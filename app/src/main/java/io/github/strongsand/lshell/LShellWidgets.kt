package io.github.strongsand.lshell

import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.provideContent
import io.github.strongsand.lshell.beacon.BeaconSyncSchedule

/** All six widgets render local data only. The exact host size decides layout and bitmap size. */
sealed class OrbitWidget : GlanceAppWidget() {
    internal abstract val kind: OrbitWidgetKind
    override val sizeMode: SizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val first = OrbitWidgetUpdates.revision.value
        val initial = OrbitWidgetUpdates.load(context, kind)
        provideContent {
            // A live session keeps this composition, so newer readings have to be observed here.
            val revision by OrbitWidgetUpdates.revision.collectAsState()
            val data by produceState(initial, revision) {
                if (revision != first) value = OrbitWidgetUpdates.load(context, kind)
            }
            OrbitWidgetContent(context, kind, data)
        }
    }
}

class ObstructionWidget : OrbitWidget() { override val kind get() = OrbitWidgetKind.OBSTRUCTION }
class NowWidget : OrbitWidget() { override val kind get() = OrbitWidgetKind.NOW }
class DropsWidget : OrbitWidget() { override val kind get() = OrbitWidgetKind.DROPS }
class PowerWidget : OrbitWidget() { override val kind get() = OrbitWidgetKind.POWER }
class SummaryWidget : OrbitWidget() { override val kind get() = OrbitWidgetKind.SUMMARY }
class BeaconWidget : OrbitWidget() { override val kind get() = OrbitWidgetKind.BEACON }

sealed class OrbitWidgetReceiver : GlanceAppWidgetReceiver() {
    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        WidgetRefreshSchedule.configure(context)
        WidgetRefreshSchedule.refreshNow(context)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        WidgetRefreshSchedule.configure(context)
    }
}

class ObstructionWidgetReceiver : OrbitWidgetReceiver() { override val glanceAppWidget: GlanceAppWidget = ObstructionWidget() }
class NowWidgetReceiver : OrbitWidgetReceiver() { override val glanceAppWidget: GlanceAppWidget = NowWidget() }
class DropsWidgetReceiver : OrbitWidgetReceiver() { override val glanceAppWidget: GlanceAppWidget = DropsWidget() }
class PowerWidgetReceiver : OrbitWidgetReceiver() { override val glanceAppWidget: GlanceAppWidget = PowerWidget() }
class SummaryWidgetReceiver : OrbitWidgetReceiver() { override val glanceAppWidget: GlanceAppWidget = SummaryWidget() }
class BeaconWidgetReceiver : OrbitWidgetReceiver() { override val glanceAppWidget: GlanceAppWidget = BeaconWidget() }

internal class OrbitWidgetEntry(val kind: OrbitWidgetKind, val receiver: Class<out GlanceAppWidgetReceiver>,
    val create: () -> GlanceAppWidget)

internal val orbitWidgets = listOf(
    OrbitWidgetEntry(OrbitWidgetKind.OBSTRUCTION, ObstructionWidgetReceiver::class.java, ::ObstructionWidget),
    OrbitWidgetEntry(OrbitWidgetKind.NOW, NowWidgetReceiver::class.java, ::NowWidget),
    OrbitWidgetEntry(OrbitWidgetKind.DROPS, DropsWidgetReceiver::class.java, ::DropsWidget),
    OrbitWidgetEntry(OrbitWidgetKind.POWER, PowerWidgetReceiver::class.java, ::PowerWidget),
    OrbitWidgetEntry(OrbitWidgetKind.SUMMARY, SummaryWidgetReceiver::class.java, ::SummaryWidget),
    OrbitWidgetEntry(OrbitWidgetKind.BEACON, BeaconWidgetReceiver::class.java, ::BeaconWidget)
)

/** The read runs in WorkManager; the callback only shows progress and returns. */
class RefreshOrbitWidgetsAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        WidgetReadingStore(context).saveRefreshStarted(System.currentTimeMillis())
        WidgetRefreshSchedule.refreshNow(context)
        OrbitWidgetUpdates.publish(context)
    }
}

class SyncBeaconWidgetAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val store = WidgetReadingStore(context)
        val now = System.currentTimeMillis()
        if (beaconSyncPhase(store.load().beacon, now) == BeaconSyncPhase.RUNNING) return
        store.saveSync(BeaconSyncPhase.RUNNING, now)
        BeaconSyncSchedule.requestFromWidget(context)
        OrbitWidgetUpdates.publish(context)
    }
}
