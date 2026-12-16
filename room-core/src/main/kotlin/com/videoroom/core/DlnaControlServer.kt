package com.videoroom.core

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.routing.route
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.BindException
import java.net.InetAddress
import java.net.NetworkInterface

/** UPnP AVTransport endpoint. Media is played from the sender's original HTTP(S) URL; the phone is not a proxy. */
class DlnaControlServer(private val identity: String, private val displayName: String) {
    data class Track(val url: String, val title: String, val mimeType: String? = null)
    sealed interface Command {
        data class Load(val track: Track) : Command
        data class Play(val speed: Float) : Command
        data object Pause : Command
        data object Stop : Command
        data class Seek(val positionMs: Long) : Command
    }
    data class Playback(val state: String, val positionMs: Long, val durationMs: Long, val url: String?)

    private val gate = Any()
    @Volatile private var following = true
    private var controllerAddress: String? = null
    private var localAddress: InetAddress? = null
    private val events = Channel<Command>(32)
    val commands = events.receiveAsFlow()
    @Volatile private var currentTrack: Track? = null
    @Volatile private var playback = Playback("STOPPED", 0, 0, null)
    @Volatile private var endpoint: DlnaUpnp.Description? = null
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    suspend fun start(host: String, preferredPort: Int = 0): Int {
        check(server == null)
        localAddress = DlnaUpnp.literalAddress(host)
        suspend fun bind(port: Int): Int {
            val description = DlnaUpnp.Description("uuid:$identity", displayName, host, port)
            val candidate = embeddedServer(CIO, host = host, port = port) {
                routing {
                    get("/upnp/description.xml") {
                        call.respondText(DlnaUpnp.deviceDescription(requireNotNull(endpoint)), ContentType.parse("text/xml; charset=utf-8"))
                    }
                    get("/upnp/avtransport.xml") {
                        call.respondText(DlnaUpnp.serviceDescription(DlnaUpnp.AV_TRANSPORT), ContentType.parse("text/xml; charset=utf-8"))
                    }
                    get("/upnp/connectionmanager.xml") {
                        call.respondText(DlnaUpnp.serviceDescription(DlnaUpnp.CONNECTION_MANAGER), ContentType.parse("text/xml; charset=utf-8"))
                    }
                    get("/upnp/renderingcontrol.xml") {
                        call.respondText(DlnaUpnp.serviceDescription(DlnaUpnp.RENDERING_CONTROL), ContentType.Text.Xml)
                    }
                    // Event callbacks are deliberately not implemented in this experimental receiver.
                    route("/upnp/event/{service}") {
                        handle { call.respondText("Eventing unavailable", status = HttpStatusCode.PreconditionFailed) }
                    }
                    post("/upnp/control/{service}") {
                        val service = when (call.parameters["service"]) {
                            "avtransport" -> DlnaUpnp.AV_TRANSPORT
                            "connectionmanager" -> DlnaUpnp.CONNECTION_MANAGER
                            "renderingcontrol" -> DlnaUpnp.RENDERING_CONTROL
                            else -> {
                                call.respondText("Not found", status = HttpStatusCode.NotFound)
                                return@post
                            }
                        }
                        val peer = call.request.local.remoteAddress
                        if (call.request.header("Origin") != null || !isLocalPeer(peer)) {
                            call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
                            return@post
                        }
                        val channel = call.receiveChannel()
                        try {
                            val declared = call.request.header("Content-Length")?.toLongOrNull()
                            require(declared == null || declared in 1..DlnaUpnp.MAX_SOAP_BYTES.toLong())
                            val bytes = withTimeout(3_000) { channel.readRemaining(DlnaUpnp.MAX_SOAP_BYTES.toLong() + 1).readByteArray() }
                            require(bytes.size in 1..DlnaUpnp.MAX_SOAP_BYTES)
                            val body = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                            val request = DlnaUpnp.parseSoap(body, call.request.header("SOAPAction"))
                            require(request.service == service)
                            val output = synchronized(gate) { action(service, request, peer) }
                            call.respondText(DlnaUpnp.soapResponse(service, request.name, output), ContentType.parse("text/xml; charset=utf-8"))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            call.respondText(DlnaUpnp.soapFault(), ContentType.parse("text/xml; charset=utf-8"), HttpStatusCode.InternalServerError)
                        } finally { channel.cancel(null) }
                    }
                    get("/") { call.respondText("视频播放室 DLNA 投屏接收器") }
                }
            }
            try {
                candidate.startSuspend(wait = false)
                val actual = candidate.engine.resolvedConnectors().single().port
                server = candidate
                endpoint = description.copy(port = actual)
                return actual
            } catch (failure: Exception) {
                withContext(NonCancellable) { runCatching { candidate.stopSuspend(0, 500) } }
                throw failure
            }
        }
        return try { bind(preferredPort) }
        catch (failure: Exception) {
            if (preferredPort == 0 || generateSequence<Throwable>(failure) { it.cause }.none { it is BindException }) throw failure
            bind(0)
        }
    }

