package com.videoroom.app

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.videoroom.app.network.DiscoveredRoom
import com.videoroom.app.network.LanDiscovery
import com.videoroom.app.network.RoomClient
import com.videoroom.app.source.LocalMedia
import com.videoroom.core.Correction
import com.videoroom.core.CommentKind
import com.videoroom.core.RoomConversation
import com.videoroom.core.MAX_CHAT_HISTORY
import com.videoroom.core.MAX_DANMAKU_HISTORY
import com.videoroom.core.validateCommentText
import com.videoroom.core.DirectMedia
import com.videoroom.core.DlnaControlServer
import com.videoroom.core.DlnaUpnp
import com.videoroom.core.HLS_MIME_TYPE
import com.videoroom.core.SsdpAdvertiser
import com.videoroom.core.HostClock
import com.videoroom.core.MessageType
import com.videoroom.core.PROTOCOL_VERSION
import com.videoroom.core.RoomServer
import com.videoroom.core.ViewerPlayback
import com.videoroom.core.ViewerTimeline
import com.videoroom.core.correction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Dns
import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.UnknownHostException
import okhttp3.Request
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.UUID

internal enum class RoomScreen { HOME, HOST, GUEST }
internal data class RoomUi(
    val screen: RoomScreen = RoomScreen.HOME,
    val busy: Boolean = false,
    val title: String = "",
    val status: String = "",
    val problem: String? = null,
    val viewerCount: Int = 0,
    val roomLink: String = "",
    val playing: Boolean = false,
    val casting: Boolean = false,
    val castName: String = "",
    val followCast: Boolean = false,
    val directSource: Boolean = false,
    val messagingReady: Boolean = false,
    val messageProblem: String? = null,
    val messageDraft: String = "",
    val messageKind: CommentKind = CommentKind.CHAT,
    val sendingMessage: Boolean = false,
)

