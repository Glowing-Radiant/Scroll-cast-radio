package com.scrollcast.radio.data.providers

import com.scrollcast.radio.data.Station
import com.scrollcast.radio.playback.SocketStreams
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/**
 * FM-DX Webserver (https://servers.fmdx.org): FM tuners that listeners share online, mostly for
 * catching far-away stations. Each is a station that plays whatever the tuner is on right now;
 * see [com.scrollcast.radio.playback.FmDxStream].
 */
class FmDxProvider(private val http: OkHttpClient, private val json: Json) : ListedProvider() {
    override val id = ID
    override val name = "FM-DX"
    override val description = "FM tuners shared by listeners around the world. You hear whatever each one is tuned to right now."

    override suspend fun load(): List<Station> = parse(json, http.fetchText(LIST_URL.toHttpUrl(), name))

    @Serializable
    internal data class Servers(val dataset: List<Server> = emptyList())

    @Serializable
    internal data class Server(
        val name: String = "",
        val url: String = "",
        val country: String = "",
        val city: String = "",
        /** 1 available, 2 locked to its owner (still fine to listen to), 0 unreachable. */
        val status: Int = 0,
        val audioQuality: String = "",
    )

    internal companion object {
        const val ID = "fmdx"

        /** The public list; its site asks clients to fetch it sparingly, so it's loaded once per run. */
        const val LIST_URL = "https://servers.fmdx.org/api/"

        private val NOT_ID = Regex("[^A-Za-z0-9._-]+")

        fun parse(json: Json, text: String): List<Station> =
            json.decodeFromString(Servers.serializer(), text).dataset
                .filter { (it.status == 1 || it.status == 2) && (it.url.startsWith("http://") || it.url.startsWith("https://")) }
                .map { it.toStation() }
                .distinctBy { it.uuid }

        private fun Server.toStation(): Station {
            val web = url.trimEnd('/')
            val address = web.substringAfter("://")
            val code = country.trim().uppercase().takeIf { it.length == 2 }
            return Station(
                uuid = Station.id(ID, address.replace(NOT_ID, "-").trim('-').take(100)),
                name = name.trim().ifBlank { city.trim() },
                url = web,
                urlResolved = SocketStreams.scheme(SocketStreams.FMDX, web) + "://" + address + "/",
                homepage = web,
                tags = "fm,live tuner",
                country = code?.let(Countries::name).orEmpty(),
                countryCode = code.orEmpty(),
                codec = "MP3",
                bitrate = audioQuality.removeSuffix("k").toIntOrNull() ?: 0,
            )
        }
    }
}
