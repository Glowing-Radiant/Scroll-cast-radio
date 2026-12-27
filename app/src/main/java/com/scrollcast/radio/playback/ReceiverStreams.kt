package com.scrollcast.radio.playback

import android.net.Uri
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.WebSocket
import okio.ByteString
import java.net.URLDecoder

/**
 * A public KiwiSDR receiver (https://kiwisdr.com), listened to on the frequency and mode its
 * owner set as the default, as its own web page does. Each listener takes one of the receiver's
 * few channels, so the connection is closed as soon as playback stops (see [PlaybackService]).
 *
 * Protocol as spoken by kiwiclient (github.com/jks-prv/kiwiclient): text commands go up, and
 * "MSG" (settings) and "SND" (audio) frames come down. Audio arrives as IMA ADPCM, which is
 * decoded here and handed to the player as an endless 16-bit WAV stream.
 */
internal class KiwiSdrStream(uri: Uri) : SocketStream() {
    private val stamp = System.currentTimeMillis() / 1000

    /**
     * kiwiclient's own address first; older receivers ignore it, and take the audio-only address
     * of their web page instead. Either way the receiver knows this is an app, not its page, and
     * applies the owner's limit on app listeners (see [com.scrollcast.radio.data.providers.KiwiSdrProvider]).
     */
    override val urls = listOf(
        SocketStreams.socketUrl(uri, "$stamp/SND"),
        SocketStreams.socketUrl(uri, "no_wf/$stamp/SND"),
    )

    /** For receivers behind a converter: the frequency shown minus this is what the hardware tunes. */
    private val freqOffsetKhz = uri.getQueryParameter("offset")?.toDoubleOrNull() ?: 0.0

    private var decoder = KiwiAudio.Adpcm()
    private var audioRate = 0
    private var tuned = false
    private var headerSent = false
    private var lastKeepaliveNs = 0L

    override fun onRetry() {
        decoder = KiwiAudio.Adpcm()
        audioRate = 0
        tuned = false
        headerSent = false
    }

    override fun onConnected(ws: WebSocket) {
        ws.send("SET auth t=kiwi p=")
    }

    override fun onText(ws: WebSocket, text: String) {
        if (text.startsWith("MSG")) onKiwiMessage(ws, text.drop(4))
    }

    override fun onBinary(ws: WebSocket, bytes: ByteString) {
        if (bytes.size < 3) return
        when (bytes.substring(0, 3).utf8()) {
            "MSG" -> onKiwiMessage(ws, bytes.substring(minOf(4, bytes.size)).utf8())
            "SND" -> onSound(ws, bytes)
        }
    }

    private fun onKiwiMessage(ws: WebSocket, body: String) {
        for (pair in body.split(' ')) {
            val key = pair.substringBefore('=')
            val value = pair.substringAfter('=', "")
            when (key) {
                // Also what a receiver says when its owner allows no (more) app listeners.
                "too_busy" -> fail("All channels on this receiver are busy.", refused = true)
                "badp" -> if (value != "0") fail("This receiver isn't taking listeners right now.", refused = true)
                "down" -> fail("This receiver is down.", refused = true)
                "redirect" -> fail("This receiver has moved.", refused = true)
                // Owner limits the web page also reports: daily time per listener, reserved for one use.
                "ip_limit" -> fail("Today's listening time on this receiver is used up.", refused = true)
                "exclusive_use" -> fail("This receiver is reserved right now.", refused = true)
                "inactivity_timeout" -> fail("This receiver's time limit was reached.")
                "sample_rate" -> {
                    ws.send("SET squelch=0 max=0")
                    ws.send("SET genattn=0")
                    ws.send("SET gen=0 mix=-1")
                }
                "load_cfg" -> KiwiAudio.initialTuning(value)?.let { (freq, mode) -> tune(ws, freq, mode) }
                "audio_rate" -> {
                    audioRate = value.toDoubleOrNull()?.toInt() ?: 0
                    ws.send("SET AR OK in=$audioRate out=44100")
                    if (!tuned) tune(ws, KiwiAudio.FALLBACK_FREQ_KHZ, "am")
                }
            }
        }
    }

    private fun tune(ws: WebSocket, freqKhz: Double, mode: String) {
        if (tuned) return
        tuned = true
        val (kiwiMode, low, high) = KiwiAudio.passband(mode)
        ws.send("SET ident_user=ScrollCastRadio")
        ws.send("SET mod=$kiwiMode low_cut=$low high_cut=$high freq=${"%.3f".format(java.util.Locale.ROOT, freqKhz - freqOffsetKhz)}")
        ws.send("SET agc=1 hang=0 thresh=-100 slope=6 decay=1000 manGain=50")
        keepalive(ws)
    }

    private fun keepalive(ws: WebSocket) {
        lastKeepaliveNs = System.nanoTime()
        ws.send("SET keepalive")
    }

    private fun onSound(ws: WebSocket, frame: ByteString) {
        if (frame.size <= KiwiAudio.SND_HEADER) return
        val flags = frame[3].toInt() and 0xff
        if (flags and KiwiAudio.FLAG_STEREO != 0) return // I/Q; never asked for
        val payload = frame.substring(KiwiAudio.SND_HEADER).toByteArray()
        val samples = if (flags and KiwiAudio.FLAG_COMPRESSED != 0) decoder.decode(payload) else KiwiAudio.bigEndianPcm(payload)
        if (!headerSent) {
            headerSent = true
            deliver(KiwiAudio.wavHeader(audioRate.takeIf { it > 0 } ?: KiwiAudio.DEFAULT_RATE))
        }
        deliver(KiwiAudio.littleEndian(samples))
        // The receiver drops listeners that go quiet; kiwiclient answers at most once a second.
        if (System.nanoTime() - lastKeepaliveNs >= 1_000_000_000L) keepalive(ws)
    }
}

