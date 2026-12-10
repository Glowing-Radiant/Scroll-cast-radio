package com.scrollcast.radio.playback

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KiwiAudioTest {
    @Test
    fun adpcmDecodesLowNibbleFirstAndKeepsStateAcrossFrames() {
        // Worked by hand from the IMA tables: 7 → +11, 0 → +2, 8 → -1, 0 → +1.
        assertArrayEquals(shortArrayOf(11, 13, 12, 13), KiwiAudio.Adpcm().decode(byteArrayOf(0x07, 0x08)))

        val split = KiwiAudio.Adpcm()
        val first = split.decode(byteArrayOf(0x07))
        val second = split.decode(byteArrayOf(0x08))
        assertArrayEquals(shortArrayOf(11, 13, 12, 13), first + second)
    }

    @Test
    fun pcmIsTurnedLittleEndian() {
        val samples = KiwiAudio.bigEndianPcm(byteArrayOf(0x01, 0x02, 0xff.toByte(), 0xfe.toByte()))
        assertArrayEquals(shortArrayOf(0x0102, -2), samples)
        assertArrayEquals(byteArrayOf(0x02, 0x01, 0xfe.toByte(), 0xff.toByte()), KiwiAudio.littleEndian(samples))
    }

    @Test
    fun wavHeaderDescribesAnEndlessMonoStream() {
        val header = KiwiAudio.wavHeader(12_000)
        assertEquals(44, header.size)
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
        fun int(at: Int) = (0 until 4).fold(0L) { acc, i -> acc or ((header[at + i].toLong() and 0xff) shl (8 * i)) }
        assertEquals(1L, int(22) and 0xffff) // channels
        assertEquals(12_000L, int(24)) // sample rate
        assertEquals(0xffffffffL, int(40)) // data size: unknown
    }

    @Test
    fun initialTuningComesFromTheReceiversSettings() {
        val cfg = "%7B%22init%22%3A%7B%22freq%22%3A3615%2C%22mode%22%3A%22AM%22%7D%2C%22rx_gps%22%3A%22x%22%7D"
        assertEquals(3615.0 to "am", KiwiAudio.initialTuning(cfg))
        assertNull(KiwiAudio.initialTuning("%7B%7D"))
        assertNull(KiwiAudio.initialTuning("not json"))
    }

    @Test
    fun modesTheAppCantPlayFallBackToAm() {
        assertEquals(Triple("lsb", -2700, -300), KiwiAudio.passband("lsb"))
        assertEquals(Triple("am", -4900, 4900), KiwiAudio.passband("iq"))
        assertEquals(Triple("am", -4900, 4900), KiwiAudio.passband("drm"))
    }
}
