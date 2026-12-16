package com.videoroom.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SsdpAdvertiserTest {
    private val host = "192.168.1.10"
    private val search = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
        "MAN: \"ssdp:discover\"\r\nMX: 5\r\nST: ${DlnaUpnp.DEVICE}\r\n\r\n"

    @Test fun acceptsDiscoveryAndBoundsReplyDelay() {
        assertEquals(DlnaUpnp.DEVICE, SsdpAdvertiser.parseSearch(search, host)?.target)
        assertEquals(3_000L, SsdpAdvertiser.parseSearch(search, host)?.waitMs)
        assertEquals("ssdp:all", SsdpAdvertiser.parseSearch(search.replace(DlnaUpnp.DEVICE, "ssdp:all"), host)?.target)
    }

    @Test fun ignoresMalformedSearchAndAdvertisesActualDescriptorUrl() {
        for (bad in listOf(search.replace("M-SEARCH", "NOTIFY"), search.replace("ssdp:discover", "unknown"),
            search.replace("MX: 5", "MX: 0"), search.replace("MX: 5", "MX: 1\r\nMX: 2"))) {
            assertNull(SsdpAdvertiser.parseSearch(bad, host))
        }
        val uuid = "uuid:test-renderer"
        val location = "http://$host:18737/upnp/description.xml"
        val reply = SsdpAdvertiser.response(DlnaUpnp.DEVICE, uuid, location)
        assertTrue(reply.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(reply.contains("LOCATION: $location\r\n"))
        assertTrue(reply.contains("USN: $uuid::${DlnaUpnp.DEVICE}\r\n"))
        assertTrue(reply.endsWith("\r\n\r\n"))
    }
}
