package com.scrollcast.radio.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Live receivers (KiwiSDR, FM-DX) stream over a WebSocket rather than plain HTTP. Their stations
 * carry stream addresses with schemes of their own, e.g. `kiwisdr://host:8073/` or
 * `fmdxs://host/path/` (the trailing "s" for receivers on https), which [RoutingDataSource]
 * sends here instead of to the HTTP stack.
 */
object SocketStreams {
    const val KIWISDR = "kiwisdr"
    const val FMDX = "fmdx"

    /** The scheme for a receiver at [webUrl], e.g. ("fmdx", "https://…") → "fmdxs". */
    fun scheme(base: String, webUrl: String): String = if (webUrl.startsWith("https://")) base + "s" else base

    private fun kind(url: String): String? = url.substringBefore("://", "").removeSuffix("s").takeIf { it == KIWISDR || it == FMDX }

    fun isSocketStream(url: String): Boolean = kind(url) != null

    /** Whether [url] is a KiwiSDR receiver, whose sound arrives at a very low rate. */
    fun isKiwiSdr(url: String): Boolean = kind(url) == KIWISDR

    /** What the player should expect: KiwiSDR audio arrives as WAV, FM-DX as MP3. */
    fun mimeType(url: String): String? = when (kind(url)) {
        KIWISDR -> MimeTypes.AUDIO_WAV
        FMDX -> MimeTypes.AUDIO_MPEG
        else -> null
    }

    internal fun open(uri: Uri): SocketStream? = when (uri.scheme) {
        KIWISDR, KIWISDR + "s" -> KiwiSdrStream(uri)
        FMDX, FMDX + "s" -> FmDxStream(uri)
        else -> null
    }

    /** The socket address on the receiver's own scheme, e.g. kiwisdrs://h/ + "kiwi/1/SND" → wss://h/kiwi/1/SND. */
    internal fun socketUrl(uri: Uri, path: String): String {
        val secure = uri.scheme.orEmpty().endsWith("s")
        val base = uri.encodedPath.orEmpty().let { if (it.endsWith("/")) it else "$it/" }
        return (if (secure) "wss://" else "ws://") + uri.encodedAuthority + base + path
    }
}

/** A receiver turned us away (busy, closed to us, down): trying again right away won't help. */
internal class ReceiverRefused(message: String) : FileNotFoundException(message)

/**
 * One connection to a receiver. Subclasses speak its protocol and [deliver] the bytes the player
 * reads; bytes queue here until it does.
 *
 * A receiver may offer several addresses ([urls]) because software versions differ in which they
 * accept. Each is tried in turn until one answers: an address that is refused, or that stays
 * silent for [SILENT_MS], moves on to the next.
 */
internal abstract class SocketStream {
    abstract val urls: List<String>

    private val chunks = LinkedBlockingDeque<ByteArray>()
    private val queued = AtomicLong()
    @Volatile private var failure: IOException? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var started = false
    @Volatile private var closed = false
    private var http: OkHttpClient? = null
    /** Which attempt is current; callbacks from earlier ones are ignored. */
    private val attempt = AtomicInteger()

    protected open fun onConnected(ws: WebSocket) {}
    protected open fun onText(ws: WebSocket, text: String) {}
    protected open fun onBinary(ws: WebSocket, bytes: ByteString) {}

    /** Forget protocol state before trying the next address. */
    protected open fun onRetry() {}

    protected fun deliver(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        chunks.addLast(bytes)
        queued.addAndGet(bytes.size.toLong())
        // While paused the player stops reading; keep only the latest audio.
        while (queued.get() > MAX_QUEUED_BYTES) {
            val dropped = chunks.pollFirst() ?: break
            if (dropped === END) { chunks.addFirst(END); break }
            queued.addAndGet(-dropped.size.toLong())
        }
    }

    /** Ends the stream with [message]; [refused] means trying again won't help. */
    protected fun fail(message: String, refused: Boolean = false) {
        if (failure == null) failure = if (refused) ReceiverRefused(message) else IOException(message)
        chunks.addLast(END)
        socket?.cancel()
    }

    fun connect(http: OkHttpClient) {
        this.http = http
        connectTo(0)
    }

    private fun connectTo(index: Int) {
        val client = http ?: return
        if (closed) return
        val id = attempt.incrementAndGet()
        socket = client.newWebSocket(Request.Builder().url(urls[index]).build(), Attempt(id, index))
    }

