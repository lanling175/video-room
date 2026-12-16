package com.videoroom.core

/** A picker group. Entries are complete grapheme clusters so insertion can never split UTF-16 pairs. */
data class EmojiGroup(val name: String, val emoji: List<String>)

/**
 * A small curated palette. Kept in room-core so the insert rules stay unit-testable without a device,
 * and so chat and danmaku share exactly the same set.
 */
object EmojiCatalog {
    val groups: List<EmojiGroup> = listOf(
        EmojiGroup("常用", listOf("😀", "😄", "😁", "😆", "😂", "🤣", "😊", "😍", "😘", "🥰", "😎", "🤩",
            "🤔", "😅", "😴", "🙃", "😇", "🥳")),
        EmojiGroup("反应", listOf("👍", "👎", "👏", "🙌", "🤝", "💪", "🙏", "👌", "✌️", "🤞", "👀", "🤯",
            "😱", "😭", "😤", "😡", "🤢", "🤡")),
        EmojiGroup("心情", listOf("❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "💔", "💯", "🔥", "✨", "🎉",
            "🎬", "🍿", "🎵", "🎧", "📺", "💡")),
        EmojiGroup("提示", listOf("😲", "😳", "🙈", "🙉", "🙊", "😬", "🫠", "🥲", "😵", "🤐", "🤫", "🤨",
            "🧐", "😏", "😒", "😑", "😶", "🫡")),
    )

    /** Flattened palette, in picker order. */
    val all: List<String> = groups.flatMap { it.emoji }
}

data class EmojiInsertion(val text: String, val cursor: Int, val inserted: Boolean)

/**
 * Inserts [emoji] into [text] at the current selection, replacing a non-empty selection.
 *
 * - Both selection edges are widened so a surrogate pair is never split; a half pair would be rejected by
 *   [validateCommentText] and would also be invalid JSON on the wire.
 * - Returns `inserted = false` with the untouched text when the result would exceed [limit], so the caller can
 *   show a message instead of silently dropping the tap.
 */
fun insertEmoji(text: String, emoji: String, selectionStart: Int, selectionEnd: Int, limit: Int): EmojiInsertion {
    val caret = selectionStart.coerceIn(0, text.length)
    if (emoji.isEmpty()) return EmojiInsertion(text, caret, false)

    var start = caret
    var end = selectionEnd.coerceIn(caret, text.length)
    if (start in 1 until text.length && text[start - 1].isHighSurrogate() && text[start].isLowSurrogate()) start -= 1
    if (end in 1 until text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end -= 1
    if (end < start) end = start

    val merged = text.substring(0, start) + emoji + text.substring(end)
    if (merged.length > limit) return EmojiInsertion(text, caret, false)
    return EmojiInsertion(merged, start + emoji.length, true)
}
