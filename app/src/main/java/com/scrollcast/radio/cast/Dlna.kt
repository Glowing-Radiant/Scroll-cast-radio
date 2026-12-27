package com.scrollcast.radio.cast

import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** The device understood the request and said no. */
internal class DlnaRefused(message: String) : Exception(message)

/** Finds and talks to DLNA devices. */
internal class DlnaClient(http: OkHttpClient) {
    private val http = http.newBuilder().callTimeout(10, TimeUnit.SECONDS).followRedirects(false).build()

    /** Looks for devices on every local network until cancelled. */
    suspend fun search(onFound: suspend (DlnaRenderer) -> Unit) = withContext(Dispatchers.IO) {
        val asked = ConcurrentHashMap.newKeySet<String>()
        val addresses = localNetworks()
            .flatMap { net -> net.inetAddresses.toList().filterIsInstance<Inet4Address>().map { net to it } }
        coroutineScope {
            for ((net, address) in addresses) launch {
                try {
                    searchFrom(net, address) { url -> if (asked.add(url)) launch { describe(url)?.let { onFound(it) } } }
                } catch (_: IOException) {
                    // This network can't be searched (or went away); the others still can.
                }
            }
        }
    }

    private suspend fun searchFrom(net: NetworkInterface, address: InetAddress, onReply: (String) -> Unit) = coroutineScope {
        MulticastSocket(InetSocketAddress(address, 0)).use { socket ->
            socket.networkInterface = net
            socket.timeToLive = 4
            socket.soTimeout = 500
            val message = DlnaProtocol.searchMessage().toByteArray()
            val target = InetSocketAddress(DlnaProtocol.SEARCH_ADDRESS, DlnaProtocol.SEARCH_PORT)
            val buffer = ByteArray(8 * 1024)
            var nextAt = 0L
            while (isActive) {
                val now = System.nanoTime() / 1_000_000
                if (nextAt == 0L || now >= nextAt) {
                    // Datagrams get lost, so ask again every few seconds.
                    socket.send(DatagramPacket(message, message.size, target))
                    nextAt = now + 3_000
                }
                val packet = DatagramPacket(buffer, buffer.size)
                try { socket.receive(packet) } catch (_: SocketTimeoutException) { continue }
                val reply = String(packet.data, 0, packet.length)
                DlnaProtocol.descriptionUrl(reply, packet.address.hostAddress.orEmpty())?.let(onReply)
            }
        }
    }

    private fun describe(url: String): DlnaRenderer? = try {
        http.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (response.isSuccessful) DlnaProtocol.parseDescription(response.peekBody(MAX_XML_BYTES).string(), url) else null
        }
    } catch (_: IOException) {
        null
    }

    /** Runs [action] and returns the device's answer. */
    suspend fun call(url: String, type: String, action: String, vararg arguments: Pair<String, String>): String =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url)
                .header("SOAPAction", "\"$type#$action\"")
                .post(DlnaProtocol.envelope(type, action, arguments.toList()).toByteArray().toRequestBody(XML))
                .build()
            http.newCall(request).execute().use { response ->
                val body = response.peekBody(MAX_XML_BYTES).string()
                if (!response.isSuccessful) {
                    throw DlnaRefused(DlnaProtocol.value(body, "errorDescription") ?: "Error ${response.code}")
                }
                body
            }
        }

    private companion object {
        const val MAX_XML_BYTES = 512L * 1024
        val XML = "text/xml; charset=\"utf-8\"".toMediaType()
    }
}

/**
 * Plays on a DLNA device. There is no lasting connection: the app sends commands and asks every
 * few seconds how it's going. Radio can't really be paused on these devices, so pausing stops
 * the stream and playing starts it afresh.
 */
