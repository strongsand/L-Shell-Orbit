package io.github.strongsand.lshell

import io.github.strongsand.lshell.beacon.BeaconSampleSource
import io.github.strongsand.lshell.core.data.TelemetrySample
import io.github.strongsand.lshell.core.data.TerminalHistoryKey
import io.github.strongsand.lshell.core.data.TerminalHistoryTimeline
import io.github.strongsand.lshell.core.data.asSamples
import io.github.strongsand.lshell.core.data.mergeRecentTelemetry
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import io.github.strongsand.lshell.core.network.grpc.TerminalHistoryClock
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

/** Simulated dish: counter c is ready at [EPOCH] + c seconds. Only the receipt moves. */
class HistoryContinuityTest {
    private data class Poll(val newest: Long, val receivedAt: Long, val roundTripMs: Long)

    private fun polls(seed: Long, jitter: Int = 250, until: Long = 600_000, every: Long = 5_000): List<Poll> {
        val random = Random(seed)
        val phase = random.nextInt(1_000)
        return (30_000L + phase..until step every).map { nominal ->
            val readAt = nominal + random.nextInt(2 * jitter + 1) - jitter
            val back = random.nextInt(jitter + 1).toLong()
            Poll(readAt / 1_000, EPOCH + readAt + back, back * 2)
        }
    }

    private fun row(counter: Long, time: Long, boot: Long = 1, down: Float = 8f) = HistoryEntry(time, "terminal_history", "",
        down, 1f, 30f, 0f, powerWatts = 40f, historyKey = TerminalHistoryKey(boot, counter))

    /** Same steps as the database import: only new counters, on the time line of this boot. */
    private fun import(polls: List<Poll>, ring: Long = 900, skip: (Long) -> Boolean = { false }): List<HistoryEntry> {
        var origin: Long? = null
        var last = -1L
        return buildList {
            polls.forEach { poll ->
                val at = poll.receivedAt / 1_000 * 1_000
                origin = TerminalHistoryClock.origin(origin, poll.newest, at, poll.roundTripMs)
                for (counter in maxOf(last + 1, poll.newest - ring + 1, 0)..poll.newest) if (!skip(counter))
                    add(row(counter, TerminalHistoryClock.time(origin!!, counter)))
                last = poll.newest
            }
        }
    }

    /** The projection used before: each response placed its own samples. */
    private fun importPerReceipt(polls: List<Poll>): List<HistoryEntry> {
        var last = -1L
        return polls.flatMap { poll ->
            (last + 1..poll.newest).map { row(it, (poll.receivedAt / 1_000 - (poll.newest - it)) * 1_000) }
                .also { last = poll.newest }
        }
    }

    private fun window(rows: List<HistoryEntry>): Pair<Long, Long> =
        rows.first().timestamp + 60_000 to rows.maxOf { it.timestamp } + 1_000

    @Test fun jitterBetweenPollsProducesNoGapAndFullCoverage() {
        for (jitter in listOf(50, 150, 250, 300)) repeat(100) { seed ->
            val rows = import(polls(seed.toLong(), jitter))
            val (start, end) = window(rows)
            val a = TrafficSessionAnalyzer.analyze(rows, start, end)
            assertEquals("jitter $jitter seed $seed", emptyList<TrafficGap>(), a.gaps)
            assertEquals(100.0, a.coveragePercent, 0.0)
            for (metric in HistoricalMetric.entries - HistoricalMetric.SIGNAL_QUALITY) {
                val series = MetricHistorySeriesBuilder.build(rows, metric, start, end)
                assertEquals(100.0, series.coveragePercent, 0.0)
                assertTrue(series.plot.none { it.value == null })
            }
        }
    }

    @Test fun countersKeepOneSecondStepsExceptForBoundedCorrections() {
        repeat(100) { seed ->
            val times = import(polls(seed.toLong())).map { it.timestamp }
            // The only possible step is back, when a later receipt proves less delay.
            val steps = times.zipWithNext { a, b -> b - a }
            assertTrue(steps.all { it <= 1_000L })
            assertTrue(steps.sumOf { 1_000L - it } <= 2_000L)
        }
    }

    @Test fun rowsSavedWithPerReceiptTimesLoseTheirFalseGapsToo() {
        var jumps = 0
        repeat(100) { seed ->
            val rows = importPerReceipt(polls(seed.toLong()))
            jumps += rows.zipWithNext().count { (a, b) -> b.timestamp - a.timestamp > 1_000 }
            val (start, end) = window(rows)
            assertEquals("seed $seed", emptyList<TrafficGap>(), TrafficSessionAnalyzer.analyze(rows, start, end).gaps)
            assertEquals(100.0, MetricHistorySeriesBuilder.build(rows, HistoricalMetric.POWER, start, end).coveragePercent, 0.0)
        }
        assertTrue("the fixture must reproduce the reported defect", jumps > 100)
    }

    @Test fun missingCountersRemainARealGap() {
        repeat(50) { seed ->
            for (missing in 1L..3L) {
                val lost = 300L until 300L + missing
                val rows = import(polls(seed.toLong())) { it in lost }
                val (start, end) = window(rows)
                val gap = TrafficSessionAnalyzer.analyze(rows, start, end).gaps.single()
                assertEquals(missing * 1_000, gap.end - gap.start)
                val series = MetricHistorySeriesBuilder.build(rows, HistoricalMetric.DOWNLOAD, start, end)
                assertEquals(missing * 1_000, end - start - series.coveredMs)
                assertTrue(series.plot.any { it.value == null })
            }
        }
    }

