package com.scrollcast.radio.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaProtocolTest {
    private fun service(name: String, control: String) =
        "<service><serviceType>urn:schemas-upnp-org:service:$name:1</serviceType><controlURL>$control</controlURL></service>"

    private fun description(control: String = "/AVT/control", extra: String = "") = """<?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">$extra<device>
          <friendlyName>Zone</friendlyName><modelName>Amp 1</modelName><UDN>uuid:root</UDN>
          <deviceList><device>
            <friendlyName>Kitchen &amp; Bar</friendlyName><UDN>uuid:renderer</UDN>
            <serviceList>${service("RenderingControl", "RC/control")}${service("AVTransport", control)}</serviceList>
          </device></deviceList>
        </device></root>"""

    @Test
    fun findsTheRendererInsideADevice() {
        val r = DlnaProtocol.parseDescription(description(), "http://192.168.1.9:1400/xml/desc.xml")!!
        assertEquals("Kitchen & Bar", r.name)
        assertEquals("Amp 1", r.model)
        assertEquals("uuid:renderer", r.id)
        assertEquals("http://192.168.1.9:1400/AVT/control", r.transportUrl)
        assertEquals("http://192.168.1.9:1400/xml/RC/control", r.renderingUrl)
        assertEquals("urn:schemas-upnp-org:service:AVTransport:1", r.transportType)
    }

    @Test
    fun refusesAddressesOnOtherHosts() {
        assertNull(DlnaProtocol.parseDescription(description("http://evil.example/x"), "http://192.168.1.9/d.xml"))
        assertNull(DlnaProtocol.parseDescription(description(extra = "<URLBase>http://10.0.0.1/</URLBase>"), "http://192.168.1.9/d.xml"))
        val reply = "HTTP/1.1 200 OK\r\nLocation: http://192.168.1.9:80/d.xml\r\n\r\n"
        assertEquals("http://192.168.1.9:80/d.xml", DlnaProtocol.descriptionUrl(reply, "192.168.1.9"))
        assertNull(DlnaProtocol.descriptionUrl(reply, "192.168.1.10"))
        assertNull(DlnaProtocol.descriptionUrl("NOTIFY * HTTP/1.1\r\nLocation: http://192.168.1.9/\r\n", "192.168.1.9"))
    }

    @Test
    fun rejectsDocumentTypesAndNonsense() {
        assertNull(DlnaProtocol.parseDescription("<!DOCTYPE x>" + description(), "http://192.168.1.9/d.xml"))
        assertNull(DlnaProtocol.parseDescription("not xml", "http://192.168.1.9/d.xml"))
    }

    @Test
    fun metadataSurvivesAwkwardNames() {
        val stream = RemoteStream("http://h/a?b=1&c=2", "audio/mpeg", "Rock & <Roll> \"FM\"\u0001", "Köln")
        val didl = DlnaProtocol.metadata(stream, stream.url)
        assertEquals("Rock & <Roll> \"FM\"", DlnaProtocol.value(didl, "title"))
        assertEquals("http://h/a?b=1&c=2", DlnaProtocol.value(didl, "res"))
        // It travels as text inside another XML document.
        val envelope = DlnaProtocol.envelope("urn:x", "SetAVTransportURI", listOf("CurrentURIMetaData" to didl))
        assertEquals(didl, DlnaProtocol.value(envelope, "CurrentURIMetaData"))
        assertTrue("<InstanceID>0</InstanceID>" in envelope)
    }
}
