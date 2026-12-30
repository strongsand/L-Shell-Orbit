package io.github.strongsand.lshell

import io.github.strongsand.lshell.core.model.DishySnapshot

/** Dish context saved beside a test round. Missing stays missing: NaN or null, never a zero. */
internal data class TestRoundTelemetry(val latencyMs: Float?, val packetLossPercent: Float,
    val obstructionPercent: Float, val dishState: String, val alerts: List<String>) {
    companion object {
        /** Slowest screen cadence plus one slow response; the monitor may poll less often than a round. */
        const val MAX_AGE_MS = 10_000L

        /** Only an answer from the dish during the round, or right before it ended, describes the round. */
        fun usable(snapshot: DishySnapshot, roundStartedAt: Long, now: Long): DishySnapshot? = snapshot.takeIf {
            it.isOnline && !it.isFromCache && it.timestamp <= now && it.timestamp >= minOf(roundStartedAt, now - MAX_AGE_MS)
        }

        fun from(snapshot: DishySnapshot?): TestRoundTelemetry = if (snapshot == null)
            TestRoundTelemetry(null, Float.NaN, Float.NaN, "UNKNOWN", emptyList())
        else TestRoundTelemetry(snapshot.latency.popPingLatencyMs.takeIf { it > 0f },
            snapshot.latency.popPingDropRate * 100f, snapshot.obstruction.obstructionPercentage,
            snapshot.state.name, snapshot.alerts.getActiveAlertsList())
    }
}
