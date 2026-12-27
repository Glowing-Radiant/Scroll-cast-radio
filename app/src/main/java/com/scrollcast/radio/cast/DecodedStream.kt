package com.scrollcast.radio.cast

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.scrollcast.radio.playback.AudioOnly
import com.scrollcast.radio.playback.KiwiAudio
import com.scrollcast.radio.playback.SocketStreams
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArraySet

/**
 * A station as plain, endless 16-bit WAV, made by the phone's own player with its sound going
 * here instead of to the speaker. So a cast device can play whatever the phone can.
 */
internal class DecodedStream(
    private val context: Context,
    private val sources: DataSource.Factory,
    private val stream: RemoteStream,
) : DataSource, Player.Listener {
    private val main = Handler(Looper.getMainLooper())
    /**
     * Receivers send sound no faster than it is heard, so a device that starts right away has
     * nothing in hand and stops again at once. Silence first gives it a reserve. Google Cast
     * wants about 5 seconds; with less it stops for as long as it takes to collect that.
     */
    private val pipe = PcmPipe(leadMs = if (SocketStreams.isSocketStream(stream.url)) LEAD_MS else 0)
    /** Only touched on the main thread. */
    private var player: ExoPlayer? = null

    /** Waits until there is sound; throws if the station doesn't play here either. */
    override fun open(dataSpec: DataSpec): Long {
        main.post(::start)
        pipe.awaitSound(START_TIMEOUT_MS)
        return C.LENGTH_UNSET.toLong()
    }

    private fun start() {
        // One rate and at most two channels for the whole stream: a WAV can't change on the way,
        // but stations do, for example when an advert starts.
        val mixer = ChannelMixingAudioProcessor().apply {
            for (n in 1..2) putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(n, 2))
            for (n in 3..6) putChannelMixingMatrix(ChannelMixingMatrix.createForConstantPower(n, 2))
        }
        val resampler = SonicAudioProcessor()
        // Devices collect a fixed amount of data before they start, about 230 KB on Google Cast.
        // At KiwiSDR's low rate that takes 10 seconds. Other stations keep the rate they have.
        if (SocketStreams.isKiwiSdr(stream.url)) resampler.setOutputSampleRateHz(FULL_RATE)
        val renderers = object : AudioOnly.RenderersFactory(context) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf(mixer, resampler))
                    .setAudioOutputProvider(PcmOutputProvider(pipe, onFirstRate = resampler::setOutputSampleRateHz))
                    .build()
        }
        player = ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(sources))
            .setLooper(Looper.getMainLooper())
            .build()
            .also { player ->
                AudioOnly(player).attach()
                player.addListener(this)
                player.setMediaItem(MediaItem.Builder().setUri(stream.url).setMimeType(stream.mimeType).build())
                player.playWhenReady = true
                player.prepare()
            }
    }

    override fun onPlayerError(error: PlaybackException) = pipe.finish()

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_ENDED) pipe.finish()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = pipe.read(buffer, offset, length)

    override fun close() {
        pipe.finish()
        main.post {
            player?.release()
            player = null
        }
    }

    override fun getUri(): Uri = Uri.parse(stream.url)
    override fun addTransferListener(transferListener: TransferListener) = Unit

    private companion object {
        const val START_TIMEOUT_MS = 15_000L
        const val FULL_RATE = 48_000
        const val LEAD_MS = 6_000
    }
}

/** Sound on its way from the player's thread to the one that sends it. */
internal class PcmPipe(private val capacity: Int = 2 * 1024 * 1024, private val leadMs: Int = 0) {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") // for wait and notify
    private val lock = Object()
    private val chunks = ArrayDeque<ByteArray>()
    private var taken = 0
    private var size = 0
    private var started = false
    private var sounding = false
    private var finished = false

    fun hasRoom(): Boolean = synchronized(lock) { size < capacity }

    /** Called before the first sound. Later calls change nothing: the format is fixed by then. */
    fun start(sampleRate: Int, channels: Int) = synchronized(lock) {
        if (!started) {
            started = true
            add(KiwiAudio.wavHeader(sampleRate, channels))
            add(ByteArray(sampleRate * leadMs / 1_000 * channels * 2))
        }
    }

    fun write(sound: ByteArray) = synchronized(lock) {
        if (!finished) {
            sounding = true
            add(sound)
        }
    }

    private fun add(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        chunks += bytes
        size += bytes.size
        lock.notifyAll()
    }

    /** No more sound will come; what is already here can still be read. */
    fun finish() = synchronized(lock) {
        finished = true
        lock.notifyAll()
    }

    fun awaitSound(timeoutMs: Long) = synchronized(lock) {
        val until = System.nanoTime() + timeoutMs * 1_000_000
        while (!sounding && !finished) {
            val left = (until - System.nanoTime()) / 1_000_000
            if (left <= 0) break
            pause(left)
        }
        if (!sounding) throw IOException("The station doesn't play")
    }

