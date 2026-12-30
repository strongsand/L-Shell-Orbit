package io.github.strongsand.lshell

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import androidx.glance.appwidget.GlanceAppWidgetManager
import io.github.strongsand.lshell.beacon.AndroidBeaconLanClient
import io.github.strongsand.lshell.beacon.BeaconPreferences
import io.github.strongsand.lshell.beaconhost.BeaconHostEngine
import io.github.strongsand.lshell.beaconhost.BeaconUiState
import io.github.strongsand.lshell.core.data.DishyRepository
import io.github.strongsand.lshell.core.data.LivePowerReading
import io.github.strongsand.lshell.core.data.livePower
import io.github.strongsand.lshell.core.model.DishState
import io.github.strongsand.lshell.core.model.DishySnapshot
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class OrbitWidgetData(
    val now: Long, val cache: WidgetCache, val everRead: Boolean = false,
    val map: WidgetSkyMap? = null, val drops: WidgetDropSummary? = null, val trace: List<Float?> = emptyList()
)

/** Folds one successful status into the cache. A single place decides what counts as missing. */
internal fun WidgetCache.withSnapshot(snapshot: DishySnapshot, provenStart: Long? = null): WidgetCache = copy(
    reading = WidgetReading(snapshot.timestamp, snapshot.state,
        snapshot.throughput.downlinkMbps.takeIf { it.isFinite() }, snapshot.throughput.uplinkMbps.takeIf { it.isFinite() },
        snapshot.latency.popPingLatencyMs.takeIf { it.isFinite() && it > 0f },
        widgetOfflineSince(snapshot.state, snapshot.timestamp, reading?.at, reading?.offlineSince, provenStart),
        batteryPercent = snapshot.livePowerSource()?.battery?.stateOfChargePercent,
        batteryCharging = snapshot.livePowerSource()?.battery?.charging),
    obstruction = antennaObstructionPercent(snapshot.obstruction.fractionObstructed, true)
        ?.let { WidgetObstruction(it, snapshot.obstruction.currentlyObstructed, snapshot.timestamp) } ?: obstruction,
    failureAt = null)

/**
 * Receives readings that the app or Beacon Mode already made, stores them and redraws the widgets
 * at most once a minute. It never starts a polling loop of its own.
 */
internal object OrbitWidgetUpdates {
    private const val MAP_REFRESH_MS = 15 * 60_000L
    private const val POWER_WINDOW_MS = 60 * 60_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private val throttle = WidgetThrottle()
    private val started = AtomicBoolean(false)
    private val refreshMutex = Mutex()
    private val lock = Any()
    private var pending: WidgetCache? = null
    private var mapAttemptAt: Long? = null

    /** Observed inside live Glance sessions, which do not run provideGlance again on update(). */
    private val _revision = MutableStateFlow(0L)
    val revision = _revision.asStateFlow()

    private fun start(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext ?: context
        scope.launch {
            for (request in signal) {
                delay(throttle.remaining(SystemClock.elapsedRealtime()))
                try { publish(app) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* A widget failure must not stop later readings. */ }
            }
        }
    }

    private fun edit(context: Context, change: (WidgetCache) -> WidgetCache) {
        synchronized(lock) { pending = change(pending ?: WidgetReadingStore(context).load()) }
        start(context)
        signal.trySend(Unit)
    }

    /** Called once by the process-wide telemetry runtime. */
    fun observe(context: Context, repository: DishyRepository) {
        scope.launch { repository.telemetryFlow.collect { onSnapshot(context, it) } }
        scope.launch { repository.livePower.collect { it?.let { power -> onPower(context, power) } } }
    }

    private fun onSnapshot(context: Context, snapshot: DishySnapshot) {
        when {
            snapshot.isOnline && !snapshot.isFromCache -> edit(context) { it.withSnapshot(snapshot) }
            // The repository's initial placeholder is neither a reading nor a failure.
            snapshot.isFromCache || snapshot.state == DishState.UNREACHABLE -> onFailure(context)
        }
    }

