package com.videoroom.app

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Paint
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.videoroom.core.DANMAKU_DURATION_MS
import com.videoroom.core.DanmakuTimeline
import com.videoroom.core.RoomConversation
import com.videoroom.core.gestureLevel
import com.videoroom.core.gestureSeekTarget
import com.videoroom.core.subtitlePositionUs
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.abs
import kotlin.math.roundToInt

private fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

/** Uses a per-window override, with no system brightness permission or persistent system setting. */
@Composable
internal fun VideoBrightnessEffect(brightness: Float?, enabled: Boolean) {
    val window = LocalContext.current.activity()?.window ?: return
    if (enabled) {
        DisposableEffect(window) {
            val original = window.attributes.screenBrightness
            onDispose { window.attributes = window.attributes.apply { screenBrightness = original } }
        }
        LaunchedEffect(window, brightness) {
            if (brightness != null) window.attributes = window.attributes.apply {
                screenBrightness = brightness.coerceIn(0.02f, 1f)
            }
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun RoomVideo(player: Player, canControl: Boolean, fullscreen: Boolean, conversation: RoomConversation,
                       showDanmaku: Boolean, onShowDanmaku: (Boolean) -> Unit, onFullscreen: () -> Unit,
                       onSeek: (Long) -> Boolean, onTogglePlayback: () -> Unit,
                       onBrightness: (Float) -> Unit, playbackOptions: PlaybackOptionsUi, onOptions: () -> Unit,
                       modifier: Modifier = Modifier,
                       chatPanel: (@Composable BoxScope.(onClose: () -> Unit) -> Unit)? = null) {
    var controls by remember(player, fullscreen) { mutableStateOf(false) }
    var feedback by remember(player) { mutableStateOf<String?>(null) }
    var chatOpen by remember { mutableStateOf(false) }
    var position by remember(player) { mutableLongStateOf(player.currentPosition.coerceAtLeast(0)) }
    var duration by remember(player) { mutableLongStateOf(0) }
    var playing by remember(player) { mutableStateOf(false) }
    var canSeek by remember(player) { mutableStateOf(false) }
    var scrub by remember(player) { mutableStateOf<Float?>(null) }
    LaunchedEffect(player) {
        while (isActive) {
            position = player.currentPosition.coerceAtLeast(0)
            duration = player.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0
            playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED
            canSeek = player.isCurrentMediaItemSeekable
            delay(200)
        }
    }
    LaunchedEffect(controls) { if (!controls) scrub = null }
    BackHandler(enabled = chatOpen) { chatOpen = false }
    val localCues = localSubtitleCues(player, playbackOptions)

    Box(modifier.background(Color.Black)) {
        AndroidView(
            factory = { GestureVideoView(it) }, modifier = Modifier.fillMaxSize(),
            onRelease = { it.releaseView() },
            update = { view ->
                view.player = player
                view.showLocalCues(localCues, playbackOptions.textSizeSp)
                view.allowSeeking = canControl
                view.onTap = { if (chatOpen) chatOpen = false else controls = !controls }
                view.onFeedback = { feedback = it }
                view.onSeek = onSeek
                view.onBrightness = onBrightness
            },
        )
        if (showDanmaku && conversation.danmaku.isNotEmpty()) {
            val overlay = Modifier.fillMaxSize().then(if (fullscreen) Modifier.safeDrawingPadding() else Modifier)
            DanmakuOverlay(player, conversation, overlay.padding(top = 10.dp, bottom = 64.dp))
        }
        feedback?.let { text ->
            Text(text, modifier = Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = 0.72f))
                .padding(16.dp), color = Color.White, style = MaterialTheme.typography.titleMedium)
        }
        if (controls) {
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.72f))
                .then(if (fullscreen) Modifier.safeDrawingPadding() else Modifier).padding(horizontal = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (canControl) TextButton(onTogglePlayback) {
                        Text(if (playing) "暂停" else "播放", color = Color.White)
                    }
                    Text("${formatVideoTime(position)} / ${formatVideoTime(duration)}", color = Color.White,
                        style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                    TextButton({ onShowDanmaku(!showDanmaku) }) {
                        Text(if (showDanmaku) "弹幕开" else "弹幕关", color = Color.White)
                    }
                    if (chatPanel != null) TextButton({ chatOpen = true }) { Text("聊天", color = Color.White) }
                    IconButton(onClick = onOptions, modifier = Modifier.semantics {
                        contentDescription = "音轨和字幕"
                    }) { Text("CC", color = Color.White, style = MaterialTheme.typography.labelLarge) }
                    IconButton(onClick = onFullscreen, modifier = Modifier.semantics {
                        contentDescription = if (fullscreen) "退出全屏" else "全屏播放"
                    }) { FullscreenSymbol(fullscreen) }
                }
                if (duration > 0) Slider(value = scrub ?: (position.toFloat() / duration).coerceIn(0f, 1f),
                    onValueChange = { scrub = it },
                    onValueChangeFinished = {
                        scrub?.let { onSeek((it * duration).toLong()) }
                        scrub = null
                    }, enabled = canControl && canSeek, modifier = Modifier.fillMaxWidth())
            }
        }
        if (chatOpen && chatPanel != null) chatPanel { chatOpen = false }
    }
}

