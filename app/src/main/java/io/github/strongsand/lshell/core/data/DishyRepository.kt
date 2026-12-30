// =========================================================================
// PROJETO: L-Shell Orbit (L-Shell Orbit Android)
// ARQUIVO: DishyRepository.kt
// PACOTE: io.github.strongsand.lshell.core.data
// VERSÃO: v1.2 (2026-09-20)
//
// CHANGELOG:
// - [v1.2 | 2026-09-20]: Padronização de imports para 'io.github.strongsand.lshell.*'.
// - [v1.0 | 2026-09-20]: Repositório com StateFlow, polling contínuo e cache offline.
// =========================================================================

package io.github.strongsand.lshell.core.data
import io.github.strongsand.lshell.core.network.grpc.TerminalHistoryClock
import io.github.strongsand.lshell.core.network.grpc.terminalHistorySize
import io.github.strongsand.lshell.core.network.grpc.terminalHistoryValue

import io.github.strongsand.lshell.dishId
import io.github.strongsand.lshell.core.model.DishState
import io.github.strongsand.lshell.core.model.DishSignalQuality
import io.github.strongsand.lshell.core.model.DishySnapshot
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class TelemetrySample(
    val timestamp: Long,
    val downloadMbps: Float,
    val uploadMbps: Float,
    val latencyMs: Float,
    val dropPercent: Float,
    val powerWatts: Float? = null,
    /** Distinguishes actual 1 Hz history from live status observations. */
    val isHistory: Boolean = false,
    val historyKey: TerminalHistoryKey? = null,
    /** The dish that gave this answer; a screen showing another antenna must leave it out. */
    val dishId: String? = null
)

data class TerminalHistoryKey(val boot: Long, val counter: Long)
/** Boot identity and projected time of counter zero, shared by the database and the live samples. */
data class TerminalHistoryTimeline(val boot: Long, val origin: Long)
data class DishSignalSample(val timestamp: Long, val quality: DishSignalQuality?)

data class ConnectionEvent(val timestamp: Long, val description: String, val dishId: String? = null)

/** How long to wait for the next request while the dish does not answer. */
internal object OfflineBackoff {
    /** Short losses keep the normal cadence. */
    const val FAST_ATTEMPTS = 2
    const val MAX_MS = 15_000L

    /** Never faster than [intervalMs]; doubles after [FAST_ATTEMPTS] failures in a row, up to [MAX_MS]. */
    fun waitMs(intervalMs: Long, failures: Int): Long {
        val doublings = (failures - FAST_ATTEMPTS).coerceIn(0, 4)
        return (intervalMs shl doublings).coerceAtMost(maxOf(intervalMs, MAX_MS))
    }
}