    /** The power, obstruction and sky map on the widgets were read from another antenna. */
    fun onDishChanged(context: Context) {
        synchronized(lock) {
            WidgetReadingStore(context).run { clearDishDetail(); pending = (pending ?: load()).copy(power = null, obstruction = null) }
            mapAttemptAt = null
        }
        start(context); signal.trySend(Unit)
    }

    private fun onFailure(context: Context) = edit(context) { it.copy(failureAt = System.currentTimeMillis()) }

    private fun onPower(context: Context, reading: LivePowerReading) {
        if (reading.powerWatts.isFinite() && reading.powerWatts >= 0f)
            edit(context) { it.copy(power = WidgetPower(reading.powerWatts, reading.timestamp)) }
    }

    /** Beacon Mode on this phone. It reports no obstruction, so that value keeps its own older time. */
    fun observeHost(context: Context) {
        scope.launch {
            var lastCapture: Long? = null
            var lastHost: Pair<Boolean, Long>? = null
            BeaconHostEngine.get(context).state.collect { state ->
                val host = state.stats.enabled to state.stats.pending
                if (state.stats.beaconId.isNotEmpty() && host != lastHost) {
                    lastHost = host
                    WidgetReadingStore(context).saveHost(host.first, host.second, System.currentTimeMillis())
                    start(context); signal.trySend(Unit)
                }
                if (!state.serviceActive) return@collect
                if (state.reachable == false) onFailure(context)
                else if (state.sample != null && state.sample?.capturedAt != lastCapture) {
                    lastCapture = state.sample?.capturedAt
                    onHostSample(context, state)
                }
            }
        }
    }

    private fun onHostSample(context: Context, host: BeaconUiState) {
        val sample = host.sample ?: return
        val state = DishState.entries.firstOrNull { it.name == sample.connectivity } ?: return
        if (state == DishState.UNREACHABLE) return
        edit(context) { cache ->
            if (cache.reading != null && cache.reading.at > sample.capturedAt) cache else cache.copy(
                reading = WidgetReading(sample.capturedAt, state, sample.download, sample.upload,
                    sample.latency?.takeIf { it > 0f },
                    widgetOfflineSince(state, sample.capturedAt, cache.reading?.at, cache.reading?.offlineSince),
                    batteryPercent = host.dishPower?.source?.battery?.stateOfChargePercent,
                    batteryCharging = host.dishPower?.source?.battery?.charging),
                power = sample.power?.let { WidgetPower(it, sample.capturedAt) } ?: cache.power, failureAt = null)
        }
    }

    /** The Antenna screen shares its map, so both show the same reading. */
    fun onObstructionMap(context: Context, map: DishyGrpcClient.ObstructionMapReading) {
        val app = context.applicationContext ?: context
        scope.launch { saveMap(app, map, TelemetryRuntime.get(app).repository.telemetryFlow.value); start(app); signal.trySend(Unit) }
    }

    private fun saveMap(context: Context, map: DishyGrpcClient.ObstructionMapReading, snapshot: DishySnapshot) {
        if (!validSkyGrid(map.rows, map.columns, map.usableFractions)) return
        val azimuth = snapshot.takeIf { it.isOnline || it.isFromCache }?.deviceInfo?.boresightAzimuthDeg?.takeIf { it.isFinite() }
        try { WidgetReadingStore(context).saveMap(WidgetSkyMap(map, azimuth, System.currentTimeMillis())) }
        catch (_: java.io.IOException) { /* The previous map stays available. */ }
    }

    fun onBeacon(context: Context, configured: Boolean, pendingRecords: Long?) {
        WidgetReadingStore(context).saveBeaconPending(configured, pendingRecords?.takeIf { it >= 0L }, System.currentTimeMillis())
        start(context); signal.trySend(Unit)
    }