internal class DlnaOutput(
    private val device: DlnaRenderer,
    private val client: DlnaClient,
    private val relay: StreamRelay,
    private val scope: CoroutineScope,
    private val onLost: () -> Unit,
) : RemoteOutput {
    override var listener: RemoteOutput.Listener? = null
        set(value) {
            field = value
            if (value != null) scope.launch { readVolume() }
        }

    /** Address the relay serves the current station at, when it does. */
    private var relayed: String? = null
    private var stream: RemoteStream? = null
    /** Everything about the current station; replaced as a whole when it changes. */
    private var session: Job? = null
    private var volumeJob: Job? = null

    override fun load(stream: RemoteStream) {
        this.stream = stream
        val previous = session
        previous?.cancel()
        session = scope.launch {
            // Commands must reach the device in order.
            previous?.join()
            run(stream)
        }
    }

    override fun play() {
        stream?.let(::load)
    }

    override fun pause() = silence()

    override fun stop() {
        stream = null
        silence()
    }

    private fun silence() {
        val previous = session
        previous?.cancel()
        session = scope.launch {
            previous?.join()
            ignoringErrors { transport("Stop") }
            stopRelay()
        }
    }

    override fun release() {
        listener = null
        volumeJob?.cancel()
        stop()
    }

    private suspend fun run(stream: RemoteStream) {
        try {
            val decode = StreamFormats.needsDecoding(stream)
            try {
                start(stream, decode)
            } catch (e: DlnaRefused) {
                // The device can't play it. The phone may do better, so have it decode the station.
                if (decode) throw e
                start(stream, decode = true)
            }
        } catch (e: DlnaRefused) {
            listener?.onFailed(e.message ?: "The device wouldn't play this station.")
        } catch (_: IOException) {
            coroutineEnsureActive()
            onLost()
        }
    }

    /** Starts the station and follows it until it stops; throws [DlnaRefused] if it never plays. */
    private suspend fun start(stream: RemoteStream, decode: Boolean) {
        stopRelay()
        val url = if (decode || StreamFormats.dlnaNeedsRelay(stream)) {
            withContext(Dispatchers.IO) { relay.serve(stream, InetAddress.getByName(device.host), decode) }.also { relayed = it }
        } else {
            stream.url
        }
        val sent = if (decode) stream.copy(mimeType = StreamRelay.WAV) else stream
        // Some devices only take a new address once stopped; others object to stopping twice.
        ignoringErrors { transport("Stop") }
        transport("SetAVTransportURI", "CurrentURI" to url, "CurrentURIMetaData" to DlnaProtocol.metadata(sent, url))
        transport("Play", "Speed" to "1")
        watch(if (decode) START_TIMEOUT_NS else DIRECT_TIMEOUT_NS)
    }

    private suspend fun stopRelay() {
        val address = relayed ?: return
        relayed = null
        withContext(Dispatchers.IO) { relay.stop(address) }
    }

    private suspend fun watch(startTimeoutNs: Long) {
        var misses = 0
        var heard = false
        var polls = 0
        val startedAt = System.nanoTime()
        while (true) {
            delay(if (heard) POLL_MS else FIRST_POLL_MS)
            val state = try {
                DlnaProtocol.value(transport("GetTransportInfo"), "CurrentTransportState").also { misses = 0 }
            } catch (e: IOException) {
                coroutineEnsureActive()
                if (++misses >= MAX_MISSES) throw e
                continue
            }
            when (state) {
                "PLAYING" -> { heard = true; listener?.onPlaying() }
                "TRANSITIONING" -> listener?.onBuffering()
                "STOPPED", "PAUSED_PLAYBACK", "NO_MEDIA_PRESENT" -> if (heard) {
                    listener?.onPausedRemotely()
                    return
                }
            }
            if (!heard && System.nanoTime() - startedAt > startTimeoutNs) {
                throw DlnaRefused("The device couldn't play this station.")
            }
            if (heard && ++polls % VOLUME_EVERY == 0) readVolume()
        }
    }

    private suspend fun transport(action: String, vararg arguments: Pair<String, String>): String =
        client.call(device.transportUrl, device.transportType, action, *arguments)

    // --- Volume --------------------------------------------------------------------------------

    private suspend fun readVolume() {
        val url = device.renderingUrl ?: return
        val type = device.renderingType ?: return
        ignoringErrors {
            val level = DlnaProtocol.value(client.call(url, type, "GetVolume", "Channel" to "Master"), "CurrentVolume")
            // Not while the user is changing it: the answer may already be out of date.
            if (volumeJob?.isActive != true) level?.toIntOrNull()?.let { listener?.onVolume(it / 100f) }
        }
    }

    override fun setVolume(volume: Float) {
        val url = device.renderingUrl ?: return
        val type = device.renderingType ?: return
        volumeJob?.cancel()
        volumeJob = scope.launch {
            delay(VOLUME_SETTLE_MS) // a held key sends many steps; only the last one matters
            ignoringErrors {
                client.call(url, type, "SetVolume", "Channel" to "Master", "DesiredVolume" to (volume * 100).roundToInt().toString())
            }
        }
    }

    private suspend fun coroutineEnsureActive() = currentCoroutineContext().ensureActive()

    private suspend fun ignoringErrors(block: suspend () -> Unit) {
        try { block() } catch (_: IOException) { coroutineEnsureActive() } catch (_: DlnaRefused) {}
    }

    private companion object {
        const val FIRST_POLL_MS = 1_000L
        const val POLL_MS = 3_000L
        const val MAX_MISSES = 4
        const val VOLUME_EVERY = 3
        const val VOLUME_SETTLE_MS = 100L
        /** The same as for Google Cast: how long the phone's version gets, and the station itself. */
        const val START_TIMEOUT_NS = 20_000_000_000L
        const val DIRECT_TIMEOUT_NS = 12_000_000_000L
    }
}