/** The parts of the KiwiSDR protocol that are plain data, kept apart so they can be tested. */
internal object KiwiAudio {
    const val SND_HEADER = 10 // "SND", flags, sequence (4), S-meter (2)
    const val FLAG_STEREO = 0x08
    const val FLAG_COMPRESSED = 0x10
    const val DEFAULT_RATE = 12_000

    /** Used only if a receiver sends no settings: the 10 MHz time-signal channel. */
    const val FALLBACK_FREQ_KHZ = 10_000.0

    private val json = Json { ignoreUnknownKeys = true }

    /** The receiver's start-up frequency (kHz) and mode, from the URL-encoded JSON of "MSG load_cfg=". */
    fun initialTuning(encodedCfg: String): Pair<Double, String>? = runCatching {
        val cfg = json.parseToJsonElement(URLDecoder.decode(encodedCfg, "UTF-8")).jsonObject
        val init = cfg["init"]?.jsonObject ?: return null
        val freq = init["freq"]?.jsonPrimitive?.doubleOrNull?.takeIf { it > 0 } ?: return null
        freq to (init["mode"]?.jsonPrimitive?.contentOrNull ?: "am").lowercase()
    }.getOrNull()

    /**
     * The Kiwi mode to ask for and its audio passband (Hz), following the web page's defaults.
     * Modes the app can't play as mono audio (I/Q, DRM) fall back to AM.
     */
    fun passband(mode: String): Triple<String, Int, Int> = when (mode) {
        "amn" -> Triple("amn", -2500, 2500)
        "amw" -> Triple("amw", -6000, 6000)
        "sam", "sal", "sau", "sas", "qam" -> Triple("sam", -4900, 4900)
        "usb" -> Triple("usb", 300, 2700)
        "usn" -> Triple("usn", 300, 2400)
        "lsb" -> Triple("lsb", -2700, -300)
        "lsn" -> Triple("lsn", -2400, -300)
        "cw" -> Triple("cw", 300, 700)
        "cwn" -> Triple("cwn", 470, 530)
        "nbfm" -> Triple("nbfm", -6000, 6000)
        "nnfm" -> Triple("nnfm", -3000, 3000)
        else -> Triple("am", -4900, 4900)
    }

    fun bigEndianPcm(bytes: ByteArray): ShortArray =
        ShortArray(bytes.size / 2) { i -> ((bytes[2 * i].toInt() shl 8) or (bytes[2 * i + 1].toInt() and 0xff)).toShort() }

    fun littleEndian(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        samples.forEachIndexed { i, s ->
            out[2 * i] = s.toInt().toByte()
            out[2 * i + 1] = (s.toInt() shr 8).toByte()
        }
        return out
    }

    /** Header of a 16-bit WAV stream with no end: both sizes are the "unknown" value. */
    fun wavHeader(sampleRate: Int, channels: Int = 1): ByteArray {
        val out = java.io.ByteArrayOutputStream(44)
        fun text(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun int(v: Int) = repeat(4) { out.write(v ushr (8 * it) and 0xff) }
        fun short(v: Int) = repeat(2) { out.write(v ushr (8 * it) and 0xff) }
        text("RIFF"); int(-1); text("WAVE")
        text("fmt "); int(16); short(1); short(channels); int(sampleRate); int(sampleRate * channels * 2); short(channels * 2); short(16)
        text("data"); int(-1)
        return out.toByteArray()
    }

    /** IMA ADPCM as KiwiSDR sends it: low nibble first, state carried from frame to frame. */
    class Adpcm {
        private var index = 0
        private var previous = 0

        fun decode(data: ByteArray): ShortArray {
            val out = ShortArray(data.size * 2)
            data.forEachIndexed { i, b ->
                out[2 * i] = sample(b.toInt() and 0x0f)
                out[2 * i + 1] = sample((b.toInt() shr 4) and 0x0f)
            }
            return out
        }

        private fun sample(code: Int): Short {
            val step = STEPS[index]
            index = (index + INDEX_ADJUST[code]).coerceIn(0, STEPS.size - 1)
            var difference = step shr 3
            if (code and 1 != 0) difference += step shr 2
            if (code and 2 != 0) difference += step shr 1
            if (code and 4 != 0) difference += step
            if (code and 8 != 0) difference = -difference
            previous = (previous + difference).coerceIn(-32768, 32767)
            return previous.toShort()
        }

        private companion object {
            val STEPS = intArrayOf(
                7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34,
                37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
                157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494,
                544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552,
                1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026,
                4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442,
                11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623,
                27086, 29794, 32767,
            )
            val INDEX_ADJUST = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8)
        }
    }
}

/**
 * A public FM-DX Webserver tuner (https://servers.fmdx.org): whatever station it is tuned to
 * right now, as MP3. The tuner is shared by everyone listening, so the app never changes it.
 */
internal class FmDxStream(uri: Uri) : SocketStream() {
    override val urls = listOf(SocketStreams.socketUrl(uri, "audio"))

    override fun onConnected(ws: WebSocket) {
        // Asks the server's 3LAS audio stream for MP3 instead of its WebRTC/WAV options.
        ws.send("""{"type":"fallback","data":"mp3"}""")
    }

    override fun onBinary(ws: WebSocket, bytes: ByteString) = deliver(bytes.toByteArray())
}