@Composable
private fun FullscreenSymbol(exit: Boolean) {
    Canvas(Modifier.size(24.dp)) {
        val stroke = 2.dp.toPx()
        val margin = 3.dp.toPx()
        val length = 6.dp.toPx()
        for (sx in listOf(-1, 1)) for (sy in listOf(-1, 1)) {
            val outer = Offset(if (sx < 0) margin else size.width - margin, if (sy < 0) margin else size.height - margin)
            val corner = if (exit) outer + Offset(-sx * length, -sy * length) else outer
            val direction = if (exit) 1 else -1
            drawLine(Color.White, corner, corner + Offset(direction * sx * length, 0f), strokeWidth = stroke)
            drawLine(Color.White, corner, corner + Offset(0f, direction * sy * length), strokeWidth = stroke)
        }
    }
}

/** Follow the local renderer, so pause, room seeks and playback speed need no extra synchronization. */
@Composable
private fun localSubtitleCues(player: Player, options: PlaybackOptionsUi): List<Cue> {
    val subtitle = options.localSubtitle
    if (!options.localEnabled || subtitle == null) return emptyList()
    var cues by remember(player, subtitle) { mutableStateOf(emptyList<Cue>()) }
    LaunchedEffect(player, subtitle, options.delayMs) {
        while (isActive) {
            val state = player.playbackState
            cues = if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) emptyList()
            else subtitle.timeline.cuesAt(subtitlePositionUs(player.currentPosition, options.delayMs))
            delay(if (player.isPlaying) 33L else 100L)
        }
    }
    return cues
}

@Composable
private fun DanmakuOverlay(player: Player, conversation: RoomConversation, modifier: Modifier) {
    val timeline = remember(player) { DanmakuTimeline() }
    var position by remember(player) { mutableLongStateOf(0) }
    var running by remember(player) { mutableStateOf(false) }
    var seek by remember(player) { mutableLongStateOf(0) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) { seek++ }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    LaunchedEffect(player) {
        while (isActive) withFrameNanos {
            position = player.currentPosition.coerceAtLeast(0)
            running = player.isPlaying
        }
    }
    val visible = timeline.visible(conversation.danmaku, conversation.contentId, conversation.sourceGeneration, position, running, seek)
    val textSize = with(LocalDensity.current) { 18.sp.toPx() }
    val rowHeight = with(LocalDensity.current) { 29.dp.toPx() }
    val paint = remember(textSize) { Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        this.textSize = textSize
        textAlign = Paint.Align.LEFT
        style = Paint.Style.FILL
        setShadowLayer(3f, 1f, 1f, android.graphics.Color.BLACK)
    } }
    Canvas(modifier.clipToBounds()) {
        val lanes = (size.height / rowHeight).toInt().coerceIn(1, 5)
        // Stable lane assignment prevents existing messages jumping when another comment arrives.
        val occupied = mutableSetOf<Int>()
        for (message in visible) {
            val lane = (message.sequence % lanes).toInt()
            if (!occupied.add(lane)) continue
            val progress = ((position - requireNotNull(message.positionMs)).toFloat() / DANMAKU_DURATION_MS).coerceIn(0f, 1f)
            val width = paint.measureText(message.text)
            val x = size.width - (size.width + width) * progress
            drawContext.canvas.nativeCanvas.drawText(message.text, x, rowHeight * lane + textSize, paint)
        }
    }
}

internal fun formatVideoTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1_000
    val hours = seconds / 3_600
    return if (hours > 0) "%d:%02d:%02d".format(hours, seconds / 60 % 60, seconds % 60)
        else "%02d:%02d".format(seconds / 60, seconds % 60)
}

