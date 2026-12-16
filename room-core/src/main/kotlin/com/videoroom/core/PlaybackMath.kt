package com.videoroom.core

import kotlin.math.abs

class HostClock {
    private data class Sample(val at: Long, val offset: Long, val rtt: Long)
    private val samples = ArrayDeque<Sample>()

    fun record(localSent: Long, hostReceived: Long, hostSent: Long, localReceived: Long) {
        if (localSent < 0 || hostReceived < 0 || hostSent < hostReceived || localReceived < localSent) return
        val elapsed = localReceived - localSent
        if (elapsed > 5_000 || hostSent - hostReceived > elapsed) return
        val delay = elapsed - (hostSent - hostReceived)
        val offset = ((hostReceived - localSent) / 2) + ((hostSent - localReceived) / 2)
        samples.addLast(Sample(localReceived, offset, delay))
        while (samples.size > 8) samples.removeFirst()
    }

    fun estimate(localNow: Long): Long? = samples.asSequence().filter { localNow - it.at in 0..20_000 }
        .minByOrNull { it.rtt }?.let { localNow + it.offset }
}

fun PlaybackAnchor.targetPosition(hostNow: Long?): Long {
    val advance = if (playing && hostNow != null) (hostNow - hostTimeMs).coerceAtLeast(0) * speed else 0.0
    return (positionMs + advance).toLong().coerceAtLeast(0)
}

sealed interface Correction {
    data class Seek(val positionMs: Long) : Correction
    data class Speed(val value: Float) : Correction
}

fun correction(anchor: PlaybackAnchor, currentMs: Long, targetMs: Long, force: Boolean): Correction {
    val drift = targetMs - currentMs
    return when {
        force || abs(drift) > 750 || (!anchor.playing && abs(drift) > 80) -> Correction.Seek(targetMs)
        anchor.playing && abs(drift) > 180 -> Correction.Speed((anchor.speed * if (drift > 0) 1.06 else 0.94).toFloat())
        else -> Correction.Speed(anchor.speed.toFloat())
    }
}
