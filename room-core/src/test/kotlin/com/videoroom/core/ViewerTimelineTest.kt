package com.videoroom.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ViewerTimelineTest {
    private val path = "/s/${"c".repeat(32)}"
    private val timeline = ViewerTimeline("room")

    private fun update(type: MessageType, generation: Long, version: Long, position: Long = 0) = WireMessage(
        type, PROTOCOL_VERSION, roomId = "room", sourceGeneration = generation, stateVersion = version,
        source = if (type != MessageType.PLAYBACK_STATE) MediaDescriptor("media-$generation", "视频", 1024) else null,
        mediaPath = if (type != MessageType.PLAYBACK_STATE) path else null,
        playback = PlaybackAnchor(positionMs = position, playing = true, hostTimeMs = 30_000), hostSentMs = 30_020,
    )

    @Test fun snapshotBeforeUpdatesAndOldGenerationsNeverReplaceCurrent() {
        assertNull(timeline.accept(update(MessageType.PLAYBACK_STATE, 1, 2), 100))
        val first = requireNotNull(timeline.accept(update(MessageType.ROOM_SNAPSHOT, 1, 2), 100))
        val play = requireNotNull(timeline.accept(update(MessageType.PLAYBACK_STATE, 1, 3, 700), 120))
        assertEquals(first.source, play.source)
        assertEquals(path, play.mediaPath)
        assertEquals(800L, play.targetPosition(HostClock(), 200))
        assertNull(timeline.accept(update(MessageType.PLAYBACK_STATE, 1, 3), 130))
        val latest = requireNotNull(timeline.accept(update(MessageType.SOURCE_CHANGED, 3, 5), 180))
        assertNull(timeline.accept(update(MessageType.SOURCE_CHANGED, 2, 6), 200))
        assertNull(timeline.accept(update(MessageType.PLAYBACK_STATE, 1, 7), 200))
        assertEquals(latest, timeline.current)
    }

    @Test fun reconnectAcceptsLatestGenerationAsInitialSnapshot() {
        assertEquals("media-4", timeline.accept(update(MessageType.ROOM_SNAPSHOT, 4, 9), 100)?.source?.contentId)
        assertNull(timeline.accept(update(MessageType.ROOM_SNAPSHOT, 5, 10), 110))
    }

    @Test fun quarterSpeedMatchesMedia3ControlsAndRejectsInvalidValues() {
        val snapshot = update(MessageType.ROOM_SNAPSHOT, 1, 2)
        val quarter = snapshot.copy(playback = snapshot.playback!!.copy(speed = 0.25))
        val state = requireNotNull(timeline.accept(quarter, 100))
        assertEquals(30L, state.targetPosition(HostClock(), 200))
        val next = update(MessageType.PLAYBACK_STATE, 1, 3)
        assertNull(timeline.accept(next.copy(playback = next.playback!!.copy(speed = 0.125)), 200))
        assertNull(timeline.accept(next.copy(playback = next.playback!!.copy(speed = Double.NaN)), 200))
        assertEquals(state, timeline.current)
    }

    @Test fun clockAndCorrectionUseHostOffsetAndDoNotAdvancePausedVideo() {
        val clock = HostClock()
        clock.record(1_000, 6_010, 6_015, 1_025)
        clock.record(1_100, 6_190, 6_190, 1_200)
        assertEquals(6_220L, clock.estimate(1_220))
        val anchor = PlaybackAnchor(positionMs = 500, playing = true, hostTimeMs = 6_000)
        assertEquals(720L, anchor.targetPosition(clock.estimate(1_220)))
        assertEquals(500L, anchor.copy(playing = false).targetPosition(clock.estimate(1_220)))
        assertEquals(Correction.Speed(1.06f), correction(anchor, 500, 720, false))
        assertEquals(Correction.Seek(720), correction(anchor, 700, 720, true))
        assertEquals(Correction.Seek(1_200), correction(anchor, 400, 1_200, false))
    }
}
