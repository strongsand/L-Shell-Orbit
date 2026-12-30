package io.github.strongsand.lshell.beacon

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.strongsand.lshell.DailyReportStore
import io.github.strongsand.lshell.HistoryStore
import io.github.strongsand.lshell.BeaconSyncNotification
import io.github.strongsand.lshell.BeaconSyncPhase
import io.github.strongsand.lshell.OrbitWidgetUpdates
import io.github.strongsand.lshell.WidgetReadingStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/** Unique work survives process death/reboot. Android controls actual execution times. */
object BeaconSyncSchedule {
    val intervals = listOf(15L, 30L, 60L, 180L, 360L)
    fun normalizeInterval(minutes: Long): Long = minutes.takeIf { it in intervals } ?: 30L
    private const val PERIODIC = "beacon_periodic_sync"
    private const val IMMEDIATE = "beacon_immediate_sync"
    private const val WIDGET = "beacon_widget_sync"
    internal const val FROM_WIDGET = "from_widget"
    private val constraints = Constraints.Builder().setRequiresBatteryNotLow(true).build()

    fun configure(context: Context) {
        val preferences = BeaconPreferences(context)
        val work = WorkManager.getInstance(context)
        if (!preferences.settings().backgroundSync || preferences.configuredBeacon() == null) {
            work.cancelUniqueWork(PERIODIC)
            work.cancelUniqueWork(IMMEDIATE)
            return
        }
        val request = PeriodicWorkRequestBuilder<BeaconSyncWorker>(
            normalizeInterval(preferences.settings().syncIntervalMinutes), TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        work.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    /** Explicit tap on the widget: runs once, without the periodic-sync setting or a retry loop. */
    fun requestFromWidget(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(WIDGET, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<BeaconSyncWorker>()
                .setInputData(workDataOf(FROM_WIDGET to true))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build())
    }

    fun requestNow(context: Context) {
        val prefs = BeaconPreferences(context)
        if (!prefs.settings().backgroundSync || prefs.configuredBeacon() == null) return
        val request = OneTimeWorkRequestBuilder<BeaconSyncWorker>().setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        WorkManager.getInstance(context).enqueueUniqueWork(IMMEDIATE, ExistingWorkPolicy.KEEP, request)
    }
}

/** No BLE scans, foreground service or permanent polling; one bounded LAN discovery fallback. */
class BeaconSyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private val fromWidget = parameters.inputData.getBoolean(BeaconSyncSchedule.FROM_WIDGET, false)
    private var imported = 0
    private var lastProgressAt = 0L

    /** Only used before Android 12, where expedited work runs as a foreground service. */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        BeaconSyncNotification.ensureChannel(applicationContext)
        val notification = BeaconSyncNotification.active(applicationContext, null, 0L, false)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ForegroundInfo(WIDGET_NOTIFICATION_ID, notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else ForegroundInfo(WIDGET_NOTIFICATION_ID, notification)
    }

    override suspend fun doWork(): Result {
        if (!fromWidget) return synchronize()
        val store = WidgetReadingStore(applicationContext)
        store.saveSync(BeaconSyncPhase.RUNNING, System.currentTimeMillis())
        var completed = false
        try {
            return synchronize().also { completed = it == Result.success() }
        } finally {
            store.saveSync(if (completed) BeaconSyncPhase.SUCCESS else BeaconSyncPhase.FAILED,
                System.currentTimeMillis(), imported = imported)
            withContext(NonCancellable) { OrbitWidgetUpdates.publish(applicationContext) }
        }
    }

    private suspend fun reportProgress(processed: Long, total: Long) {
        val now = SystemClock.elapsedRealtime()
        if (!fromWidget || now - lastProgressAt < 2_000L) return
        lastProgressAt = now
        WidgetReadingStore(applicationContext).saveSync(BeaconSyncPhase.RUNNING, System.currentTimeMillis(), processed, total)
        OrbitWidgetUpdates.publish(applicationContext)
    }

    private suspend fun synchronize(): Result = coroutineScope {
        val progress = MutableStateFlow<Pair<Long, Long>?>(null)
        val reporter = launch { progress.collect { it?.let { (done, total) -> reportProgress(done, total) } } }
        try { transfer { done, total -> progress.value = done to total } } finally { reporter.cancel() }
    }

    private suspend fun transfer(onProgress: (Long, Long) -> Unit): Result {
        val prefs = BeaconPreferences(applicationContext)
        fun allowed() = fromWidget || prefs.settings().backgroundSync
        if (!allowed()) return Result.success()
        val saved = prefs.configuredBeacon() ?: return unavailable()
        val connectivity = applicationContext.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val networks = connectivity.allNetworks.toList()
        val network = networks.firstOrNull {
            connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: networks.firstOrNull {
            !prefs.settings().wifiOnly &&
                connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        }
        // CONNECTED requires Internet on some devices; a local-only Wi-Fi network is sufficient here.
        if (network == null) return retryBounded()
        // Bind only this client's connections, never the process/Dishy path. Local-only Wi-Fi
        // remains usable when Android chooses cellular as its default Internet network.
        val selfGuard = BeaconSelfGuard.forContext(applicationContext)
        if (selfGuard.isSelf(saved)) return Result.failure()
        val client = AndroidBeaconLanClient(network, applicationContext)
        val manager = BeaconSyncManager(HistoryStore(applicationContext), prefs, client, onHistoryPersisted = { start, end, dishes ->
            DailyReportStore(applicationContext).markStaleForRange(start, end, dishes)
        }, selfGuard = selfGuard)
        return try {
            suspend fun validate(candidate: BeaconDevice): BeaconDevice? {
                if (selfGuard.isSelf(candidate)) return null
                val info = client.info(candidate).getOrNull() ?: return null
                selfGuard.requireRemote(info)
                require(info.id == saved.id) { "Different Beacon identity." }
                require(info.protocolVersion == 1) { "Incompatible Beacon protocol." }
                client.status(info).getOrThrow()
                return info
            }
            val device = validate(saved) ?: withTimeoutOrNull(8_000L) {
                AndroidNsdBeaconDiscovery(applicationContext).discover().first { candidate ->
                    candidate.getOrNull()?.let {
                        val info = client.info(it).getOrNull()
                        info?.id == saved.id && info.protocolVersion == 1
                    } == true
                }.getOrThrow().let { validate(it) }
            } ?: return retryBounded()
            if (!allowed() || prefs.configuredBeacon()?.id != saved.id) return unavailable()
            val synced = manager.synchronize(device, onProgress = onProgress).getOrThrow()
            imported = synced.imported
            BeaconSyncGate.mutex.withLock {
                if (prefs.configuredBeacon()?.id == saved.id) {
                    prefs.saveConfiguredBeacon(device)
                    prefs.recordBackgroundSync(synced.imported)
                }
            }
            OrbitWidgetUpdates.onBeacon(applicationContext, true, client.status(device).getOrNull()?.pendingRecords)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalArgumentException) {
            Result.failure()
        } catch (_: Exception) {
            retryBounded()
        } finally {
            manager.close()
        }
    }

    /** Nothing to do in background, but a tap on the widget must not report a sync that never ran. */
    private fun unavailable() = if (fromWidget) Result.failure() else Result.success()

    private fun retryBounded() =
        if (!fromWidget && runAttemptCount < 3) Result.retry() else Result.failure()

    private companion object { const val WIDGET_NOTIFICATION_ID = 5401 }
}
