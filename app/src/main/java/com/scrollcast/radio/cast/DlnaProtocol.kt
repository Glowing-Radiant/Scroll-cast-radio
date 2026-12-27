package com.scrollcast.radio.cast

import java.io.StringReader
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

/** A TV, speaker or amplifier that plays addresses it is given (a UPnP "MediaRenderer"). */
data class DlnaRenderer(
    val id: String,
    val name: String,
    val model: String,
    /** The device's host, as it appears in its own addresses. */
    val host: String,
    val transportType: String,
    val transportUrl: String,
    val renderingType: String?,
    val renderingUrl: String?,
)

/** The parts of UPnP that are plain text, kept apart so they can be tested. */
internal object DlnaProtocol {
    const val SEARCH_ADDRESS = "239.255.255.250"
    const val SEARCH_PORT = 1900
    private const val RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"

    /** Most devices with a screen answer to this, Cast devices among them. */
    const val DIAL = "urn:dial-multiscreen-org:service:dial:1"

    fun searchMessage(target: String = RENDERER): String =
        "M-SEARCH * HTTP/1.1\r\nHOST: $SEARCH_ADDRESS:$SEARCH_PORT\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $target\r\n\r\n"

    /**
     * Where a search reply says the device's description is. Null unless that is on the device
     * that sent the reply, so nothing on the network can point the app at some other address.
     */
    fun descriptionUrl(reply: String, sender: String): String? {
        val lines = reply.lines()
        if (!lines.first().contains("200")) return null
        val location = lines.firstOrNull { it.startsWith("location:", ignoreCase = true) }
            ?.substringAfter(':')?.trim() ?: return null
        val uri = runCatching { URI(location) }.getOrNull() ?: return null
        return location.takeIf { uri.scheme.equals("http", ignoreCase = true) && uri.host == sender }
    }

    fun parseDescription(xml: String, url: String): DlnaRenderer? {
        val root = parse(xml) ?: return null
        val base = root.child("URLBase")?.text()?.takeIf { it.isNotEmpty() } ?: url
        val rootDevice = root.child("device") ?: return null
        // The renderer may be the device itself or one of the devices inside it.
        val device = root.descendants("device").firstOrNull { it.service("AVTransport") != null } ?: return null
        val transport = device.service("AVTransport") ?: return null
        val rendering = device.service("RenderingControl")
        val host = URI(url).host ?: return null
        // Same rule as for the description: only ever talk to the device itself.
        fun control(service: Element): String? = service.child("controlURL")?.text()
            ?.let { runCatching { URI(base).resolve(it) }.getOrNull() }
            ?.takeIf { it.host == host }?.toString()
        return DlnaRenderer(
            id = device.child("UDN")?.text()?.takeIf { it.isNotEmpty() } ?: url,
            name = (device.child("friendlyName") ?: rootDevice.child("friendlyName"))?.text().orEmpty().ifEmpty { host },
            model = (device.child("modelName") ?: rootDevice.child("modelName"))?.text().orEmpty(),
            host = host,
            transportType = transport.child("serviceType")!!.text(),
            transportUrl = control(transport) ?: return null,
            renderingType = rendering?.child("serviceType")?.text(),
            renderingUrl = rendering?.let(::control),
        )
    }

    private fun Element.service(name: String): Element? =
        child("serviceList")?.children("service")?.firstOrNull { it.child("serviceType")?.text()?.contains(":$name:") == true }

    fun envelope(serviceType: String, action: String, arguments: List<Pair<String, String>>): String = buildString {
        append("""<?xml version="1.0" encoding="utf-8"?>""")
        append("""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" """)
        append("""s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>""")
        append("""<u:$action xmlns:u="$serviceType"><InstanceID>0</InstanceID>""")
        arguments.forEach { (name, value) -> append("<$name>").append(escape(value)).append("</$name>") }
        append("</u:$action></s:Body></s:Envelope>")
    }

    /** What the device shows on its screen while [stream] plays from [url]. */
    fun metadata(stream: RemoteStream, url: String): String = buildString {
        append("""<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" """)
        append("""xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">""")
        append("""<item id="0" parentID="-1" restricted="1"><dc:title>""").append(escape(stream.title)).append("</dc:title>")
        if (stream.subtitle.isNotEmpty()) append("<dc:creator>").append(escape(stream.subtitle)).append("</dc:creator>")
        append("<upnp:class>object.item.audioItem.audioBroadcast</upnp:class>")
        stream.artworkUrl?.let { append("<upnp:albumArtURI>").append(escape(it)).append("</upnp:albumArtURI>") }
        append("""<res protocolInfo="http-get:*:${escape(stream.mimeType)}:*">""").append(escape(url)).append("</res></item></DIDL-Lite>")
    }

    /** The text of the first [tag] in a device's answer. */
    fun value(xml: String, tag: String): String? = parse(xml)?.descendants(tag)?.firstOrNull()?.text()

    fun escape(text: String): String = buildString {
        for (c in text) when {
            c == '&' -> append("&amp;")
            c == '<' -> append("&lt;")
            c == '>' -> append("&gt;")
            c == '"' -> append("&quot;")
            c == '\'' -> append("&apos;")
            c < ' ' && c != '\t' && c != '\n' && c != '\r' -> Unit // not allowed in XML at all
            else -> append(c)
        }
    }

    // --- XML -----------------------------------------------------------------------------------

    private fun parse(xml: String): Element? = runCatching {
        // Device descriptions have no use for document types, which can pull in other files.
        require("<!DOCTYPE" !in xml)
        DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(InputSource(StringReader(xml.trim().trimStart('\uFEFF')))).documentElement
    }.getOrNull()

    private fun Node.localTag() = nodeName.substringAfter(':')
    private fun Element.text() = textContent.trim()

    private fun Element.children(tag: String): List<Element> =
        (0 until childNodes.length).map(childNodes::item).filterIsInstance<Element>().filter { it.localTag() == tag }

    private fun Element.child(tag: String): Element? = children(tag).firstOrNull()

    private fun Element.descendants(tag: String): List<Element> =
        getElementsByTagName("*").let { all -> (0 until all.length).map(all::item) }
            .filterIsInstance<Element>().filter { it.localTag() == tag }
}
