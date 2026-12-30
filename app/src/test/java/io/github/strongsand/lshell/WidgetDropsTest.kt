package io.github.strongsand.lshell

import org.junit.Assert.*
import org.junit.Test

class WidgetDropsTest {
    private val end = 1_800_000_000_000L
    private val start = end - WidgetDropAccumulator.WINDOW_MS

    private fun summary(rows: WidgetDropAccumulator.() -> Unit) = WidgetDropAccumulator(start, end).apply(rows).finish()
    private fun WidgetDropAccumulator.loss(from: Long, seconds: Int, percent: Float?) =
        repeat(seconds) { add(from + it * 1_000L, "terminal_history", null, percent) }
    private fun WidgetDropAccumulator.state(from: Long, seconds: Int, state: String) =
        repeat(seconds) { add(from + it * 1_000L, "reading", state, null) }

    @Test fun emptyHistoryIsNeitherAnOutageNorAConnectedDay() {
        val result = summary { }
        assertTrue(result.drops.isEmpty())
        assertTrue(result.spans.isEmpty())
        assertNull(result.lastDataAt)
        assertEquals(WidgetDropAccumulator.WINDOW_MS, result.noDataMs)
    }

    @Test fun aGapBetweenReadingsIsNoDataAndNotAnOutage() {
        val result = summary { loss(start, 100, 0f); loss(start + 10 * 3_600_000L, 100, 0f) }
        assertTrue(result.drops.isEmpty())
        assertEquals(2, result.spans.size)
        assertTrue(result.spans.none { it.down })
        assertEquals(WidgetDropAccumulator.WINDOW_MS - 200_000L, result.noDataMs)
    }

    @Test fun losingTheDishIsNotAnOutage() {
        val result = summary {
            state(start, 10, "CONNECTED")
            repeat(60) { add(start + 10_000L + it * 1_000L, "reading", "UNREACHABLE", 100f) }
            add(start + 71_000L, "CONNECTION_LOST", null, null)
        }
        assertTrue(result.drops.isEmpty())
        assertTrue(result.noDataMs >= WidgetDropAccumulator.WINDOW_MS - 12_000L)
    }

    @Test fun missingLossIsNotAMeasurement() {
        val result = summary { loss(start, 60, null); loss(start + 60_000L, 60, Float.NaN) }
        assertTrue(result.spans.isEmpty())
    }

    @Test fun outagesReportCountTotalAndLongest() {
        val result = summary {
            loss(start, 60, 0f); loss(start + 60_000L, 18, 100f); loss(start + 78_000L, 60, 0f)
            loss(start + 138_000L, 72, 100f); loss(start + 210_000L, 60, 0f)
        }
        assertEquals(2, result.drops.size)
        assertEquals(90_000L, result.totalMs)
        assertEquals(72_000L, result.longest!!.durationMs)
        assertEquals(start + 138_000L, result.longest!!.start)
    }

    @Test fun oneLostPingSecondOrPartialLossIsNotAnOutage() {
        val result = summary { loss(start, 10, 0f); loss(start + 10_000L, 1, 100f); loss(start + 11_000L, 10, 60f) }
        assertTrue(result.drops.isEmpty())
        assertEquals(1, result.spans.size)
    }

    @Test fun offlineStatesReportedByTheDishAreOutages() {
        val result = summary { state(start, 5, "CONNECTED"); state(start + 5_000L, 20, "SEARCHING"); state(start + 25_000L, 5, "CONNECTED") }
        assertEquals(1, result.drops.size)
        assertEquals(20_000L, result.totalMs)
    }

    @Test fun anOutageInterruptedByMissingDataDoesNotCoverTheGap() {
        val result = summary { loss(start, 10, 100f); loss(start + 3_600_000L, 10, 100f) }
        assertEquals(2, result.drops.size)
        assertEquals(20_000L, result.totalMs)
    }

    @Test fun shortHistorySaysWhenItBegan() {
        val since = end - 3_600_000L
        assertEquals(since, summary { loss(since, 3_000, 0f) }.dataSince)
        assertNull(summary { loss(start + 60_000L, 60, 0f) }.dataSince)
    }

    @Test fun rowsOutsideTheWindowAreIgnored() {
        val result = summary { loss(start - 60_000L, 30, 100f); loss(end, 30, 100f) }
        assertTrue(result.drops.isEmpty())
    }
}
