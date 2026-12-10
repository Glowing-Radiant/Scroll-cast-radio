package com.scrollcast.radio.data.providers

import com.scrollcast.radio.data.Station
import com.scrollcast.radio.playback.SocketStreams
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/**
 * KiwiSDR (https://kiwisdr.com): shortwave receivers that radio hobbyists share online. Each is
 * a station that plays the frequency its owner set as the default; see
 * [com.scrollcast.radio.playback.KiwiSdrStream].
 */
class KiwiSdrProvider(private val http: OkHttpClient, private val json: Json) : ListedProvider() {
    override val id = ID
    override val name = "KiwiSDR"
    override val description = "Shortwave receivers shared by radio hobbyists around the world, " +
        "each on the frequency its owner picked. Only receivers whose owners welcome apps are used."

    override suspend fun load(): List<Station> = parse(json, http.fetchText(LIST_URL.toHttpUrl(), name))

    @Serializable
    internal data class Receiver(
        val id: String = "",
        val name: String = "",
        val url: String = "",
        val loc: String = "",
        val antenna: String = "",
        val status: String = "",
        val offline: String = "",
        val users: String = "",
        @SerialName("users_max") val usersMax: String = "",
        @SerialName("freq_offset") val freqOffset: String = "",
        /** How many channels the owner lets apps use (as opposed to its web page); "0" means none. */
        @SerialName("ext_api") val appChannels: String = "",
    )

    internal companion object {
        const val ID = "kiwisdr"

        /**
         * The receiver list kiwisdr.com publishes, as a JavaScript file regenerated every few
         * minutes for the "dyatlov" map: `var kiwisdr_com = [ {…}, ];`.
         */
        const val LIST_URL = "http://rx.linkfanel.net/kiwisdr_com.js"

        private val TRAILING_COMMA = Regex(",\\s*]\\s*$")

        fun parse(json: Json, script: String): List<Station> {
            val start = script.indexOf('[')
            val end = script.lastIndexOf(']')
            if (start < 0 || end < start) return emptyList()
            val array = script.substring(start, end + 1).replace(TRAILING_COMMA, "]")
            // Lenient: the file is written by a script, not a JSON library.
            return Json(json) { isLenient = true }.decodeFromString(ListSerializer(Receiver.serializer()), array)
                .filter { it.isListening() }
                .distinctBy { it.id }
                .map { it.toStation() }
        }

        /** Online, open to apps like this one, and with a free channel when the list was made. */
        private fun Receiver.isListening(): Boolean {
            if (id.isBlank() || offline == "yes" || status.isNotEmpty() && status != "active") return false
            // Receivers turn away apps their owner hasn't allowed, ten seconds in; skip them.
            if ((appChannels.toIntOrNull() ?: 0) <= 0) return false
            if (!url.startsWith("http://") && !url.startsWith("https://")) return false
            val used = users.toIntOrNull() ?: 0
            val max = usersMax.toIntOrNull() ?: 0
            return max == 0 || used < max
        }

        private fun Receiver.toStation(): Station {
            val web = url.trimEnd('/')
            val authority = web.substringAfter("://").substringBefore('/')
            val offset = freqOffset.toDoubleOrNull()?.takeIf { it != 0.0 }
            val stream = SocketStreams.scheme(SocketStreams.KIWISDR, web) + "://" + authority + "/" +
                (offset?.let { "?offset=$it" } ?: "")
            val code = Countries.codeIn(loc)
            return Station(
                uuid = Station.id(ID, id.filter { it.isLetterOrDigit() }),
                name = name.trim(),
                url = web,
                urlResolved = stream,
                homepage = web,
                tags = "shortwave,live receiver",
                country = code?.let(Countries::name).orEmpty(),
                countryCode = code.orEmpty(),
                codec = "ADPCM",
            )
        }
    }
}
