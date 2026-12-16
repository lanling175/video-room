package com.videoroom.core

internal sealed interface RangeResult {
    data object Full : RangeResult
    data object Unsatisfiable : RangeResult
    data class Part(val start: Long, val end: Long) : RangeResult {
        val length: Long get() = end - start + 1
    }
}

private val singleRange = Regex("bytes=([0-9]*)-([0-9]*)", RegexOption.IGNORE_CASE)

/** The MVP serves one byte range. Malformed, unknown units and multi-ranges are ignored. */
internal fun parseRange(header: String?, size: Long): RangeResult {
    require(size > 0)
    val groups = header?.trim()?.let(singleRange::matchEntire)?.groupValues ?: return RangeResult.Full
    val first = groups[1]
    val last = groups[2]
    fun saturated(text: String): Long {
        val digits = text.trimStart('0')
        return if (digits.isEmpty()) 0 else digits.toLongOrNull() ?: Long.MAX_VALUE
    }
    if (first.isEmpty()) {
        if (last.isEmpty()) return RangeResult.Full
        val suffix = saturated(last).coerceAtMost(size)
        return if (suffix == 0L) RangeResult.Unsatisfiable else RangeResult.Part(size - suffix, size - 1)
    }
    val start = saturated(first)
    val end = if (last.isEmpty()) size - 1 else saturated(last)
    if (last.isNotEmpty() && end < start) return RangeResult.Full
    if (start >= size) return RangeResult.Unsatisfiable
    return RangeResult.Part(start, end.coerceAtMost(size - 1))
}
