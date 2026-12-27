package com.scrollcast.radio.cast

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.PowerManager
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Passes a station on to a cast device from the phone, for streams the device can't open itself:
 * live receivers (which speak their own protocols) and, on DLNA devices, https. Streams it can't
 * play either are decoded on the way.
 *
 * A tiny HTTP server that only ever serves the current station, at an unguessable address, and
 * only listens while a station needs it.
 */
class StreamRelay(
    /** Opens a station's stream; throws [IOException] if it can't. */
    private val open: (url: String) -> DataSource,
    /** Opens a station's stream as WAV; throws [IOException] if it can't. */
    private val openDecoded: (RemoteStream) -> DataSource = { throw IOException("Can't decode") },
    /** Called as the first listener arrives and the last one leaves, to keep the phone awake. */
    private val onActive: (Boolean) -> Unit = {},
) {
    private class Served(val path: String, val mimeType: String, val address: String, val open: () -> DataSource)

    private val threads = Executors.newCachedThreadPool { Thread(it, "stream-relay").apply { isDaemon = true } }
    private val clients = ConcurrentHashMap<Socket, Future<*>>()
    private val lock = Any()
    private var active = 0
    private var server: ServerSocket? = null
    @Volatile private var served: Served? = null

    /**
     * Starts serving [stream], as [WAV] if [decoded], and returns the address [device] can fetch
     * it from. Blocks briefly.
     */
    fun serve(stream: RemoteStream, device: InetAddress, decoded: Boolean = false): String {
        val host = addressFacing(device).hostAddress
        val mimeType = if (decoded) WAV else stream.mimeType
        return synchronized(lock) {
            dropClients()
            val port = (server ?: ServerSocket(0).also { server = it; accept(it) }).localPort
            val path = "/${UUID.randomUUID()}${extension(mimeType)}"
            val address = "http://$host:$port$path"
            served = Served(path, mimeType, address) { if (decoded) openDecoded(stream) else open(stream.url) }
            address
        }
    }

    /** Stops serving [address], unless something newer has replaced it already. */
    fun stop(address: String?) = synchronized(lock) {
        if (address == null || served?.address != address) return@synchronized
        served = null
        runCatching { server?.close() }
        server = null
        dropClients()
    }

    private fun dropClients() {
        for ((socket, job) in clients.entries.toList()) {
            clients.remove(socket)
            runCatching { socket.close() }
            job.cancel(true)
        }
    }

    private fun accept(server: ServerSocket) {
        threads.execute {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                clients[socket] = threads.submit {
                    try {
                        socket.use(::answer)
                    } catch (_: IOException) {
                        // The device hung up, or the station did; either way this listener is done.
                    } finally {
                        clients.remove(socket)
                    }
                }
                // It may have finished before it was filed.
                if (socket.isClosed) clients.remove(socket)
            }
        }
    }

    private fun answer(socket: Socket) {
        socket.soTimeout = REQUEST_TIMEOUT_MS
        val input = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val request = input.readLine()?.split(' ') ?: return
        while (!input.readLine().isNullOrEmpty()) Unit

        val out = socket.getOutputStream()
        fun head(status: String, type: String? = null) = out.write(
            buildString {
                append("HTTP/1.1 ").append(status).append("\r\n")
                if (type != null) append("Content-Type: ").append(type).append("\r\n")
                append("Accept-Ranges: none\r\nCache-Control: no-cache\r\nAccess-Control-Allow-Origin: *\r\n")
                append("transferMode.dlna.org: Streaming\r\nConnection: close\r\n\r\n")
            }.toByteArray(Charsets.ISO_8859_1),
        )

        val method = request.first()
        val station = served
        if (station == null || request.getOrNull(1) != station.path) return head("404 Not Found")
        if (method == "HEAD") return head("200 OK", station.mimeType)
        if (method != "GET") return head("405 Method Not Allowed")

        setActive(true)
        var source: DataSource? = null
        try {
            source = try { station.open() } catch (_: IOException) { return head("502 Bad Gateway") }
            head("200 OK", station.mimeType)
            val buffer = ByteArray(16 * 1024)
            while (served === station) {
                val n = source.read(buffer, 0, buffer.size)
                if (n == C.RESULT_END_OF_INPUT) break
                out.write(buffer, 0, n)
            }
        } finally {
            runCatching { source?.close() }
            setActive(false)
        }
    }

    private fun setActive(started: Boolean) = synchronized(lock) {
        active += if (started) 1 else -1
        if (started && active == 1) onActive(true)
        if (!started && active == 0) onActive(false)
    }

    companion object {
        private const val REQUEST_TIMEOUT_MS = 10_000
        const val WAV = "audio/wav"

        /** A relay that keeps the phone and its Wi-Fi awake while a device is listening. */
        fun create(context: Context, sources: DataSource.Factory): StreamRelay {
            val app = context.applicationContext
            val wake = app.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScrollCast:relay").apply { setReferenceCounted(false) }
            @Suppress("DEPRECATION") // Its replacement only works with the screen on.
            val wifi = app.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ScrollCast:relay").apply { setReferenceCounted(false) }
            fun DataSource.opened(url: String) = apply {
                try {
                    open(DataSpec(Uri.parse(url)))
                } catch (e: IOException) {
                    runCatching { close() }
                    throw e
                }
            }
            return StreamRelay(
                open = { url -> sources.createDataSource().opened(url) },
                openDecoded = { stream -> DecodedStream(app, sources, stream).opened(stream.url) },
            ) { active ->
                if (active) {
                    @Suppress("WakelockTimeout") // Radio has no end; released when the device stops listening.
                    wake.acquire()
                    wifi.acquire()
                } else {
                    wifi.release()
                    wake.release()
                }
            }
        }

        /** The phone's own IPv4 address on the network [device] is on. Sends nothing. */
        fun addressFacing(device: InetAddress): InetAddress {
            // A device known by its IPv6 address can still use the other kind, which fits in a URL.
            if (device !is Inet4Address) {
                localNetworks().flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address }?.let { return it }
            }
            return DatagramSocket().use { it.connect(device, 9); it.localAddress }
        }

        /** Some devices go by the file name. */
        private fun extension(mimeType: String): String = when (mimeType) {
            "audio/mpeg" -> ".mp3"
            "audio/aac" -> ".aac"
            "audio/ogg" -> ".ogg"
            "audio/flac" -> ".flac"
            WAV -> ".wav"
            else -> ""
        }
    }
}
