package com.videoroom.app

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.ClipboardManager
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.ViewModelProvider
import com.videoroom.core.MATROSKA_MIME_TYPE
import com.videoroom.core.MP4_MIME_TYPE

class MainActivity : ComponentActivity() {
    private lateinit var controller: RoomController
    private var fullscreen by mutableStateOf(false)
    private var normalOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        controller = ViewModelProvider(this)[RoomController::class.java]
        normalOrientation = savedInstanceState?.getInt(STATE_ORIENTATION) ?: requestedOrientation
        fullscreen = savedInstanceState?.getBoolean(STATE_FULLSCREEN) == true &&
            controller.ui.value.screen != RoomScreen.HOME
        applyFullscreen()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                VideoRoomApp(controller, fullscreen, ::setFullscreenMode)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_FULLSCREEN, fullscreen)
        outState.putInt(STATE_ORIENTATION, normalOrientation)
        super.onSaveInstanceState(outState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && fullscreen) applyFullscreen()
    }

    private fun setFullscreenMode(enabled: Boolean) {
        if (fullscreen == enabled) return
        if (enabled) normalOrientation = requestedOrientation
        fullscreen = enabled
        applyFullscreen()
    }

    private fun applyFullscreen() {
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        val systemBars = WindowInsetsCompat.Type.systemBars()
        if (fullscreen) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(systemBars)
        } else {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            bars.show(systemBars)
        }
        val orientation = if (fullscreen) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else normalOrientation
        if (requestedOrientation != orientation) requestedOrientation = orientation
    }

    override fun onStop() {
        if (::controller.isInitialized && !isChangingConfigurations) controller.pauseForBackground()
        super.onStop()
    }

    private companion object {
        const val STATE_FULLSCREEN = "playerFullScreen"
        const val STATE_ORIENTATION = "playerNormalOrientation"
    }
}

private object OpenLocalSubtitle : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>) = super.createIntent(context, input)
        .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

private val videoDocumentTypes = arrayOf(MP4_MIME_TYPE, MATROSKA_MIME_TYPE, "video/mkv", "video/matroska",
    "application/x-matroska", "application/mkv", "application/octet-stream")

