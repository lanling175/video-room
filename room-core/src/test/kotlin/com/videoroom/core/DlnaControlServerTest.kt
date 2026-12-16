package com.videoroom.core

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Proxy
import java.util.concurrent.TimeUnit

class DlnaControlServerTest {
    @Test(timeout = 20_000) fun descriptionTransportAndTakeoverOnLocalHttp() = runBlocking {
        val receiver = DlnaControlServer("fixture-renderer", "测试 & 投屏")
        val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).callTimeout(4, TimeUnit.SECONDS).build()
        val observed = Channel<DlnaControlServer.Command>(8)
        val reader = launch { receiver.commands.collect { observed.send(it) } }
        try {
            val port = receiver.start("127.0.0.1")
            val base = "http://127.0.0.1:$port"
            suspend fun call(path: String, request: Request.Builder.() -> Unit = {}): Pair<Int, String> =
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    http.newCall(Request.Builder().url(base + path).apply(request).build()).execute().use {
                        it.code to it.body!!.string()
                    }
                }
            suspend fun soap(name: String, args: String = "", service: String = DlnaUpnp.AV_TRANSPORT,
                             route: String = "avtransport", origin: Boolean = false): Pair<Int, String> {
                val body = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:$name xmlns:u="$service">$args</u:$name></s:Body></s:Envelope>"""
                return call("/upnp/control/$route") {
                    header("SOAPAction", "\"$service#$name\"")
                    if (origin) header("Origin", "http://example.org")
                    post(body.toRequestBody("text/xml; charset=utf-8".toMediaType()))
                }
            }
            suspend fun command() = withTimeout(2_000) { observed.receive() }

            val description = call("/upnp/description.xml")
            assertEquals(200, description.first)
            assertTrue(description.second.contains("<URLBase>$base/</URLBase>"))
            assertTrue(description.second.contains("测试 &amp; 投屏"))
            val service = call("/upnp/avtransport.xml")
            assertEquals(200, service.first)
            assertTrue(service.second.contains("<name>SetAVTransportURI</name>"))
            val protocols = soap("GetProtocolInfo", service = DlnaUpnp.CONNECTION_MANAGER, route = "connectionmanager")
            assertEquals(200, protocols.first)
            assertTrue(protocols.second.contains("video/mp4"))

            val instance = "<InstanceID>0</InstanceID>"
            val url = "https://example.org/sample.mp4?value=%2f"
            val track = "$instance<CurrentURI>$url</CurrentURI><CurrentURIMetaData/>"
            assertEquals(403, soap("SetAVTransportURI", track, origin = true).first)
            assertEquals(500, soap("SetAVTransportURI", track, route = "renderingcontrol").first)
            assertNull(observed.tryReceive().getOrNull())
            assertEquals(200, soap("SetAVTransportURI", track).first)
            assertEquals(DlnaControlServer.Command.Load(DlnaControlServer.Track(url, "sample")), command())
            assertEquals(200, soap("Play", "$instance<Speed>1</Speed>").first)
            assertEquals(DlnaControlServer.Command.Play(1f), command())
            assertEquals(200, soap("Pause", instance).first)
            assertEquals(DlnaControlServer.Command.Pause, command())
            assertEquals(200, soap("Seek", "$instance<Unit>REL_TIME</Unit><Target>00:01:12.125</Target>").first)
            assertEquals(DlnaControlServer.Command.Seek(72_125), command())
            assertEquals(200, soap("Stop", instance).first)
            assertEquals(DlnaControlServer.Command.Stop, command())
            receiver.updatePlayback("PLAYING", 72_125, 100_000)
            assertTrue(soap("GetPositionInfo", instance).second.contains("<RelTime>00:01:12</RelTime>"))

            receiver.setFollowing(false)
            assertEquals(200, soap("Stop", instance).first)
            assertEquals(200, soap("SetAVTransportURI", track.replace("sample", "replacement")).first)
            assertNull(observed.tryReceive().getOrNull())
            val position = soap("GetPositionInfo", instance)
            assertTrue(position.second.contains(url))
            assertTrue(soap("GetTransportInfo", instance).second.contains(">PLAYING<"))
        } finally {
            reader.cancel()
            try { receiver.stop() } finally {
                http.dispatcher.cancelAll()
                http.connectionPool.evictAll()
                http.dispatcher.executorService.shutdownNow()
            }
        }
    }
}
