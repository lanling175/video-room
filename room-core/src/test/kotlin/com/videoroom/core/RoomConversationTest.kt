package com.videoroom.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomConversationTest {
    private fun comment(number: Long, position: Long = 1_000, content: String = "film", generation: Long = 1,
                        kind: CommentKind = CommentKind.DANMAKU, text: String = "一起看") =
        RoomComment("comment-$number", number, "host", "房主", text, kind, 12_000,
            content.takeIf { kind == CommentKind.DANMAKU }, generation.takeIf { kind == CommentKind.DANMAKU },
            position.takeIf { kind == CommentKind.DANMAKU })

    @Test fun validationRejectsOversizeControlsAndBrokenEmoji() {
        assertNull(validateCommentText("  好看 🎬  ", CommentKind.CHAT))
        assertNull(validateCommentText("好".repeat(MAX_CHAT_LENGTH), CommentKind.CHAT))
        assertNotNull(validateCommentText("好".repeat(MAX_CHAT_LENGTH + 1), CommentKind.CHAT))
        assertNotNull(validateCommentText("好".repeat(MAX_DANMAKU_LENGTH + 1), CommentKind.DANMAKU))
        assertNotNull(validateCommentText(" \t ", CommentKind.CHAT))
        assertNotNull(validateCommentText("你好\n大家", CommentKind.CHAT))
        assertNotNull(validateCommentText("\uD83D", CommentKind.CHAT))
        assertNotNull(validateCommentText("\uDC00", CommentKind.CHAT))
        assertNull(validateCommentText("\uD83D\uDE00", CommentKind.DANMAKU))
    }

    @Test fun historiesDeduplicateBoundMemoryAndRejectAnotherGeneration() {
        var state = RoomConversation(contentId = "film", sourceGeneration = 1)
        for (number in 1L..250L) {
            state = state.append(comment(number, kind = CommentKind.CHAT))
            state = state.append(comment(number + 1_000))
        }
        assertEquals(MAX_CHAT_HISTORY, state.chat.size)
        assertEquals(MAX_DANMAKU_HISTORY, state.danmaku.size)
        assertEquals("comment-171", state.chat.first().id)
        val duplicated = state.append(state.danmaku.last())
        assertEquals(state.danmaku, duplicated.danmaku)
        assertEquals(state, state.append(comment(50_000, generation = 2)))
        assertEquals(state, state.append(comment(50_000, content = "another")))
        val switched = state.copy(contentId = "next", sourceGeneration = 2, danmaku = emptyList())
        assertEquals(state.chat, switched.chat)
        assertTrue(switched.danmaku.isEmpty())
    }

    @Test fun timelineUsesActualVideoPositionAndFreezesNewArrivalsDuringPauseOrBuffering() {
        val timeline = DanmakuTimeline()
        val first = comment(1)
        val atThreeSeconds = comment(2, position = 3_000)
        assertEquals(listOf(first), timeline.visible(listOf(first, atThreeSeconds), "film", 1, 1_100, true, 0))
        assertEquals(listOf(first), timeline.visible(listOf(first, atThreeSeconds), "film", 1, 1_100, false, 0))
        val pausedArrival = comment(3, position = 1_100)
        assertEquals(listOf(first), timeline.visible(listOf(first, atThreeSeconds, pausedArrival), "film", 1, 1_100, false, 0))
        assertEquals(listOf(first, pausedArrival), timeline.visible(listOf(first, atThreeSeconds, pausedArrival), "film", 1, 1_150, true, 0))
        assertEquals(listOf(first, pausedArrival, atThreeSeconds),
            timeline.visible(listOf(first, atThreeSeconds, pausedArrival), "film", 1, 3_100, true, 0))
        assertTrue(timeline.visible(listOf(first, atThreeSeconds), "film", 1, 20_000, true, 0).isEmpty())
    }

    @Test fun seekingWhilePausedRebuildsWindowAndSourceChangesNeverRenderOldComments() {
        val timeline = DanmakuTimeline()
        val comments = listOf(comment(1), comment(2, position = 50_000))
        assertEquals(listOf(comments[0]), timeline.visible(comments, "film", 1, 1_100, false, 0))
        assertEquals(listOf(comments[1]), timeline.visible(comments, "film", 1, 50_100, false, 1))
        assertEquals(listOf(comments[0]), timeline.visible(comments, "film", 1, 1_100, false, 2))
        assertEquals(listOf(comments[0]), timeline.visible(comments, "film", 1, 1_100, true, 2))
        assertTrue(timeline.visible(comments, "other", 2, 1_100, false, 0).isEmpty())
        assertTrue(timeline.visible(comments, "film", 2, 1_100, false, 0).isEmpty())
    }

    @Test fun boundedWorstCaseSnapshotFitsTheReceiveBudgetAndSurvivesWireRoundTrip() {
        val chat = (1L..MAX_CHAT_HISTORY.toLong()).map {
            comment(it, kind = CommentKind.CHAT, text = "中".repeat(MAX_CHAT_LENGTH)).copy(
                id = "f".repeat(32), senderId = "viewer-${"f".repeat(32)}", senderName = "观众1000000", sequence = Long.MAX_VALUE, hostTimeMs = Long.MAX_VALUE)
        }
        val danmaku = (1L..MAX_DANMAKU_HISTORY.toLong()).map {
            comment(it, position = Long.MAX_VALUE, text = "中".repeat(MAX_DANMAKU_LENGTH)).copy(
                id = "f".repeat(32), senderId = "viewer-${"f".repeat(32)}", senderName = "观众1000000", contentId = "f".repeat(36),
                sequence = Long.MAX_VALUE, sourceGeneration = Long.MAX_VALUE, hostTimeMs = Long.MAX_VALUE)
        }
        val message = WireMessage(MessageType.ROOM_SNAPSHOT, roomId = "f".repeat(32), sourceGeneration = Long.MAX_VALUE,
            source = MediaDescriptor("f".repeat(36), "中".repeat(96), Long.MAX_VALUE), mediaUrl = "http://192.168.1.5/" + "x".repeat(4_000),
            chatHistory = chat, danmakuHistory = danmaku)
        val encoded = RoomWire.encode(message)
        assertTrue("snapshot bytes=${encoded.toByteArray(Charsets.UTF_8).size}", encoded.toByteArray(Charsets.UTF_8).size < MAX_ROOM_MESSAGE_BYTES - 16_384)
        val decoded = RoomWire.decode(encoded)
        assertEquals(chat, decoded.chatHistory)
        assertEquals(danmaku, decoded.danmakuHistory)
        assertEquals(PROTOCOL_VERSION, decoded.protocolVersion)
    }

    @Test fun gestureMathClampsVideoBoundariesAndLocalLevels() {
        assertEquals(90_000L, gestureSeekTarget(60_000, 250f, 1_000f, 600_000))
        assertEquals(30_000L, gestureSeekTarget(60_000, -250f, 1_000f, 600_000))
        assertEquals(0L, gestureSeekTarget(10_000, -1_000f, 1_000f, 600_000))
        assertEquals(600_000L, gestureSeekTarget(590_000, 1_000f, 1_000f, 600_000))
        assertEquals(20_000L, gestureSeekTarget(10_000, 250f, 1_000f, 40_000))
        assertEquals(10_000L, gestureSeekTarget(10_000, 250f, 0f, 40_000))
        assertEquals(0.75f, gestureLevel(0.5f, -250f, 1_000f), 0.001f)
        assertEquals(0.25f, gestureLevel(0.5f, 250f, 1_000f), 0.001f)
        assertEquals(1f, gestureLevel(0.5f, -2_000f, 1_000f), 0.001f)
        assertEquals(0f, gestureLevel(0.5f, 2_000f, 1_000f), 0.001f)
        assertFalse(gestureSeekTarget(0, Float.NaN, 1_000f, 600_000) < 0)
    }
}
