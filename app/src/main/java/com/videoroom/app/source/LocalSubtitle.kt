package com.videoroom.app.source

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.media3.common.Format
import androidx.media3.common.text.Cue
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import com.videoroom.core.MAX_SUBTITLE_GROUPS
import com.videoroom.core.SubtitleSpan
import com.videoroom.core.SubtitleTimeline
import com.videoroom.core.decodeSubtitle
import com.videoroom.core.readSubtitleBytes

/** In-memory captions never enter the room protocol or replace/reprepare the playing MediaItem. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal data class LocalSubtitle(val name: String, val encoding: String, val timeline: SubtitleTimeline<Cue>) {
    companion object {
        fun open(context: Context, uri: Uri): LocalSubtitle {
            require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "请从系统文件选择器选择字幕" }
            val resolver = context.contentResolver
            val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
            val mime = runCatching { resolver.getType(uri) }.getOrNull()
            val bytes = resolver.openInputStream(uri)?.use(::readSubtitleBytes) ?: error("无法读取字幕，请选择本地副本")
            val decoded = decodeSubtitle(name, mime, bytes)
            val format = Format.Builder().setSampleMimeType(decoded.kind.mimeType).build()
            val parser = DefaultSubtitleParserFactory().create(format)
            val normalized = decoded.text.toByteArray(Charsets.UTF_8)
            val spans = mutableListOf<SubtitleSpan<Cue>>()
            parser.parse(normalized, SubtitleParser.OutputOptions.allCues()) { cues ->
                if (cues.cues.isNotEmpty()) {
                    require(spans.size < MAX_SUBTITLE_GROUPS) { "字幕条目不能超过 20000 条" }
                    spans += SubtitleSpan(cues.startTimeUs, cues.durationUs, cues.cues.toList())
                }
            }
            val title = name?.filterNot(Char::isISOControl)?.trim()?.take(160)?.takeIf(String::isNotBlank) ?: "本机字幕"
            return LocalSubtitle(title, decoded.encoding, SubtitleTimeline(spans))
        }
    }
}