    /** Something other than a live reading changed: imported history, language or theme. */
    fun requestUpdate(context: Context) { start(context); signal.trySend(Unit) }

    /** Redraws now. Only the throttled loop and explicit user actions call this. */
    suspend fun publish(context: Context) = withContext(Dispatchers.IO) {
        flush(context)
        throttle.mark(SystemClock.elapsedRealtime())
        _revision.update { it + 1 }
        val host = AppWidgetManager.getInstance(context) ?: return@withContext
        val glance = GlanceAppWidgetManager(context)
        orbitWidgets.forEach { entry ->
            host.getAppWidgetIds(ComponentName(context, entry.receiver)).forEach { id ->
                try { entry.create().update(context, glance.getGlanceIdBy(id)) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* One launcher failure must not block the other widgets. */ }
            }
        }
    }

    private fun flush(context: Context) = synchronized(lock) {
        pending?.let { WidgetReadingStore(context).saveDish(it) }
        Unit
    }

    fun installed(context: Context): Set<OrbitWidgetKind> {
        val host = AppWidgetManager.getInstance(context) ?: return emptySet()
        return orbitWidgets.filter { host.getAppWidgetIds(ComponentName(context, it.receiver)).isNotEmpty() }
            .map { it.kind }.toSet()
    }

    /** One bounded read for a closed app or a refresh button. Live polling is reused, not doubled. */
    suspend fun refresh(context: Context) = refreshMutex.withLock {
        val kinds = installed(context)
        try {
            if (kinds.any { it != OrbitWidgetKind.BEACON }) refreshDish(context, OrbitWidgetKind.OBSTRUCTION in kinds)
            if (OrbitWidgetKind.BEACON in kinds) refreshBeacon(context)
        } finally {
            WidgetReadingStore(context).saveRefreshStarted(null)
        }
        publish(context)
    }

    private suspend fun refreshDish(context: Context, needsMap: Boolean) {
        val runtime = TelemetryRuntime.get(context)
        DishyGrpcClient(timeoutMs = 5_000L).use { client ->
            val live = runtime.repository.telemetryFlow.value.takeIf { runtime.polling && it.isOnline && !it.isFromCache }
            val snapshot = live ?: client.fetchStatus().fold({ it }, { onFailure(context); return })
            if (live == null) {
                val history = client.fetchHistory().getOrNull()
                val receivedAt = System.currentTimeMillis()
                runtime.persistWidgetPoll(snapshot, history, receivedAt)
                val proven = if (snapshot.state == DishState.CONNECTED) null else provenOfflineStart(context, snapshot.timestamp)
                edit(context) { it.withSnapshot(snapshot, proven) }
                history?.livePower(receivedAt)?.let { onPower(context, it) }
            }
            if (needsMap) client.fetchObstructionMap().onSuccess { saveMap(context, it, snapshot) }
        }
    }

    private fun provenOfflineStart(context: Context, at: Long): Long? = HistoryStore(context).use { store ->
        store.widgetDrops(at - WidgetDropAccumulator.WINDOW_MS, at + 1L, AntennaProfiles.home(context, store)).drops.lastOrNull()
            ?.takeIf { at - it.end <= WidgetDropAccumulator.CONTIGUOUS_MS }?.start
    }

    private suspend fun refreshBeacon(context: Context) {
        val device = BeaconPreferences(context).configuredBeacon()
        val status = device?.let { AndroidBeaconLanClient(context = context).status(it).getOrNull() }
        WidgetReadingStore(context).saveBeaconPending(device != null, status?.pendingRecords?.takeIf { it >= 0L },
            System.currentTimeMillis())
    }