    /** Waits for sound. Returns [C.RESULT_END_OF_INPUT] when there won't be any more. */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int = synchronized(lock) {
        while (chunks.isEmpty() && !finished) pause(0)
        val chunk = chunks.firstOrNull() ?: return C.RESULT_END_OF_INPUT
        val n = minOf(length, chunk.size - taken)
        chunk.copyInto(buffer, offset, taken, taken + n)
        taken += n
        size -= n
        if (taken == chunk.size) {
            chunks.removeFirst()
            taken = 0
        }
        n
    }

    private fun pause(ms: Long) = try {
        lock.wait(ms)
    } catch (_: InterruptedException) {
        throw InterruptedIOException()
    }
}

/** Gives the player [PcmOutput]s to play through instead of the phone's speaker. */
private class PcmOutputProvider(private val pipe: PcmPipe, private val onFirstRate: (Int) -> Unit) : AudioOutputProvider {
    private var rate = 0

    // Anything but plain sound (Dolby and the like) has to be decoded first.
    override fun getFormatSupport(config: AudioOutputProvider.FormatConfig): AudioOutputProvider.FormatSupport {
        val plain = config.format.sampleMimeType == MimeTypes.AUDIO_RAW && config.format.pcmEncoding == C.ENCODING_PCM_16BIT
        if (!plain) return AudioOutputProvider.FormatSupport.UNSUPPORTED
        return AudioOutputProvider.FormatSupport.Builder()
            .setFormatSupportLevel(AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY).build()
    }

    override fun getOutputConfig(config: AudioOutputProvider.FormatConfig): AudioOutputProvider.OutputConfig {
        if (rate == 0) {
            rate = config.format.sampleRate
            onFirstRate(rate)
        }
        return AudioOutputProvider.OutputConfig.Builder()
            .setEncoding(config.format.pcmEncoding)
            .setSampleRate(config.format.sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .setBufferSize(PcmOutput.AHEAD_S * config.format.sampleRate * PcmOutput.FRAME_BYTES)
            .setAudioAttributes(config.audioAttributes)
            .build()
    }

    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput = PcmOutput(config.sampleRate, pipe)

    override fun addListener(listener: AudioOutputProvider.Listener) = Unit
    override fun removeListener(listener: AudioOutputProvider.Listener) = Unit
    override fun release() = Unit
}

/**
 * Takes stereo 16-bit sound and "plays" it at normal speed by the clock, as the player expects,
 * but accepts it a few seconds early, so the device has something in hand when the network
 * hiccups. Only used on the player's thread.
 */
internal class PcmOutput(
    private val sampleRate: Int,
    private val pipe: PcmPipe,
    private val now: () -> Long = System::nanoTime,
) : AudioOutput {
    private val listeners = CopyOnWriteArraySet<AudioOutput.Listener>()
    private var writtenFrames = 0L
    /** How far playing had come when it was last started or stopped, and when that was. */
    private var playedUs = 0L
    private var since: Long? = null

    override fun play() {
        if (since == null) since = now()
    }

    override fun pause() {
        playedUs = getPositionUs()
        since = null
    }

    override fun getPositionUs(): Long {
        val writtenUs = writtenFrames * C.MICROS_PER_SECOND / sampleRate
        val position = playedUs + (since?.let { (now() - it) / 1_000 } ?: 0)
        if (position <= writtenUs) return position
        // Ran out of sound: time stands still until there is more.
        playedUs = writtenUs
        if (since != null) since = now()
        return writtenUs
    }

    override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
        val aheadUs = writtenFrames * C.MICROS_PER_SECOND / sampleRate - getPositionUs()
        if (aheadUs >= AHEAD_S * C.MICROS_PER_SECOND || !pipe.hasRoom()) return false
        val sound = ByteArray(buffer.remaining())
        buffer.get(sound)
        pipe.start(sampleRate, FRAME_BYTES / 2)
        pipe.write(sound)
        writtenFrames += sound.size / FRAME_BYTES
        return true
    }

    override fun flush() {
        writtenFrames = 0
        playedUs = 0
        if (since != null) since = now()
    }

    override fun stop() = Unit // plays out what it has, as the clock does anyway

    override fun release() = listeners.forEach { it.onReleased() }

    override fun getSampleRate() = sampleRate
    override fun getBufferSizeInFrames() = AHEAD_S.toLong() * sampleRate
    override fun isStalled() = false
    override fun isOffloadedPlayback() = false
    override fun getAudioSessionId() = C.AUDIO_SESSION_ID_UNSET
    override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT
    override fun addListener(listener: AudioOutput.Listener) { listeners += listener }
    override fun removeListener(listener: AudioOutput.Listener) { listeners -= listener }

    // Nothing here applies to sound that isn't played on the phone.
    override fun setVolume(volume: Float) = Unit
    override fun setPlaybackParameters(playbackParams: PlaybackParameters) = Unit
    override fun setOffloadDelayPadding(delayInFrames: Int, paddingInFrames: Int) = Unit
    override fun setOffloadEndOfStream() = Unit
    override fun attachAuxEffect(effectId: Int) = Unit
    override fun setAuxEffectSendLevel(level: Float) = Unit
    override fun setPreferredDevice(preferredDevice: AudioDeviceInfo?) = Unit

    companion object {
        const val AHEAD_S = 8
        const val FRAME_BYTES = 4
    }
}
