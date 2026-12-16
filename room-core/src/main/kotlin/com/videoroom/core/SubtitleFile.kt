package com.videoroom.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

const val MAX_SUBTITLE_BYTES = 2 * 1024 * 1024
const val MAX_SUBTITLE_GROUPS = 20_000
const val MAX_SUBTITLE_DELAY_MS = 30_000L

enum class SubtitleKind(val mimeType: String) {
    SRT("application/x-subrip"), VTT("text/vtt"), SSA("text/x-ssa"),
}

data class SubtitleText(val kind: SubtitleKind, val text: String, val encoding: String)

/** Limit while reading, including providers that do not report a length. Does not close its input. */
fun readSubtitleBytes(input: InputStream): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    while (true) {
        val count = input.read(buffer, 0, minOf(buffer.size, MAX_SUBTITLE_BYTES + 1 - output.size()))
        if (count < 0) break
        require(count > 0) { "字幕文件读取中断，请选择本地副本" }
        require(output.size() + count <= MAX_SUBTITLE_BYTES) { "字幕文件不能超过 2 MiB" }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

/** A BOM takes priority; unmarked Chinese subtitles may use GB18030 instead of UTF-8. */
fun decodeSubtitle(name: String?, mimeType: String?, bytes: ByteArray): SubtitleText {
    require(bytes.isNotEmpty() && bytes.size <= MAX_SUBTITLE_BYTES) { "字幕为空或超过 2 MiB" }
    fun starts(vararg prefix: Int) = bytes.size >= prefix.size && prefix.indices.all { bytes[it].toInt() and 255 == prefix[it] }
    fun decode(charset: String, skip: Int = 0): String = Charset.forName(charset).newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes, skip, bytes.size - skip)).toString()
    val (text, encoding) = when {
        starts(0xEF, 0xBB, 0xBF) -> decode("UTF-8", 3) to "UTF-8"
        starts(0xFF, 0xFE) -> decode("UTF-16LE", 2) to "UTF-16LE"
        starts(0xFE, 0xFF) -> decode("UTF-16BE", 2) to "UTF-16BE"
        else -> runCatching { decode("UTF-8") to "UTF-8" }.getOrElse { decode("GB18030") to "GB18030" }
    }
    require(text.isNotBlank() && '\u0000' !in text) { "字幕内容无效，请选择 SRT、VTT 或 ASS/SSA 文本字幕" }
    val kind = when (name?.substringAfterLast('.', "")?.lowercase(java.util.Locale.ROOT)) {
        "srt" -> SubtitleKind.SRT
        "vtt" -> SubtitleKind.VTT
        "ass", "ssa" -> SubtitleKind.SSA
        else -> when (mimeType?.substringBefore(';')?.lowercase(java.util.Locale.ROOT)) {
            "application/x-subrip", "application/srt" -> SubtitleKind.SRT
            "text/vtt" -> SubtitleKind.VTT
            "text/x-ssa", "text/x-ass", "application/x-ass", "application/x-ssa" -> SubtitleKind.SSA
            else -> throw IllegalArgumentException("请选择 SRT、VTT 或 ASS/SSA 字幕文件")
        }
    }
    return SubtitleText(kind, text.replace("\r\n", "\n").replace('\r', '\n'), encoding)
}

/** Positive delay makes a caption appear later. Values outside the video timeline yield no cues. */
fun subtitlePositionUs(positionMs: Long, delayMs: Long): Long {
    val bounded = delayMs.coerceIn(-MAX_SUBTITLE_DELAY_MS, MAX_SUBTITLE_DELAY_MS)
    val position = positionMs.coerceIn(0, Long.MAX_VALUE / 1_000 - MAX_SUBTITLE_DELAY_MS)
    return (position - bounded) * 1_000
}

/** End-exclusive cue intervals; data remains immutable while the UI seeks in either direction. */
data class SubtitleSpan<T>(val startUs: Long, val durationUs: Long, val cues: List<T>)

class SubtitleTimeline<T>(spans: List<SubtitleSpan<T>>) {
    private val times: LongArray
    private val frames: List<List<T>>

    init {
        require(spans.isNotEmpty() && spans.size <= MAX_SUBTITLE_GROUPS) { "字幕没有有效时间轴或条目过多" }
        data class Change(val id: Int, val add: Boolean)
        val events = java.util.TreeMap<Long, MutableList<Change>>()
        spans.forEachIndexed { id, span ->
            require(span.startUs >= 0 && span.durationUs > 0 && span.startUs <= Long.MAX_VALUE - span.durationUs) {
                "字幕时间轴无效"
            }
            require(span.cues.isNotEmpty() && span.cues.size <= 64) { "字幕同时显示的内容过多" }
            events.getOrPut(span.startUs) { mutableListOf() }.add(Change(id, true))
            events.getOrPut(span.startUs + span.durationUs) { mutableListOf() }.add(Change(id, false))
        }
        val active = linkedMapOf<Int, List<T>>()
        times = LongArray(events.size)
        frames = events.entries.mapIndexed { index, (time, changes) ->
            times[index] = time
            changes.filterNot { it.add }.forEach { active.remove(it.id) }
            changes.filter { it.add }.forEach { active[it.id] = spans[it.id].cues }
            require(active.values.sumOf { it.size } <= 64) { "字幕重叠内容过多" }
            active.values.flatten()
        }
    }

    fun cuesAt(timeUs: Long): List<T> {
        val found = times.binarySearch(timeUs)
        val index = if (found >= 0) found else -found - 2
        return if (index < 0) emptyList() else frames[index]
    }
}
