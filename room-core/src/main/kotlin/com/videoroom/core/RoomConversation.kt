package com.videoroom.core

import kotlinx.serialization.Serializable

const val MAX_CHAT_LENGTH = 200
const val MAX_DANMAKU_LENGTH = 60
const val MAX_CHAT_HISTORY = 80
const val MAX_DANMAKU_HISTORY = 160
const val MAX_ROOM_MESSAGE_BYTES = 180_000
const val DANMAKU_DURATION_MS = 8_000L

@Serializable
enum class CommentKind { CHAT, DANMAKU }

@Serializable
data class RoomComment(
    val id: String,
    val sequence: Long,
    val senderId: String,
    val senderName: String,
    val text: String,
    val kind: CommentKind,
    val hostTimeMs: Long,
    val contentId: String? = null,
    val sourceGeneration: Long? = null,
    val positionMs: Long? = null,
)

data class RoomConversation(
    val chat: List<RoomComment> = emptyList(),
    val danmaku: List<RoomComment> = emptyList(),
    val contentId: String? = null,
    val sourceGeneration: Long = 0,
) {
    fun append(comment: RoomComment): RoomConversation = when (comment.kind) {
        CommentKind.CHAT -> copy(chat = (chat.filterNot { it.id == comment.id } + comment).takeLast(MAX_CHAT_HISTORY))
        CommentKind.DANMAKU -> if (comment.contentId == contentId && comment.sourceGeneration == sourceGeneration)
            copy(danmaku = (danmaku.filterNot { it.id == comment.id } + comment).takeLast(MAX_DANMAKU_HISTORY)) else this
    }
}

fun validateCommentText(raw: String, kind: CommentKind): String? {
    val text = raw.trim()
    val limit = if (kind == CommentKind.CHAT) MAX_CHAT_LENGTH else MAX_DANMAKU_LENGTH
    if (text.isEmpty()) return "请输入消息"
    if (text.length > limit) return "${if (kind == CommentKind.CHAT) "聊天" else "弹幕"}最多 $limit 个字符"
    if (text.any(Char::isISOControl)) return "消息不能包含换行或控制字符"
    // Do not put invalid UTF-16 into JSON or text rendering (e.g. a truncated emoji).
    var i = 0
    while (i < text.length) {
        val char = text[i++]
        if (char.isHighSurrogate()) {
            if (i == text.length || !text[i++].isLowSurrogate()) return "消息包含无效字符"
        } else if (char.isLowSurrogate()) return "消息包含无效字符"
    }
    return null
}

/** Keeps the visible set frozen while paused/buffering, and rebuilds it on a seek or source change. */
class DanmakuTimeline {
    private var contentId: String? = null
    private var generation = -1L
    private var seekSerial = -1L
    private var pool: List<RoomComment> = emptyList()

    fun visible(messages: List<RoomComment>, contentId: String?, generation: Long, positionMs: Long,
                playing: Boolean, seekSerial: Long): List<RoomComment> {
        if (this.contentId != contentId || this.generation != generation || this.seekSerial != seekSerial || playing) {
            this.contentId = contentId
            this.generation = generation
            this.seekSerial = seekSerial
            pool = messages.takeLast(MAX_DANMAKU_HISTORY).filter {
                it.kind == CommentKind.DANMAKU && it.contentId == contentId && it.sourceGeneration == generation &&
                    it.positionMs != null && it.positionMs >= 0
            }
        }
        val lower = (positionMs - DANMAKU_DURATION_MS).coerceAtLeast(0)
        return pool.filter { it.positionMs!! in lower..positionMs }.sortedWith(
            compareBy<RoomComment> { it.positionMs }.thenBy { it.sequence },
        )
    }
}

/** A full-width swipe seeks up to two minutes, scaled down for shorter videos. */
fun gestureSeekTarget(startMs: Long, deltaX: Float, widthPx: Float, durationMs: Long): Long {
    if (!deltaX.isFinite() || !widthPx.isFinite() || widthPx <= 0 || durationMs <= 0) return startMs.coerceAtLeast(0)
    val span = minOf(durationMs, 120_000L)
    val delta = (deltaX.toDouble() / widthPx * span).coerceIn(-span.toDouble(), span.toDouble()).toLong()
    return (startMs.coerceIn(0, durationMs) + delta).coerceIn(0, durationMs)
}

/** Up increases brightness/volume. Values are fractions, independent of display density. */
fun gestureLevel(start: Float, deltaY: Float, heightPx: Float): Float {
    if (!start.isFinite()) return 0.5f
    if (!deltaY.isFinite() || !heightPx.isFinite() || heightPx <= 0) return start.coerceIn(0f, 1f)
    return (start - deltaY / heightPx).coerceIn(0f, 1f)
}
