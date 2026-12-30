package io.github.strongsand.lshell

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import io.github.strongsand.lshell.core.data.DishyRepository
import io.github.strongsand.lshell.core.data.TerminalHistoryTimeline
import io.github.strongsand.lshell.core.model.DishySnapshot
import io.github.strongsand.lshell.core.model.DishBatteryEvent
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import io.github.strongsand.lshell.core.network.grpc.terminalHistorySize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/** One polling owner map, not one gRPC loop per screen/service. */
internal class TelemetryLeases {
    private val owners = mutableMapOf<String, Long>()
    fun acquire(owner: String, intervalMs: Long) { owners[owner] = intervalMs.coerceAtLeast(1000) }
    fun release(owner: String) { owners.remove(owner) }
    val interval: Long? get() = owners.values.minOrNull()
    val persistStatus get() = owners.keys.any { it != UI && !it.startsWith("$UI:") }
    val statusPersistenceInterval get() = owners[SESSION] ?: owners[MONITOR]
    val historyInterval get() = if (owners.keys.any { it == SESSION || it == UI || it.startsWith("$UI:") }) 5000L else 60000L
    val persistEvents get() = SESSION in owners && MONITOR !in owners
    companion object { const val UI = "ui"; const val MONITOR = "monitor"; const val SESSION = "session" }
}

/** Process-scoped repository; only explicit leases enable polling. No Activity references. */
internal class TelemetryRuntime private constructor(private val context: Context) {
    private val leases = TelemetryLeases()
    private val lock = Any()
    private val dbLock = Any()
    private var historyStore: HistoryStore? = null
    private val connectivity by lazy { context.getSystemService(ConnectivityManager::class.java) }
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var generation = 0L
    private val _storageFailure = MutableStateFlow(false)
    val storageFailure = _storageFailure.asStateFlow()
    private val _batteryAlerts = MutableSharedFlow<List<DishBatteryEvent>>(extraBufferCapacity = 1)
    val batteryAlerts = _batteryAlerts.asSharedFlow()
    @Volatile private var nextStatusSaveAt = 0L
    val repository = DishyRepository(onStatus = { snapshot ->
        val cadence = synchronized(lock) { leases.statusPersistenceInterval }
            ?: if (snapshot.signalQuality != null || snapshot.powerSource != null) 60_000L else null
        val now = android.os.SystemClock.elapsedRealtime()
        if (cadence != null && now >= nextStatusSaveAt) {
            // A reading refused by a busy database is due again at the next answer.
            if (persist { addReading(snapshot) }) nextStatusSaveAt = now + cadence
        }
    }, onHistory = { data, snapshot, receivedAt -> importHistory(data, snapshot, receivedAt) }, onEvent = { event ->
        // The alert service already persists its own connection events when enabled.
        if (synchronized(lock) { leases.persistEvents }) persist { addEvent(event.description, event.timestamp, event.dishId) }
    })

    fun acquire(owner: String, intervalMs: Long) = synchronized(lock) {
        generation++
        leases.acquire(owner, intervalMs)
        if (owner == TelemetryLeases.SESSION) nextStatusSaveAt = 0L
        repository.startMonitoring(leases.interval!!, leases.historyInterval)
        repository.retryNow()
        watchNetwork()
    }
    fun release(owner: String) = synchronized(lock) {
        generation++
        leases.release(owner)
        val interval = leases.interval
        if (interval == null) {
            repository.close()
            networkCallback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
            networkCallback = null
            val releasedGeneration = generation
            cleanupScope.launch {
                synchronized(dbLock) {
                    if (generation == releasedGeneration) {
                        historyStore?.close(); historyStore = null
                    }
                }
            }
        } else repository.startMonitoring(interval, leases.historyInterval)
    }
    /** Reaching the dish's Wi-Fi or cable again ends the offline wait at once. */
    private fun watchNetwork() {
        if (networkCallback != null) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = repository.retryNow()
        }
        // The dish answers on the local network even while it has no Internet.
        val request = NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build()
        // Without the callback the bounded offline wait still reconnects.
        if (runCatching { connectivity.registerNetworkCallback(request, callback) }.isSuccess) networkCallback = callback
    }
    /** True while a screen, the monitor or a traffic session already polls the dish. */
    val polling: Boolean get() = synchronized(lock) { leases.interval != null }

    /** Stores the single read made for the home-screen widgets with the app closed. */
    fun persistWidgetPoll(snapshot: DishySnapshot, history: DishyGrpcClient.HistoryReading?, receivedAt: Long) {
        snapshot.dishId?.let { if (!polling) AntennaProfiles.answered(context, it) }
        persist { addReading(snapshot) }
        if (history != null) importHistory(history, snapshot, receivedAt)
        synchronized(dbLock) { if (!polling) { historyStore?.close(); historyStore = null } }
    }

    private fun persist(action: HistoryStore.() -> Unit): Boolean {
        return try {
            synchronized(dbLock) {
                val store = historyStore ?: HistoryStore(context).also { historyStore = it }
                store.action()
            }
            _storageFailure.value = false
            true
        }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { _storageFailure.value = true; false }
    }
    private fun importHistory(data: DishyGrpcClient.HistoryReading, snapshot: DishySnapshot, receivedAt: Long): TerminalHistoryTimeline? {
        if (!snapshot.isOnline) return null
        var timeline: TerminalHistoryTimeline? = null
        var newEvents = emptyList<DishBatteryEvent>()
        persist {
            observeDish(snapshot)
            val dish = snapshot.dishId
            val (oldCounter, oldBoot) = MonitorPreferences.historyCursor(context, dish)
            val candidateBoot = if (snapshot.deviceInfo.uptimeSeconds > 0)
                receivedAt / 1_000L - snapshot.deviceInfo.uptimeSeconds else oldBoot.coerceAtLeast(0)
            val sameBoot = oldCounter < data.current && abs(candidateBoot - oldBoot) <= 60
            val boot = if (sameBoot) oldBoot else candidateBoot
            val origin = terminalHistoryOrigin(data, boot, receivedAt, dish)
            timeline = TerminalHistoryTimeline(boot, origin)
            importTerminalHistory(data, if (sameBoot) oldCounter else -1, boot, origin, dish)
            if (data.current > 0 && terminalHistorySize(data) > 0)
                MonitorPreferences.setHistoryCursor(context, dish, data.current - 1, boot)
            newEvents = importDishBatteryEvents(data.batteryEvents, dish)
        }
        val now = System.currentTimeMillis()
        val recent = newEvents.filter { now - it.startEpochMillis in 0L..120_000L }
        if (recent.isNotEmpty()) _batteryAlerts.tryEmit(recent)
        return timeline
    }
    companion object {
        @Volatile private var instance: TelemetryRuntime? = null
        fun get(context: Context): TelemetryRuntime = instance ?: synchronized(this) {
            instance ?: TelemetryRuntime(context.applicationContext).also {
                instance = it
                AntennaProfiles.observe(it.context, it.repository)
                OrbitWidgetUpdates.observe(it.context, it.repository)
            }
        }
    }
}
