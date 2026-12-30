package io.github.strongsand.lshell.beaconhost

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val appContext = context.applicationContext ?: context
            val dbExists = appContext.getDatabasePath(BeaconHostEngine.DATABASE_NAME).exists()
            val engine = BeaconHostEngine.get(appContext)
            try {
                when (BeaconHostGatePolicy.decideBootAction(intent.action, dbExists) { engine.store.enabled() }) {
                    BeaconHostGatePolicy.BootAction.IGNORE_ACTION,
                    BeaconHostGatePolicy.BootAction.NO_OP -> Unit
                    BeaconHostGatePolicy.BootAction.SELF_DISABLE_NO_DB -> {
                        if (!BeaconHostGate.isBootReceiverEnabledByDefault(appContext)) {
                            BeaconHostGate.setBootReceiverEnabled(appContext, false)
                        }
                    }
                    BeaconHostGatePolicy.BootAction.RECORD_BOOT_ONLY -> {
                        // Durable epoch before collection. Package replacement is not a physical reboot.
                        engine.store.bootCompleted()
                    }
                    BeaconHostGatePolicy.BootAction.RECORD_BOOT_AND_START -> {
                        engine.store.bootCompleted()
                        BeaconService.requestStart(appContext)
                    }
                    BeaconHostGatePolicy.BootAction.START_ONLY -> {
                        BeaconService.requestStart(appContext)
                    }
                }
            } catch (_: Exception) {
                engine.storageFailed()
            } finally {
                pending.finish()
            }
        }
    }
}
