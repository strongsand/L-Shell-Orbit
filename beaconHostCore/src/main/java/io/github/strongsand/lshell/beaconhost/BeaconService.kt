package io.github.strongsand.lshell.beaconhost

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import io.github.strongsand.lshell.beaconprotocol.DishIdentity
import io.github.strongsand.lshell.beaconhost.core.R
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import io.github.strongsand.lshell.core.network.grpc.DishyTelemetryMapper
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** 5 s doubling to 5 min; an attempt that collected for a while starts again from the shortest wait. */
internal object HostRetryPolicy {
    const val MAX_DELAY_MS = 300_000L
    private const val HEALTHY_MS = 600_000L
    fun failures(previous: Int, ranForMs: Long): Int = if (ranForMs >= HEALTHY_MS) 1 else (previous + 1).coerceAtMost(16)
    fun delayMs(failures: Int): Long = (5_000L shl (failures - 1).coerceIn(0, 10)).coerceAtMost(MAX_DELAY_MS)
}

class BeaconService : Service() {
    companion object {
        const val CHANNEL = "beacon_host_collection"
        const val EXTRA_LAUNCH_ROUTE = "route"
        const val ROUTE_BEACON_HOST = "beacon_host"
        private const val NOTIFICATION_ID = 0x4C42
        private const val ACTION_STOP = "io.github.strongsand.lshell.beaconhost.STOP"
        /** Only callers in a visible Activity, BOOT_COMPLETED or package replacement invoke this. */
        internal fun requestStart(context: Context) {
            val engine = BeaconHostEngine.get(context)
            try {
                engine.store.startIssue(0)
                HostPlatform.startCollector(context, Intent(context, BeaconService::class.java))
            } catch (_: RuntimeException) {
                engine.store.startIssue(1)
            }
            engine.refreshStats()
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var collector: Job? = null
    private val retryNow = Channel<Unit>(Channel.CONFLATED)
    private val engine get() = BeaconHostEngine.get(this)
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            scope.launch {
                try {
                    engine.store.setEnabled(false)
                    BeaconHostGate.syncBootReceiverForState(this@BeaconService, false)
                    collector?.cancelAndJoin()
                    engine.runtime(false, null, null); engine.refreshStats()
                } catch (_: Exception) { engine.storageFailed() }
                withContext(Dispatchers.Main) { HostPlatform.removeForeground(this@BeaconService); stopSelf() }
            }
            return START_NOT_STICKY
        }
        HostPlatform.createChannel(this)
        try {
            HostPlatform.foreground(this, NOTIFICATION_ID, notification(null))
        } catch (_: RuntimeException) {
            scope.launch {
                runCatching { engine.store.startIssue(1); engine.refreshStats() }.onFailure { engine.storageFailed() }
                withContext(Dispatchers.Main) { stopSelf() }
            }
            return START_NOT_STICKY
        }
        if (collector?.isActive != true) collector = scope.launch { collectUntilStopped() }
        else retryNow.trySend(Unit) // Opening the app does not wait for the next attempt.
        return START_STICKY
    }

    /**
     * A failure outside the dish (storage, network service, Keystore) ends one attempt, not the
     * collection the user left enabled. Each attempt restarts from the durable identity and cursor.
     */
    private suspend fun collectUntilStopped() {
        // gRPC has no implicit CPU lock. Keep the dedicated collector awake only on external power.
        val cpu = HostPlatform.service(this, PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:collection").apply { setReferenceCounted(false) }
        var failures = 0
        try {
            while (true) {
                val started = SystemClock.elapsedRealtime()
                try { collect(cpu); break }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    // Preserve enabled, identity and cursor: a failed DB transaction advanced nothing.
                    engine.storageFailed()
                }
                failures = HostRetryPolicy.failures(failures, SystemClock.elapsedRealtime() - started)
                val wait = HostRetryPolicy.delayMs(failures)
                if (runCatching { HostPlatform.isCharging(this) }.getOrDefault(false)) cpu.acquire(wait + 60_000L)
                runCatching { HostPlatform.service(this, NotificationManager::class.java).notify(NOTIFICATION_ID, notification(null)) }
                while (retryNow.tryReceive().isSuccess) Unit
                withTimeoutOrNull(wait) { retryNow.receive() }
            }
            withContext(Dispatchers.Main) { HostPlatform.removeForeground(this@BeaconService); stopSelf() }
        } finally {
            if (cpu.isHeld) cpu.release()
        }
    }

