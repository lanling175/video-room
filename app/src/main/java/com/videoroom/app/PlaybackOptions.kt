package com.videoroom.app

import android.content.Context
import android.media.MediaCodecList
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import com.videoroom.app.source.LocalSubtitle
import com.videoroom.core.MAX_SUBTITLE_DELAY_MS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

internal data class TrackChoice(val group: TrackGroup, val index: Int, val name: String,
                                val supported: Boolean, val selected: Boolean, val reason: String? = null)
internal data class PlaybackOptionsUi(
    val audio: List<TrackChoice> = emptyList(),
    val subtitles: List<TrackChoice> = emptyList(),
    val audioAutomatic: Boolean = true,
    val subtitlesAutomatic: Boolean = true,
    val subtitlesOff: Boolean = false,
    val localSubtitle: LocalSubtitle? = null,
    val localEnabled: Boolean = false,
    val loading: Boolean = false,
    /** Subtitle-related problems; rendered inside the subtitle section. */
    val problem: String? = null,
    /** Audio-related problems; rendered inside the audio section so they are not mistaken for subtitle errors. */
    val audioProblem: String? = null,
    val delayMs: Long = 0,
    val textSizeSp: Float = 22f,
    val sourceVideo: String = "尚未识别",
    val sourceAudio: String = "尚未识别",
    val audioDecoders: String = "正在查询…",
)

