package com.videoroom.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiTextTest {
    @Test fun insertsAtCaretAndMovesCaretPastTheEmoji() {
        val result = insertEmoji("好看", "🎬", 2, 2, MAX_CHAT_LENGTH)
        assertTrue(result.inserted)
        assertEquals("好看🎬", result.text)
        assertEquals(4, result.cursor)
    }

    @Test fun insertsInTheMiddleWithoutTouchingSurroundingText() {
        val result = insertEmoji("ab", "🔥", 1, 1, MAX_CHAT_LENGTH)
        assertTrue(result.inserted)
        assertEquals("a🔥b", result.text)
        assertEquals(3, result.cursor)
    }

    @Test fun replacesTheCurrentSelection() {
        val result = insertEmoji("好看极了", "🍿", 2, 4, MAX_CHAT_LENGTH)
        assertTrue(result.inserted)
        assertEquals("好看🍿", result.text)
        assertEquals(4, result.cursor)
    }

    @Test fun neverSplitsASurrogatePairAtEitherEdge() {
        // Caret between the two halves of 😀 must widen to a full cluster boundary.
        val text = "a😀b"
        val insidePair = 2
        val result = insertEmoji(text, "👍", insidePair, insidePair, MAX_CHAT_LENGTH)
        assertTrue(result.inserted)
        // Either "a👍😀b" or "a😀👍b" is acceptable; what matters is that no lone surrogate remains.
        assertNull(validateCommentText(result.text, CommentKind.CHAT))
        assertEquals("a\uD83D\uDE00b".length + 2, result.text.length)

        val selectionCut = insertEmoji(text, "👍", 1, 2, MAX_CHAT_LENGTH)
        assertNull(validateCommentText(selectionCut.text, CommentKind.CHAT))
    }

    @Test fun respectsTheDanmakuLimitAndLeavesTextUntouchedWhenFull() {
        val almostFull = "中".repeat(MAX_DANMAKU_LENGTH - 1)
        val fits = insertEmoji(almostFull, "✨", almostFull.length, almostFull.length, MAX_DANMAKU_LENGTH)
        assertTrue(fits.inserted)
        assertEquals(MAX_DANMAKU_LENGTH, fits.text.length)
        assertNull(validateCommentText(fits.text, CommentKind.DANMAKU))

        val full = "中".repeat(MAX_DANMAKU_LENGTH)
        val rejected = insertEmoji(full, "✨", full.length, full.length, MAX_DANMAKU_LENGTH)
        assertFalse(rejected.inserted)
        assertEquals(full, rejected.text)
        assertEquals(full.length, rejected.cursor)
    }

    @Test fun toleratesOutOfRangeAndInvertedSelections() {
        val clamped = insertEmoji("ab", "😀", 99, 99, MAX_CHAT_LENGTH)
        assertEquals("ab😀", clamped.text)
        val inverted = insertEmoji("ab", "😀", 2, 0, MAX_CHAT_LENGTH)
        assertTrue(inverted.inserted)
        assertEquals("ab😀", inverted.text)
        assertFalse(insertEmoji("ab", "", 1, 1, MAX_CHAT_LENGTH).inserted)
    }

    @Test fun catalogEntriesAreCompleteClustersAndInsertable() {
        assertTrue(EmojiCatalog.all.isNotEmpty())
        EmojiCatalog.all.forEach { emoji ->
            // A bare surrogate or stray variation selector would break wire encoding.
            assertNull("$emoji 应当是可插入的完整表情", validateCommentText(emoji, CommentKind.DANMAKU))
            val inserted = insertEmoji("", emoji, 0, 0, MAX_DANMAKU_LENGTH)
            assertTrue(inserted.inserted)
            assertEquals(emoji, inserted.text)
        }
        assertEquals(EmojiCatalog.all.size, EmojiCatalog.groups.sumOf { it.emoji.size })
        assertTrue(EmojiCatalog.all.distinct().size == EmojiCatalog.all.size)
    }
}
