package io.github.strongsand.lshell

import io.github.strongsand.lshell.core.network.grpc.RouterClientInfo
import kotlin.math.abs

internal data class TrafficRouterReading(
    val wallTime: Long,
    val monotonicTime: Long,
    val clients: List<RouterClientInfo>
)

internal data class TrafficClientDelta(val key: String, val label: String, val bytes: Double)
internal data class TrafficCounterWindow(val start: Long, val end: Long, val devices: List<TrafficClientDelta>)
internal data class TrafficDeviceEvidence(val sessionId: String, val windows: List<TrafficCounterWindow> = emptyList())

internal object TrafficBurstAttribution {
    private const val minimumBytes = 5_000_000.0
    private val macPattern = Regex("([0-9a-f]{2}:){5}[0-9a-f]{2}", RegexOption.IGNORE_CASE)
    private val ipLike = Regex("[0-9A-Fa-f:.]+")

    /** Use only comparable client sets from the same endpoint. Resets break evidence. */
    fun compare(before: TrafficRouterReading, after: TrafficRouterReading): TrafficCounterWindow? {
        val elapsed = after.monotonicTime - before.monotonicTime
        val wallElapsed = after.wallTime - before.wallTime
        if (elapsed !in 1_000L..8_000L || wallElapsed <= 0L || abs(wallElapsed - elapsed) > 750L) return null

        val earlier = before.clients.filter { it.active && it.reportedRole != 2 }
        val latest = after.clients.filter { it.active && it.reportedRole != 2 }
        val oldByMac = earlier.associateBy { it.mac.lowercase() }
        val newByMac = latest.associateBy { it.mac.lowercase() }
        if (oldByMac.isEmpty() || oldByMac.size != earlier.size || newByMac.size != latest.size ||
            oldByMac.keys != newByMac.keys || oldByMac.keys.any { !macPattern.matches(it) }) return null
        val devices = buildList {
            for ((key, current) in newByMac) {
                val previous = oldByMac.getValue(key)
                if (!previous.receivedBytesAvailable || !previous.sentBytesAvailable ||
                    !current.receivedBytesAvailable || !current.sentBytesAvailable ||
                    current.connectedSeconds < previous.connectedSeconds ||
                    current.receivedBytes < previous.receivedBytes || current.sentBytes < previous.sentBytes) return null

                // LAN counters can be router-relative. Use movement in either direction,
                // then require the WAN interval to be dominated by download.
                val total = (current.receivedBytes - previous.receivedBytes).toDouble() +
                    (current.sentBytes - previous.sentBytes).toDouble()
                val label = current.name.trim().take(60).takeIf {
                    it.isNotEmpty() && it != current.ipv4 && !macPattern.containsMatchIn(it) && !ipLike.matches(it)
                }.orEmpty()
                add(TrafficClientDelta(key, label, total))
            }
        }
        return TrafficCounterWindow(before.wallTime, after.wallTime, devices)
    }

    fun candidates(burst: TrafficBurst, down: List<TrafficSegment>, up: List<TrafficSegment>,
        windows: List<TrafficCounterWindow>): List<String> {
        if (burst.estimatedBytes < minimumBytes) return emptyList()
        val candidates = linkedMapOf<String, TrafficClientDelta>()
        var downloadBytes = 0.0
        var episodeBytes = 0.0
        var previousEnd = Long.MIN_VALUE
        for (window in windows) {
            val start = maxOf(window.start, burst.start)
            val end = minOf(window.end, burst.end)
            val duration = window.end - window.start
            if (window.start < previousEnd || end - start < duration * .60) continue
            val (received, receivedCoverage) = integrate(down, window.start, window.end)
            val (sent, sentCoverage) = integrate(up, window.start, window.end)
            val (inside, _) = integrate(down, start, end)
            if (received <= 0.0 || receivedCoverage < duration * .80 || sentCoverage < duration * .80 ||
                sent > received * .20 || inside < received * .80) continue
            downloadBytes += received
            episodeBytes += inside
            previousEnd = window.end
            for (device in window.devices) {
                val old = candidates[device.key]
                candidates[device.key] = device.copy(bytes = (old?.bytes ?: 0.0) + device.bytes)
            }
        }
        if (episodeBytes < burst.estimatedBytes * .65) return emptyList()
        val ranked = candidates.values.sortedByDescending { it.bytes }
        val total = ranked.sumOf { it.bytes }
        if (total < minimumBytes || total !in (downloadBytes * .60)..(downloadBytes * 1.45)) return emptyList()
        val first = ranked.firstOrNull() ?: return emptyList()
        val second = ranked.getOrNull(1)
        val likely = when {
            second != null && second.bytes / total >= .25 && (first.bytes + second.bytes) / total >= .80 ->
                listOf(first.label, second.label)
            first.bytes / total >= .70 -> listOf(first.label)
            else -> emptyList()
        }
        return likely.takeUnless { labels -> labels.any { it.isBlank() } || labels.distinct().size != labels.size }.orEmpty()
    }

    private fun integrate(segments: List<TrafficSegment>, start: Long, end: Long): Pair<Double, Long> {
        var low = 0
        var high = segments.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (segments[middle].end <= start) low = middle + 1 else high = middle
        }
        var bytes = 0.0
        var coverage = 0L
        for (index in low until segments.size) {
            val segment = segments[index]
            if (segment.start >= end) break
            val duration = minOf(segment.end, end) - maxOf(segment.start, start)
            bytes += segment.value * duration * 125.0
            coverage += duration
        }
        return bytes to coverage
    }
}
