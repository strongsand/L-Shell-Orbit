package io.github.strongsand.lshell

import io.github.strongsand.lshell.core.data.TelemetrySample
import io.github.strongsand.lshell.core.data.TerminalHistoryKey
import io.github.strongsand.lshell.core.data.mergeRecentTelemetry
import org.junit.Assert.assertEquals
import org.junit.Test

class TelemetryHistoryMergeTest {
    private val key = TerminalHistoryKey(100, 42)
    private fun sample(at: Long, down: Float, id: TerminalHistoryKey = key) =
        TelemetrySample(at, down, 1f, 20f, 0f, isHistory = true, historyKey = id)

    @Test fun repeatedRingCounterDoesNotMoveToASecondBucketInMemory() {
        val first = sample(2_100, 500f)
        val updated = sample(3_100, 500f)
        val sameCounterAfterReboot = sample(5_100, 10f, key.copy(boot = 200))
        val result = mergeRecentTelemetry(
            listOf(first), listOf(updated, sameCounterAfterReboot), 1_000
        )
        assertEquals(listOf(first, sameCounterAfterReboot), result)
        assertEquals(listOf(sameCounterAfterReboot),
            mergeRecentTelemetry(result, listOf(updated, sameCounterAfterReboot), 3_000))
    }

    @Test fun duplicateFromMemoryUsesStoredTimeAndDoesNotInflateTrafficSummary() {
        val stored = sample(2_000, 500f).toHistoryEntry()
        val duplicate = sample(3_100, 500f).copy(powerWatts = 0f).toHistoryEntry()
        val next = sample(4_000, 20f, key.copy(counter = 44)).toHistoryEntry()
        val rows = mergeTelemetryHistory(listOf(stored, next), listOf(duplicate))
        assertEquals(listOf(2_000L, 4_000L), rows.map { it.timestamp })
        assertEquals(0f, rows.first().powerWatts!!, 0f)
        val chart = MetricHistorySeriesBuilder.build(rows, HistoricalMetric.DOWNLOAD, 1_000, 6_000)
        assertEquals(listOf(500.0, 20.0), chart.values)
        val download = TrafficSessionAnalyzer.analyze(rows, 1_000, 6_000).download
        assertEquals(2, download.count)
        assertEquals(500.0, download.peak!!, 0.0)
        assertEquals(260.0, download.mean!!, 0.0)
        assertEquals(65_000_000.0, download.estimatedBytes!!, 0.0)
        assertEquals(2_000L, download.coveredMs)
    }

    @Test fun overlapRequiresBothBootAndCounterAndLeavesUnkeyedHistoryUsable() {
        val stored = sample(2_000, 1f).toHistoryEntry()
        val afterReboot = sample(4_000, 100f, key.copy(boot = 200)).toHistoryEntry()
        val noIdentity = sample(5_000, 200f).copy(historyKey = null).toHistoryEntry()
        assertEquals(listOf(stored, afterReboot, noIdentity),
            mergeTelemetryHistory(listOf(stored), listOf(afterReboot, noIdentity)))
    }
}
