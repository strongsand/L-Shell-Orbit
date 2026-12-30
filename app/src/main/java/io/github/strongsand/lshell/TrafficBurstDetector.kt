package io.github.strongsand.lshell

import kotlin.math.max

internal data class TrafficBurst(
    val start: Long,
    val end: Long,
    val peakMbps: Double,
    val estimatedBytes: Double,
    val ongoing: Boolean
)

/** High downstream activity inferred from observed, bounded traffic segments. */
internal object TrafficBurstDetector {
    private const val startFloorMbps = 100.0
    private const val releaseFloorMbps = 80.0
    private const val quietBaselineMs = 30_000.0
    private const val confirmMs = 8_000L
    private const val releaseMs = 4_000L
    const val displayLimit = 100

    private class Candidate(val start: Long, val trigger: Double) {
        var lastBusy = start
        var peak = 0.0
        var bytes = 0.0
        var busyBytes = 0.0
        var busyObservations = 0
        var confirmed = false
    }

    fun detect(segments: List<TrafficSegment>, end: Long, recording: Boolean): List<TrafficBurst> {
        val bursts = ArrayDeque<TrafficBurst>()
        var baseline = 0.0
        var observedEnd: Long? = null
        var candidate: Candidate? = null

        fun emit(ongoing: Boolean = false) {
            val episode = candidate
            if (episode != null && episode.confirmed) {
                if (bursts.size == displayLimit) bursts.removeFirst()
                bursts.addLast(TrafficBurst(episode.start, episode.lastBusy, episode.peak, episode.busyBytes, ongoing))
            }
            candidate = null
        }

        for (segment in segments) {
            val duration = segment.end - segment.start
            if (duration <= 0 || !segment.value.isFinite() || segment.value < 0) continue
            if (observedEnd?.let { it != segment.start } == true) {
                emit()
                baseline = 0.0
            }
            observedEnd = segment.end
            val trigger = candidate?.trigger ?: max(startFloorMbps, baseline * 2 + 25)
            val confirmed = candidate?.confirmed == true
            val threshold = if (confirmed) max(releaseFloorMbps, trigger * .75) else trigger
            if (!confirmed && segment.value < threshold) {
                candidate = null
                baseline += (segment.value - baseline) * (duration / quietBaselineMs).coerceAtMost(1.0)
                continue
            }
            val episode = candidate ?: Candidate(segment.start, trigger).also { candidate = it }
            episode.bytes += segment.value * duration * 125.0
            if (segment.value >= threshold) {
                episode.lastBusy = segment.end
                episode.peak = max(episode.peak, segment.value)
                episode.busyBytes = episode.bytes
                episode.busyObservations++
                if (episode.lastBusy - episode.start >= confirmMs && episode.busyObservations >= 3) {
                    episode.confirmed = true
                }
            } else if (segment.end - episode.lastBusy >= releaseMs) {
                emit()
            }
        }
        emit(recording && observedEnd?.let { end - it in 0L until releaseMs } == true)
        return bursts.toList()
    }
}
