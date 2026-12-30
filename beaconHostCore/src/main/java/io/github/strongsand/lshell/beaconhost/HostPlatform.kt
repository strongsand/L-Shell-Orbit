package io.github.strongsand.lshell.beaconhost

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.strongsand.lshell.beaconhost.core.R

/** Platform differences only; collection, persistence and scheduling stay in their existing owners. */
internal object HostPlatform {
    fun <T : Any> service(context: Context, type: Class<T>): T =
        checkNotNull(ContextCompat.getSystemService(context, type)) { "System service unavailable" }

    fun startCollector(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
        else context.startService(intent)
    }

    fun foreground(service: Service, id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            ServiceCompat.startForeground(service, id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else service.startForeground(id, notification)
    }

    fun removeForeground(service: Service) = ServiceCompat.stopForeground(service, ServiceCompat.STOP_FOREGROUND_REMOVE)

    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            service(context, NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(BeaconService.CHANNEL, context.getString(R.string.beacon_host_channel), NotificationManager.IMPORTANCE_LOW))
        }
    }

    fun notificationsAllowed(context: Context): Boolean = NotificationManagerCompat.from(context).areNotificationsEnabled() &&
        (Build.VERSION.SDK_INT < 26 || service(context, NotificationManager::class.java)
            .getNotificationChannel(BeaconService.CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE)

    fun backgroundConditions(context: Context): BackgroundConditions {
        val power = service(context, PowerManager::class.java)
        return BackgroundConditions(notificationsAllowed(context),
            Build.VERSION.SDK_INT >= 23 && !power.isIgnoringBatteryOptimizations(context.packageName),
            Build.VERSION.SDK_INT >= 28 && service(context, ActivityManager::class.java).isBackgroundRestricted,
            power.isPowerSaveMode)
    }

    /** On external power, even when a charge limit (for example 80%) keeps the battery from charging. */
    fun isCharging(context: Context): Boolean {
        // Sticky battery state exists before API 21; no receiver, timer or extra collector is registered.
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return externalPower(battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) ||
            if (Build.VERSION.SDK_INT >= 23) service(context, BatteryManager::class.java).isCharging
            else chargingStatus(battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1))
    }

    /** Zero is battery; every other value is a source: AC, USB, wireless or dock. */
    internal fun externalPower(plugged: Int?): Boolean = plugged != null && plugged > 0

    internal fun chargingStatus(status: Int?): Boolean =
        status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
}
