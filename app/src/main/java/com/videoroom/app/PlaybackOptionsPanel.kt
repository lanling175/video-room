package com.videoroom.app

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.view.Display
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.media3.common.C

@Composable
internal fun PlaybackOptionsDialog(options: PlaybackOptionsUi, controls: PlaybackOptions,
                                   onSelectSubtitle: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val hdr = remember(context) { screenHdrTypes(context) }
    AlertDialog(onDismissRequest = onClose, title = { Text("音轨、字幕与播放能力") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                item { Text("只调整本机，房间成员可各自选择。", style = MaterialTheme.typography.bodySmall) }
                item { Text("音轨", style = MaterialTheme.typography.titleSmall) }
                item { ChoiceRow("自动选择音轨", options.audioAutomatic, true) { controls.automatic(C.TRACK_TYPE_AUDIO) } }
                if (options.audio.isEmpty()) item { Text("暂未发现音轨", style = MaterialTheme.typography.bodySmall) }
                itemsIndexed(options.audio) { index, choice ->
                    ChoiceRow("${index + 1}. ${choice.name}", choice.selected, choice.supported, choice.reason) {
                        controls.chooseTrack(choice, C.TRACK_TYPE_AUDIO)
                    }
                }
                options.audioProblem?.let { audioProblem ->
                    item { Text(audioProblem, color = MaterialTheme.colorScheme.error) }
                }
                item { Text("字幕", style = MaterialTheme.typography.titleSmall) }
                item {
                    Row {
                        TextButton({ controls.automatic(C.TRACK_TYPE_TEXT) }) { Text(if (options.subtitlesAutomatic) "✓ 自动" else "自动") }
                        TextButton(controls::subtitlesOff) { Text(if (options.subtitlesOff) "✓ 关闭字幕" else "关闭字幕") }
                    }
                }
                if (options.subtitles.isEmpty()) item { Text("视频未提供可选字幕", style = MaterialTheme.typography.bodySmall) }
                itemsIndexed(options.subtitles) { index, choice ->
                    ChoiceRow("${index + 1}. ${choice.name}", choice.selected && !options.localEnabled, choice.supported, choice.reason) {
                        controls.chooseTrack(choice, C.TRACK_TYPE_TEXT)
                    }
                }
                item {
                    TextButton(onSelectSubtitle, enabled = !options.loading) {
                        Text(if (options.loading) "正在读取字幕…" else "选择 / 更换本机字幕")
                    }
                    Text("支持 SRT、VTT、ASS/SSA，最多 2 MiB；支持 UTF-8、带 BOM 的 UTF-16 和 GB18030。字幕只在本机使用。",
                        style = MaterialTheme.typography.bodySmall)
                }
                options.localSubtitle?.let { local ->
                    item {
                        ChoiceRow("${local.name} · ${local.encoding}", options.localEnabled, true,
                            onClick = controls::enableLocalSubtitle)
                    }
                }
                options.problem?.let { problem -> item { Text(problem, color = MaterialTheme.colorScheme.error) } }
                if (options.localSubtitle != null) item {
                    Text("本机字幕延迟：${String.format(java.util.Locale.ROOT, "%+.1f", options.delayMs / 1000.0)} 秒（正值晚出现）",
                        style = MaterialTheme.typography.bodySmall)
                    Row {
                        TextButton({ controls.changeDelay(-500) }) { Text("−0.5 秒") }
                        TextButton(controls::resetDelay) { Text("归零") }
                        TextButton({ controls.changeDelay(500) }) { Text("+0.5 秒") }
                    }
                }
                item {
                    Row {
                        TextButton({ controls.changeTextSize(-2f) }) { Text("字号 −") }
                        Text("${options.textSizeSp.toInt()} sp", Modifier.padding(top = 14.dp))
                        TextButton({ controls.changeTextSize(2f) }) { Text("字号 +") }
                    }
                    Text("字号仅调整导入的本机字幕；ASS 特效和排版可能与原样不同。", style = MaterialTheme.typography.bodySmall)
                }
                item { Text("杜比与 HDR", style = MaterialTheme.typography.titleSmall) }
                item { Text("当前视频：${options.sourceVideo}\n当前音轨：${options.sourceAudio}", style = MaterialTheme.typography.bodySmall) }
                item { Text("当前屏幕报告：$hdr\n平台音频解码能力：${options.audioDecoders}\nDTS/TrueHD 等缺失格式由内置 FFmpeg 解码", style = MaterialTheme.typography.bodySmall) }
                item {
                    Text("片源和设备都支持时，播放器走系统原生解码与输出。以上信息不能证明实际已输出 HDR 或 Atmos。" +
                        "实际效果取决于片源、系统、屏幕与扬声器/耳机/外接设备；普通 SDR 或立体声音源不会变成真正的 HDR 或杜比全景声。",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }, confirmButton = { TextButton(onClose) { Text("完成") } })
}

@Composable
private fun ChoiceRow(label: String, selected: Boolean, supported: Boolean, reason: String? = null,
                      onClick: () -> Unit) {
    // Still clickable when unsupported: the tap reports why instead of looking like a frozen button.
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Text("${if (selected) "✓ " else ""}$label${if (supported) "" else "（${reason ?: "本机不支持"}）"}",
            Modifier.fillMaxWidth())
    }
}

private tailrec fun Context.ownerActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.ownerActivity()
    else -> null
}

private fun screenHdrTypes(context: Context): String = runCatching {
    val display = if (Build.VERSION.SDK_INT >= 30) context.display else {
        @Suppress("DEPRECATION")
        context.ownerActivity()?.windowManager?.defaultDisplay
    }
    display?.hdrCapabilities?.supportedHdrTypes?.map { type -> when (type) {
        Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "Dolby Vision"
        Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
        Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
        Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "HDR10+"
        else -> "HDR 类型 $type"
    } }?.joinToString("、")?.ifEmpty { "未报告 HDR 支持" } ?: "无法读取屏幕能力"
}.getOrDefault("无法读取屏幕能力")