class DishyRepository(
    private val grpcClient: DishyGrpcClient = DishyGrpcClient(),
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob()),
    private val onStatus: suspend (DishySnapshot) -> Unit = {},
    private val onHistory: suspend (DishyGrpcClient.HistoryReading, DishySnapshot, Long) -> TerminalHistoryTimeline? = { _, _, _ -> null },
    private val onEvent: (ConnectionEvent) -> Unit = {}
) {

    private val _telemetryFlow = MutableStateFlow(
        DishySnapshot(
            state = DishState.UNKNOWN,
            isOnline = false,
            isFromCache = false,
            errorMessage = "Aguardando primeira leitura..."
        )
    )
    val telemetryFlow: StateFlow<DishySnapshot> = _telemetryFlow.asStateFlow()

    private val _samples = MutableStateFlow<List<TelemetrySample>>(emptyList())
    val samples: StateFlow<List<TelemetrySample>> = _samples.asStateFlow()

    private val _signalSamples = MutableStateFlow<List<DishSignalSample>>(emptyList())
    val signalSamples: StateFlow<List<DishSignalSample>> = _signalSamples.asStateFlow()

    private val _livePower = MutableStateFlow<LivePowerReading?>(null)
    val livePower: StateFlow<LivePowerReading?> = _livePower.asStateFlow()

    private val _events = MutableStateFlow<List<ConnectionEvent>>(emptyList())
    val events: StateFlow<List<ConnectionEvent>> = _events.asStateFlow()

    private val _history = MutableStateFlow<DishyGrpcClient.HistoryReading?>(null)
    val history: StateFlow<DishyGrpcClient.HistoryReading?> = _history.asStateFlow()

    private var lastKnownValidSnapshot: DishySnapshot? = null
    private var pollingJob: Job? = null
    @Volatile private var intervalMs = 2000L
    @Volatile private var historyIntervalMs = 5000L
    @Volatile private var failures = 0
    private val wake = Channel<Unit>(Channel.CONFLATED)

    fun startMonitoring(pollIntervalMs: Long = 2000L, historyPollIntervalMs: Long = 5000L) {
        val nextInterval = pollIntervalMs.coerceAtLeast(1000L)
        val nextHistoryInterval = historyPollIntervalMs.coerceAtLeast(5000L)
        val faster = nextInterval < intervalMs || nextHistoryInterval < historyIntervalMs
        intervalMs = nextInterval
        historyIntervalMs = nextHistoryInterval
        if (pollingJob?.isActive == true) {
            // A new recording or screen must not wait out the previous, slower interval.
            if (faster) wake.trySend(Unit)
            return
        }

        pollingJob = scope.launch {
            // Monotonic: a wall clock moved back must not pause history until it catches up.
            var lastHistoryAttemptAt: Long? = null
            while (isActive) {
                if (failures > 0) grpcClient.reconnect()
                val result = grpcClient.fetchStatus()
                failures = if (result.isSuccess) 0 else failures + 1
                result.fold(
                    onSuccess = { snapshot ->
                        val otherDish = resetForOtherDish(snapshot)
                        val previous = _telemetryFlow.value
                        if (otherDish) Unit // Two dishes have no transition between them.
                        else if (previous.isOnline && previous.state != snapshot.state) {
                            recordEvent(snapshot.timestamp, "${previous.state.displayName} → ${snapshot.state.displayName}", snapshot.dishId)
                        } else if (!previous.isOnline && previous.timestamp != 0L && lastKnownValidSnapshot != null) {
                            recordEvent(snapshot.timestamp, "Conexão restabelecida", snapshot.dishId)
                        }
                        _samples.value = (_samples.value + TelemetrySample(
                            snapshot.timestamp,
                            snapshot.throughput.downlinkMbps,
                            snapshot.throughput.uplinkMbps,
                            snapshot.latency.popPingLatencyMs,
                            snapshot.latency.popPingDropRate * 100f,
                            dishId = snapshot.dishId
                        )).filter { it.timestamp >= snapshot.timestamp - 600_000L }.takeLast(650)
                        val signal = snapshot.signalQuality.takeIf { snapshot.isOnline && !snapshot.isFromCache }
                        if (signal != null || _signalSamples.value.isNotEmpty()) {
                            _signalSamples.value = (_signalSamples.value + DishSignalSample(snapshot.timestamp, signal))
                                .filter { it.timestamp >= snapshot.timestamp - 600_000L }.takeLast(600)
                        }
                        lastKnownValidSnapshot = snapshot
                        _telemetryFlow.value = snapshot
                        onStatus(snapshot)
                    },
                    onFailure = { error ->
                        if (_telemetryFlow.value.isOnline) {
                            recordEvent(System.currentTimeMillis(), "Conexão com a antena perdida", lastKnownValidSnapshot?.dishId)
                        }
                        val offlineSnapshot = DishySnapshot.offlineFallback(
                            cached = lastKnownValidSnapshot,
                            reason = error.message ?: "Conexão perdida com a antena."
                        )
                        _telemetryFlow.value = offlineSnapshot
                    }
                )
                val elapsed = System.nanoTime() / 1_000_000L
                if (result.isSuccess && lastHistoryAttemptAt.let { it == null || elapsed - it >= historyIntervalMs }) {
                    // power_in is a 1 Hz ring buffer. Refresh the existing history request every
                    // five seconds so the displayed "current" wattage does not lag by a minute.
                    lastHistoryAttemptAt = elapsed
                    grpcClient.fetchHistory().onSuccess { history ->
                        val projectedAt = System.currentTimeMillis()
                        // The status of this same round names the dish; the history answer does not.
                        val answered = result.getOrThrow()
                        val timeline = onHistory(history, answered, projectedAt)
                        _history.value = history
                        val historical = history.asSamples(projectedAt, timeline,
                            _samples.value.lastOrNull { it.historyKey != null && it.historyKey.boot == timeline?.boot }
                                ?.historyKey?.counter, answered.dishId)
                        _livePower.value = history.livePower(projectedAt, timeline?.boot)
                        if (historical.isNotEmpty()) {
                            _samples.value = mergeRecentTelemetry(_samples.value, historical, projectedAt - 600_000L)
                        }
                    }
                }
                withTimeoutOrNull(OfflineBackoff.waitMs(intervalMs, failures)) { wake.receive() }
            }
        }
    }

    /** A network came back or a screen opened: ask now and return to the normal cadence. No effect online. */
    fun retryNow() {
        if (failures == 0) return
        failures = 0
        wake.trySend(Unit)
    }

    /** The live series belong to one dish. Nothing of the previous one continues into the next. */
    private fun resetForOtherDish(snapshot: DishySnapshot): Boolean {
        val known = lastKnownValidSnapshot?.dishId ?: return false
        if (snapshot.dishId == null || snapshot.dishId == known) return false
        _samples.value = emptyList()
        _signalSamples.value = emptyList()
        _livePower.value = null
        _history.value = null
        _events.value = emptyList()
        return true
    }

    private fun recordEvent(timestamp: Long, description: String, dishId: String?) {
        val event = ConnectionEvent(timestamp, description, dishId)
        _events.value = (listOf(event) + _events.value).take(40)
        onEvent(event)
    }

    fun stopMonitoring() {
        pollingJob?.cancel()
        pollingJob = null
    }

    fun close() {
        stopMonitoring()
        grpcClient.close()
    }

    suspend fun queryImmediateSnapshot(): DishySnapshot {
        val result = grpcClient.fetchStatus()
        return result.getOrElse { error ->
            DishySnapshot.offlineFallback(
                cached = lastKnownValidSnapshot,
                reason = error.message ?: "Falha ao consultar a antena."
            )
        }.also { snapshot ->
            if (snapshot.isOnline) {
                resetForOtherDish(snapshot)
                lastKnownValidSnapshot = snapshot
                _telemetryFlow.value = snapshot
            }
        }
    }
}

