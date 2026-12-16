package com.videoroom.core

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.BindException
import java.security.SecureRandom
import kotlin.coroutines.cancellation.CancellationException

class RoomServer(
    val roomId: String,
    val roomName: String,
    initialMedia: RoomMedia,
    private val clock: () -> Long,
) {
    private class Viewer(var token: String, val id: String, val name: String) {
        var lastCommentMs = Long.MIN_VALUE / 2
        val outgoing = Channel<WireMessage>(16)
        var reading = 0
    }

    // Every room state change and enqueue occurs under this lock. Socket writes and I/O never do.
    private val lock = Any()
    private val random = SecureRandom()
    private val viewers = linkedSetOf<Viewer>()
    private val count = MutableStateFlow(0)
    val viewerCount = count.asStateFlow()
    private var media = initialMedia
    private val _conversation = MutableStateFlow(RoomConversation(
        contentId = initialMedia.descriptor.contentId, sourceGeneration = 1))
    val conversation = _conversation.asStateFlow()
    private var commentSequence = 0L
    private var nextViewerNumber = 0
    private var hostLastCommentMs = Long.MIN_VALUE / 2
    private var generation = 1L
    private var version = 1L
    private var playback = PlaybackAnchor(hostTimeMs = clock())
    private val operations = LinkedHashSet<String>()
    private var stopped = false
    private var engine: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    suspend fun start(bindAddress: String, preferredPort: Int = 8737): Int {
        check(engine == null && !stopped)
        suspend fun bind(port: Int): Int {
            val server = embeddedServer(CIO, host = bindAddress, port = port) {
                install(WebSockets) {
                    maxFrameSize = MAX_ROOM_MESSAGE_BYTES.toLong()
                    pingPeriodMillis = 6_000
                    timeoutMillis = 8_000
                }
                routing {
                    webSocket(WS_PATH) { handleSocket() }
                    get("/s/{token}") { serveMedia(call, headOnly = false) }
                    head("/s/{token}") { serveMedia(call, headOnly = true) }
                }
            }
            try {
                server.startSuspend(wait = false)
                val actualPort = server.engine.resolvedConnectors().single().port
                engine = server
                return actualPort
            } catch (failure: Exception) {
                withContext(NonCancellable) { runCatching { server.stopSuspend(0, 600) } }
                throw failure
            }
        }
        return try {
            bind(preferredPort)
        } catch (failure: Exception) {
            if (preferredPort == 0 || generateSequence<Throwable>(failure) { it.cause }.none { it is BindException }) throw failure
            bind(0)
        }
    }

    /** The caller keeps ownership and closes media handles after replacing/ending the room. */
    fun replaceMedia(newMedia: RoomMedia) {
        synchronized(lock) {
            if (stopped) return
            media = newMedia
            generation += 1
            _conversation.value = _conversation.value.copy(contentId = newMedia.descriptor.contentId,
                sourceGeneration = generation, danmaku = emptyList())
            version += 1
            playback = PlaybackAnchor(hostTimeMs = clock())
            for (viewer in viewers) viewer.token = token()
            broadcast { snapshot(MessageType.SOURCE_CHANGED, it) }
        }
    }

    fun publish(playing: Boolean, positionMs: Long, speed: Double = 1.0, discontinuity: Boolean = false, operationId: String? = null) {
        require(speed.isFinite() && speed in 0.25..2.0)
        synchronized(lock) {
            if (stopped) return
            if (operationId != null) {
                if (!operations.add(operationId)) return
                if (operations.size > 64) operations.remove(operations.first())
            }
            version += 1
            playback = PlaybackAnchor(positionMs.coerceAtLeast(0), playing, speed, clock(),
                playback.seekSerial + if (discontinuity) 1 else 0)
            broadcast { WireMessage(MessageType.PLAYBACK_STATE, roomId = roomId, sourceGeneration = generation,
                stateVersion = version, playback = playback, hostSentMs = clock()) }
        }
    }

    /** Sender identity and video generation are assigned/checked by the host, never trusted from the client. */
    fun sendHostComment(text: String, kind: CommentKind, positionMs: Long): String? = synchronized(lock) {
        postComment("host", "房主", kind, text, media.descriptor.contentId, generation, positionMs, hostLastCommentMs).also {
            if (it == null) hostLastCommentMs = clock()
        }
    }

    private fun postComment(senderId: String, senderName: String, kind: CommentKind?, raw: String,
                            contentId: String?, sourceGeneration: Long?, positionMs: Long?, lastSentMs: Long,
                            requestId: String? = null): String? {
        if (stopped) return "房间已关闭"
        if (kind == null) return "消息类型无效"
        validateCommentText(raw, kind)?.let { return it }
        if (requestId != null && (requestId.length !in 1..64 || requestId.any { !it.isLetterOrDigit() && it != '-' }))
            return "消息标识无效"
        if (clock() - lastSentMs < 500) return "发送太快，请稍后再试"
        if (kind == CommentKind.DANMAKU) {
            if (contentId != media.descriptor.contentId || sourceGeneration != generation) return "视频已切换，请重新发送弹幕"
            if (positionMs == null || positionMs !in 0..359_999_999_999L) return "弹幕时间无效"
            val advancedMs = if (playback.playing) ((clock() - playback.hostTimeMs).coerceAtLeast(0) * playback.speed).toLong() else 0L
            val currentPosition = playback.positionMs + advancedMs
            if (kotlin.math.abs(positionMs - currentPosition) > 30_000) return "播放进度不同步，请稍后再发送弹幕"
        }
        val message = RoomComment(token(), ++commentSequence, senderId, senderName, raw.trim(), kind, clock(),
            contentId.takeIf { kind == CommentKind.DANMAKU }, sourceGeneration.takeIf { kind == CommentKind.DANMAKU },
            positionMs.takeIf { kind == CommentKind.DANMAKU })
        _conversation.value = _conversation.value.append(message)
        val before = viewers.size
        broadcast { viewer ->
            WireMessage(MessageType.COMMENT_POSTED, roomId = roomId, comment = message,
                commentRequestId = requestId.takeIf { viewer.id == senderId })
        }
        if (viewers.size != before) membershipChanged()
        return null
    }

    suspend fun stop() {
        val server = engine
        engine = null
        val leaving = synchronized(lock) {
            if (stopped) return
            stopped = true
            _conversation.value = RoomConversation()
            val remaining = viewers.toList()
            for (viewer in remaining) {
                viewer.outgoing.trySend(WireMessage(MessageType.ROOM_CLOSED, roomId = roomId))
                viewer.outgoing.close()
            }
            viewers.clear()
            count.value = 0
            remaining.isNotEmpty()
        }
        // Give connected viewers a short chance to receive ROOM_CLOSED before closing the engine.
        if (server != null) withContext(NonCancellable) {
            if (leaving) kotlinx.coroutines.delay(200)
            server.stopSuspend(0, 1_000)
        }
    }

    private fun token(): String = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun snapshot(type: MessageType, viewer: Viewer) = WireMessage(type, roomId = roomId,
        roomName = roomName, sourceGeneration = generation, stateVersion = version, source = media.descriptor,
        mediaPath = if (media is HostedMedia) "/s/${viewer.token}" else null,
        mediaUrl = (media as? DirectMedia)?.url, playback = playback, viewerCount = viewers.size, hostSentMs = clock(),
        chatHistory = _conversation.value.chat, danmakuHistory = _conversation.value.danmaku)

    private fun broadcast(make: (Viewer) -> WireMessage) {
        val stalled = viewers.filterNot { it.outgoing.trySend(make(it)).isSuccess }
        stalled.forEach { viewer -> viewers.remove(viewer); viewer.outgoing.cancel() }
        count.value = viewers.size
    }

    private fun membershipChanged() {
        val before = viewers.size
        broadcast { WireMessage(MessageType.MEMBER_COUNT, roomId = roomId, viewerCount = before) }
        if (viewers.size != before) membershipChanged()
    }

    private suspend fun DefaultWebSocketServerSession.handleSocket() {
        if (call.request.header(HttpHeaders.Origin) != null) {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Native clients only"))
            return
        }
        suspend fun deny(reason: String) {
            send(Frame.Text(RoomWire.encode(WireMessage(MessageType.ERROR, roomId = roomId, error = reason))))
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Join rejected"))
        }
        val hello = withTimeoutOrNull(5_000) { (incoming.receiveCatching().getOrNull() as? Frame.Text)?.message() }
        if (hello?.type != MessageType.JOIN || hello.protocolVersion != PROTOCOL_VERSION || hello.roomId != roomId) {
            deny("房间不匹配或应用版本不兼容")
            return
        }
        val viewer = synchronized(lock) {
            val number = ++nextViewerNumber
            Viewer(token(), "viewer-${token()}", "观众$number")
        }
        val denied = synchronized(lock) {
            when {
                stopped -> "房间已关闭"
                viewers.size >= MAX_VIEWERS -> "房间已满（最多 $MAX_VIEWERS 位观众）"
                else -> {
                    viewers += viewer
                    // Its first frame is queued before any membership or playback event can reach it.
                    check(viewer.outgoing.trySend(snapshot(MessageType.ROOM_SNAPSHOT, viewer)).isSuccess)
                    membershipChanged()
                    null
                }
            }
        }
        if (denied != null) { deny(denied); return }
        try {
            coroutineScope {
                val writer = launch {
                    for (message in viewer.outgoing) send(Frame.Text(RoomWire.encode(message)))
                    close(CloseReason(CloseReason.Codes.NORMAL, "Room ended"))
                }
                try {
                    for (frame in incoming) {
                        val received = clock()
                        val request = (frame as? Frame.Text)?.message()
                        if (request == null || request.protocolVersion != PROTOCOL_VERSION || request.roomId != roomId) {
                            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Unexpected message"))
                            break
                        }
                        val enqueued = synchronized(lock) {
                            if (viewer !in viewers) false else when (request.type) {
                                MessageType.PING -> request.clientTimeMs != null && viewer.outgoing.trySend(
                                    WireMessage(MessageType.PONG, roomId = roomId, clientTimeMs = request.clientTimeMs,
                                        hostReceivedMs = received, hostSentMs = clock())).isSuccess
                                MessageType.COMMENT_SEND -> {
                                    val error = postComment(viewer.id, viewer.name, request.commentKind, request.text.orEmpty(),
                                        request.contentId, request.sourceGeneration, request.positionMs, viewer.lastCommentMs, request.commentRequestId)
                                    if (error == null) { viewer.lastCommentMs = clock(); true }
                                    else viewer.outgoing.trySend(WireMessage(MessageType.COMMENT_REJECTED, roomId = roomId, error = error,
                                        commentRequestId = request.commentRequestId?.take(64))).isSuccess
                                }
                                else -> false
                            }
                        }
                        if (!enqueued) break
                    }
                } finally {
                    viewer.outgoing.close()
                    writer.cancel()
                }
            }
        } finally {
            synchronized(lock) {
                if (viewers.remove(viewer)) membershipChanged()
            }
        }
    }

    private fun Frame.Text.message(): WireMessage? = try {
        readText().takeIf { it.toByteArray(Charsets.UTF_8).size <= 8_192 }?.let(RoomWire::decode)
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        null
    }

    private suspend fun serveMedia(call: ApplicationCall, headOnly: Boolean) {
        val token = call.parameters["token"]
        val selection = synchronized(lock) {
            val viewer = viewers.firstOrNull { it.token == token }
            val hosted = media as? HostedMedia
            when {
                viewer == null || hosted == null -> null
                !headOnly && viewer.reading >= 2 -> viewer to null
                else -> {
                    if (!headOnly) viewer.reading += 1
                    viewer to hosted
                }
            }
        }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        if (selection == null) { call.respond(HttpStatusCode.NotFound); return }
        val (viewer, source) = selection
        if (source == null) { call.respond(HttpStatusCode.TooManyRequests); return }
        try {
            val size = source.descriptor.sizeBytes
            val range = parseRange(if (headOnly) null else call.request.header(HttpHeaders.Range), size)
            call.response.header(HttpHeaders.AcceptRanges, "bytes")
            if (range == RangeResult.Unsatisfiable) {
                call.response.header(HttpHeaders.ContentRange, "bytes */$size")
                call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
                return
            }
            val part = range as? RangeResult.Part
            val length = part?.length ?: size
            val status = if (part == null) HttpStatusCode.OK else HttpStatusCode.PartialContent
            if (part != null) call.response.header(HttpHeaders.ContentRange, "bytes ${part.start}-${part.end}/$size")
            val type = if (source.descriptor.mimeType == MATROSKA_MIME_TYPE)
                ContentType("video", "x-matroska") else ContentType.Video.MP4
            if (headOnly) {
                call.respond(object : OutgoingContent.NoContent() {
                    override val status = HttpStatusCode.OK
                    override val contentType = type
                    override val contentLength = length
                })
            } else {
                call.respondOutputStream(type, status, length) {
                    withContext(Dispatchers.IO) { source.readSlice(part?.start ?: 0, length, this@respondOutputStream) }
                }
            }
        } finally {
            if (!headOnly) synchronized(lock) { viewer.reading -= 1 }
        }
    }
}
