package io.github.strongsand.lshell

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.os.Build
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.GlanceId
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.compose
import androidx.glance.appwidget.provideContent
import io.github.strongsand.lshell.core.model.DishState
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Fixed example for the widget picker. It is never a fallback for a missing reading. */
internal object OrbitWidgetSamples {
    fun data(now: Long): OrbitWidgetData {
        val at = now - 60_000L
        val start = now - WidgetDropAccumulator.WINDOW_MS
        val hour = 3_600_000L
        val drops = listOf(WidgetDrop(start + 6 * hour, start + 6 * hour + 18_000L),
            WidgetDrop(start + 14 * hour, start + 14 * hour + 72_000L), WidgetDrop(start + 20 * hour, start + 20 * hour + 18_000L))
        val spans = buildList {
            var cursor = start
            drops.forEach { add(WidgetDropSpan(cursor, it.start, false)); add(WidgetDropSpan(it.start, it.end, true)); cursor = it.end }
            add(WidgetDropSpan(cursor, now, false))
        }
        val side = 51
        val cells = List(side * side) { index ->
            val east = (index % side - 25) / 25f
            val north = (25 - index / side) / 25f
            val inside = (east + .05f).let { it * it } / .5f + (north + .2f).let { it * it } / .28f <= 1f
            when { !inside -> -1f; east > .42f && north < -.42f -> 0f; else -> 1f }
        }
        val map = WidgetSkyMap(DishyGrpcClient.ObstructionMapReading(side, side, cells, null,
            DishyGrpcClient.ObstructionMapReading.ReferenceFrame.EARTH), null, at)
        return OrbitWidgetData(now, WidgetCache(
            reading = WidgetReading(at, DishState.CONNECTED, 6.6f, .3f, 20f),
            obstruction = WidgetObstruction(.1f, false, at), power = WidgetPower(18.4f, at),
            beacon = BeaconWidgetState(configured = true, pending = 60L, pendingAt = at)), true, map,
            WidgetDropSummary(start, now, spans, drops, start, now),
            listOf(12f, 12f, 12f, 16f, 15f, 19f, 21f, 18f, 20f, 24f, 18f, 20f, 16f, 19f, 18f, 20f, 18f, 21f, 18f, 22f, 20f,
                15f, 16f, 12f, 12f, 18.4f))
    }
}

/** Composes the real widget content for the picker; it is not a registered provider. */
private class OrbitWidgetPreview(private val kind: OrbitWidgetKind) : GlanceAppWidget() {
    override val sizeMode = SizeMode.Single
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val data = OrbitWidgetSamples.data(System.currentTimeMillis())
        provideContent { OrbitWidgetContent(context, kind, data) }
    }
}

private fun previewSize(kind: OrbitWidgetKind) = when (kind) {
    OrbitWidgetKind.POWER -> DpSize(180.dp, 180.dp)
    OrbitWidgetKind.SUMMARY, OrbitWidgetKind.BEACON -> DpSize(360.dp, 84.dp)
    else -> DpSize(360.dp, 180.dp)
}

private val previewMutex = Mutex()
private const val PREVIEW_REVISION = 4

/** Foreground event only. Android limits the rate, so some previews may wait for a later opening. */
internal suspend fun publishOrbitWidgetPreviews(context: Context) {
    if (Build.VERSION.SDK_INT < 35) return
    previewMutex.withLock {
        val prefs = context.getSharedPreferences("orbit_widget_previews", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now < prefs.getLong("retry_after", 0L)) return@withLock
        val key = "$PREVIEW_REVISION:${context.resources.configuration.locales.toLanguageTags()}"
        val manager = AppWidgetManager.getInstance(context)
        for (entry in orbitWidgets) {
            if (prefs.getString(entry.kind.name, null) == key) continue
            try {
                val views = OrbitWidgetPreview(entry.kind).compose(context, size = previewSize(entry.kind))
                if (!manager.setWidgetPreview(ComponentName(context, entry.receiver),
                        AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN, views)) {
                    prefs.edit().putLong("retry_after", now + 3_600_000L).apply()
                    break
                }
                prefs.edit().putString(entry.kind.name, key).apply()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The XML and image previews remain available.
                prefs.edit().putLong("retry_after", now + 3_600_000L).apply()
                break
            }
        }
    }
}
