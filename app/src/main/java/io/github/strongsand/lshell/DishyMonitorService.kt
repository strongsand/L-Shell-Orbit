package io.github.strongsand.lshell

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.strongsand.lshell.core.model.DishState
import io.github.strongsand.lshell.core.model.DishySnapshot
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

class DishyMonitorService : Service() {
    companion object {
        const val ACTION_START = "io.github.strongsand.lshell.monitor.START"
        const val ACTION_STOP = "io.github.strongsand.lshell.monitor.STOP"
        const val ACTION_TEST = "io.github.strongsand.lshell.monitor.TEST"
        const val ACTION_RESUME = "io.github.strongsand.lshell.monitor.RESUME"
        private const val CHANNEL_MONITOR = "dish_monitor"
        private const val CHANNEL_ALERT = "dish_alert"
        private const val CHANNEL_ALERT_SILENT = "dish_alert_silent"
        private const val MONITOR_NOTIFICATION_ID = 1001

        fun start(context: android.content.Context) {
            ContextCompat.startForegroundService(context, Intent(context, DishyMonitorService::class.java).setAction(ACTION_START))
        }

        /** Brings back a monitor the user left enabled; an already running one is left alone. */
        fun resumeIfEnabled(context: android.content.Context) {
            if (!MonitorPreferences.enabled(context)) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, DishyMonitorService::class.java).setAction(ACTION_RESUME))
            } catch (e: RuntimeException) { // Android 12+ may refuse a background start; opening the app tries again.
                MonitorPreferences.reportFailure(context, e.message ?: e.javaClass.simpleName)
            }
        }

        fun stop(context: android.content.Context) {
            context.startService(Intent(context, DishyMonitorService::class.java).setAction(ACTION_STOP))
        }

        fun testNotification(context: android.content.Context) {
            ContextCompat.startForegroundService(context, Intent(context, DishyMonitorService::class.java).setAction(ACTION_TEST))
        }
    }

    // START_STICKY would turn an uncaught failure into a crash loop, so it is reported instead.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
        MonitorPreferences.reportFailure(this, e.message ?: e.javaClass.simpleName)
    })
    private val runtime by lazy { TelemetryRuntime.get(applicationContext) }
    // Opened by the first event on the IO dispatcher, where a storage failure is handled.
    private val historyDelegate = lazy { HistoryStore(applicationContext) }
    private val history by historyDelegate
    private var pollingJob: Job? = null
    private var notificationJob: Job? = null
    private var batteryAlertJob: Job? = null
    private var seenOnlineForNotification = false
    private var lastOnline: Boolean? = null
    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val command = MonitorCommandPolicy.decide(action, MonitorPreferences.enabled(this), pollingJob?.isActive == true)
        // Everything except STOP arrives through startForegroundService, which requires this call even
        // when the service is about to stop.
        val foreground = action == ACTION_STOP || enterForeground()
        if (foreground && action == ACTION_TEST)
            showAlerts(setOf(getString(R.string.ui_notification_test_ok)), test = true)
        if (command == MonitorCommand.STOP || command == MonitorCommand.TEST_AND_STOP) {
            MonitorPreferences.setEnabled(this, false)
            return stopMonitoring()
        }
        // Refused by the system: the preference stays on and the next app launch resumes the monitor.
        if (!foreground) return stopMonitoring()
        if (command == MonitorCommand.KEEP_RUNNING) return START_STICKY

        pollingJob?.cancel()
        notificationJob?.cancel()
        batteryAlertJob?.cancel()
        batteryAlertJob = scope.launch {
            val lastNotified = mutableMapOf<String, Long>()
            runtime.batteryAlerts.collect { events ->
                val now = android.os.SystemClock.elapsedRealtime()
                val alerts = events.map { it.alert.name }.distinct().filter {
                    lastNotified[it]?.let { at -> now - at >= 300_000L } ?: true
                }.toSet()
                if (alerts.isNotEmpty()) {
                    alerts.forEach { lastNotified[it] = now }
                    showAlerts(alerts)
                }
            }
        }
        runtime.acquire(TelemetryLeases.MONITOR, MonitorPreferences.intervalSeconds(this) * 1000L)
        pollingJob = scope.launch {
            runtime.repository.telemetryFlow.collectMonitorChecks(
                intervalMs = { MonitorPreferences.intervalSeconds(this@DishyMonitorService) * 1000L },
                elapsed = android.os.SystemClock::elapsedRealtime
            ) { snapshot ->
                try {
                    if (snapshot.isOnline && !snapshot.isFromCache) {
                        val dish = snapshot.dishId
                        val knownDish = MonitorPreferences.alertDish(this@DishyMonitorService)
                        // Another antenna restored nothing and resolved no alert of the previous one.
                        val otherDish = dish != null && knownDish != null && dish != knownDish
                        if (dish != null && dish != knownDish) MonitorPreferences.setAlertDish(this@DishyMonitorService, dish)
                        val restored = lastOnline == false && !otherDish
                        lastOnline = true
                        MonitorPreferences.reportSuccess(this@DishyMonitorService)
                        val active = activeConditions(snapshot)
                        val previousAlerts = if (otherDish) emptySet() else MonitorPreferences.lastAlerts(this@DishyMonitorService)
                        val newAlerts = active - previousAlerts
                        val resolvedAlerts = previousAlerts - active
                        MonitorPreferences.setLastAlerts(this@DishyMonitorService, active)
                        if (newAlerts.isNotEmpty()) showAlerts(newAlerts) // A storage failure must not silence the notification.
                        saveEvents((if (restored) listOf("Conexão com a antena restabelecida" to System.currentTimeMillis()) else emptyList()) +
                            newAlerts.map { "Alerta: $it" to snapshot.timestamp } +
                            resolvedAlerts.map { "Alerta resolvido: $it" to snapshot.timestamp }, dish)
                    } else {
                        MonitorPreferences.reportFailure(this@DishyMonitorService,
                            snapshot.errorMessage ?: "Sem resposta da antena")
                        val lost = lastOnline == true
                        lastOnline = false
                        if (lost) {
                            showAlerts(setOf("Conexão com a antena perdida"))
                            saveEvents(listOf("Conexão com a antena perdida" to System.currentTimeMillis()), snapshot.dishId)
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    MonitorPreferences.reportFailure(this@DishyMonitorService, e.message ?: "Falha na coleta")
                }
            }
        }
        notificationJob = scope.launch {
            var previous: MonitorReading? = null
            while (isActive) {
                val snapshot = runtime.repository.telemetryFlow.value
                if (snapshot.isOnline && !snapshot.isFromCache) seenOnlineForNotification = true
                val reading = MonitorNotificationModel.reading(snapshot, System.currentTimeMillis(),
                    MonitorPreferences.intervalSeconds(this@DishyMonitorService), seenOnlineForNotification)
                if (reading != previous) {
                    try { notificationManager.notify(MONITOR_NOTIFICATION_ID, monitorNotification(reading)) }
                    catch (_: SecurityException) { }
                    previous = reading
                }
                delay(MonitorNotificationModel.UPDATE_MS)
            }
        }
        return START_STICKY
    }

    /** One failed write does not discard the other events; the failure is still reported. */
    private fun saveEvents(events: List<Pair<String, Long>>, dishId: String?) {
        events.mapNotNull { (label, at) -> runCatching { history.addEvent(label, at, dishId) }.exceptionOrNull() }
            .firstOrNull()?.let { throw it }
    }

    private fun enterForeground(): Boolean = try {
        val notification = monitorNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(MONITOR_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(MONITOR_NOTIFICATION_ID, notification)
        }
        true
    } catch (e: RuntimeException) { // ForegroundServiceStartNotAllowedException (12+) or a missing prerequisite (14+).
        MonitorPreferences.reportFailure(this, e.message ?: e.javaClass.simpleName)
        false
    }

    private fun stopMonitoring(): Int {
        pollingJob?.cancel()
        notificationJob?.cancel()
        batteryAlertJob?.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        return START_NOT_STICKY
    }

    private fun activeConditions(snapshot: DishySnapshot): Set<String> = buildSet {
        addAll(snapshot.alerts.getActiveAlertsList())
        if (snapshot.obstruction.currentlyObstructed || snapshot.state == DishState.OBSTRUCTED)
            add("Antena obstruída agora")
        when (snapshot.state) {
            DishState.NO_DOWNLINK -> add("Sem enlace de descida")
            DishState.NO_PINGS -> add("Sem resposta de rede")
            else -> Unit
        }
        if (snapshot.latency.popPingDropRate >= 0.25f)
            add("Perda elevada de pacotes na conexão")
    }

    private fun createChannels() {
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL_MONITOR, getString(R.string.editorial_monitor_channel), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.editorial_monitor_channel_detail)
                setSound(null, null)
            }
        )
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERT, getString(R.string.editorial_alert_channel), NotificationManager.IMPORTANCE_DEFAULT)
        )
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERT_SILENT, getString(R.string.editorial_silent_alert_channel), NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                enableVibration(false)
            }
        )
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun monitorNotification(reading: MonitorReading = MonitorReading(MonitorConnection.NO_DATA)): Notification {
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, DishyMonitorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val status = getString(when (reading.connection) {
            MonitorConnection.CONNECTED -> R.string.monitor_connected
            MonitorConnection.NO_DATA -> R.string.monitor_no_data
            MonitorConnection.RECONNECTING -> R.string.monitor_reconnecting
            MonitorConnection.UNAVAILABLE -> R.string.monitor_unavailable
        })
        val metrics = monitorMetricText(this, reading)
        val text = if (reading.connection == MonitorConnection.CONNECTED) metrics else status
        val public = NotificationCompat.Builder(this, CHANNEL_MONITOR)
            .setSmallIcon(R.drawable.ic_session_notification).setContentTitle(getString(R.string.editorial_monitor_title))
            .setContentText(status).build()
        val normal = NotificationCompat.Builder(this, CHANNEL_MONITOR)
            .setSmallIcon(R.drawable.ic_session_notification)
            .setContentTitle(getString(R.string.editorial_monitor_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(listOf(status, metrics).joinToString("\n")))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public)
            .setLocalOnly(true).setSilent(true)
            .setContentIntent(openAppIntent())
            .addAction(0, getString(R.string.editorial_stop_monitor), stopIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return applyMonitorMetricStyle(this, normal, reading)
    }

    private fun showAlerts(alerts: Set<String>, test: Boolean = false) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val silent = MonitorPreferences.silent(this)
        val notification = NotificationCompat.Builder(this, if (silent) CHANNEL_ALERT_SILENT else CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_notification_warning)
            .setContentTitle(if (test) getString(R.string.ui_notification_test) else resources.getQuantityString(R.plurals.ui_dish_alerts, alerts.size, alerts.size))
            .setContentText(alerts.joinToString(" · ") { telemetryText(it) }.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(alerts.joinToString("\n") { telemetryText(it) }))
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .setSilent(silent)
            .build()
        try {
            notificationManager.notify((System.currentTimeMillis() / 1000L).toInt(), notification)
        } catch (_: SecurityException) { }
    }

    override fun onDestroy() {
        notificationJob?.cancel()
        pollingJob?.cancel()
        scope.cancel()
        runtime.release(TelemetryLeases.MONITOR)
        if (historyDelegate.isInitialized()) history.close()
        super.onDestroy()
    }
}

/** The monitor is a user setting, so it comes back after a reboot or an app update. */
class MonitorResumeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (MonitorCommandPolicy.resumesAfter(intent?.action)) DishyMonitorService.resumeIfEnabled(context)
    }
}