/** Owns the room and player across Activity recreation; all player calls run on the main thread. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class RoomController(application: Application) : AndroidViewModel(application) {
    private val app = application
    val playbackOptions = PlaybackOptions(app, viewModelScope)
    private val discovery = LanDiscovery(app)
    val rooms = discovery.rooms
    val discoveryIssue = discovery.issue
    private val _ui = MutableStateFlow(RoomUi())
    val ui = _ui.asStateFlow()
    private val _conversation = MutableStateFlow(RoomConversation())
    val conversation = _conversation.asStateFlow()
    var player: ExoPlayer? by mutableStateOf(null)
        private set
    private var server: RoomServer? = null
    private var media: LocalMedia? = null
    private var client: RoomClient? = null
    private var sessionJob: Job? = null
    private var sourceJob: Job? = null
    private var viewerJob: Job? = null
    private var conversationJob: Job? = null
    private data class PendingComment(val id: String, val text: String, val kind: CommentKind)
    private var pendingComment: PendingComment? = null
    private var commentTimeout: Job? = null
    private var sessionId = 0L
    private var castServer: DlnaControlServer? = null
    private var castAdvertiser: SsdpAdvertiser? = null
    private var castJob: Job? = null
    private var multicast: WifiManager.MulticastLock? = null
    // Public video URLs use the device's normal internet route, not the room's LAN-only socket.
    private val directHttp = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = Dns.SYSTEM.lookup(hostname)
                .filter { isRemoteMediaAddress(it) }.ifEmpty { throw UnknownHostException("片源地址不可访问") }
        })
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val valid = runCatching { DlnaUpnp.validateDirectUrl(request.url.toString()) }.isSuccess
            val address = chain.connection()?.route()?.socketAddress?.address
            if (!valid || address == null || !isRemoteMediaAddress(address)) throw IOException("片源地址不可访问")
            chain.proceed(request)
        }
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()

    private fun isRemoteMediaAddress(address: InetAddress): Boolean = DlnaUpnp.isAllowedMediaAddress(address) &&
        runCatching { NetworkInterface.getByInetAddress(address) == null }.getOrDefault(false)

    init { discovery.start() }

    private fun change(block: RoomUi.() -> RoomUi) { _ui.value = _ui.value.block() }

    fun selectVideo(uri: Uri, requestedName: String) {
        if (ui.value.busy || ui.value.screen == RoomScreen.GUEST) return
        val replacing = server != null
        if (ui.value.casting) takeOverCast()
        val session = sessionId
        change { copy(busy = true, problem = null) }
        sourceJob = viewModelScope.launch {
            var opened: LocalMedia? = null
            var starting: RoomServer? = null
            try {
                // A live descriptor is enough for this session; failure to persist need not reject a valid grant.
                runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                // Assign inside IO so cancellation on the dispatch back cannot lose an open descriptor.
                withContext(Dispatchers.IO) { opened = LocalMedia.open(app, uri) }
                if (session != sessionId) return@launch
                val video = requireNotNull(opened)
                if (replacing) {
                    val host = server ?: return@launch
                    val renderer = hostPlayer(video, host)
                    val oldPlayer = player
                    val old = media
                    // Swap ownership before releasing the old player so stale callbacks cannot publish.
                    host.replaceMedia(video)
                    _conversation.value = host.conversation.value
                    media = video
                    opened = null
                    player = renderer
                    playbackOptions.bind(renderer, video.descriptor.contentId)
                    oldPlayer?.release()
                    withContext(NonCancellable + Dispatchers.IO) { old?.close() }
                    change { copy(title = video.descriptor.title, status = "已换片，等待房主播放", playing = false, directSource = false) }
                } else {
                    val address = discovery.hostAddress() ?: error("未找到局域网 IPv4 地址，请连接 Wi-Fi 或开启热点后重试")
                    val name = requestedName.trim().filterNot(Char::isISOControl).take(48).ifBlank { "一起看视频" }
                    val host = RoomServer(UUID.randomUUID().toString().replace("-", ""), name, video, SystemClock::elapsedRealtime)
                    starting = host
                    val port = withContext(Dispatchers.IO) { host.start(requireNotNull(address.hostAddress)) }
                    if (session != sessionId) return@launch
                    // Prepare the local renderer before exposing the room to clients.
                    val renderer = hostPlayer(video, host)
                    server = host
                    media = video
                    player = renderer
                    playbackOptions.bind(renderer, video.descriptor.contentId)
                    opened = null
                    starting = null
                    change { copy(screen = RoomScreen.HOST, title = video.descriptor.title, status = "房间已创建，等待播放",
                        roomLink = "http://${address.hostAddress}:$port/join/${host.roomId}", directSource = false) }
                    discovery.advertise(host.roomId, name, port)
                    observeHost(host)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (session == sessionId) change { copy(problem = failure.message ?: "打开片源失败") }
            } finally {
                try {
                    withContext(NonCancellable + Dispatchers.IO) {
                        try { starting?.stop() } finally { opened?.close() }
                    }
                } finally {
                    if (session == sessionId) change { copy(busy = false) }
                }
            }
        }
    }

    private fun observeHost(host: RoomServer) {
        viewerJob?.cancel()
        sessionJob?.cancel()
        conversationJob?.cancel()
        conversationJob = viewModelScope.launch { host.conversation.collect { _conversation.value = it } }
        change { copy(messagingReady = true, messageProblem = null) }
        viewerJob = viewModelScope.launch { host.viewerCount.collect { count -> change { copy(viewerCount = count) } } }
        sessionJob = viewModelScope.launch {
            while (isActive && server === host) { publishHost(); delay(2_000) }
        }
    }

    /**
     * NextRenderersFactory 在平台解码器可用时优先用平台解码器，平台不支持时回退到内置 FFmpeg，
     * 从而覆盖 DTS（dca）、TrueHD、MLP 等系统没有软件解码器的格式。
     */
    private fun playerBuilder() = ExoPlayer.Builder(app,
        NextRenderersFactory(app)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true))
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), false)

    private fun hostPlayer(video: LocalMedia, host: RoomServer): ExoPlayer =
        hostPlayer(MediaItem.Builder().setUri(video.uri).setMimeType(video.descriptor.mimeType).build(), host)

    private fun hostPlayer(item: MediaItem, host: RoomServer, remote: Boolean = false): ExoPlayer {
        val builder = playerBuilder()
        if (remote) builder.setMediaSourceFactory(DefaultMediaSourceFactory(
            OkHttpDataSource.Factory(directHttp)))
        val exo = builder.build()
        exo.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (this@RoomController.player !== exo || server !== host) return
                if (events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) || events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED) ||
                    events.contains(Player.EVENT_PLAYBACK_PARAMETERS_CHANGED) || events.contains(Player.EVENT_IS_PLAYING_CHANGED)) publishHost()
            }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (this@RoomController.player === exo && server === host && reason == Player.DISCONTINUITY_REASON_SEEK) publishHost(discontinuity = true)
            }
            override fun onPlayerError(error: PlaybackException) {
                if (this@RoomController.player === exo) {
                    exo.pause()
                    publishHost()
                    change { copy(problem = if (directSource)
                        "投屏视频加载失败（${error.errorCodeName}），请确认链接可直连、未过期且不需要登录或 DRM"
                        else "播放失败（${error.errorCodeName}），可能是本机不支持该视频或音轨；可试其他音轨或 H.264/AAC 的 MP4") }
                }
            }
        })
        try { exo.setMediaItem(item); exo.prepare() }
        catch (failure: Exception) { exo.release(); throw failure }
        return exo
    }

    private fun publishHost(discontinuity: Boolean = false) {
        val exo = player ?: return
        val host = server ?: return
        // Stop the timeline while the host is buffering/paused/ended; viewers resume when it is ready.
        host.publish(exo.isPlaying, exo.currentPosition.coerceAtLeast(0), exo.playbackParameters.speed.toDouble(),
            discontinuity, if (discontinuity) UUID.randomUUID().toString() else null)
        castServer?.updatePlayback(when {
            exo.playerError != null || exo.playbackState == Player.STATE_ENDED -> "STOPPED"
            exo.playbackState == Player.STATE_BUFFERING -> "TRANSITIONING"
            exo.isPlaying -> "PLAYING"
            else -> "PAUSED_PLAYBACK"
        }, exo.currentPosition, exo.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0)
        change { copy(playing = exo.playWhenReady && exo.playbackState != Player.STATE_ENDED, status = when (exo.playbackState) {
            Player.STATE_BUFFERING -> "房主正在缓冲"
            Player.STATE_ENDED -> "播放结束"
            else -> if (exo.isPlaying) "正在播放 · 观众跟随" else "已暂停"
        }) }
    }

    fun togglePlayback() {
        if (ui.value.screen != RoomScreen.HOST || ui.value.followCast) return
        player?.let {
            when {
                it.playbackState == Player.STATE_ENDED -> { it.seekTo(0); it.play() }
                it.playWhenReady -> it.pause()
                else -> it.play()
            }
            publishHost()
        }
    }

    fun seekTo(positionMs: Long): Boolean {
        if (ui.value.screen != RoomScreen.HOST || ui.value.followCast || ui.value.busy) return false
        val renderer = player ?: return false
        val duration = renderer.duration
        if (!renderer.isCurrentMediaItemSeekable || duration <= 0 || duration == C.TIME_UNSET) return false
        renderer.seekTo(positionMs.coerceIn(0, duration))
        // onPositionDiscontinuity publishes the authoritative seek serial for every guest.
        return true
    }

    fun updateMessageDraft(text: String) { change { copy(messageDraft = text, messageProblem = null) } }
    fun updateMessageKind(kind: CommentKind) { change { copy(messageKind = kind, messageProblem = null) } }

    private fun completeComment(requestId: String?, error: String? = null) {
        val pending = pendingComment ?: return
        if (requestId != pending.id) return
        pendingComment = null
        commentTimeout?.cancel(); commentTimeout = null
        change { copy(sendingMessage = false, messageProblem = error,
            messageDraft = if (error == null && messageDraft == pending.text && messageKind == pending.kind) "" else messageDraft) }
    }

    fun sendComment(text: String, kind: CommentKind): Boolean {
        if (pendingComment != null) return false
        val invalid = validateCommentText(text, kind)
        if (invalid != null) { change { copy(messageProblem = invalid) }; return false }
        if (!ui.value.messagingReady || ui.value.busy) {
            change { copy(messageProblem = "正在连接或切换视频，请稍后发送") }; return false
        }
        val renderer = player
        if (kind == CommentKind.DANMAKU && (renderer == null || renderer.playbackState != Player.STATE_READY)) {
            change { copy(messageProblem = "视频尚未就绪，请稍后发送弹幕") }; return false
        }
        val state = _conversation.value
        val position = renderer?.currentPosition?.coerceAtLeast(0) ?: 0
        if (ui.value.screen == RoomScreen.HOST) {
            val host = server ?: return false
            val error = host.sendHostComment(text, kind, position)
            if (error == null) _conversation.value = host.conversation.value
            change { copy(messageProblem = error,
                messageDraft = if (error == null && messageDraft == text && messageKind == kind) "" else messageDraft) }
            return error == null
        }
        val request = PendingComment(UUID.randomUUID().toString(), text, kind)
        if (client?.sendComment(text, kind, state.contentId, state.sourceGeneration, position, request.id) != true) {
            change { copy(messageProblem = "消息未发送，请检查房间连接") }; return false
        }
        pendingComment = request
        change { copy(sendingMessage = true, messageProblem = null) }
        commentTimeout = viewModelScope.launch {
            delay(8_000)
            completeComment(request.id, "尚未确认消息送达，草稿已保留；请先查看聊天记录再重试")
        }
        return true
    }

    fun pauseForBackground() {
        // While following a casting app on this phone, switching back to that app must not pause the room.
        // A foreground service is still needed for reliable long-running background playback.
        if (server != null && !ui.value.followCast && !playbackOptions.isSelectingSubtitle) { player?.pause(); publishHost() }
    }

    fun enableCast(requestedName: String) {
        if (ui.value.screen != RoomScreen.HOME || ui.value.busy) return
        val session = ++sessionId
        val name = requestedName.trim().filterNot(Char::isISOControl).take(32).ifBlank { "一起看视频" }
        val receiverName = "视频播放室 · $name"
        change { RoomUi(RoomScreen.HOST, busy = true, title = "等待视频应用投屏", status = "正在开启投屏接收…",
            casting = true, castName = receiverName, followCast = true) }
        sourceJob = viewModelScope.launch {
            var starting: DlnaControlServer? = null
            var announcing: SsdpAdvertiser? = null
            var wifiLock: WifiManager.MulticastLock? = null
            try {
                val address = discovery.hostAddress() ?: error("请先连接同一 Wi-Fi，再开启投屏接收")
                val host = requireNotNull(address.hostAddress)
                val receiver = DlnaControlServer(UUID.randomUUID().toString(), receiverName)
                starting = receiver
                withContext(Dispatchers.IO) { receiver.start(host) }
                val wifi = app.getSystemService(WifiManager::class.java)
                wifiLock = wifi.createMulticastLock("VideoRoom-DLNA").apply { setReferenceCounted(false); acquire() }
                val advertiser = SsdpAdvertiser(requireNotNull(receiver.description()))
                announcing = advertiser
                withContext(Dispatchers.IO) { advertiser.start() }
                if (session != sessionId) return@launch
                castServer = receiver
                castAdvertiser = advertiser
                multicast = wifiLock
                starting = null; announcing = null; wifiLock = null
                change { copy(busy = false, status = "投屏接收已开启，请在视频应用的投屏列表选择下方设备") }
                castJob = viewModelScope.launch {
                    receiver.commands.collect { command ->
                        if (session == sessionId && ui.value.followCast) {
                            try { handleCastCommand(command, receiver, name, host, session) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) { change { copy(busy = false, problem = failure.message ?: "投屏处理失败") } }
                        }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (session == sessionId) change { RoomUi(problem = "无法开启投屏接收：${failure.message ?: "请检查 Wi-Fi"}") }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    try { announcing?.close() } finally {
                        try { starting?.stop() } finally { wifiLock?.let { if (it.isHeld) it.release() } }
                    }
                }
            }
        }
    }

    fun takeOverCast() {
        castServer?.setFollowing(false)
        change { copy(followCast = false, status = if (player == null) status else "已由房主接管播放") }
    }

    private suspend fun handleCastCommand(command: DlnaControlServer.Command, receiver: DlnaControlServer,
                                          roomName: String, hostAddress: String, session: Long) {
        when (command) {
            is DlnaControlServer.Command.Load -> loadCastTrack(command.track, roomName, hostAddress, session)
            is DlnaControlServer.Command.Play -> player?.let { exo ->
                exo.setPlaybackSpeed(command.speed)
                if (exo.playbackState == Player.STATE_ENDED) exo.seekTo(0)
                exo.play()
            }
            DlnaControlServer.Command.Pause -> player?.pause()
            DlnaControlServer.Command.Stop -> player?.let { it.pause(); it.seekTo(0) }
            is DlnaControlServer.Command.Seek -> player?.let { exo ->
                if (exo.isCurrentMediaItemSeekable) exo.seekTo(command.positionMs)
            }
        }
        if (receiver === castServer && session == sessionId) publishHost()
    }

    private suspend fun loadCastTrack(track: DlnaControlServer.Track, roomName: String, hostAddress: String, session: Long) {
        val contentId = UUID.randomUUID().toString()
        var source = DirectMedia(track.url, track.title, contentId, track.mimeType)
        change { copy(busy = true, problem = null, status = "正在检查投屏视频…") }
        var starting: RoomServer? = null
        var renderer: ExoPlayer? = null
        try {
            // Only probe a single range; close immediately instead of downloading the whole video.
            val detectedType = withContext(Dispatchers.IO) {
                val probe = directHttp.newBuilder().callTimeout(6, TimeUnit.SECONDS).build()
                probe.newCall(Request.Builder().url(source.url).header("Range", "bytes=0-0").build()).execute().use {
                    check(it.isSuccessful) { "投屏地址无法直接访问（HTTP ${it.code}），请选择无需登录的片源" }
                    val type = it.header("Content-Type").orEmpty().substringBefore(';').trim()
                    check(!type.equals("text/html", true) && !type.equals("application/json", true)) {
                        "投屏地址返回了网页，请投送可播放的视频地址"
                    }
                    type
                }
            }
            if (detectedType.equals(HLS_MIME_TYPE, true) || detectedType.equals("application/vnd.apple.mpegurl", true))
                source = DirectMedia(track.url, track.title, contentId, detectedType)
            if (session != sessionId || !ui.value.followCast) return
            val existing = server
            val room = existing ?: RoomServer(UUID.randomUUID().toString().replace("-", ""), roomName, source, SystemClock::elapsedRealtime)
            val port = if (existing == null) {
                starting = room
                withContext(Dispatchers.IO) { room.start(hostAddress) }
            } else null
            if (session != sessionId || !ui.value.followCast) return
            renderer = hostPlayer(MediaItem.Builder().setUri(source.url).setMimeType(source.descriptor.mimeType).build(), room, remote = true)
            val oldPlayer = player
            val oldMedia = media
            if (existing != null) {
                room.replaceMedia(source)
                _conversation.value = room.conversation.value
            }
            server = room
            player = renderer
            playbackOptions.bind(requireNotNull(renderer), source.descriptor.contentId)
            media = null
            renderer = null; starting = null
            oldPlayer?.release()
            withContext(NonCancellable + Dispatchers.IO) { oldMedia?.close() }
            change { copy(title = source.descriptor.title, directSource = true, playing = false,
                roomLink = if (port != null) "http://$hostAddress:$port/join/${room.roomId}" else roomLink,
                status = "已接收视频，等待投屏端播放") }
            if (existing == null) {
                discovery.advertise(room.roomId, roomName, requireNotNull(port))
                observeHost(room)
            }
        } finally {
            renderer?.release()
            withContext(NonCancellable + Dispatchers.IO) { starting?.stop() }
            if (session == sessionId) change { copy(busy = false) }
        }
    }

    fun joinLink(raw: String) {
        val url = raw.trim().toHttpUrlOrNull()
        val id = url?.pathSegments?.takeIf { it.size == 2 && it[0] == "join" }?.get(1)
        val address = url?.host
        val octets = address?.split('.')?.map { it.toIntOrNull() }
        val validAddress = octets?.size == 4 && octets.all { it != null && it in 0..255 } && (
            octets[0] == 10 || (octets[0] == 172 && octets[1]!! in 16..31) ||
                (octets[0] == 192 && octets[1] == 168) || (octets[0] == 169 && octets[1] == 254))
        if (url == null || url.scheme != "http" || !validAddress || id == null || !id.matches(Regex("[0-9a-f]{32}")) ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) {
            change { copy(problem = "请粘贴房主页面的完整局域网加入链接") }
            return
        }
        join(DiscoveredRoom(id, "局域网房间", url.host, url.port))
    }

    fun join(room: DiscoveredRoom) {
        if (ui.value.screen != RoomScreen.HOME || ui.value.busy) return
        sessionId++
        val session = sessionId
        change { RoomUi(screen = RoomScreen.GUEST, title = room.name, status = "正在连接房主…") }
        sessionJob = viewModelScope.launch {
            try {
                repeat(6) { attempt ->
                    if (session != sessionId) return@launch
                    val endpoint = rooms.value.firstOrNull { it.roomId == room.roomId } ?: room
                    val connection = RoomClient(endpoint, discovery.networkFor(endpoint.host))
                    client = connection
                    val timeline = ViewerTimeline(room.roomId)
                    val clock = HostClock()
                    var ping: Job? = null
                    var sync: Job? = null
                    var localPlayer: ExoPlayer? = null
                    var appliedSerial = -1L
                    var wasReady = false
                    var newest: ViewerPlayback? = null
                    var terminal = false
                    try {
                        coroutineScope {
                            connection.connect()
                            val first = withTimeoutOrNull(7_000) { connection.receive() }
                            if (first?.message?.type == MessageType.ERROR) {
                                change { copy(status = "无法加入", problem = first.message.error ?: "房间拒绝了连接") }
                                terminal = true
                                return@coroutineScope
                            }
                            if (first != null && first.message.type != MessageType.ROOM_SNAPSHOT) error("房间没有发送初始快照")
                            try {
                                var arrival = first
                                while (arrival != null && session == sessionId) {
                                    val message = arrival.message
                                    if (message.protocolVersion != PROTOCOL_VERSION || message.roomId != room.roomId) error("房间协议不兼容")
                                    when (message.type) {
                                        MessageType.ROOM_SNAPSHOT, MessageType.SOURCE_CHANGED, MessageType.PLAYBACK_STATE -> {
                                            val playback = timeline.accept(message, arrival.receivedMs) ?: error("房间播放状态无效")
                                            val changed = newest?.generation != playback.generation || newest?.mediaPath != playback.mediaPath ||
                                                newest?.mediaUrl != playback.mediaUrl
                                            newest = playback
                                            if (message.type != MessageType.PLAYBACK_STATE) {
                                                _conversation.value = RoomConversation(
                                                    message.chatHistory.takeLast(MAX_CHAT_HISTORY), message.danmakuHistory.takeLast(MAX_DANMAKU_HISTORY),
                                                    playback.source.contentId, playback.generation)
                                            }
                                            if (changed) {
                                                val oldPlayer = localPlayer
                                                localPlayer = null
                                                player = null
                                                playbackOptions.detach()
                                                oldPlayer?.release()
                                                val upstream = OkHttpDataSource.Factory(if (playback.mediaUrl != null) directHttp else connection.http)
                                                val exo = playerBuilder().setMediaSourceFactory(DefaultMediaSourceFactory(upstream)).build()
                                                localPlayer = exo
                                                player = exo
                                                appliedSerial = -1
                                                wasReady = false
                                                exo.addListener(object : Player.Listener {
                                                    override fun onPlayerError(error: PlaybackException) {
                                                        if (player === exo && session == sessionId) change { copy(problem = "视频加载失败（${error.errorCodeName}），可离开后重新加入") }
                                                    }
                                                })
                                                val url = playback.mediaUrl ?: connection.mediaUrl(requireNotNull(playback.mediaPath)).toString()
                                                exo.setMediaItem(MediaItem.Builder().setUri(url).setMimeType(playback.source.mimeType).build())
                                                playbackOptions.bind(exo, playback.source.contentId)
                                                exo.seekTo(playback.targetPosition(clock, SystemClock.elapsedRealtime()))
                                                exo.playWhenReady = playback.anchor.playing
                                                exo.prepare()
                                            }
                                            change { copy(title = playback.source.title, status = "已连接 · 跟随房主", problem = if (changed) null else problem,
                                                viewerCount = message.viewerCount ?: viewerCount, directSource = playback.mediaUrl != null,
                                                messagingReady = true) }
                                            if (sync == null) sync = launch {
                                                while (isActive && session == sessionId && client === connection) {
                                                    val state = newest
                                                    val exo = localPlayer
                                                    if (state != null && exo != null && player === exo) {
                                                        exo.playWhenReady = state.anchor.playing
                                                        val ready = exo.playbackState == Player.STATE_READY || exo.playbackState == Player.STATE_ENDED
                                                        if (ready && exo.playerError == null) {
                                                            val target = state.targetPosition(clock, SystemClock.elapsedRealtime()).let { pos ->
                                                                if (exo.duration > 0 && exo.duration != C.TIME_UNSET) minOf(pos, exo.duration) else pos
                                                            }
                                                            val force = !wasReady || appliedSerial != state.anchor.seekSerial
                                                            when (val action = correction(state.anchor, exo.currentPosition, target, force)) {
                                                                is Correction.Seek -> { exo.setPlaybackSpeed(state.anchor.speed.toFloat()); exo.seekTo(action.positionMs) }
                                                                is Correction.Speed -> exo.setPlaybackSpeed(action.value)
                                                            }
                                                            appliedSerial = state.anchor.seekSerial
                                                        }
                                                        wasReady = ready || exo.playbackState == Player.STATE_BUFFERING &&
                                                            appliedSerial == state.anchor.seekSerial
                                                    }
                                                    delay(250)
                                                }
                                            }
                                            if (ping == null) ping = launch { while (isActive) { connection.ping(SystemClock.elapsedRealtime()); delay(2_000) } }
                                        }
                                        MessageType.PONG -> {
                                            val sent = message.clientTimeMs
                                            val received = message.hostReceivedMs
                                            val hostSent = message.hostSentMs
                                            if (sent != null && received != null && hostSent != null) clock.record(sent, received, hostSent, arrival.receivedMs)
                                        }
                                        MessageType.COMMENT_POSTED -> {
                                            val comment = message.comment ?: error("消息数据无效")
                                            _conversation.value = _conversation.value.append(comment)
                                            completeComment(message.commentRequestId)
                                        }
                                        MessageType.COMMENT_REJECTED -> completeComment(message.commentRequestId, message.error ?: "消息发送失败")
                                        MessageType.MEMBER_COUNT -> change { copy(viewerCount = message.viewerCount ?: viewerCount) }
                                        MessageType.ROOM_CLOSED, MessageType.ERROR -> {
                                            terminal = true
                                            change { copy(status = if (message.type == MessageType.ROOM_CLOSED) "房间已关闭" else "连接已结束", problem = message.error) }
                                            break
                                        }
                                        else -> error("收到不支持的房间消息")
                                    }
                                    arrival = connection.receive()
                                }
                            } finally {
                                ping?.cancel()
                                sync?.cancel()
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Reconnect to obtain a current snapshot and a fresh media token.
                    } finally {
                        try {
                            if (player === localPlayer) {
                                val renderer = player
                                player = null
                                if (renderer != null) playbackOptions.detach()
                                renderer?.release()
                            }
                        } finally {
                            if (client === connection) {
                                completeComment(pendingComment?.id, "连接已断开，消息送达未确认，草稿已保留")
                                change { copy(messagingReady = false) }
                                client = null
                                connection.close()
                            }
                        }
                    }
                    if (terminal || session != sessionId) return@launch
                    change { copy(status = "连接断开，正在重连（${attempt + 1}/6）…") }
                    delay(minOf(1_000L * (attempt + 1), 3_000))
                }
                change { copy(status = "连接已中断", problem = "无法重新连接房主，请确认 Wi-Fi 后返回重新加入") }
            } finally {
                if (session == sessionId && ui.value.screen == RoomScreen.GUEST) change { copy(playing = false) }
            }
        }
    }

    fun leave() {
        sessionId++
        commentTimeout?.cancel(); commentTimeout = null; pendingComment = null
        val opening = sourceJob?.takeUnless { it.isCompleted }
        sourceJob = null
        opening?.cancel()
        val receiving = castJob; castJob = null; receiving?.cancel()
        val oldReceiver = castServer; castServer = null; oldReceiver?.setFollowing(false)
        val oldAdvertiser = castAdvertiser; castAdvertiser = null
        val oldMulticast = multicast; multicast = null
        sessionJob?.cancel(); sessionJob = null
        viewerJob?.cancel(); viewerJob = null
        conversationJob?.cancel(); conversationJob = null
        _conversation.value = RoomConversation()
        discovery.unadvertise()
        val oldClient = client; client = null; oldClient?.close()
        playbackOptions.clear()
        val oldPlayer = player; player = null; oldPlayer?.release()
        val oldServer = server; server = null
        val oldMedia = media; media = null
        val leaving = sessionId
        val cleaning = oldServer != null || opening != null || oldReceiver != null || receiving != null
        change { RoomUi(busy = cleaning) }
        if (cleaning) viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    opening?.join()
                    receiving?.join()
                    withContext(Dispatchers.IO) {
                        try {
                            try { oldAdvertiser?.close() } finally { oldReceiver?.stop() }
                        } finally {
                            try { oldServer?.stop() } finally {
                                oldMedia?.close()
                                oldMulticast?.let { if (it.isHeld) it.release() }
                            }
                        }
                    }
                }
            } finally {
                if (sessionId == leaving) change { copy(busy = false) }
            }
        }
    }

    override fun onCleared() {
        sessionId++
        commentTimeout?.cancel(); pendingComment = null
        sourceJob?.cancel(); sessionJob?.cancel(); viewerJob?.cancel(); conversationJob?.cancel(); castJob?.cancel()
        discovery.close()
        val oldClient = client; client = null; oldClient?.close()
        playbackOptions.clear()
        val oldPlayer = player; player = null; oldPlayer?.release()
        val oldServer = server; server = null
        val oldReceiver = castServer; castServer = null; oldReceiver?.setFollowing(false)
        val oldAdvertiser = castAdvertiser; castAdvertiser = null
        val oldMulticast = multicast; multicast = null
        val oldMedia = media
        directHttp.dispatcher.cancelAll()
        directHttp.connectionPool.evictAll()
        directHttp.dispatcher.executorService.shutdown()
        // A pending start is owned by sourceJob's finally block, not by this cleanup.
        val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        cleanup.launch {
            try {
                try { oldAdvertiser?.close() } finally { oldReceiver?.stop() }
            } finally {
                try { oldServer?.stop() } finally {
                    oldMedia?.close()
                    oldMulticast?.let { if (it.isHeld) it.release() }
                    cleanup.cancel()
                }
            }
        }
    }
}
