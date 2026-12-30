package io.github.strongsand.lshell.beaconhost

import io.github.strongsand.lshell.core.model.DishPowerSource
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import io.github.strongsand.lshell.core.network.grpc.TerminalHistoryClock
import io.github.strongsand.lshell.core.network.grpc.terminalHistorySize
import io.github.strongsand.lshell.core.network.grpc.terminalHistoryValue

internal data class DishObservation(val connectivity: String, val uptime: Long?, val bootCount: Int?,
    val dishId: String? = null)
internal data class DishCursor(val current: Long?, val uptime: Long?, val bootCount: Int?)
data class BackgroundConditions(val notifications: Boolean = true,
    val optimized: Boolean = true, val restricted: Boolean = false, val powerSave: Boolean = false)
data class HostSample(
    val timestamp: Long, val capturedAt: Long,
    val download: Float? = null, val upload: Float? = null, val latency: Float? = null,
    val loss: Float? = null, val signal: Float? = null, val power: Float? = null,
    val connectivity: String? = null, val uptime: Long? = null, val counter: Long? = null,
    val capturedElapsed: Long? = null, val timeConfirmed: Boolean = false
)
data class HostStats(val beaconId: String = "", val enabled: Boolean = false,
    val records: Long = 0, val lastCollection: Long? = null, val storageBytes: Long = 0, val startIssue: Int = 0,
    val acknowledged: Long = 0, val pending: Long = 0, val lastSync: Long? = null,
    val storageWarning: Boolean = false, val invalidTimes: Long = 0, val paired: Boolean = false,
    val timeState: HostTimeState = HostTimeState.WAITING)
/** Battery and USB-C of the newest status answer. Kept in memory only, like the live status. */
data class HostDishPower(val source: DishPowerSource, val capturedElapsed: Long)
data class BeaconUiState(val stats: HostStats = HostStats(), val serviceActive: Boolean = false,
    val reachable: Boolean? = null, val sample: HostSample? = null, val storageError: Boolean = false,
    val heartbeat: Long = 0, val lanAddress: String? = null, val lanError: Boolean = false,
    val tokenInvalidated: Boolean = false, val dishPower: HostDishPower? = null)
typealias BeaconHostUiState = BeaconUiState

object HostPolicy {
    const val RETENTION_DAYS = 30L
    const val TRIM_INTERVAL_MS = 3_600_000L
    const val TRIM_BATCH = 10_000
    const val FRESH_MS = 15_000L
    fun fresh(sample: HostSample, elapsedNow: Long, wallNow: Long): Boolean =
        sample.capturedElapsed?.let { elapsedNow - it in 0..FRESH_MS }
            ?: (wallNow - sample.timestamp in 0..FRESH_MS)
    fun cutoff(now: Long, days: Long = RETENTION_DAYS) = now - days * 86_400_000L
    /** Only two known, different ids prove another dish. A first or missing id proves nothing. */
    internal fun otherDish(known: String?, reported: String?): Boolean = known != null && reported != null && known != reported
    internal fun newGeneration(old: DishCursor, current: Long, status: DishObservation): Boolean =
        (old.current != null && current < old.current) ||
        (old.uptime != null && status.uptime != null && status.uptime < old.uptime) ||
        (old.bootCount != null && status.bootCount != null && old.bootCount != status.bootCount)

    /**
     * Device elapsed time of counter zero, continuing [previous] from the same Android boot.
     * The newest counter closed its second before the response, so it is at least one second old.
     */
    internal fun elapsedOrigin(history: DishyGrpcClient.HistoryReading, capturedElapsed: Long, previous: Long?): Long =
        TerminalHistoryClock.origin(previous, history.current - 1L, capturedElapsed - 1_000L, history.roundTripMs)

    /** Repeated arrays have actual presence, unlike status proto3 scalar defaults. */
    internal fun project(history: DishyGrpcClient.HistoryReading, status: DishObservation,
        capturedAt: Long, after: Long?, newestAgeMs: Long = 1_000L): List<HostSample> {
        val size = maxOf(terminalHistorySize(history), history.signal.size).coerceAtMost(3_600)
        if (history.current <= 0 || size == 0) return emptyList()
        val first = maxOf(0L, history.current - size, after ?: (history.current - 1))
        return (first until history.current).map { counter ->
            fun nonNegative(values: List<Float>) = terminalHistoryValue(values, history.current, counter)?.takeIf { it >= 0f }
            val newest = counter == history.current - 1
            HostSample(timestamp = capturedAt - newestAgeMs - (history.current - 1 - counter) * 1_000,
                capturedAt = capturedAt, counter = counter,
                download = nonNegative(history.downloadMbps), upload = nonNegative(history.uploadMbps),
                latency = nonNegative(history.latencyMs), loss = nonNegative(history.dropPercent)?.takeIf { it <= 100f },
                signal = terminalHistoryValue(history.signal, history.current, counter), power = nonNegative(history.powerWatts),
                connectivity = status.connectivity.takeIf { newest }, uptime = status.uptime.takeIf { newest })
        }
    }
}
