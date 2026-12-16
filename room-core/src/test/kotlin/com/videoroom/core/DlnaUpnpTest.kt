package com.videoroom.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DlnaUpnpTest {
    @Test fun directSourceAllowsOrdinaryHttpAndHttpsButRejectsUnplayableOrCredentialBearingUris() {
        assertEquals("https://example.org/video.mp4", DlnaUpnp.validateDirectUrl("https://example.org/video.mp4"))
        assertEquals("http://192.168.1.5:8080/playlist.m3u8", DlnaUpnp.validateDirectUrl("http://192.168.1.5:8080/playlist.m3u8"))
        listOf("file:///sdcard/video.mp4", "ftp://example.org/video", "rtsp://example.org/live", "https://user:pass@example.org/v.mp4",
            "https://example.org/v.mp4#fragment", "http://localhost/private", "http://127.0.0.1/a", "not a URL", "http://example.org/a\n<script>")
            .forEach { bad -> assertRejected { DlnaUpnp.validateDirectUrl(bad) } }
    }

    @Test fun validatesSetUriActionAndSoapActionBeforeUsingUrl() {
        val xml = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:SetAVTransportURI xmlns:u="${DlnaUpnp.AV_TRANSPORT}"><InstanceID>0</InstanceID><CurrentURI>https://example.org/v.mp4</CurrentURI><CurrentURIMetaData>&lt;DIDL-Lite&gt;&lt;item&gt;&lt;dc:title xmlns:dc="http://purl.org/dc/elements/1.1/"&gt;Test video&lt;/dc:title&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;</CurrentURIMetaData></u:SetAVTransportURI></s:Body></s:Envelope>"""
        val parsed = DlnaUpnp.parseSoap(xml, "\"${DlnaUpnp.AV_TRANSPORT}#SetAVTransportURI\"")
        assertEquals("SetAVTransportURI", parsed.name)
        assertEquals("https://example.org/v.mp4", parsed.arguments["CurrentURI"])
        assertRejected { DlnaUpnp.parseSoap(xml, "\"${DlnaUpnp.AV_TRANSPORT}#Stop\"") }
        assertRejected { DlnaUpnp.parseSoap("<!DOCTYPE foo [<!ENTITY x SYSTEM 'file:///etc/passwd'>]>" + xml.dropWhile { it != '<' }, "\"${DlnaUpnp.AV_TRANSPORT}#SetAVTransportURI\"") }
        assertRejected { DlnaUpnp.parseSoap(xml, "\"${DlnaUpnp.CONNECTION_MANAGER}#SetAVTransportURI\"") }
        assertRejected { DlnaUpnp.parseSoap(" ".repeat(DlnaUpnp.MAX_SOAP_BYTES + 1), "x") }
    }

    @Test fun descriptionAndResponseEscapeUntrustedValues() {
        val xml = DlnaUpnp.deviceDescription(DlnaUpnp.Description("uuid:example", "receiver <&> \"TV\"", "192.168.1.2", 8000))
        assertTrue(xml.contains("receiver &lt;&amp;&gt; &quot;TV&quot;"))
        assertTrue(xml.contains("<deviceType>${DlnaUpnp.DEVICE}</deviceType>"))
        val response = DlnaUpnp.soapResponse(DlnaUpnp.AV_TRANSPORT, "SetAVTransportURI", mapOf("CurrentURI" to "https://example.org/?a=1&b=<2>"))
        assertTrue(response.contains("a=1&amp;b=&lt;2&gt;"))
        assertRejected { DlnaUpnp.parseSoap("<Envelope>", null) }
    }

    private fun assertRejected(block: () -> Any?) {
        try { block(); fail("Expected malformed or unsafe UPnP input to be rejected") }
        catch (_: IllegalArgumentException) { }
        catch (_: IllegalStateException) { }
    }
}