@Composable
private fun VideoRoomApp(controller: RoomController, fullscreen: Boolean, setFullscreen: (Boolean) -> Unit) {
    val ui by controller.ui.collectAsState()
    val rooms by controller.rooms.collectAsState()
    val issue by controller.discoveryIssue.collectAsState()
    val conversation by controller.conversation.collectAsState()
    var showDanmaku by rememberSaveable { mutableStateOf(true) }
    var brightness by rememberSaveable { mutableStateOf<Float?>(null) }
    VideoBrightnessEffect(brightness, ui.screen != RoomScreen.HOME)
    LaunchedEffect(ui.screen) { if (ui.screen == RoomScreen.HOME) brightness = null }
    var roomName by rememberSaveable { mutableStateOf("一起看视频") }
    var joinLink by rememberSaveable { mutableStateOf("") }
    val context = LocalContext.current
    val subtitleOptions = controller.playbackOptions
    val subtitleUi by subtitleOptions.ui.collectAsState()
    val videoChooser = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { controller.selectVideo(it, roomName) }
    }
    val subtitleChooser = rememberLauncherForActivityResult(OpenLocalSubtitle) { uri ->
        subtitleOptions.loadSubtitle(uri)
    }
    var showOptions by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(ui.screen, fullscreen) {
        if (ui.screen == RoomScreen.HOME) {
            showOptions = false
            if (fullscreen) setFullscreen(false)
        }
    }
    BackHandler(enabled = fullscreen || ui.screen != RoomScreen.HOME) {
        if (fullscreen) setFullscreen(false) else controller.leave()
    }
    val canControl = ui.screen == RoomScreen.HOST && !ui.followCast && !ui.busy
    val renderer = controller.player
    if (renderer != null && showOptions) {
        PlaybackOptionsDialog(subtitleUi, subtitleOptions, onSelectSubtitle = {
            // Documents providers disagree on subtitle MIME types; validate the selected file on import.
            if (subtitleOptions.beginSubtitleSelection()) {
                try { subtitleChooser.launch(arrayOf("*/*")) }
                catch (_: ActivityNotFoundException) { subtitleOptions.subtitlePickerUnavailable() }
            }
        }, onClose = { showOptions = false })
    }
    if (fullscreen) {
        if (renderer != null) {
            RoomVideo(renderer, canControl, fullscreen = true, conversation,
                showDanmaku, { showDanmaku = it }, { setFullscreen(false) }, controller::seekTo,
                controller::togglePlayback, { brightness = it }, subtitleUi, { showOptions = true }, Modifier.fillMaxSize()) { close ->
                ChatPanel(conversation, ui, controller,
                    Modifier.align(Alignment.CenterEnd).safeDrawingPadding().imePadding().padding(8.dp)
                        .widthIn(max = 340.dp).fillMaxHeight(), onClose = close)
            }
        } else {
            Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                Text(ui.problem ?: ui.status, Modifier.padding(24.dp), color = Color.White)
            }
        }
        return
    }

    Scaffold { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Column(Modifier.fillMaxWidth().padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("视频播放室", style = MaterialTheme.typography.headlineMedium)
                    Text(if (ui.screen == RoomScreen.HOME) "同一 Wi-Fi，一起看本地视频或投屏片源" else ui.title,
                        style = MaterialTheme.typography.titleMedium)
                }
            }
            item {
                Text(if (ui.casting) "仅在可信 Wi-Fi 开启接收。投屏后请切回本应用，锁屏或长期后台可能中断。"
                    else "局域网试用版 · 本地播放时请保持房主应用在前台。",
                    style = MaterialTheme.typography.bodySmall)
            }
            ui.problem?.let { problem -> item { Text(problem, color = MaterialTheme.colorScheme.error) } }
            issue?.let { detail -> item { Text(detail, color = MaterialTheme.colorScheme.error) } }
            if (ui.screen == RoomScreen.HOME) {
                item {
                    OutlinedTextField(roomName, { roomName = it.take(48) }, label = { Text("房间名称") },
                        singleLine = true, enabled = !ui.busy, modifier = Modifier.fillMaxWidth())
                }
                item {
                    Button({ videoChooser.launch(videoDocumentTypes) }, enabled = !ui.busy,
                        modifier = Modifier.fillMaxWidth()) {
                        Text(if (ui.busy) "正在准备视频…" else "选择本地 MP4 / MKV 并创建房间")
                    }
                }
                item {
                    OutlinedButton({ controller.enableCast(roomName) }, enabled = !ui.busy,
                        modifier = Modifier.fillMaxWidth()) { Text("接收视频应用投屏并开房") }
                }
                item { Text("附近房间（${rooms.size}）", style = MaterialTheme.typography.titleLarge) }
                if (rooms.isEmpty()) item {
                    Text("正在搜索… 请让房主和观众连接到同一 Wi-Fi。访客网络或设备隔离可能阻止互相访问。")
                }
                items(rooms, key = { it.roomId }) { room ->
                    Card(Modifier.fillMaxWidth()) {
                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(room.name, style = MaterialTheme.typography.titleMedium)
                                Text("${room.host}:${room.port}", style = MaterialTheme.typography.bodySmall)
                            }
                            TextButton({ controller.join(room) }, enabled = !ui.busy) { Text("加入") }
                        }
                    }
                }
                item {
                    OutlinedTextField(joinLink, { joinLink = it.take(256) }, label = { Text("找不到房间？粘贴房主的加入链接") },
                        singleLine = true, enabled = !ui.busy, modifier = Modifier.fillMaxWidth())
                }
                item {
                    OutlinedButton({ controller.joinLink(joinLink) }, enabled = !ui.busy && joinLink.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()) { Text("通过链接加入") }
                }
                item { Text("本地视频仅走局域网。投屏需视频应用支持 DLNA，且片源能在各设备直接访问。", style = MaterialTheme.typography.bodySmall) }
            } else {
                item { Text(ui.status, style = MaterialTheme.typography.bodyMedium) }
                if (ui.casting && ui.followCast) {
                    item {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("投屏设备：${ui.castName}", style = MaterialTheme.typography.titleMedium)
                                Text("在同一 Wi-Fi 的视频应用里打开投屏（DLNA/电视投屏），选择此设备。收到可播放地址后自动开房。")
                            }
                        }
                    }
                }
                if (ui.directSource) item {
                    Text("投屏片源由每台设备直接访问。公网片源需要各自联网，不会由房主中转。", style = MaterialTheme.typography.bodySmall)
                }
                if (renderer != null) {
                    item {
                        RoomVideo(renderer, canControl, fullscreen = false, conversation,
                            showDanmaku, { showDanmaku = it }, { setFullscreen(true) }, controller::seekTo,
                            controller::togglePlayback, { brightness = it }, subtitleUi, { showOptions = true },
                            Modifier.fillMaxWidth().height(230.dp))
                    }
                    item {
                        Text("轻点显示音轨/字幕等控制项 · 左半屏上下滑调亮度，右半屏调音量" +
                            if (canControl) " · 左右滑调整播放进度" else "",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (ui.roomLink.isNotEmpty() || ui.screen == RoomScreen.GUEST && renderer != null) {
                    item {
                        val control = when {
                            ui.followCast -> "由投屏应用控制"
                            canControl -> "你控制播放和进度"
                            else -> "播放进度由房主控制"
                        }
                        Text("在线观众 ${ui.viewerCount}/4 · $control")
                    }
                }
                if (ui.screen == RoomScreen.HOST) {
                    if (ui.followCast && renderer != null) item {
                        OutlinedButton(controller::takeOverCast, enabled = !ui.busy,
                            modifier = Modifier.fillMaxWidth()) { Text("房主接管") }
                    }
                    if (!ui.followCast && renderer != null) item {
                        OutlinedButton({ videoChooser.launch(videoDocumentTypes) }, enabled = !ui.busy) {
                            Text(if (ui.busy) "正在换片…" else "更换视频")
                        }
                    }
                    if (ui.roomLink.isNotEmpty()) item {
                        OutlinedButton({
                            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(
                                ClipData.newPlainText("视频播放室加入链接", ui.roomLink))
                        }) { Text("复制房间加入链接") }
                    }
                }
                if (ui.messagingReady || ui.screen == RoomScreen.GUEST && conversation.contentId != null) {
                    item {
                        ChatPanel(conversation, ui, controller, Modifier.fillMaxWidth().height(270.dp))
                    }
                }
                item {
                    OutlinedButton(controller::leave, modifier = Modifier.fillMaxWidth()) {
                        Text(when {
                            ui.screen == RoomScreen.GUEST -> "离开房间"
                            ui.casting && ui.roomLink.isEmpty() -> "关闭投屏接收"
                            else -> "关闭房间"
                        })
                    }
                }
            }
            item { Text(" ", Modifier.padding(bottom = 12.dp)) }
        }
    }
}
