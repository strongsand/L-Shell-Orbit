package io.github.strongsand.lshell

import io.github.strongsand.lshell.beacon.BeaconSampleSource
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DailyReportOutOfRangeTest {
    @get:Rule val folder = TemporaryFolder()
    private val hour = 3_600_000L
    private val start = 1_800_000_000_000L
    private val lost = "Conexão com a antena perdida"
    private val restored = "Conexão com a antena restabelecida"
    private fun event(time: Long, label: String) = HistoryEntry(start + time, "event", label)
    private fun native(from: Long, until: Long, loss: Float = 0f) = (from until until step 1_000L).map {
        HistoryEntry(start + it, "terminal_history", "", 10f, 1f, 20f, loss)
    }
    private fun beacon(from: Long, until: Long, state: String) = (from until until step 5_000L).map {
        HistoryEntry(start + it, "beacon_history", "", dishState = state, source = BeaconSampleSource.BEACON)
    }

    @Test fun leavingHomeIsOutOfRangeAndNeverAnOutage() {
        val report = DailyReportGenerator.generate(native(0, hour) + event(hour, lost) +
            event(3 * hour, restored) + native(3 * hour, 4 * hour), start, start + 4 * hour)
        assertTrue(report.interruptions.isEmpty())
        assertEquals(0L, report.offlineMs)
        assertEquals(100f, report.availabilityPercent!!, 0f)
        assertEquals(2 * hour, report.monitoredMs) // The time away is not monitored time.
        assertEquals(listOf(ReportInterruption(start + hour, start + 3 * hour, ReportLabels.OUT_OF_RANGE, true)), report.outOfRange)
        assertTrue(report.timeline.none { it.title == ReportLabels.LINK_LOST })
    }

    @Test fun anOutageAnsweredByTheDishStillCounts() {
        val outage = 10 * 60_000L
        val rows = native(0, hour) + native(hour, hour + outage, 100f) + native(hour + outage, 2 * hour)
        val report = DailyReportGenerator.generate(rows, start, start + 2 * hour)
        assertEquals(listOf(ReportInterruption(start + hour, start + hour + outage, ReportLabels.LINK_LOST, true)), report.interruptions)
        assertEquals(outage, report.offlineMs)
        assertEquals(2 * hour, report.monitoredMs)
        assertEquals(110f / 120f * 100f, report.availabilityPercent!!, .001f)
        assertTrue(report.outOfRange!!.isEmpty())
    }

    @Test fun aBeaconWithoutContactAddsNeitherOutageNorConnectedTime() {
        val report = DailyReportGenerator.generate(beacon(0, hour, "CONNECTED") + beacon(hour, 2 * hour, "UNREACHABLE"),
            start, start + 2 * hour)
        assertTrue(report.interruptions.isEmpty())
        assertEquals(hour.toDouble(), report.monitoredMs.toDouble(), 5_000.0)
        assertEquals(720, report.sampleCount)
    }

    @Test fun dataRecoveredForTheTimeAwayIsNotReportedAsMissing() {
        // The native buffer covers the last 15 of 45 minutes away.
        val quarter = hour / 4
        val report = DailyReportGenerator.generate(native(0, hour) + event(hour, lost) + native(hour + 2 * quarter, 2 * hour) +
            event(hour + 3 * quarter, restored), start, start + 2 * hour)
        assertEquals(listOf(2 * quarter), report.outOfRange!!.map { it.durationMs })
    }

    @Test fun aWholeDayAwayHasNoAvailabilityInsteadOfAHundredPercentOutage() {
        val report = DailyReportGenerator.generate(listOf(event(0, lost)), start, start + 24 * hour)
        assertNull(report.availabilityPercent)
        assertTrue(report.interruptions.isEmpty())
        assertEquals("Não houve dados suficientes neste período", report.summary)
        assertFalse(report.outOfRange!!.single().resolved)
    }

    @Test fun reducedHistoryKeepsOneLongOutageWhole() {
        val day = 24 * hour
        val rows = (0 until 2 * hour step 10_000L).map {
            HistoryEntry(start + it, "terminal_history", "", 10f, 1f, 20f, if (it in hour until hour + 600_000L) 100f else 0f)
        }
        val report = DailyReportGenerator.generate(rows, start, start + 2 * hour, now = start + 4 * day)
        assertEquals(1, report.interruptions.size)
        assertEquals(110f / 120f * 100f, report.availabilityPercent!!, .5f)
        // The same spacing in intact one-second history is a real gap.
        assertTrue(DailyReportGenerator.generate(rows, start, start + 2 * hour).interruptions.isEmpty())
    }

    @Test fun reportsClosedUnderThePreviousRuleAreNeitherRewrittenNorRelabelled() {
        val current = DailyReportGenerator.generate(native(0, hour), start, start + hour)
        val previousRule = current.copy(outOfRange = null, offlineMs = 5_000,
            interruptions = listOf(ReportInterruption(start, start + 5_000, "Conexão perdida", true)))
        assertFalse(previousRule.toJson().has("outOfRange"))
        val store = DailyReportStore(folder.root)
        store.save(previousRule)
        store.markStaleForRange(start, start + hour)
        val kept = store.refreshIfStale(previousRule.end) { _, _ -> error("must not be generated again") }!!
        assertNull(kept.outOfRange)
        assertEquals(previousRule.toJson().toString(), kept.toJson().toString())
        // Reports made with the current rule still receive late Beacon data.
        store.save(current); store.markStaleForRange(start, start + hour)
        assertTrue(store.isStale(store.get(current.end)!!))
    }

    @Test fun outOfRangeSurvivesStorage() {
        val report = DailyReportGenerator.generate(listOf(event(0, lost), event(hour, restored)), start, start + hour + 1)
        assertEquals(report.outOfRange, reportFromJson(JSONObject(report.toJson().toString())).outOfRange)
    }

    @Test fun reenablingReportsCoversAtMostOneDay() {
        val end = start + 100 * 24 * hour
        val yesterday = end - 24 * hour
        // Off for weeks, enabled again ten hours before the boundary.
        assertEquals(end - 10 * hour, dailyReportStart(end, yesterday, end - 40 * 24 * hour, end - 10 * hour))
        // Enabled all along: continues without a hole, also after the report time changed.
        assertEquals(yesterday, dailyReportStart(end, yesterday, yesterday, start))
        assertEquals(end - 26 * hour, dailyReportStart(end, yesterday, end - 26 * hour, start))
        // The worker did not run for weeks.
        assertEquals(yesterday, dailyReportStart(end, yesterday, end - 20 * 24 * hour, start))
        // First report, and an installation without a stored activation time.
        assertEquals(yesterday, dailyReportStart(end, yesterday, 0L, start))
        assertEquals(yesterday, dailyReportStart(end, yesterday, yesterday, end + hour))
    }
}
