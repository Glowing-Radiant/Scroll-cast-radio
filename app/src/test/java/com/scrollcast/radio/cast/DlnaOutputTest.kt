package com.scrollcast.radio.cast

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plays through a make-believe DLNA speaker that really fetches the stream it's given. */
class DlnaOutputTest {
    /** Endless sound, or a dead station. */
    private class FakeSource : DataSource {
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long = C.LENGTH_UNSET.toLong()
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            buffer.fill(7, offset, offset + length)
            return length
        }
        override fun getUri(): Uri? = null
        override fun close() = Unit
    }

    private class FakeSpeaker : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${server.localPort}/control"
        val actions = CopyOnWriteArrayList<String>()
        @Volatile var state = "STOPPED"
        @Volatile var uri = ""
        @Volatile var received = 0
        @Volatile var refuse = false
        @Volatile var onlyWav = false

        init {
            thread(isDaemon = true) {
                while (true) {
                    val socket = try { server.accept() } catch (_: IOException) { break }
                    thread(isDaemon = true) { socket.use { s ->
                        val input = s.getInputStream()
                        val head = StringBuilder()
                        while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                        val length = Regex("(?i)content-length: (\\d+)").find(head)!!.groupValues[1].toInt()
                        val body = String(input.readNBytes(length))
                        val action = Regex("SOAPAction: \".*#(\\w+)\"").find(head)!!.groupValues[1]
                        if (action != "GetTransportInfo" && action != "GetVolume") actions += action
                        val answer = act(action, body)
                        val status = if (answer == null) "500 Internal Server Error" else "200 OK"
                        val xml = "<r>${answer ?: "<errorDescription>Unsupported</errorDescription>"}</r>"
                        s.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: ${xml.length}\r\nConnection: close\r\n\r\n$xml".toByteArray())
                    } }
                }
            }
        }

        private fun act(action: String, body: String): String? {
            when (action) {
                "SetAVTransportURI" -> {
                    val next = DlnaProtocol.value(body, "CurrentURI")!!
                    if (refuse || onlyWav && !next.endsWith(".wav")) return null
                    uri = next
                }
                "Play" -> {
                    val connection = URL(uri).openConnection() as HttpURLConnection
                    received = connection.inputStream.use { it.readNBytes(50_000).size }
                    state = "PLAYING"
                }
                "Stop" -> state = "STOPPED"
                "GetTransportInfo" -> return "<CurrentTransportState>$state</CurrentTransportState>"
                "GetVolume" -> return "<CurrentVolume>40</CurrentVolume>"
            }
            return ""
        }

        override fun close() = server.close()
    }

    private class Log : RemoteOutput.Listener {
        val events = CopyOnWriteArrayList<String>()
        override fun onPlaying() { events += "playing" }
        override fun onBuffering() { events += "buffering" }
        override fun onPausedRemotely() { events += "paused" }
        override fun onEnded() { events += "ended" }
        override fun onFailed(message: String) { events += "failed: $message" }
        override fun onVolume(volume: Float) { events += "volume $volume" }
    }

    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val speaker = FakeSpeaker()
    private val relay = StreamRelay({ url -> if ("dead" in url) throw IOException() else FakeSource() }, { FakeSource() })
    private val log = Log()
    private var lost = false
    private val type = "urn:schemas-upnp-org:service:AVTransport:1"
    private val output = DlnaOutput(
        DlnaRenderer("id", "Speaker", "", "127.0.0.1", type, speaker.url, type, speaker.url),
        DlnaClient(OkHttpClient()), relay, CoroutineScope(SupervisorJob() + main), onLost = { lost = true },
    )

    private fun onMain(block: () -> Unit) = runBlocking { withContext(main) { block() } }
    private fun await(what: String, condition: () -> Boolean) = runBlocking {
        try { withTimeout(8_000) { while (!condition()) delay(20) } }
        catch (e: Exception) { throw AssertionError("No $what. Events ${log.events}, actions ${speaker.actions}", e) }
    }

    @After fun close() { speaker.close(); main.close() }

    @Test
    fun playsHttpsThroughThePhoneThenStops() {
        onMain { output.listener = log; output.load(RemoteStream("https://station/live", "audio/mpeg", "A & B")) }
        await("playing") { "playing" in log.events }
        assertEquals(50_000, speaker.received)
        assertTrue(speaker.uri, speaker.uri.startsWith("http://127.0.0.1:") && speaker.uri.endsWith(".mp3"))
        assertEquals(listOf("Stop", "SetAVTransportURI", "Play"), speaker.actions.toList())
        await("volume") { "volume 0.4" in log.events }

        onMain { output.pause() }
        await("stop") { speaker.actions.last() == "Stop" }
        // The relay stops listening with it.
        await("closed relay") { runCatching { URL(speaker.uri).openStream().close() }.isFailure }
        assertFalse("paused" in log.events)

        onMain { output.play() }
        await("second start") { speaker.actions.count { it == "Play" } == 2 }
    }

    @Test
    fun passesPlainHttpStraightOn() {
        val station = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            runCatching {
                station.accept().use { it.getOutputStream().write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\nx".toByteArray()) }
            }
        }
        val url = "http://127.0.0.1:${station.localPort}/live"
        onMain { output.listener = log; output.load(RemoteStream(url, "audio/mpeg", "A")) }
        await("play") { "Play" in speaker.actions }
        assertEquals(url, speaker.uri)
        station.close()
    }

    @Test
    fun noticesStopOnTheDevice() {
        onMain { output.listener = log; output.load(RemoteStream("https://station/live", "audio/mpeg", "A")) }
        await("playing") { "playing" in log.events }
        speaker.state = "STOPPED"
        await("paused") { "paused" in log.events }
    }

    @Test
    fun decodesWhatTheDeviceRefuses() {
        speaker.onlyWav = true
        onMain { output.listener = log; output.load(RemoteStream("http://station/live", "audio/aac", "A")) }
        await("playing") { "playing" in log.events }
        assertTrue(speaker.uri, speaker.uri.startsWith("http://127.0.0.1:") && speaker.uri.endsWith(".wav"))
        assertTrue(log.events.none { it.startsWith("failed") })
    }

    @Test
    fun reportsRefusalAndLoss() {
        speaker.refuse = true
        onMain { output.listener = log; output.load(RemoteStream("http://station/live", "audio/mpeg", "A")) }
        await("failure") { "failed: Unsupported" in log.events }
        assertFalse(lost)

        speaker.close()
        onMain { output.load(RemoteStream("http://station/live", "audio/mpeg", "B")) }
        await("loss") { lost }
    }

    @Test
    fun aNewStationReplacesTheOldRelay() {
        val device = InetAddress.getByName("127.0.0.1")
        val first = relay.serve(RemoteStream("https://a", "audio/mpeg", "A"), device)
        val second = relay.serve(RemoteStream("https://b", "audio/aac", "B"), device)
        fun code(url: String) = (URL(url).openConnection() as HttpURLConnection).responseCode
        relay.stop(first) // late clean-up of the old one leaves the new one alone
        assertEquals(404, code(first))
        assertEquals(200, code(second))
        val dead = relay.serve(RemoteStream("https://dead", "audio/mpeg", "C"), device)
        assertEquals(502, code(dead))
        relay.stop(dead)
    }
}