internal fun mergeRecentTelemetry(previous: List<TelemetrySample>, history: List<TelemetrySample>,
    cutoff: Long): List<TelemetrySample> {
    // An unkeyed response can replace the resident native ring, but cannot be
    // matched to earlier native samples across a reconnect or clock change.
    val keyedHistory = history.firstOrNull()?.historyKey != null
    val retained = previous.filter { !it.isHistory || (keyedHistory && it.historyKey != null) }
    val seen = HashSet<TerminalHistoryKey>()
    val perSecond = mutableMapOf<Long, TelemetrySample>()
    for (sample in retained + history) {
        if (sample.historyKey != null && !seen.add(sample.historyKey)) continue
        if (sample.timestamp < cutoff) continue
        val second = sample.timestamp / 1_000L
        if (sample.isHistory || perSecond[second]?.isHistory != true) perSecond[second] = sample
    }
    return perSecond.values.sortedBy { it.timestamp }.takeLast(650)
}

/** [after] is the newest counter already held for this boot; earlier ones keep their first projection. */
internal fun DishyGrpcClient.HistoryReading.asSamples(now: Long, timeline: TerminalHistoryTimeline?,
    after: Long? = null, dishId: String? = null): List<TelemetrySample> {
    val count = terminalHistorySize(this)
    if (count == 0 || current <= 0L) return emptyList()
    val firstCounter = maxOf(0L, current - count, current - 600L, (after ?: -1L) + 1L)
    val origin = timeline?.origin ?: TerminalHistoryClock.origin(null, current - 1L, now)
    return (firstCounter until current).mapNotNull { counter ->
        val down = terminalHistoryValue(downloadMbps, current, counter)?.takeIf { it >= 0f }
        val up = terminalHistoryValue(uploadMbps, current, counter)?.takeIf { it >= 0f }
        val ping = terminalHistoryValue(latencyMs, current, counter)?.takeIf { it > 0f }
        val drop = terminalHistoryValue(dropPercent, current, counter)?.takeIf { it in 0f..100f }
        val power = terminalHistoryValue(powerWatts, current, counter)?.takeIf { it > 0f }
        // Other existing consumers expect complete samples. The DB import retains
        // independent optional metrics even when this legacy live projection cannot.
        if (down == null || up == null || ping == null || drop == null) null
        else TelemetrySample(TerminalHistoryClock.time(origin, counter),
            down, up, ping, drop, power, isHistory = true, historyKey = timeline?.let { TerminalHistoryKey(it.boot, counter) },
            dishId = dishId)
    }
}

