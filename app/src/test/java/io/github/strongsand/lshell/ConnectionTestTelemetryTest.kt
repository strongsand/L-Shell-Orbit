package io.github.strongsand.lshell

import io.github.strongsand.lshell.core.model.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConnectionTestTelemetryTest {
    private val now = 1_800_000_000_000L
    private val online = DishySnapshot(timestamp = now - 1_000, state = DishState.CONNECTED, isOnline = true,
        latency = LatencyStats(25f, 0f), obstruction = DishObstruction(fractionObstructed = 0f))
    private fun run(index: Int, telemetry: TestRoundTelemetry) = ExtremeRun(index, now, 100f, 10f, telemetry.latencyMs,
        telemetry.packetLossPercent, telemetry.obstructionPercent, telemetry.dishState, telemetry.alerts, 1_000, 0)

    @Test fun offlineCachedOldAndFutureSnapshotsAreNotReadingsOfTheRound() {
        fun usable(snapshot: DishySnapshot, started: Long = now - 5_000) = TestRoundTelemetry.usable(snapshot, started, now)
        assertSame(online, usable(online))
        assertNull(usable(DishySnapshot(state = DishState.UNKNOWN)))
        assertNull(usable(DishySnapshot.offlineFallback(online, "timeout")))
        assertNull(usable(DishySnapshot.offlineFallback(null, "timeout")))
        assertNull(usable(online.copy(timestamp = now - 60_000)))
        assertNull(usable(online.copy(timestamp = now + 1)))
        assertNotNull(usable(online.copy(timestamp = now - 60_000), started = now - 90_000)) // Read during a long round.
    }

    @Test fun missingTelemetryStaysMissingWhileMeasuredZeroStaysZero() {
        val missing = TestRoundTelemetry.from(null)
        assertNull(missing.latencyMs)
        assertTrue(missing.packetLossPercent.isNaN() && missing.obstructionPercent.isNaN())
        assertEquals("UNKNOWN", missing.dishState)
        val measured = TestRoundTelemetry.from(online)
        assertEquals(0f, measured.packetLossPercent, 0f)
        assertEquals(0f, measured.obstructionPercent, 0f)
    }

    @Test fun missingRoundsAreStoredAsNullAndLeaveTheStatistics() {
        val session = ExtremeSession(1, 2, now, now + 5_000, listOf(run(1, TestRoundTelemetry.from(null)),
            run(2, TestRoundTelemetry.from(online.copy(latency = LatencyStats(25f, .04f))))))
        val json = JSONObject(session.toJson().toString())
        assertTrue(json.getJSONArray("runs").getJSONObject(0).isNull("loss"))
        val restored = sessionFromJson(json)
        assertTrue(restored.runs.first().packetLossPercent.isNaN())
        assertEquals(4f, ExtremeStats.from(restored).lossAverage, .001f) // Not 2% with an invented zero.
        val none = ExtremeStats.from(session.copy(runs = session.runs.take(1)))
        assertTrue(none.lossAverage.isNaN() && none.lossMax.isNaN())
        assertEquals(0, none.testsWithLoss)
        assertEquals(R.string.test_done, ExtremeTestNotificationModel.qualityLabel(none))
    }
}
