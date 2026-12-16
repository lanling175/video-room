package com.videoroom.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.OutputStream

const val PROTOCOL_VERSION = 4
const val MAX_VIEWERS = 4
const val WS_PATH = "/api/v1/ws"
const val MAX_ROOM_NAME = 48
private val mediaPathPattern = Regex("/s/[0-9a-f]{32}")
fun isMediaPath(path: String): Boolean = mediaPathPattern.matches(path)

@Serializable
data class MediaDescriptor(
    val contentId: String,
    val title: String,
    val sizeBytes: Long,
    val mimeType: String = "video/mp4",
)

const val HLS_MIME_TYPE = "application/x-mpegURL"

sealed interface RoomMedia {
    val descriptor: MediaDescriptor
}

interface HostedMedia : RoomMedia {
    fun readSlice(offset: Long, length: Long, out: OutputStream)
}

class DirectMedia(rawUrl: String, title: String, contentId: String, mimeHint: String? = null) : RoomMedia {
    val url = DlnaUpnp.validateDirectUrl(rawUrl)
    override val descriptor = MediaDescriptor(contentId, title, 0, directMimeType(url, mimeHint))

    companion object {
        private fun directMimeType(url: String, hint: String?): String {
            val hls = java.net.URI(url).path?.endsWith(".m3u8", ignoreCase = true) == true ||
                hint.equals(HLS_MIME_TYPE, ignoreCase = true) || hint.equals("application/vnd.apple.mpegurl", ignoreCase = true)
            return if (hls) HLS_MIME_TYPE else "video/mp4"
        }
    }
}

@Serializable
data class PlaybackAnchor(
    val positionMs: Long = 0,
    val playing: Boolean = false,
    val speed: Double = 1.0,
    val hostTimeMs: Long = 0,
    val seekSerial: Long = 0,
)

@Serializable
enum class MessageType { JOIN, PING, ROOM_SNAPSHOT, SOURCE_CHANGED, PLAYBACK_STATE, PONG, ERROR, ROOM_CLOSED, MEMBER_COUNT, COMMENT_SEND, COMMENT_POSTED, COMMENT_REJECTED }

@Serializable
data class WireMessage(
    val type: MessageType,
    val protocolVersion: Int = 0,
    val roomId: String? = null,
    val roomName: String? = null,
    val sourceGeneration: Long? = null,
    val stateVersion: Long? = null,
    val source: MediaDescriptor? = null,
    val mediaPath: String? = null,
    /** Direct, receiver-supplied HTTP(S) source. Only sent on the joined room socket. */
    val mediaUrl: String? = null,
    val playback: PlaybackAnchor? = null,
    val viewerCount: Int? = null,
    val clientTimeMs: Long? = null,
    val hostReceivedMs: Long? = null,
    val hostSentMs: Long? = null,
    val error: String? = null,
    val commentKind: CommentKind? = null,
    val text: String? = null,
    val contentId: String? = null,
    val positionMs: Long? = null,
    val comment: RoomComment? = null,
    val commentRequestId: String? = null,
    val chatHistory: List<RoomComment> = emptyList(),
    val danmakuHistory: List<RoomComment> = emptyList(),
)

object RoomWire {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true; explicitNulls = false }
    fun encode(message: WireMessage): String = json.encodeToString(message.copy(protocolVersion = PROTOCOL_VERSION))
    fun decode(text: String): WireMessage = json.decodeFromString(text)
}