/** Direction locks after touch-slop; cancelled/multitouch gestures never commit a seek. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class GestureVideoView(context: Context) : PlayerView(context) {
    var allowSeeking = false
    var onTap: () -> Unit = {}
    var onFeedback: (String?) -> Unit = {}
    var onSeek: (Long) -> Boolean = { false }
    var onBrightness: (Float) -> Unit = {}
    private val audio = context.getSystemService(AudioManager::class.java)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var axis = 0
    private var active = false
    private var gesturePlayer: Player? = null
    private var startPosition = 0L
    private var startDuration = 0L
    private var targetPosition = 0L
    private var startLevel = 0f
    private var seekAllowed = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val clearFeedback = Runnable { onFeedback(null) }

    private var localSubtitleView: SubtitleView? = null
    private var localTextSizeSp = 0f
    private var localCues: List<Cue> = emptyList()

    // Keep default PlayerView SurfaceView (native HDR); both caption views live in its video frame.
    init { useController = false; keepScreenOn = true; isClickable = true }

    fun showLocalCues(cues: List<Cue>, textSizeSp: Float) {
        if (cues.isEmpty() && localSubtitleView == null) return
        val view = localSubtitleView ?: run {
            val builtIn = subtitleView ?: return
            val frame = builtIn.parent as? ViewGroup ?: return
            SubtitleView(context).apply {
                setUserDefaultStyle()
                setApplyEmbeddedFontSizes(false)
                setBottomPaddingFraction(0.10f)
                frame.addView(this, frame.indexOfChild(builtIn) + 1,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                localSubtitleView = this
            }
        }
        if (localTextSizeSp != textSizeSp) {
            localTextSizeSp = textSizeSp
            view.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
        }
        if (localCues !== cues) {
            localCues = cues
            view.setCues(cues)
        }
    }

    override fun onInterceptTouchEvent(event: MotionEvent) = true

    override fun performClick(): Boolean { super.performClick(); onTap(); return true }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mainHandler.removeCallbacks(clearFeedback)
                active = true; axis = 0; downX = event.x; downY = event.y
                gesturePlayer = player
                startPosition = player?.currentPosition?.coerceAtLeast(0) ?: 0
                startDuration = player?.duration?.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0
                targetPosition = startPosition
                seekAllowed = allowSeeking && player?.isCurrentMediaItemSeekable == true && startDuration > 0
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                active = false; axis = 0
                parent?.requestDisallowInterceptTouchEvent(false)
                mainHandler.postDelayed(clearFeedback, 500)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!active || player !== gesturePlayer) return true
                val dx = event.x - downX; val dy = event.y - downY
                if (axis == 0 && maxOf(abs(dx), abs(dy)) > slop) {
                    axis = if (abs(dx) > abs(dy)) 1 else if (downX < width / 2f) 2 else 3
                    startLevel = if (axis == 2) currentBrightness() else {
                        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                        audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
                    }
                }
                when (axis) {
                    1 -> if (seekAllowed) {
                        targetPosition = gestureSeekTarget(startPosition, dx, width.toFloat(), startDuration)
                        val delta = targetPosition - startPosition
                        onFeedback("${if (delta >= 0) "快进" else "快退"} ${formatVideoTime(abs(delta))}\n${formatVideoTime(targetPosition)} / ${formatVideoTime(startDuration)}")
                    } else onFeedback(if (!allowSeeking) "播放进度由房主或投屏端控制" else "当前视频暂不支持拖动")
                    2 -> {
                        val level = gestureLevel(startLevel, dy, height.toFloat()).coerceAtLeast(0.02f)
                        onBrightness(level)
                        onFeedback("亮度 ${(level * 100).roundToInt()}%")
                    }
                    3 -> {
                        val level = gestureLevel(startLevel, dy, height.toFloat())
                        if (audio.isVolumeFixed) onFeedback("当前设备音量固定") else try {
                            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                            val volume = (level * max).roundToInt().coerceIn(0, max)
                            if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) != volume)
                                audio.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
                            onFeedback("音量 ${(volume * 100f / max).roundToInt()}%")
                        } catch (_: SecurityException) { onFeedback("当前设备不允许调节音量") }
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (active && player === gesturePlayer) {
                    if (axis == 0) performClick()
                    else if (axis == 1 && seekAllowed && !onSeek(targetPosition)) onFeedback("当前无法调整播放进度")
                }
                active = false; axis = 0
                parent?.requestDisallowInterceptTouchEvent(false)
                mainHandler.postDelayed(clearFeedback, 800)
                return true
            }
        }
        return true
    }

    private fun currentBrightness(): Float {
        val current = context.activity()?.window?.attributes?.screenBrightness ?: -1f
        if (current >= 0) return current.coerceIn(0f, 1f)
        return runCatching { Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f }
            .getOrDefault(0.5f).coerceIn(0f, 1f)
    }

    fun releaseView() {
        active = false
        mainHandler.removeCallbacks(clearFeedback)
        player = null
        localSubtitleView?.setCues(emptyList())
        onTap = {}; onFeedback = {}; onSeek = { false }; onBrightness = {}
    }
}
