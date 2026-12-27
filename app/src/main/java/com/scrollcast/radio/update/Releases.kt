package com.scrollcast.radio.update

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/** The server was reached but didn't answer as expected. */
internal class UnexpectedAnswer(message: String) : IOException(message)

/**
 * Finds the newest release of [repo] on GitHub, from the pages a browser would use. GitHub's API
 * would tell all this at once, but it only answers 60 requests an hour from one internet address,
 * which everyone at home, and with some providers many homes, share.
 */
class Releases(http: OkHttpClient, private val repo: String) {
    private val http = http.newBuilder().followRedirects(false).build()

    /** The newest release if it is newer than [installed]. Blocks; throws [IOException]. */
    fun newerThan(installed: String): UpdateInfo? {
        // Leads to the page of the newest release, .../releases/tag/v1.2.3.
        val tag = get("https://github.com/$repo/releases/latest") { response ->
            response.header("Location")?.substringAfter("/releases/tag/", "")?.takeIf(String::isNotEmpty)
                ?: throw UnexpectedAnswer("No release (${response.code})")
        }
        val version = tag.removePrefix("v")
        if (!Versions.isNewer(version, installed)) return null
        // An update without its notes is better than none.
        val changes = try {
            get("https://raw.githubusercontent.com/$repo/$tag/CHANGELOG.md") { response ->
                if (response.isSuccessful) changes(response.body.string(), installed, version) else emptyList()
            }
        } catch (_: IOException) {
            emptyList()
        }
        return UpdateInfo(version, "https://github.com/$repo/releases/download/$tag/ScrollCastRadio-$version.apk", changes)
    }

    private fun <T> get(url: String, read: (Response) -> T): T =
        http.newCall(Request.Builder().url(url).build()).execute().use(read)

    companion object {
        /** The sections of [changelog] for versions after [installed], up to [latest], newest first. */
        fun changes(changelog: String, installed: String, latest: String): List<ReleaseNotes> =
            ("\n" + changelog.replace("\r\n", "\n")).split("\n## ").drop(1)
                .map { ReleaseNotes(it.substringBefore('\n').trim(), it.substringAfter('\n', "").trim()) }
                .filter { Versions.isNewer(it.version, installed) && !Versions.isNewer(it.version, latest) }
    }
}