    /** Moves on to the next address if there is one; false when this was the last. */
    private fun retry(index: Int): Boolean {
        if (started || index + 1 >= urls.size) return false
        socket?.cancel()
        onRetry()
        connectTo(index + 1)
        return true
    }

    private inner class Attempt(private val id: Int, private val index: Int) : WebSocketListener() {
        @Volatile private var heard = false
        private val current get() = id == attempt.get() && !closed

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!current) return
            onConnected(webSocket)
            TIMER.schedule({ if (current && !heard) retry(index) }, SILENT_MS, TimeUnit.MILLISECONDS)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!current) return
            heard = true
            onText(webSocket, text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!current) return
            heard = true
            onBinary(webSocket, bytes)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (!current) return
            if (!heard && retry(index)) return
            fail(reason.ifBlank { "The receiver closed the connection." })
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!current) return
            if (!heard && retry(index)) return
            fail(t.message ?: "Couldn't reach the receiver.")
        }
    }

    /** Waits for the first audio, so an unreachable or busy receiver fails before playback starts. */
    fun awaitAudio() {
        val first = take(OPEN_TIMEOUT_S)
        if (first === END) {
            val error = failure
            throw if (error is ReceiverRefused) error else ReceiverRefused(error?.message ?: "The receiver closed the connection.")
        }
        chunks.addFirst(first)
        queued.addAndGet(first.size.toLong())
        started = true
    }

    /** The next chunk of audio, or null at the end of the stream. */
    fun next(): ByteArray? {
        val chunk = take(READ_TIMEOUT_S)
        if (chunk === END) {
            chunks.addFirst(END)
            failure?.let { throw it }
            return null
        }
        return chunk
    }

    private fun take(timeoutS: Long): ByteArray {
        val chunk = try {
            chunks.pollFirst(timeoutS, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        } ?: throw if (started) IOException("The receiver stopped sending.") else ReceiverRefused("The receiver didn't answer.")
        queued.addAndGet(-chunk.size.toLong())
        return chunk
    }

    fun close() {
        closed = true
        socket?.close(1000, null)
        socket = null
        chunks.clear()
        chunks.addLast(END)
    }

    private companion object {
        val END = ByteArray(0)
        const val MAX_QUEUED_BYTES = 1L shl 20
        const val OPEN_TIMEOUT_S = 20L
        const val READ_TIMEOUT_S = 20L
        const val SILENT_MS = 4_000L

        /** Watches for addresses that connect but never answer. */
        val TIMER: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "receiver-watchdog").apply { isDaemon = true }
        }
    }
}

/** Reads a [SocketStream] for the player. */
internal class SocketDataSource(private val http: OkHttpClient) : BaseDataSource(/* isNetwork = */ true) {
    private var stream: SocketStream? = null
    private var uri: Uri? = null
    private var chunk: ByteArray? = null
    private var offset = 0
    private var transferring = false

    override fun open(dataSpec: DataSpec): Long {
        val s = SocketStreams.open(dataSpec.uri) ?: throw IOException("Not a receiver stream: ${dataSpec.uri}")
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        stream = s
        s.connect(http)
        s.awaitAudio()
        transferStarted(dataSpec)
        transferring = true
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        var current = chunk
        if (current == null || this.offset >= current.size) {
            current = stream?.next() ?: return C.RESULT_END_OF_INPUT
            chunk = current
            this.offset = 0
        }
        val n = minOf(length, current.size - this.offset)
        System.arraycopy(current, this.offset, buffer, offset, n)
        this.offset += n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        val s = stream ?: return
        stream = null
        uri = null
        chunk = null
        s.close()
        // Only a stream that got as far as playing has a transfer to end.
        if (transferring) {
            transferring = false
            transferEnded()
        }
    }
}

/** HTTP for ordinary stations, [SocketDataSource] for receivers. */
internal class RoutingDataSource(
    private val http: DataSource,
    private val socket: SocketDataSource,
) : DataSource {
    private var active: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        http.addTransferListener(transferListener)
        socket.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val target = if (SocketStreams.isSocketStream(dataSpec.uri.toString())) socket else http
        active = target
        return target.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        active?.read(buffer, offset, length) ?: throw IOException("Not open")

    override fun getUri(): Uri? = active?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders ?: emptyMap()

    override fun close() {
        val target = active ?: return
        active = null
        target.close()
    }

    class Factory(private val http: DataSource.Factory, private val client: OkHttpClient) : DataSource.Factory {
        override fun createDataSource(): DataSource = RoutingDataSource(http.createDataSource(), SocketDataSource(client))
    }
}