    /** Foreground event: refreshes an old map once and offers the generated picker previews. */
    suspend fun onAppVisible(context: Context) {
        WidgetRefreshSchedule.configure(context)
        WidgetReadingStore(context).let { store ->
            store.saveBeaconPending(BeaconPreferences(context).configuredBeacon() != null, null, null)
        }
        if (OrbitWidgetKind.OBSTRUCTION in installed(context)) {
            val now = SystemClock.elapsedRealtime()
            val due = synchronized(lock) { (mapAttemptAt?.let { now - it >= MAP_REFRESH_MS } ?: true).also { if (it) mapAttemptAt = now } }
            if (due) DishyGrpcClient(timeoutMs = 5_000L).use { client ->
                client.fetchStatus().onSuccess { snapshot ->
                    client.fetchObstructionMap().onSuccess { withContext(Dispatchers.IO) { saveMap(context, it, snapshot) } }
                }
            }
        }
        start(context); signal.trySend(Unit)
        publishOrbitWidgetPreviews(context)
    }

    suspend fun load(context: Context, kind: OrbitWidgetKind): OrbitWidgetData = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val store = WidgetReadingStore(context)
        val cache = store.load()
        if (kind == OrbitWidgetKind.BEACON) return@withContext OrbitWidgetData(now,
            cache.copy(beacon = cache.beacon.copy(configured = BeaconPreferences(context).configuredBeacon() != null)))
        try {
            HistoryStore(context).use { history ->
                val scope = AntennaProfiles.home(context, history)
                withHistory(now, seeded(cache, history, scope), kind, store, history, scope)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            // The saved reading is still valid when the history database cannot be opened.
            OrbitWidgetData(now, cache, cache.reading != null, map = store.loadMap().takeIf { kind == OrbitWidgetKind.OBSTRUCTION })
        }
    }

    /** First run after an update: use the newest stored status instead of claiming no dish was ever seen. */
    private fun seeded(cache: WidgetCache, history: HistoryStore, scope: AntennaScope): WidgetCache {
        if (cache.reading != null) return cache
        val row = history.latestStatusReading(scope) ?: return cache
        val state = DishState.entries.firstOrNull { it.name == row.dishState } ?: return cache
        return cache.copy(
            reading = WidgetReading(row.timestamp, state, row.downloadMbps.takeIf { it.isFinite() },
                row.uploadMbps.takeIf { it.isFinite() }, row.latencyMs.takeIf { it.isFinite() && it > 0f },
                widgetOfflineSince(state, row.timestamp, null, null),
                batteryPercent = row.batteryPercent?.toInt()?.takeIf { it in 0..100 }, batteryCharging = row.batteryCharging),
            obstruction = cache.obstruction ?: row.obstructionPercent.takeIf { it.isFinite() && it in 0f..100f }
                ?.let { WidgetObstruction(it, false, row.timestamp) })
    }

    private fun withHistory(now: Long, cache: WidgetCache, kind: OrbitWidgetKind, store: WidgetReadingStore,
        history: HistoryStore, scope: AntennaScope): OrbitWidgetData {
        val base = OrbitWidgetData(now, cache, cache.reading != null)
        return when (kind) {
            OrbitWidgetKind.OBSTRUCTION -> base.copy(map = store.loadMap())
            OrbitWidgetKind.DROPS -> history.widgetDrops(now - WidgetDropAccumulator.WINDOW_MS, now, scope).let {
                base.copy(drops = it, everRead = base.everRead || it.lastDataAt != null)
            }
            OrbitWidgetKind.POWER, OrbitWidgetKind.SUMMARY -> {
                val start = now - POWER_WINDOW_MS
                val rows = history.powerBetween(start, now, scope)
                val newest = rows.lastOrNull()?.let { WidgetPower(it.second, it.first) }
                base.copy(cache = cache.copy(power = listOfNotNull(cache.power, newest).maxByOrNull { it.at }),
                    trace = if (kind == OrbitWidgetKind.POWER) powerTrace(rows, start, now) else emptyList(),
                    everRead = base.everRead || newest != null)
            }
            else -> base
        }
    }
}
