package com.scrollcast.radio.update

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ReleasesTest {
    private val changelog = "# Changelog\n\nIntro.\n\n## 0.10.0\n- Ten\n- More\n\n## 0.9.0\n- Nine\n\n## 0.8.0\n- Eight\n"
    private val asked = mutableListOf<String>()

    /** Answers from [pages] (address to status and body, or where it leads), and nothing else. */
    private fun releases(vararg pages: Pair<String, Pair<Int, String>>) = Releases(
        OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url.toString()
            asked += url
            val (code, text) = pages.toMap()[url] ?: (404 to "")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .apply { if (code == 302) header("Location", text) }
                .body(text.toResponseBody()).build()
        }.build(),
        "me/app",
    )

    private val latest = "https://github.com/me/app/releases/latest" to (302 to "https://github.com/me/app/releases/tag/v0.10.0")
    private val notes = "https://raw.githubusercontent.com/me/app/v0.10.0/CHANGELOG.md" to (200 to changelog)

    @Test fun `a newer release comes with the notes of every version since`() {
        val info = releases(latest, notes).newerThan("0.8.0")!!
        assertEquals("0.10.0", info.version)
        assertEquals("https://github.com/me/app/releases/download/v0.10.0/ScrollCastRadio-0.10.0.apk", info.apkUrl)
        assertEquals(listOf(ReleaseNotes("0.10.0", "- Ten\n- More"), ReleaseNotes("0.9.0", "- Nine")), info.changes)
    }

    @Test fun `the installed version isn't an update, and needs no notes`() {
        assertNull(releases(latest, notes).newerThan("0.10.0"))
        assertEquals(1, asked.size)
    }

    @Test fun `missing notes don't hide an update`() {
        val info = releases(latest).newerThan("0.9.0")!!
        assertEquals("0.10.0", info.version)
        assertEquals(emptyList<ReleaseNotes>(), info.changes)
    }

    @Test fun `a refusal is an error, not up to date`() {
        assertThrows(UnexpectedAnswer::class.java) {
            releases("https://github.com/me/app/releases/latest" to (429 to "")).newerThan("0.9.0")
        }
    }

    @Test fun `the limited API is never asked`() {
        releases(latest, notes).newerThan("0.8.0")
        assertEquals(emptyList<String>(), asked.filter { "api.github.com" in it })
    }

    @Test fun `notes with Windows line ends, and ones not released yet`() {
        assertEquals(
            listOf(ReleaseNotes("0.9.0", "- Nine")),
            Releases.changes(changelog.replace("\n", "\r\n"), installed = "0.8.0", latest = "0.9.0"),
        )
    }
}
