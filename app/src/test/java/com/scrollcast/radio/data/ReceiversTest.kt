package com.scrollcast.radio.data

import com.scrollcast.radio.data.providers.Countries
import com.scrollcast.radio.data.providers.FmDxProvider
import com.scrollcast.radio.data.providers.KiwiSdrProvider
import com.scrollcast.radio.playback.SocketStreams
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiversTest {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false }

    private fun kiwi(
        id: String, name: String, url: String, loc: String,
        users: String = "1", offline: String = "no", offset: String = "0.000", apps: String = "4",
    ) = """
        {
            "id":"$id", "status":"active", "offline":"$offline", "name":"$name", "bands":"0-30000000",
            "freq_offset":"$offset", "users":"$users", "users_max":"8", "loc":"$loc", "antenna":"vertical",
            "ext_api":"$apps", "url":"$url"
        },"""

    private val kiwiScript = """
        // KiwiSDR.com receiver list for dyatlov map maker
        var kiwisdr_com =
        [
        ${kiwi("3ce4b0f8f760", "0-30 MHz SDR | Brettnach", "http://f4kiy.ddns.net:8073", "Hamburg, Drage, 🇩🇪 Germany 🇩🇪")}
        ${kiwi("aa01", "Converter", "https://sdr.example.org:8074/", "Milford, PA USA", offset = "110000.000")}
        ${kiwi("aa02", "Full", "http://full.example.org:8073", "Chichester UK", users = "8")}
        ${kiwi("aa03", "Gone", "http://gone.example.org:8073", "Chichester UK", offline = "yes")}
        ${kiwi("aa04", "Web page only", "http://noapps.example.org:8073", "Chichester UK", apps = "0")}
        ]
        ;
    """.trimIndent()

    @Test
    fun kiwiListParsesTheScriptAndSkipsFullOfflineOrAppClosedReceivers() {
        val stations = KiwiSdrProvider.parse(json, kiwiScript)
        assertEquals(listOf("kiwisdr:3ce4b0f8f760", "kiwisdr:aa01"), stations.map { it.uuid })

        val first = stations[0]
        assertEquals("0-30 MHz SDR | Brettnach", first.name)
        assertEquals("http://f4kiy.ddns.net:8073", first.url)
        assertEquals("kiwisdr://f4kiy.ddns.net:8073/", first.streamUrl)
        assertEquals("DE", first.countryCode)
        assertEquals("Germany", first.country)

        val secure = stations[1]
        assertEquals("kiwisdrs://sdr.example.org:8074/?offset=110000.0", secure.streamUrl)
        assertEquals("US", secure.countryCode)
    }

    @Test
    fun fmdxListKeepsReachableServers() {
        val text = """
            {"dataset":[
              {"name":" Cheltenham [Headless TEF]","url":"https://cheltdx.fmtuner.org","country":"gb","status":1,"audioQuality":"256k"},
              {"name":"Locked","url":"http://80.99.74.235:8080/","country":"hu","status":2,"audioQuality":"128k"},
              {"name":"Path","url":"https://signal.ozdatahub.com/fm-sw","country":"au","status":1},
              {"name":"Down","url":"https://down.example.org","country":"nl","status":0}
            ]}
        """.trimIndent()
        val stations = FmDxProvider.parse(json, text)
        assertEquals(
            listOf("fmdx:cheltdx.fmtuner.org", "fmdx:80.99.74.235-8080", "fmdx:signal.ozdatahub.com-fm-sw"),
            stations.map { it.uuid },
        )
        assertEquals("Cheltenham [Headless TEF]", stations[0].name)
        assertEquals("fmdxs://cheltdx.fmtuner.org/", stations[0].streamUrl)
        assertEquals("United Kingdom", stations[0].country)
        assertEquals(256, stations[0].bitrate)
        assertEquals("fmdx://80.99.74.235:8080/", stations[1].streamUrl)
        assertEquals("fmdxs://signal.ozdatahub.com/fm-sw/", stations[2].streamUrl)
    }

    @Test
    fun receiverStreamsAreRecognised() {
        assertEquals("audio/wav", SocketStreams.mimeType("kiwisdrs://h:8073/"))
        assertEquals("audio/mpeg", SocketStreams.mimeType("fmdx://h/"))
        assertNull(SocketStreams.mimeType("https://ice1.somafm.com/groovesalad-128-mp3"))
        assertTrue(SocketStreams.isSocketStream("fmdxs://h/p/"))
    }

    @Test
    fun countriesAreReadFromPlaceNames() {
        assertEquals("DE", Countries.codeIn("Hamburg, 🇩🇪 Germany"))
        assertEquals("US", Countries.codeIn("Cortland, New York USA"))
        assertEquals("GB", Countries.codeIn("Wessex - KiwiSDR - G8JNJ - South West UK"))
        assertEquals("NL", Countries.codeIn("Fryslan, the Netherlands"))
        assertEquals("KR", Countries.codeIn("Dae_Gu City, South Korea"))
        assertEquals("HU", Countries.codeIn("Szekesfehervar/Maroshegy, Hungary"))
        assertEquals("AU", Countries.codeIn("Sydney, New South Wales"))
        assertEquals("US", Countries.codeIn("Albuquerque, New Mexico"))
        assertNull(Countries.codeIn("Atlanta, Georgia"))
        assertNull(Countries.codeIn("Rudolstadt"))
        assertEquals("United Kingdom", Countries.name("gb"))
    }

    @Test
    fun receiverShareLinksPointAtTheirWebPage() {
        val station = KiwiSdrProvider.parse(json, kiwiScript).first()
        assertEquals("0-30 MHz SDR | Brettnach: http://f4kiy.ddns.net:8073", ShareLinks.directShareText(station))
        val link = ShareLinks.appLink("https://me.github.io/app", station)
        assertEquals(
            "https://me.github.io/app/s/?id=kiwisdr:3ce4b0f8f760&n=0-30%20MHz%20SDR%20%7C%20Brettnach" +
                "&u=http%3A%2F%2Ff4kiy.ddns.net%3A8073",
            link,
        )
        assertEquals("kiwisdr:3ce4b0f8f760", ShareLinks.stationIdFrom(link))
    }
}
