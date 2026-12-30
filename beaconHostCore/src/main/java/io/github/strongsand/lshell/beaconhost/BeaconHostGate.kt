package io.github.strongsand.lshell.beaconhost

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import io.github.strongsand.lshell.beaconhost.core.R

/** Pure, JVM-testable zero-overhead component gating & boot decision policy. */
internal object BeaconHostGatePolicy {
    enum class BootAction {
        IGNORE_ACTION,
        SELF_DISABLE_NO_DB,
        RECORD_BOOT_AND_START,
        RECORD_BOOT_ONLY,
        START_ONLY,
        NO_OP,
    }

    enum class ComponentDesiredState {
        ENABLE,
        DISABLE,
    }

    /**
     * Decides what [BootReceiver] must do without ever touching or creating the DB when [dbExists] is false.
     * [isEnabled] is evaluated lazily only when [dbExists] is true.
     */
    fun decideBootAction(
        action: String?,
        dbExists: Boolean,
        isEnabled: () -> Boolean,
    ): BootAction {
        val isBoot = action == Intent.ACTION_BOOT_COMPLETED
        val isReplaced = action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (!isBoot && !isReplaced) return BootAction.IGNORE_ACTION
        if (!dbExists) return BootAction.SELF_DISABLE_NO_DB
        val enabled = isEnabled()
        return when {
            isBoot && enabled -> BootAction.RECORD_BOOT_AND_START
            isBoot -> BootAction.RECORD_BOOT_ONLY
            enabled -> BootAction.START_ONLY
            else -> BootAction.NO_OP
        }
    }

    /**
     * Decides whether [BootReceiver] should be enabled via PackageManager.
     * Standalone (`defaultBootEnabled = true`) keeps it enabled; embedded (`false`) enables it
     * strictly when the host DB exists and host mode is enabled.
     */
    fun desiredBootReceiverState(
        dbExists: Boolean,
        isEnabled: () -> Boolean,
        defaultBootEnabled: Boolean,
    ): ComponentDesiredState {
        if (defaultBootEnabled) return ComponentDesiredState.ENABLE
        if (!dbExists) return ComponentDesiredState.DISABLE
        return if (isEnabled()) ComponentDesiredState.ENABLE else ComponentDesiredState.DISABLE
    }
}

/**
 * Runtime PackageManager gate for Beacon Host manifest components (`BootReceiver`, `HostNfcService`).
 * Uses [PackageManager.DONT_KILL_APP] so toggling never kills the host process.
 */
object BeaconHostGate {
    fun isBootReceiverEnabledByDefault(context: Context): Boolean = runCatching {
        context.resources.getBoolean(R.bool.beacon_host_boot_enabled_default)
    }.getOrDefault(false)

    internal fun setBootReceiverEnabled(context: Context, enabled: Boolean) {
        val app = context.applicationContext ?: context
        val desired = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        runCatching {
            app.packageManager.setComponentEnabledSetting(
                ComponentName(app, BootReceiver::class.java),
                desired,
                PackageManager.DONT_KILL_APP,
            )
        }
    }

    internal fun syncBootReceiverForState(context: Context, enabled: Boolean) {
        val defaultEnabled = isBootReceiverEnabledByDefault(context)
        if (defaultEnabled) {
            setBootReceiverEnabled(context, true)
        } else {
            setBootReceiverEnabled(context, enabled)
        }
    }

    /**
     * Reconciles component states with authoritative DB state (e.g. after `pm clear` or process death).
     * Never creates `beacon-host.db` if it does not already exist.
     */
    fun reconcile(context: Context) {
        val app = context.applicationContext ?: context
        val dbExists = app.getDatabasePath(BeaconHostEngine.DATABASE_NAME).exists()
        val defaultEnabled = isBootReceiverEnabledByDefault(app)
        val desiredBoot = BeaconHostGatePolicy.desiredBootReceiverState(
            dbExists = dbExists,
            isEnabled = { runCatching { BeaconHostEngine.get(app).store.enabled() }.getOrDefault(false) },
            defaultBootEnabled = defaultEnabled,
        )
        setBootReceiverEnabled(app, desiredBoot == BeaconHostGatePolicy.ComponentDesiredState.ENABLE)
        if (HostNfcSession.active == null) {
            HostPairingController.setNfcServiceEnabled(app, false)
        }
    }
}
