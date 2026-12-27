package com.scrollcast.radio.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamFormatsTest {
    private fun type(url: String, codec: String = "", declared: String? = null) = StreamFormats.mimeType(declared, url, codec)

    @Test
    fun prefersDeclaredThenManifestThenCodecThenName() {
        assertEquals("audio/wav", type("kiwisdr://h:8073/", "MP3", declared = "audio/wav"))
        assertEquals("application/x-mpegURL", type("https://h/live.M3U8?token=a.mp3", "AAC"))
        assertEquals("application/dash+xml", type("https://h/live.mpd"))
        assertEquals("audio/aac", type("http://h/stream.mp3", "AAC+"))
        assertEquals("audio/ogg", type("http://h/radio.opus"))
        assertEquals("audio/mpeg", type("http://h:8000/;", "UNKNOWN"))
    }

    @Test
    fun relaysOnlyWhatDevicesCantOpen() {
        fun dlna(url: String) = StreamFormats.dlnaNeedsRelay(RemoteStream(url, type(url), "x"))
        assertFalse(dlna("http://h/a.mp3"))
        assertTrue(dlna("https://h/a.mp3"))
    }

    @Test
    fun playlistsAndReceiversAreDecodedOnThePhone() {
        fun decoded(url: String, codec: String = "") = StreamFormats.needsDecoding(RemoteStream(url, type(url, codec), "x"))
        assertTrue(decoded("https://h/a.m3u8", "AAC"))
        assertTrue(decoded("https://h/a.mpd"))
        assertFalse(decoded("https://h/a.mp3"))
        assertFalse(decoded("https://h/a", "AAC+"))
        assertTrue(decoded("kiwisdr://h:8073/"))
        assertTrue(decoded("fmdxs://h/"))
    }
}