    /** Returns only when collection is disabled. */
    private suspend fun collect(cpu: PowerManager.WakeLock) {
        var latest: HostSample? = null
        var lan: HostLanRuntime? = null
        var reachable: Boolean? = null
        var renewedAt: Long? = null
        try {
            if (!engine.store.enabled()) return
            engine.runtime(true, null, null); engine.refreshStats()
            lan = HostLanRuntime(engine)
            DishyGrpcClient().use { client ->
                var nextHistoryAt = 0L
                var lastNotificationAt = 0L
                var notifiedReachable: Boolean? = null
                var failures = 0
                while (currentCoroutineContext().isActive && engine.store.enabled()) {
                    val started = SystemClock.elapsedRealtime()
                    if (HostPlatform.isCharging(this)) {
                        if (!cpu.isHeld || renewedAt.let { it == null || started - it >= 300_000L }) {
                            cpu.acquire(600_000L); renewedAt = started
                        }
                    } else if (cpu.isHeld) cpu.release()
                    lan?.refresh()
                    if (engine.store.spaceWarning()) {
                        latest = null; engine.runtime(true, null, null); engine.refreshStats()
                        engine.store.maybeTrim(System.currentTimeMillis())
                        delay(30_000L); continue
                    }
                    val raw = client.fetchTechnicalStatus().getOrNull()
                    reachable = raw != null
                    var dishPower: HostDishPower? = null
                    if (raw != null) {
                        failures = 0
                        val snapshot = DishyTelemetryMapper.map(raw)
                        dishPower = snapshot.powerSource?.takeIf { it.reportsBatteryOrUsbC }
                            ?.let { HostDishPower(it, SystemClock.elapsedRealtime()) }
                        val status = DishObservation(snapshot.state.name,
                            raw.deviceState.uptimeS.takeIf { raw.hasDeviceState() && it > 0 },
                            raw.deviceInfo.bootcount.takeIf { raw.hasDeviceInfo() && it > 0 },
                            DishIdentity.normalize(snapshot.deviceInfo.id))
                        if (started >= nextHistoryAt) {
                            nextHistoryAt = started + 5_000L
                            client.fetchHistory().getOrNull()?.let { history ->
                                val sample = engine.store.ingest(history, status, engine.store.captureClock())
                                if (sample != null) latest = sample
                            }
                            engine.store.maybeTrim(System.currentTimeMillis())
                            engine.refreshStats()
                        }
                    } else {
                        failures = (failures + 1).coerceAtMost(5)
                        latest = null
                        engine.store.unavailable(engine.store.captureClock())
                        engine.store.maybeTrim(System.currentTimeMillis()); engine.refreshStats()
                    }
                    engine.runtime(true, reachable, latest, dishPower)
                    if (notifiedReachable != reachable || started - lastNotificationAt >= 15_000L) {
                        runCatching { HostPlatform.service(this, NotificationManager::class.java).notify(NOTIFICATION_ID, notification(reachable)) }
                        lastNotificationAt = started; notifiedReachable = reachable
                    }
                    // One status stream, sequential RPCs on one shared channel. History supplies 1 Hz samples.
                    val interval = if (failures == 0) 2_000L else (1_000L shl failures).coerceAtMost(30_000L)
                    delay((interval - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(250L))
                }
            }
        } finally {
            lan?.close()
            engine.runtime(false, null, null)
        }
    }

    private fun notification(reachable: Boolean?): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            putExtra(EXTRA_LAUNCH_ROUTE, ROUTE_BEACON_HOST)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val open = launchIntent?.let {
            PendingIntent.getActivity(this, NOTIFICATION_ID, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val stop = PendingIntent.getService(this, 1, Intent(this, BeaconService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val text = getString(when (reachable) {
            true -> R.string.beacon_host_notification_collecting
            false -> R.string.beacon_host_notification_unavailable
            null -> R.string.beacon_host_notification_starting
        })
        val public = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_beacon)
            .setContentTitle(getString(R.string.beacon_host_notification_title))
            .setContentText(getString(R.string.beacon_host_service_active)).build()
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_beacon)
            .setContentTitle(getString(R.string.beacon_host_notification_title))
            .setContentText(text).apply { if (open != null) setContentIntent(open) }
            .setOngoing(true).setSilent(true).setOnlyAlertOnce(true).setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public)
            .addAction(0, getString(R.string.beacon_host_stop), stop).build()
    }
    override fun onDestroy() {
        scope.cancel()
        engine.runtime(false, null, null)
        super.onDestroy()
    }
}

