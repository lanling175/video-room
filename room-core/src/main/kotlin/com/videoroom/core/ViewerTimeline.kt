package com.videoroom.core

/** State for a single subscribed socket. A reconnect starts with a new timeline. */
data class ViewerPlayback(
    val source: MediaDescriptor,
    val mediaPath: String?,
    val mediaUrl: String?,
    val generation: Long,
    val version: Long,
    val anchor: PlaybackAnchor,
    val hostSentMs: Long,
    val receivedMs: Long,
) {
    fun targetPosition(clock: HostClock, localNow: Long): Long = anchor.targetPosition(
        clock.estimate(localNow) ?: hostSentMs + (localNow - receivedMs).coerceAtLeast(0),
    )
}

class ViewerTimeline(private val roomId: String) {
    var current: ViewerPlayback? = null
        private set

    fun accept(message: WireMessage, receivedMs: Long): ViewerPlayback? {
        if (message.protocolVersion != PROTOCOL_VERSION || message.roomId != roomId) return null
        val generation = message.sourceGeneration?.takeIf { it > 0 } ?: return null
        val version = message.stateVersion?.takeIf { it > 0 } ?: return null
        val anchor = message.playback?.takeIf {
            it.positionMs >= 0 && it.hostTimeMs >= 0 && it.seekSerial >= 0 && it.speed in 0.25..2.0
        } ?: return null
        val previous = current
        if (previous != null && version <= previous.version) return null
        val hostSent = maxOf(message.hostSentMs ?: anchor.hostTimeMs, anchor.hostTimeMs)
        val next = when (message.type) {
            MessageType.ROOM_SNAPSHOT, MessageType.SOURCE_CHANGED -> {
                if (message.type == MessageType.ROOM_SNAPSHOT && previous != null) return null
                if (message.type == MessageType.SOURCE_CHANGED && (previous == null || generation <= previous.generation)) return null
                val source = message.source?.takeIf { it.contentId.isNotBlank() } ?: return null
                val path = message.mediaPath
                val url = message.mediaUrl
                if (path != null) {
                    if (url != null || !isMediaPath(path) || source.sizeBytes <= 0 || !isLocalVideoMimeType(source.mimeType)) return null
                } else {
                    if (url == null || source.sizeBytes != 0L || source.mimeType !in setOf("video/mp4", HLS_MIME_TYPE) ||
                        runCatching { DlnaUpnp.validateDirectUrl(url) }.getOrNull() != url) return null
                }
                ViewerPlayback(source, path, url, generation, version, anchor, hostSent, receivedMs)
            }
            MessageType.PLAYBACK_STATE -> {
                if (previous == null || generation != previous.generation || anchor.seekSerial < previous.anchor.seekSerial) return null
                previous.copy(version = version, anchor = anchor, hostSentMs = hostSent, receivedMs = receivedMs)
            }
            else -> return null
        }
        current = next
        return next
    }
}