    @Test fun oneMissingCounterIsNeverBridgedWithPerReceiptTimesEither() {
        val rows = listOf(row(1, 10_000), row(3, 12_000), row(4, 14_000))
        val a = TrafficSessionAnalyzer.analyze(rows, 10_000, 15_000)
        assertEquals(listOf(TrafficGap(11_000, 12_000)), a.gaps)
    }

    @Test fun offlineLongerThanTheRingKeepsTheUnrecoveredPartOpen() {
        val all = polls(7, until = 400_000)
        val online = all.filter { it.newest !in 100L..200L }
        val rows = import(online, ring = 30)
        val (start, end) = window(rows)
        val gap = TrafficSessionAnalyzer.analyze(rows, start, end).gaps.single()
        val before = online.last { it.newest < 100 }.newest
        val after = online.first { it.newest > 200 }.newest - 29
        assertEquals((after - before - 1) * 1_000, gap.end - gap.start)
    }

    @Test fun anotherBootOrMissingIdentityIsNotContinuous() {
        fun gaps(second: HistoryEntry) = TrafficSessionAnalyzer.analyze(listOf(row(1, 10_000), second), 10_000, 13_000).gaps
        assertEquals(0, gaps(row(2, 12_000)).size)
        assertEquals(1, gaps(row(2, 12_000, boot = 2)).size)
        assertEquals(1, gaps(row(2, 12_000).copy(historyKey = null)).size)
        assertTrue(TrafficSessionAnalyzer.analyze(listOf(row(1, 10_000), row(2, 14_000)), 10_000, 15_000).gaps.isNotEmpty())
    }

    @Test fun invalidMetricInTheNextCounterStillBreaksThatMetricOnly() {
        val rows = listOf(row(1, 10_000), row(2, 12_000, down = Float.NaN), row(3, 13_000))
        val a = TrafficSessionAnalyzer.analyze(rows, 10_000, 14_000)
        assertEquals(2_000L, a.download.coveredMs)
        assertEquals(4_000L, a.upload.coveredMs)
    }

    @Test fun consumptionSavedBesideABeaconRowDoesNotCutItsSupport() {
        val beacon = HistoryEntry(10_900, "beacon_history", "", 8f, 1f, source = BeaconSampleSource.BEACON)
        val consumption = HistoryEntry(11_000, "terminal_history", "", consumptionWatts = 30f, historyKey = TerminalHistoryKey(1, 1))
        val a = TrafficSessionAnalyzer.analyze(listOf(beacon, consumption), 10_000, 15_000)
        assertEquals(5_000L, a.coveredMs)
    }

    @Test fun slowResponsesClockStepsAndDriftAreHandledSeparately() {
        val origin = TerminalHistoryClock.origin(null, 100, 1_000_000)
        assertEquals(900_000L, origin)
        // A four-second response says nothing about the dish clock.
        assertEquals(origin, TerminalHistoryClock.origin(origin, 105, 1_009_000, roundTripMs = 4_000))
        assertEquals(origin + 1_000, TerminalHistoryClock.origin(origin, 105, 1_007_500))
        assertEquals(origin - 1_000, TerminalHistoryClock.origin(origin, 105, 1_004_700))
        // The counter stopped or the clock changed: no old projection survives.
        assertEquals(origin + 60_000, TerminalHistoryClock.origin(origin, 105, 1_065_000))
        assertEquals(origin - 60_000, TerminalHistoryClock.origin(origin, 105, 945_000))
    }

    @Test fun slowClockDriftNeverOpensAGap() {
        // 200 ppm, far beyond a phone clock, over eleven hours.
        val rows = import((0L..8_000L).map { Poll(30 + it * 5, EPOCH + 30_300 + it * 5_001, 40) })
        val (start, end) = window(rows)
        assertTrue(rows.zipWithNext().any { (a, b) -> b.timestamp - a.timestamp == 2_000L })
        assertEquals(emptyList<TrafficGap>(), TrafficSessionAnalyzer.analyze(rows, start, end).gaps)
    }

    @Test fun liveSamplesFollowTheStoredTimeLine() {
        var origin: Long? = null
        var live = emptyList<TelemetrySample>()
        polls(3, until = 200_000).forEach { poll ->
            val values = List(900) { 8f }
            val data = DishyGrpcClient.HistoryReading(poll.newest + 1, values, values, values, values, values, roundTripMs = poll.roundTripMs)
            origin = TerminalHistoryClock.origin(origin, poll.newest, poll.receivedAt / 1_000 * 1_000, poll.roundTripMs)
            val history = data.asSamples(poll.receivedAt, TerminalHistoryTimeline(1, origin!!), live.lastOrNull()?.historyKey?.counter)
            assertTrue(live.isEmpty() || history.size <= 6)
            live = mergeRecentTelemetry(live, history, poll.receivedAt - 600_000)
        }
        val rows = live.map { it.toHistoryEntry() }.dropWhile { it.historyKey!!.counter < 60 }
        assertEquals(emptyList<TrafficGap>(),
            TrafficSessionAnalyzer.analyze(rows, rows.first().timestamp, rows.last().timestamp + 1_000).gaps)
    }

    @Test fun chartsRefreshWithTheHistoryResponseWhileItIsRecent() {
        val native = TelemetrySample(20_000, 1f, 1f, 1f, 0f, isHistory = true)
        val status = native.copy(timestamp = 21_000, isHistory = false)
        assertEquals(20_000L, historyRefreshTime(21_000, listOf(native, status)))
        assertEquals(40_000L, historyRefreshTime(40_000, listOf(native, status)))
        assertEquals(21_000L, historyRefreshTime(21_000, listOf(status)))
    }

    private companion object { const val EPOCH = 1_790_000_000_000L }
}