/** Per-device presentation preferences. No command here mutates the room's timeline or MediaItem. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlaybackOptions(private val context: Context, private val scope: CoroutineScope) {
    private val _ui = MutableStateFlow(PlaybackOptionsUi())
    val ui = _ui.asStateFlow()
    private var renderer: ExoPlayer? = null
    private var contentId: String? = null
    private var revision = 0L
    private var pickerRevision: Long? = null
    val isSelectingSubtitle: Boolean get() = pickerRevision != null
    private var savedTracks: TrackSelectionParameters? = null
    private var importJob: Job? = null
    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(Player.EVENT_TRACKS_CHANGED, Player.EVENT_TRACK_SELECTION_PARAMETERS_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_VIDEO_SIZE_CHANGED)) refresh()
        }
    }

    init {
        scope.launch {
            val decoders = withContext(Dispatchers.Default) {
                runCatching {
                    val types = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                        .filterNot { it.isEncoder }.flatMap { it.supportedTypes.toList() }.toSet()
                    listOf(MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC,
                        MimeTypes.AUDIO_AC4, MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD,
                        MimeTypes.AUDIO_DTS_EXPRESS).filter { it in types }
                        .joinToString("、") { audioCodecName(it) }
                        .ifEmpty { "系统未报告杜比/DTS 音频解码器" }
                }.getOrDefault("无法读取系统解码能力")
            }
            _ui.value = _ui.value.copy(audioDecoders = decoders)
        }
    }

    fun bind(player: ExoPlayer, newContentId: String) {
        detach()
        if (contentId != newContentId) {
            savedTracks = null
            _ui.value = PlaybackOptionsUi(textSizeSp = _ui.value.textSizeSp, audioDecoders = _ui.value.audioDecoders)
        }
        contentId = newContentId
        renderer = player
        savedTracks?.let { player.trackSelectionParameters = it }
        player.addListener(listener)
        refresh()
    }

    /** Keep the caption data for reconnecting to the same content; invalidate outstanding file picks. */
    fun detach() {
        revision++
        pickerRevision = null
        importJob?.cancel(); importJob = null
        renderer?.let { player ->
            savedTracks = player.trackSelectionParameters
            player.removeListener(listener)
        }
        renderer = null
        _ui.value = _ui.value.copy(audio = emptyList(), subtitles = emptyList(), loading = false)
    }

    fun clear() {
        detach()
        contentId = null
        savedTracks = null
        _ui.value = PlaybackOptionsUi(textSizeSp = _ui.value.textSizeSp, audioDecoders = _ui.value.audioDecoders)
    }

    private fun choices(tracks: Tracks, type: Int): List<TrackChoice> = tracks.groups.filter { it.type == type }
        .flatMap { group -> (0 until group.length).map { index ->
            val format = group.getTrackFormat(index)
            val language = format.language?.takeUnless { it == "und" || it.isBlank() }?.let {
                Locale.forLanguageTag(it).getDisplayName(Locale.SIMPLIFIED_CHINESE).ifBlank { it }
            }
            val details = listOfNotNull(format.label?.takeIf(String::isNotBlank), language,
                format.sampleMimeType?.let { mime ->
                    if (type == C.TRACK_TYPE_AUDIO) audioCodecName(mime)
                    else subtitleCodecName(if (mime == MimeTypes.APPLICATION_MEDIA3_CUES) format.codecs ?: mime else mime)
                },
                format.channelCount.takeIf { type == C.TRACK_TYPE_AUDIO && it > 0 }?.let { "$it 声道" },
                if (format.roleFlags and C.ROLE_FLAG_COMMENTARY != 0) "解说" else null).distinct()
            TrackChoice(group.mediaTrackGroup, index, details.joinToString(" · ").ifEmpty { "轨道 ${index + 1}" },
                group.isTrackSupported(index), group.isTrackSelected(index),
                if (group.isTrackSupported(index)) null else unsupportedReason(format.sampleMimeType))
        } }

    private fun refresh() {
        val exo = renderer ?: return
        val parameters = exo.trackSelectionParameters
        val tracks = exo.currentTracks
        val video = exo.videoFormat ?: tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }
            ?.let { group -> (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let { group.getTrackFormat(it) } }
        val audio = exo.audioFormat ?: tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
            ?.let { group -> (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let { group.getTrackFormat(it) } }
        _ui.value = _ui.value.copy(audio = choices(tracks, C.TRACK_TYPE_AUDIO), subtitles = choices(tracks, C.TRACK_TYPE_TEXT),
            audioAutomatic = parameters.overrides.values.none { it.type == C.TRACK_TYPE_AUDIO },
            subtitlesAutomatic = !(_ui.value.localEnabled || C.TRACK_TYPE_TEXT in parameters.disabledTrackTypes) &&
                parameters.overrides.values.none { it.type == C.TRACK_TYPE_TEXT },
            subtitlesOff = !_ui.value.localEnabled && C.TRACK_TYPE_TEXT in parameters.disabledTrackTypes,
            sourceVideo = video?.let(::videoFormatName) ?: "尚未识别",
            sourceAudio = audio?.let { "${audioCodecName(it.sampleMimeType)}${if (it.channelCount > 0) " · ${it.channelCount} 声道" else ""}" }
                ?: "尚未识别")
    }

    fun chooseTrack(choice: TrackChoice, type: Int) {
        val exo = renderer ?: return
        if (type !in setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT)) return
        val group = exo.currentTracks.groups.firstOrNull { it.type == type && it.mediaTrackGroup == choice.group } ?: return
        if (choice.index !in 0 until group.length) return
        if (!group.isTrackSupported(choice.index)) {
            // Report instead of silently ignoring the tap: the row stays clickable but never switches.
            val mime = group.getTrackFormat(choice.index).sampleMimeType
            val message = if (type == C.TRACK_TYPE_AUDIO) unsupportedAdvice(mime)
            else "${mime?.let(::subtitleCodecName) ?: "该字幕"} 在当前设备上无法播放"
            // Route by track type: an audio notice must not surface inside the subtitle section.
            _ui.value = if (type == C.TRACK_TYPE_AUDIO) _ui.value.copy(audioProblem = message)
            else _ui.value.copy(problem = message)
            return
        }
        if (type == C.TRACK_TYPE_AUDIO) _ui.value = _ui.value.copy(audioProblem = null)
        if (type == C.TRACK_TYPE_TEXT) _ui.value = _ui.value.copy(localEnabled = false, problem = null)
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, choice.index)).build()
        refresh()
    }

    fun automatic(type: Int) {
        val exo = renderer ?: return
        if (type !in setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT)) return
        if (type == C.TRACK_TYPE_AUDIO) _ui.value = _ui.value.copy(audioProblem = null)
        if (type == C.TRACK_TYPE_TEXT) _ui.value = _ui.value.copy(localEnabled = false, problem = null)
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().clearOverridesOfType(type)
            .setTrackTypeDisabled(type, false).build()
        refresh()
    }

    private fun setTextDisabled(disabled: Boolean) {
        val exo = renderer ?: return
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, disabled).build()
    }

    fun subtitlesOff() {
        _ui.value = _ui.value.copy(localEnabled = false, problem = null)
        setTextDisabled(true)
        refresh()
    }

    fun enableLocalSubtitle() {
        if (renderer == null || _ui.value.localSubtitle == null) return
        _ui.value = _ui.value.copy(localEnabled = true, problem = null)
        setTextDisabled(true)
        refresh()
    }

    fun changeDelay(deltaMs: Long) {
        _ui.value = _ui.value.copy(delayMs = (_ui.value.delayMs + deltaMs).coerceIn(-MAX_SUBTITLE_DELAY_MS, MAX_SUBTITLE_DELAY_MS))
    }
    fun resetDelay() { _ui.value = _ui.value.copy(delayMs = 0) }
    fun changeTextSize(delta: Float) { _ui.value = _ui.value.copy(textSizeSp = (_ui.value.textSizeSp + delta).coerceIn(14f, 36f)) }

    fun beginSubtitleSelection(): Boolean {
        if (renderer == null || _ui.value.loading || isSelectingSubtitle) return false
        pickerRevision = revision
        _ui.value = _ui.value.copy(problem = null)
        return true
    }

    fun subtitlePickerUnavailable() {
        pickerRevision = null
        _ui.value = _ui.value.copy(problem = "无法打开系统文件选择器")
    }

    fun loadSubtitle(uri: Uri?) {
        val expected = pickerRevision
        pickerRevision = null
        if (uri == null) return
        if (expected == null || expected != revision || renderer == null) {
            _ui.value = _ui.value.copy(problem = "片源已经变化，请为当前视频重新选择字幕")
            return
        }
        importJob?.cancel()
        _ui.value = _ui.value.copy(loading = true, problem = null)
        importJob = scope.launch {
            try {
                val subtitles = withContext(Dispatchers.IO) {
                    ensureActive()
                    LocalSubtitle.open(context, uri).also { ensureActive() }
                }
                if (expected != revision || renderer == null) return@launch
                _ui.value = _ui.value.copy(localSubtitle = subtitles, localEnabled = true, delayMs = 0)
                setTextDisabled(true)
                refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (expected == revision) _ui.value = _ui.value.copy(problem = failure.message ?: "字幕读取失败，请选择本地副本")
            } finally {
                if (expected == revision) _ui.value = _ui.value.copy(loading = false)
            }
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun subtitleCodecName(mime: String): String = when (mime) {
    MimeTypes.APPLICATION_SUBRIP -> "SRT"
    MimeTypes.TEXT_VTT -> "WebVTT"
    MimeTypes.TEXT_SSA -> "ASS/SSA"
    MimeTypes.APPLICATION_MP4VTT -> "MP4 WebVTT"
    MimeTypes.APPLICATION_TTML -> "TTML"
    MimeTypes.APPLICATION_TX3G -> "MP4 字幕"
    MimeTypes.APPLICATION_MEDIA3_CUES -> "内嵌文本字幕"
    else -> mime.substringAfterLast('/')
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun audioCodecName(mime: String?): String = when (mime) {
    MimeTypes.AUDIO_AC3 -> "Dolby Digital (AC-3)"
    MimeTypes.AUDIO_E_AC3 -> "Dolby Digital Plus (E-AC-3)"
    MimeTypes.AUDIO_E_AC3_JOC -> "Dolby Atmos (E-AC-3 JOC)"
    MimeTypes.AUDIO_AC4 -> "Dolby AC-4"
    MimeTypes.AUDIO_TRUEHD -> "Dolby TrueHD"
    MimeTypes.AUDIO_DTS -> "DTS"
    MimeTypes.AUDIO_DTS_HD -> "DTS-HD"
    MimeTypes.AUDIO_DTS_EXPRESS -> "DTS Express"
    MimeTypes.AUDIO_DTS_X -> "DTS:X"
    MimeTypes.AUDIO_AAC -> "AAC"
    MimeTypes.AUDIO_OPUS -> "Opus"
    MimeTypes.AUDIO_FLAC -> "FLAC"
    else -> mime?.substringAfterLast('/') ?: "未知音频格式"
}

/** True for the DTS family, which Android only decodes when the vendor shipped a DTS decoder. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun isDtsMime(mime: String?): Boolean = mime in setOf(MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD,
    MimeTypes.AUDIO_DTS_EXPRESS, MimeTypes.AUDIO_DTS_X)

/**
 * Short inline suffix for an unplayable row. The full explanation is shown when the row is tapped, so this stays
 * one glanceable phrase instead of nested parentheses.
 */
internal fun unsupportedReason(mime: String?): String = when {
    isDtsMime(mime) -> "不支持：无 DTS 解码器"
    else -> "不支持"
}

/** Longer, actionable explanation used when the user taps an unplayable row. */
internal fun unsupportedAdvice(mime: String?): String = when {
    isDtsMime(mime) -> "${audioCodecName(mime)} 在本机无法播放：设备没有 DTS 解码器，也无法直通到外接设备；可换用带 AC-3/AAC 音轨的片源，或用支持 DTS 的电视/播放盒"
    else -> "${audioCodecName(mime)} 在当前设备上无法播放"
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun videoFormatName(format: Format): String {
    val range = when {
        format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION ||
            format.codecs?.let(MimeTypes::getMediaMimeType) == MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision"
        format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> "HDR / PQ"
        format.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> "HDR / HLG"
        format.colorInfo?.colorTransfer in setOf(C.COLOR_TRANSFER_SDR, C.COLOR_TRANSFER_SRGB,
            C.COLOR_TRANSFER_LINEAR, C.COLOR_TRANSFER_GAMMA_2_2) -> "SDR"
        else -> "动态范围未标记"
    }
    val codec = format.sampleMimeType?.substringAfterLast('/')
    val size = if (format.width > 0 && format.height > 0) "${format.width}×${format.height}" else null
    return listOfNotNull(range, codec, size).joinToString(" · ")
}
