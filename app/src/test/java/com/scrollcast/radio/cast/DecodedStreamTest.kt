package com.scrollcast.radio.cast

import java.io.IOException
import java.nio.ByteBuffer
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DecodedStreamTest {
    private var nowNs = 0L
    private val pipe = PcmPipe()
    private val output = PcmOutput(RATE, pipe) { nowNs }

    private fun second() = ByteBuffer.allocateDirect(RATE * PcmOutput.FRAME_BYTES)
    private fun pass(ms: Long) { nowNs += ms * 1_000_000 }

    @Test fun `takes sound a few seconds early and then at normal speed`() {
        repeat(PcmOutput.AHEAD_S) { assertTrue(output.write(second(), 1, 0)) }
        val next = second()
        assertFalse(output.write(next, 1, 0))
        assertEquals("nothing taken from it", next.capacity(), next.remaining())

        output.play()
        pass(900)
        assertEquals(900_000, output.positionUs)
        pass(100)
        assertTrue(output.write(next, 1, 0))
        assertFalse(output.write(second(), 1, 0))
    }

    @Test fun `time stands still without sound and while paused`() {
        output.write(second(), 1, 0)
        output.play()
        pass(5_000)
        assertEquals(1_000_000, output.positionUs)
        output.write(second(), 1, 0)
        assertEquals(1_000_000, output.positionUs)
        pass(300)
        output.pause()
        pass(5_000)
        assertEquals(1_300_000, output.positionUs)
        output.play()
        pass(100)
        assertEquals(1_400_000, output.positionUs)
    }

    @Test fun `gives one header and then the sound in order`() {
        val sound = ByteArray(8) { it.toByte() }
        output.write(ByteBuffer.wrap(sound), 1, 0)
        // A new output after a change in the stream goes on in the same WAV.
        PcmOutput(RATE, pipe) { nowNs }.write(ByteBuffer.wrap(sound), 1, 0)
        pipe.awaitSound(1)
        pipe.finish()

        val all = generateSequence { ByteArray(5).let { b -> pipe.read(b, 0, 5).takeIf { it > 0 }?.let(b::copyOf) } }
            .fold(ByteArray(0), ByteArray::plus)
        assertEquals("RIFF", String(all, 0, 4))
        assertEquals("two channels", 2, all[22].toInt())
        assertEquals("bytes in a second", RATE * 4, ByteBuffer.wrap(all, 28, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int)
        assertArrayEquals(sound + sound, all.copyOfRange(44, all.size))
    }

    @Test fun `receivers start with silence, which doesn't count as playing`() {
        val live = PcmPipe(leadMs = 500)
        live.start(RATE, 2)
        assertThrows(IOException::class.java) { live.awaitSound(20) }
        live.write(byteArrayOf(1, 2, 3, 4))
        live.awaitSound(20)
        live.finish()
        val all = generateSequence { ByteArray(9_000).let { b -> live.read(b, 0, b.size).takeIf { it > 0 }?.let(b::copyOf) } }
            .fold(ByteArray(0), ByteArray::plus)
        assertEquals(44 + RATE / 2 * PcmOutput.FRAME_BYTES + 4, all.size)
        assertEquals(1, all[all.size - 4].toInt())
    }

    @Test fun `a full pipe holds the player back`() {
        val small = PcmPipe(capacity = 100)
        val held = PcmOutput(RATE, small) { nowNs }
        assertTrue(held.write(ByteBuffer.allocate(200), 1, 0))
        assertFalse(held.write(ByteBuffer.allocate(4), 1, 0))
        while (!small.hasRoom()) small.read(ByteArray(64), 0, 64)
        assertTrue(held.write(ByteBuffer.allocate(4), 1, 0))
    }

    @Test fun `a station that doesn't play is an error, not silence`() {
        assertThrows(IOException::class.java) { pipe.awaitSound(20) }
        thread { Thread.sleep(50); pipe.finish() }
        assertThrows(IOException::class.java) { pipe.awaitSound(10_000) }
        assertEquals(-1, pipe.read(ByteArray(4), 0, 4))
    }

    private companion object {
        const val RATE = 48_000
    }
}