    private fun isLocalPeer(peer: String): Boolean = runCatching {
        val local = requireNotNull(localAddress)
        val remote = DlnaUpnp.literalAddress(peer)
        if (local.isLoopbackAddress) remote.isLoopbackAddress
        else !remote.isAnyLocalAddress && !remote.isLoopbackAddress && !remote.isMulticastAddress &&
            NetworkInterface.getByInetAddress(local)?.interfaceAddresses?.any {
                sameSubnet(it.address, remote, it.networkPrefixLength.toInt())
            } == true
    }.getOrDefault(false)

    internal companion object {
        fun sameSubnet(local: InetAddress, remote: InetAddress, prefix: Int): Boolean {
            val a = local.address; val b = remote.address
            if (a.size != b.size || prefix !in 1..a.size * 8) return false
            return (0 until prefix).all { bit ->
                val mask = 1 shl (7 - bit % 8)
                a[bit / 8].toInt() and mask == b[bit / 8].toInt() and mask
            }
        }
    }

    /** Once a sender loads a track, only that same LAN peer can control/query this session. */
    private fun action(service: String, request: DlnaUpnp.Action, peer: String): Map<String, String> {
        val args = request.arguments
        require(DlnaUpnp.inputs(service, request.name) == args.keys)
        if (service == DlnaUpnp.CONNECTION_MANAGER) return when (request.name) {
            "GetProtocolInfo" -> mapOf("Source" to "", "Sink" to "http-get:*:video/mp4:*,http-get:*:application/x-mpegURL:*,http-get:*:application/vnd.apple.mpegurl:*")
            "GetCurrentConnectionIDs" -> mapOf("ConnectionIDs" to "0")
            "GetCurrentConnectionInfo" -> {
                require(args["ConnectionID"] == "0")
                mapOf("RcsID" to "0", "AVTransportID" to "0", "ProtocolInfo" to "", "PeerConnectionManager" to "",
                    "PeerConnectionID" to "-1", "Direction" to "Input", "Status" to "OK")
            }
            else -> error("Unsupported ConnectionManager action")
        }
        require(args["InstanceID"] == "0")
        require(controllerAddress == null || controllerAddress == peer)
        if (service == DlnaUpnp.RENDERING_CONTROL) return when (request.name) {
            "ListPresets" -> mapOf("CurrentPresetNameList" to "FactoryDefaults")
            "GetVolume", "GetMute" -> {
                require(args["Channel"] == "Master")
                if (request.name == "GetVolume") mapOf("CurrentVolume" to "100") else mapOf("CurrentMute" to "0")
            }
            else -> error("Remote volume control unavailable")
        }
        val mutation = request.name in setOf("SetAVTransportURI", "Play", "Pause", "Stop", "Seek")
        if (mutation && !following) return emptyMap()
        fun send(command: Command) { check(events.trySend(command).isSuccess) }
        return when (request.name) {
            "SetAVTransportURI" -> {
                val url = DlnaUpnp.validateDirectUrl(args["CurrentURI"].orEmpty())
                val metadata = args["CurrentURIMetaData"].orEmpty()
                val track = Track(url, extractTitle(metadata, url), extractMime(metadata))
                send(Command.Load(track))
                controllerAddress = peer
                currentTrack = track
                playback = Playback("STOPPED", 0, 0, url)
                emptyMap()
            }
            "Play" -> {
                require(currentTrack != null && controllerAddress == peer)
                val speed = args["Speed"]?.toFloatOrNull() ?: error("Missing speed")
                require(speed.isFinite() && speed in 0.25f..2f)
                send(Command.Play(speed)); emptyMap()
            }
            "Pause", "Stop", "Seek" -> {
                require(currentTrack != null && controllerAddress == peer)
                when (request.name) {
                    "Pause" -> send(Command.Pause)
                    "Stop" -> send(Command.Stop)
                    else -> {
                        require(args["Unit"] in setOf("REL_TIME", "ABS_TIME"))
                        send(Command.Seek(parseTime(args["Target"].orEmpty())))
                    }
                }
                emptyMap()
            }
            "GetTransportInfo" -> mapOf("CurrentTransportState" to playback.state, "CurrentTransportStatus" to "OK", "CurrentSpeed" to "1")
            "GetPositionInfo" -> mapOf("Track" to if (currentTrack == null) "0" else "1", "TrackDuration" to formatTime(playback.durationMs),
                "TrackMetaData" to "", "TrackURI" to currentTrack?.url.orEmpty(), "RelTime" to formatTime(playback.positionMs),
                "AbsTime" to formatTime(playback.positionMs), "RelCount" to "0", "AbsCount" to "0")
            "GetMediaInfo" -> mapOf("NrTracks" to if (currentTrack == null) "0" else "1", "MediaDuration" to formatTime(playback.durationMs),
                "CurrentURI" to currentTrack?.url.orEmpty(), "CurrentURIMetaData" to "", "NextURI" to "", "NextURIMetaData" to "",
                "PlayMedium" to "NETWORK", "RecordMedium" to "NOT_IMPLEMENTED", "WriteStatus" to "NOT_IMPLEMENTED")
            "GetDeviceCapabilities" -> mapOf("PlayMedia" to "NETWORK", "RecMedia" to "NOT_IMPLEMENTED", "RecQualityModes" to "NOT_IMPLEMENTED")
            "GetTransportSettings" -> mapOf("PlayMode" to "NORMAL", "RecQualityMode" to "NOT_IMPLEMENTED")
            "GetCurrentTransportActions" -> mapOf("Actions" to if (currentTrack == null || !following) "" else "Play,Pause,Stop,Seek")
            else -> error("Unsupported AVTransport action")
        }
    }

    fun setFollowing(value: Boolean) { synchronized(gate) { following = value } }

    fun updatePlayback(state: String, positionMs: Long, durationMs: Long) {
        if (state in setOf("STOPPED", "PLAYING", "PAUSED_PLAYBACK", "TRANSITIONING", "NO_MEDIA_PRESENT"))
            playback = Playback(state, positionMs.coerceAtLeast(0), durationMs.coerceAtLeast(0), currentTrack?.url)
    }

    fun description(): DlnaUpnp.Description? = endpoint

    suspend fun stop() {
        val current = server ?: return
        server = null
        synchronized(gate) { following = false; controllerAddress = null; currentTrack = null }
        events.close()
        withContext(NonCancellable) { try { current.stopSuspend(0, 500) } finally { endpoint = null } }
    }

    private fun extractMime(metadata: String): String? = runCatching {
        if (metadata.isBlank() || metadata.length > 8_192) return null
        val resources = DlnaUpnp.parseXml(metadata).getElementsByTagNameNS("*", "res")
        (0 until resources.length).asSequence().mapNotNull {
            val protocol = (resources.item(it) as? org.w3c.dom.Element)?.getAttribute("protocolInfo")
            protocol?.split(':', limit = 4)?.getOrNull(2)?.takeIf { mime ->
                mime.equals(HLS_MIME_TYPE, true) || mime.equals("application/vnd.apple.mpegurl", true) ||
                    mime.equals("video/mp4", true)
            }
        }.firstOrNull()
    }.getOrNull()

    private fun extractTitle(metadata: String, uri: String): String {
        if (metadata.isNotBlank() && metadata.length <= 8_192) {
            val pattern = Regex("<(?:[A-Za-z0-9_-]+:)?title(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9_-]+:)?title\\s*>", RegexOption.DOT_MATCHES_ALL)
            val match = pattern.find(metadata)?.groupValues?.get(1)?.replace(Regex("<[^>]*>"), "")
                ?.replace("&amp;", "&")?.replace("&lt;", "<")?.replace("&gt;", ">")
                ?.replace("&quot;", "\"")?.replace("&apos;", "'")?.filterNot(Char::isISOControl)?.trim()?.take(160)
            if (!match.isNullOrBlank()) return match
        }
        return runCatching { java.net.URL(uri).path.substringAfterLast('/').takeIf(String::isNotBlank) }
            .getOrNull()?.substringBeforeLast('.')?.take(160)?.ifBlank { "网络视频" } ?: "网络视频"
    }

    private fun parseTime(value: String): Long {
        val parts = value.split(':')
        require(parts.size == 3)
        require(value.matches(Regex("[0-9]{1,5}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,3})?")))
        val hours = parts[0].toLong(); val minutes = parts[1].toLong(); val seconds = parts[2].toDouble()
        require(hours in 0..99999 && minutes in 0..59 && seconds >= 0 && seconds < 60 && seconds.isFinite())
        return (hours * 3600 + minutes * 60) * 1_000 + (seconds * 1_000).toLong()
    }

    private fun formatTime(milliseconds: Long): String {
        if (milliseconds <= 0) return "00:00:00"
        val totalSeconds = milliseconds / 1_000
        return String.format(java.util.Locale.ROOT, "%02d:%02d:%02d", totalSeconds / 3600, (totalSeconds / 60) % 60, totalSeconds % 60)
    }
}
