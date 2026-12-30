package io.github.strongsand.lshell

import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.Action
import androidx.glance.action.clickable
import androidx.glance.appwidget.CircularProgressIndicator
import androidx.glance.appwidget.LinearProgressIndicator
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.background
import androidx.glance.color.ColorProvider as dayNightColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.min

// ---- Theme and configuration ----------------------------------------------------------------

// Glance 1.1.1 provides its own LocalContext, but not Compose UI LocalConfiguration.
@Composable
private fun WidgetConfiguration(context: Context, content: @Composable () -> Unit) {
    val state = remember(context) { mutableStateOf(Configuration(context.resources.configuration)) }
    DisposableEffect(context) {
        val owner = context.applicationContext ?: context
        val callbacks = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) { state.value = Configuration(newConfig) }
            @Deprecated("Deprecated in Java") override fun onLowMemory() = Unit
        }
        owner.registerComponentCallbacks(callbacks)
        onDispose { owner.unregisterComponentCallbacks(callbacks) }
    }
    val configuration = state.value
    val resourceContext = remember(context, configuration) { context.createConfigurationContext(configuration) }
    CompositionLocalProvider(LocalConfiguration provides configuration, LocalContext provides resourceContext) { content() }
}

@Composable
private fun widgetColor(resource: Int): ColorProvider {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(context, configuration, resource) {
        fun color(mode: Int): ComposeColor {
            val themed = Configuration(configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
            }
            return ComposeColor(context.createConfigurationContext(themed).getColor(resource))
        }
        // Keep both variants in RemoteViews, including after the composition session ends.
        dayNightColorProvider(day = color(Configuration.UI_MODE_NIGHT_NO), night = color(Configuration.UI_MODE_NIGHT_YES))
    }
}

private enum class CardTone(val background: Int, val text: Int, val muted: Int, val sky: Int, val outline: Int) {
    NORMAL(R.drawable.widget_background, R.color.widget_text, R.color.widget_muted, R.color.widget_unread, R.color.widget_outline),
    BLUE(R.drawable.widget_background_blue, R.color.widget_on_blue, R.color.widget_on_blue, R.color.widget_unread, R.color.widget_outline),
    PURPLE(R.drawable.widget_background_purple, R.color.widget_on_purple, R.color.widget_on_purple, R.color.widget_unread, R.color.widget_outline),
    ALERT(R.drawable.widget_background_alert, R.color.widget_on_alert, R.color.widget_on_alert, R.color.widget_alert_sky, R.color.widget_alert_outline),
    STALE(R.drawable.widget_background_stale, R.color.widget_text, R.color.widget_stale_text, R.color.widget_unread, R.color.widget_outline)
}

/** Launch request handled by MainActivity.onNewIntent when the app is already open. */
internal fun widgetOpen(context: Context, kind: OrbitWidgetKind): Intent =
    Intent(context, MainActivity::class.java).putExtra("open_tab", kind.tab)
        .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

// ---- Entry point ----------------------------------------------------------------------------

@Composable
internal fun OrbitWidgetContent(context: Context, kind: OrbitWidgetKind, data: OrbitWidgetData) {
    WidgetConfiguration(context) {
        when (kind) {
            OrbitWidgetKind.OBSTRUCTION -> ObstructionBody(data)
            OrbitWidgetKind.NOW -> NowBody(data)
            OrbitWidgetKind.DROPS -> DropsBody(data)
            OrbitWidgetKind.POWER -> PowerBody(data)
            OrbitWidgetKind.SUMMARY -> SummaryBody(data)
            OrbitWidgetKind.BEACON -> BeaconBody(data)
        }
    }
}

private fun OrbitWidgetData.status(at: Long?, connected: Boolean = true) =
    widgetDishStatus(at, connected, cache.failureAt, everRead, now)

private val WidgetDishStatus.isMessage get() = this in setOf(WidgetDishStatus.LOADING,
    WidgetDishStatus.NOT_CONFIGURED, WidgetDishStatus.NO_DATA, WidgetDishStatus.OUT_OF_RANGE)

// ---- 1. Obstruction -------------------------------------------------------------------------

@Composable
private fun ObstructionBody(data: OrbitWidgetData) {
    val reading = data.cache.obstruction
    val status = data.status(reading?.at)
    if (reading == null || status.isMessage) return MessageCard(OrbitWidgetKind.OBSTRUCTION, status, R.string.widget_obstruction_title)
    val stale = status == WidgetDishStatus.STALE
    val level = obstructionLevel(reading.percent) ?: ObstructionLevel.CLEAR
    val high = level == ObstructionLevel.HIGH || level == ObstructionLevel.CRITICAL
    val map = data.map
    // The map is fetched less often than the percentage; an older one is not drawn as current.
    val mapCurrent = map != null && !stale && reading.at - map.at <= WIDGET_STALE_MS
    val cells = remember(map) { map?.cells().orEmpty() }
    val sector = remember(cells, mapCurrent) { if (map != null && map.oriented && mapCurrent) blockedSector(cells) else null }
    val percent = widgetPercent(reading.percent, locale())
    val phrase = when {
        high && sector != null -> text(R.string.widget_blocked_side,
            LocalContext.current.resources.getStringArray(R.array.widget_sky_sides)[sector])
        high -> text(R.string.widget_blocked_sky)
        reading.active -> text(R.string.rich_view_active)
        level == ObstructionLevel.CAUTION -> text(R.string.rich_view_caution)
        else -> text(R.string.widget_clear_sky)
    }
    val tone = when { stale -> CardTone.STALE; high -> CardTone.ALERT; else -> CardTone.NORMAL }
    val description = text(R.string.widget_description_reading, text(R.string.widget_obstruction_title),
        "$percent, $phrase", clock(reading.at, data.now))
    val size = LocalSize.current
    val scale = fontScale()
    when (obstructionWidgetLayout(size.width.value, size.height.value, scale)) {
        ObstructionWidgetLayout.RING -> if (stale) StaleCompact(OrbitWidgetKind.OBSTRUCTION, data, reading.at, percent,
            text(R.string.widget_obstruction_title), description)
        else Card(OrbitWidgetKind.OBSTRUCTION, tone, description, 14.dp) {
            Column(GlanceModifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                val side = min(size.width.value - 28f, size.height.value - 36f - 34f * scale).coerceIn(40f, 220f)
                val ringColor = when {
                    high -> R.color.widget_blocked
                    level == ObstructionLevel.CAUTION -> R.color.widget_partial
                    else -> R.color.widget_accent
                }
                // Like the Antenna screen, the filled arc is the unobstructed share of the sky.
                Box(GlanceModifier.size(side.dp), contentAlignment = Alignment.Center) {
                    Mask(WidgetBitmaps.ring(LocalContext.current, 1f, side), tone.outline, GlanceModifier.size(side.dp))
                    Mask(WidgetBitmaps.ring(LocalContext.current, 1f - reading.percent / 100f, side), ringColor, GlanceModifier.size(side.dp))
                    Label(percent, widgetHeadlineSize(percent, side * .68f, scale, (side * 27f / 116f).toInt().coerceAtLeast(12)),
                        tone.text, strong = true)
                }
                Spacer(GlanceModifier.defaultWeight())
                Label(phrase, 14, tone.muted)
                Label(clock(reading.at, data.now), 12, tone.muted)
            }
        }
        ObstructionWidgetLayout.WIDE -> Card(OrbitWidgetKind.OBSTRUCTION, tone, description, 16.dp) {
            Row(GlanceModifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                val side = min(size.height.value - 32f, (size.width.value - 32f) * .42f).coerceAtLeast(48f)
                SkyMap(map, cells, mapCurrent, tone, side)
                Spacer(GlanceModifier.width(16.dp))
                Column(GlanceModifier.defaultWeight().fillMaxHeight()) {
                    ReadingHeader(data, reading.at, stale, tone, text(R.string.widget_obstruction_title))
                    Spacer(GlanceModifier.defaultWeight())
                    Label(percent, widgetHeadlineSize(percent, size.width.value - 48f - side, scale,
                        if (size.height.value / scale < 130f) 28 else 44), if (stale) tone.muted else tone.text, strong = true)
                    if (!stale) Label(phrase, 15, tone.muted, maxLines = if (size.height.value / scale < 140f) 1 else 2)
                }
            }
        }
        ObstructionWidgetLayout.LARGE -> Card(OrbitWidgetKind.OBSTRUCTION, tone, description, 18.dp) {
            Column(GlanceModifier.fillMaxSize()) {
                Row(GlanceModifier.fillMaxWidth()) {
                    Column(GlanceModifier.defaultWeight()) {
                        Label(percent, 40, if (stale) tone.muted else tone.text, strong = true)
                        Label(if (stale) lastReading(reading.at, data.now) else phrase, 15, tone.muted, maxLines = 2)
                    }
                    if (stale) RefreshButton(data) else Label(clock(reading.at, data.now), 13, tone.muted)
                }
                val hasPartial = mapCurrent && cells.any { it.kind == SkyCellClass.PARTIAL }
                val twoRows = hasPartial && size.width.value / scale < 330f
                val legend = 20f * scale * (if (twoRows) 2 else 1)
                val side = min(size.width.value - 36f - 44f, size.height.value - 36f - 74f * scale - 34f * scale - legend - 8f)
                    .coerceAtLeast(72f)
                Column(GlanceModifier.fillMaxWidth().defaultWeight(), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalAlignment = Alignment.CenterVertically) {
                    val compass = map?.oriented == true
                    if (compass) Label(text(R.string.editorial_compass_0), 12, tone.muted)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (compass) Side(text(R.string.editorial_compass_6), tone)
                        SkyMap(map, cells, mapCurrent, tone, side)
                        if (compass) Side(text(R.string.editorial_compass_2), tone)
                    }
                    if (compass) Label(text(R.string.editorial_compass_4), 12, tone.muted)
                }
                if (map != null) {
                    Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Legend(R.drawable.widget_dot, if (mapCurrent) R.color.widget_free else R.color.widget_stale_text, R.string.editorial_free, tone)
                        Legend(R.drawable.widget_square, if (mapCurrent) R.color.widget_blocked else R.color.widget_text, R.string.editorial_blocked, tone)
                        Legend(R.drawable.widget_circle_outline, tone.outline, R.string.ui_not_surveyed, tone)
                        if (hasPartial && !twoRows) Legend(R.drawable.widget_dot, R.color.widget_partial, R.string.editorial_partial, tone)
                    }
                    if (twoRows) Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Legend(R.drawable.widget_dot, R.color.widget_partial, R.string.editorial_partial, tone)
                    }
                }
            }
        }
    }
}

@Composable
private fun Side(label: String, tone: CardTone) = Box(GlanceModifier.width(22.dp), contentAlignment = Alignment.Center) {
    Label(label, 12, tone.muted)
}

@Composable
private fun Legend(shape: Int, color: Int, label: Int, tone: CardTone) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Image(ImageProvider(shape), null, GlanceModifier.size(10.dp), colorFilter = ColorFilter.tint(widgetColor(color)))
        Spacer(GlanceModifier.width(6.dp))
        Label(text(label), 13, tone.muted)
        Spacer(GlanceModifier.width(12.dp))
    }
}

@Composable
private fun SkyMap(map: WidgetSkyMap?, cells: List<RevealSkyPoint>, current: Boolean, tone: CardTone, side: Float) {
    val context = LocalContext.current
    val modifier = GlanceModifier.size(side.dp)
    Box(modifier, contentAlignment = Alignment.Center) {
        Image(ImageProvider(R.drawable.widget_dot), null, modifier, colorFilter = ColorFilter.tint(widgetColor(tone.sky)))
        if (map == null) Image(ImageProvider(R.drawable.ic_dish_antenna), text(R.string.widget_map_missing),
            GlanceModifier.size((side / 3f).dp), colorFilter = ColorFilter.tint(widgetColor(tone.muted)))
        else {
            val present = remember(cells) { cells.mapTo(HashSet()) { it.kind } }
            listOf(SkyCellClass.CLEAR to R.color.widget_free, SkyCellClass.PARTIAL to R.color.widget_partial,
                SkyCellClass.BLOCKED to R.color.widget_blocked).forEach { (kind, color) ->
                if (kind in present) Mask(WidgetBitmaps.sky(context, map, cells, kind, side),
                    if (current) color else if (kind == SkyCellClass.BLOCKED) R.color.widget_text else R.color.widget_stale_text, modifier)
            }
        }
        Image(ImageProvider(R.drawable.widget_circle_outline), null, modifier, colorFilter = ColorFilter.tint(widgetColor(tone.outline)))
    }
}

// ---- 2. Starlink now ------------------------------------------------------------------------

@Composable
private fun NowBody(data: OrbitWidgetData) {
    val reading = data.cache.reading
    val status = data.status(reading?.at, reading?.connected == true)
    if (reading == null || status.isMessage) return MessageCard(OrbitWidgetKind.NOW, status, R.string.widget_now_title)
    val locale = locale()
    val size = LocalSize.current
    val scale = fontScale()
    val download = widgetNumber(reading.downloadMbps, locale)
    val upload = widgetNumber(reading.uploadMbps, locale)
    val latency = widgetWhole(reading.latencyMs, locale)
    val battery = batteryText(data.cache.batteryReading(reading.at))
    val values = listOfNotNull(text(R.string.widget_description_now, download, upload, latency), battery).joinToString(", ")
    when (status) {
        WidgetDishStatus.OFFLINE -> {
            val since = offlineSince(reading, data.now)
            val cause = dishCause(reading)
            Card(OrbitWidgetKind.NOW, CardTone.ALERT, text(R.string.widget_description_reading, text(R.string.widget_now_title),
                listOf(text(R.string.widget_offline), since, cause).joinToString(", "), clock(reading.at, data.now)), 18.dp) {
                Column(GlanceModifier.fillMaxSize()) {
                    ReadingHeader(data, reading.at, false, CardTone.ALERT, text(R.string.widget_now_title))
                    Spacer(GlanceModifier.defaultWeight())
                    Label(text(R.string.widget_offline), if (size.height.value / scale < 130f) 22 else 28, CardTone.ALERT.text, strong = true)
                    Label(since, 15, CardTone.ALERT.muted)
                    Spacer(GlanceModifier.defaultWeight())
                    if (size.height.value / scale >= 130f) Label(cause, 14, CardTone.ALERT.muted)
                }
            }
        }
        WidgetDishStatus.STALE -> {
            val metrics = nowMetrics(download, upload, latency)
            val short = size.height.value / scale < 140f
            val padding = if (short) 8f else 16f
            val slot = (size.width.value - 32f) / 3f - 6f
            val columns = metrics.all { widgetTextWidth(it.title, 12, scale) <= slot }
            val body = size.height.value - padding * 2f
            // The refresh button leaves only when it would push the readings out of the card.
            val needed = if (columns) widgetLines(scale, 12, 18) else widgetLines(scale, 13) * 3
            Card(OrbitWidgetKind.NOW, CardTone.STALE, lastReading(reading.at, data.now) + ". " + values, 16.dp, padding.dp) {
                Column(GlanceModifier.fillMaxSize()) {
                    if (body - 48f >= needed) StaleHeader(data, reading.at)
                    else Label(lastReading(reading.at, data.now), 13, CardTone.STALE.text, strong = true, maxLines = 2)
                    Spacer(GlanceModifier.defaultWeight())
                    if (!columns) metrics.forEach { MetricRow(it, 13, CardTone.STALE.muted) }
                    else Row(GlanceModifier.fillMaxWidth()) {
                        val unit = body - 48f >= widgetLines(scale, 12, 26, 12)
                        metrics.forEach {
                            Column(GlanceModifier.defaultWeight()) {
                                Label(it.title, 12, CardTone.STALE.muted)
                                val value = if (unit) it.value else "${it.value} ${it.unit}"
                                Label(value, widgetHeadlineSize(value, slot, scale, if (unit) 26 else 16), CardTone.STALE.muted, strong = true)
                                if (unit) Label(it.unit, 12, CardTone.STALE.muted)
                            }
                        }
                    }
                }
            }
        }
        else -> {
            val metrics = nowMetrics(download, upload, latency)
            val layout = nowWidgetLayout(size.width.value, size.height.value, scale, metrics.maxBy { it.title.length }.title,
                metrics.maxBy { it.value.length }.value)
            Card(OrbitWidgetKind.NOW, CardTone.NORMAL, text(R.string.widget_description_reading, text(R.string.widget_connected),
                values, clock(reading.at, data.now)), layout.padding.dp) {
                Column(GlanceModifier.fillMaxSize()) {
                    if (layout.header) {
                        Row(GlanceModifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Image(ImageProvider(R.drawable.ic_widget_synced), null, GlanceModifier.size(20.dp),
                                colorFilter = ColorFilter.tint(widgetColor(R.color.widget_accent)))
                            Spacer(GlanceModifier.width(8.dp))
                            val title = text(R.string.widget_connected)
                            val clock = clock(reading.at, data.now)
                            val time = battery?.let { "$it · $clock" }?.takeIf {
                                widgetExtraFits(size.width.value - layout.padding * 2f - 12f - 28f, scale, title to layout.headerSize, it to 13)
                            } ?: clock
                            val room = size.width.value - layout.padding * 2f - 12f - 28f - widgetTextWidth(time, 13, scale)
                            Label(title, widgetHeadlineSize(title, room, scale, layout.headerSize), R.color.widget_text, strong = true,
                                modifier = GlanceModifier.defaultWeight())
                            Label(time, 13, R.color.widget_muted)
                        }
                        Spacer(GlanceModifier.height(layout.gap.dp))
                    }
                    if (layout.tiles == NowTiles.ROWS) Column(GlanceModifier.fillMaxWidth().defaultWeight().padding(horizontal = 6.dp)) {
                        metrics.forEach {
                            Spacer(GlanceModifier.defaultWeight())
                            MetricRow(it, layout.tiles.value, R.color.widget_text)
                        }
                        Spacer(GlanceModifier.defaultWeight())
                    } else Row(GlanceModifier.fillMaxWidth().defaultWeight()) {
                        val room = layout.slot(size.width.value) - layout.textInset(size.width.value) * 2f
                        // The three numbers share one size, so the longest one decides.
                        val headline = metrics.minOf { widgetHeadlineSize(it.value, room, scale, layout.tiles.value) }
                        metrics.forEachIndexed { index, metric ->
                            if (index > 0) Spacer(GlanceModifier.width(8.dp))
                            Tile(GlanceModifier.defaultWeight().fillMaxHeight().background(ImageProvider(metric.background)),
                                metric, layout, headline)
                        }
                    }
                }
            }
        }
    }
}

private class NowMetric(val title: String, val value: String, val unit: String, val background: Int, val color: Int)

@Composable
private fun nowMetrics(download: String, upload: String, latency: String) = listOf(
    NowMetric(text(R.string.traffic_download), download, text(R.string.widget_unit_mbps), R.drawable.widget_tile_download, R.color.widget_on_blue),
    NowMetric(text(R.string.traffic_upload), upload, text(R.string.widget_unit_mbps), R.drawable.widget_tile_upload, R.color.widget_on_lavender),
    NowMetric(text(R.string.traffic_latency), latency, text(R.string.widget_unit_ms), R.drawable.widget_tile_latency, R.color.widget_text))

@Composable
private fun MetricRow(metric: NowMetric, size: Int, color: Int) {
    Row(GlanceModifier.fillMaxWidth()) {
        Label(metric.title, size, color, modifier = GlanceModifier.defaultWeight())
        Label("${metric.value} ${metric.unit}", size, color, strong = true)
    }
}

/** The title is always present. Without height for a third line, the unit moves beside the number. */
@Composable
private fun Tile(modifier: GlanceModifier, metric: NowMetric, layout: NowWidgetLayout, headline: Int) {
    val tiles = layout.tiles
    Column(modifier.padding(horizontal = layout.textInset(LocalSize.current.width.value).dp, vertical = tiles.inset.dp)) {
        Label(metric.title, tiles.title, metric.color)
        Spacer(GlanceModifier.defaultWeight())
        if (tiles.unit > 0) {
            Label(metric.value, headline, metric.color, strong = true)
            Label(metric.unit, tiles.unit, metric.color)
        } else Row(verticalAlignment = Alignment.Bottom) {
            Label(metric.value, headline, metric.color, strong = true)
            Spacer(GlanceModifier.width(3.dp))
            Label(metric.unit, 11, metric.color, modifier = GlanceModifier.padding(bottom = 2.dp))
        }
    }
}

// ---- 3. Outages in 24 h ---------------------------------------------------------------------

@Composable
private fun DropsBody(data: OrbitWidgetData) {
    val summary = data.drops
    val status = data.status(summary?.lastDataAt)
    val lastAt = summary?.lastDataAt
    if (summary == null || lastAt == null || status.isMessage)
        return MessageCard(OrbitWidgetKind.DROPS, status, R.string.widget_drops_title)
    val stale = status == WidgetDishStatus.STALE
    val tone = if (stale) CardTone.STALE else CardTone.NORMAL
    val count = summary.drops.size
    val headline = if (count == 0) text(R.string.widget_drops_zero) else LocalContext.current.resources
        .getQuantityString(R.plurals.widget_drops, count, NumberFormat.getIntegerInstance(locale()).format(count))
    val total = when {
        count > 0 -> text(R.string.widget_drops_total, duration(summary.totalMs))
        // "None" is only claimed for the hours that were actually observed.
        summary.noDataMs >= 60_000L -> text(R.string.widget_drops_none_partial)
        else -> text(R.string.widget_drops_none)
    }
    // Inside a 24 h window the time alone is unambiguous.
    val since = summary.dataSince?.let { text(R.string.widget_data_since, widgetTime(it)) }
    val longest = summary.longest?.let { text(R.string.widget_longest, duration(it.durationMs), widgetTime(it.start)) }
    val missing = summary.noDataMs.takeIf { it >= 60_000L }?.let { text(R.string.widget_no_data_time, duration(it)) }
    val size = LocalSize.current
    val scale = fontScale()
    val description = text(R.string.widget_description_reading, text(R.string.widget_drops_title),
        listOfNotNull(headline, total, longest, since, missing).joinToString(". "), clock(lastAt, data.now))
    val room = size.height.value / scale
    val padding = if (room < 140f) 10f else 16f
    Card(OrbitWidgetKind.DROPS, tone, description, 16.dp, padding.dp) {
        Column(GlanceModifier.fillMaxSize()) {
            val headlineSize = if (room < 140f) 20 else 24
            val barHeight = if (room < 140f) 24f else 34f
            val footer = listOfNotNull(longest, since ?: missing)
            // What is left below the bar goes to the footer first and to the hour axis second.
            val top = if (stale) maxOf(48f, widgetLines(scale, headlineSize, 14, 14)) else widgetLines(scale, headlineSize, 14)
            val spare = size.height.value - padding * 2f - top - barHeight
            val line = widgetLines(scale, 13)
            val showFooter = footer.isNotEmpty() && spare >= line
            val showAxis = spare - (if (showFooter) line else 0f) >= widgetLines(scale, 12) + 4f
            Row(GlanceModifier.fillMaxWidth()) {
                Column(GlanceModifier.defaultWeight()) {
                    Label(headline, headlineSize, tone.text, strong = true)
                    Label(if (stale) lastReading(lastAt, data.now) else total, 14, tone.muted, maxLines = if (stale) 2 else 1)
                }
                if (stale) RefreshButton(data) else Label(clock(lastAt, data.now), 13, tone.muted)
            }
            Spacer(GlanceModifier.defaultWeight())
            val width = size.width.value - 32f
            val context = LocalContext.current
            val bar = GlanceModifier.fillMaxWidth().height(barHeight.dp)
            Box(bar) {
                Mask(WidgetBitmaps.drops(context, summary, WidgetBitmaps.DropLayer.BASE, width, barHeight), R.color.widget_no_data, bar)
                Mask(WidgetBitmaps.drops(context, summary, WidgetBitmaps.DropLayer.ONLINE, width, barHeight), R.color.widget_free, bar)
                if (count > 0) Mask(WidgetBitmaps.drops(context, summary, WidgetBitmaps.DropLayer.DOWN, width, barHeight), R.color.widget_blocked, bar)
            }
            if (showAxis) Row(GlanceModifier.fillMaxWidth().padding(top = 4.dp)) {
                (0..3).forEach { step ->
                    Label(axisHour(summary.start + step * (summary.end - summary.start) / 4), 12, tone.muted,
                        modifier = GlanceModifier.defaultWeight())
                }
                Label(text(R.string.widget_axis_now), 12, tone.muted)
            }
            Spacer(GlanceModifier.defaultWeight())
            // Incomplete history is stated even when there is room for a single line.
            when {
                !showFooter -> Unit
                footer.size == 2 && showAxis && spare >= line * 2f + widgetLines(scale, 12) + 4f -> footer.forEach { Label(it, 13, tone.muted) }
                width / scale >= 330f -> Label(footer.joinToString(" · "), 13, tone.muted)
                else -> Label(footer.last(), 13, tone.muted)
            }
        }
    }
}

// ---- 4. Power -------------------------------------------------------------------------------

@Composable
private fun PowerBody(data: OrbitWidgetData) {
    val power = data.cache.power
    val status = data.status(power?.at)
    if (power == null || status.isMessage) return MessageCard(OrbitWidgetKind.POWER, status, R.string.widget_power_title)
    val value = widgetNumber(power.watts, locale())
    val time = clock(power.at, data.now)
    val battery = batteryText(data.cache.batteryReading(power.at))
    val description = text(R.string.widget_description_reading, text(R.string.widget_power_title),
        listOfNotNull("$value W", battery).joinToString(", "), time)
    if (status == WidgetDishStatus.STALE) return StaleCompact(OrbitWidgetKind.POWER, data, power.at, "$value W",
        text(R.string.widget_power_title), description)
    val tone = CardTone.PURPLE
    val size = LocalSize.current
    val scale = fontScale()
    val title = text(R.string.widget_power_title)
    val padding = if (size.height.value / scale < 140f) 14f else 18f
    val inner = size.width.value - padding * 2f
    // The time sits beside the title when both fit, which leaves the design's three blocks.
    val timeOnTop = 24f + widgetTextWidth(title, 14, scale) + 8f + widgetTextWidth(time, 12, scale) <= inner
    val preferred = if (size.height.value / scale < 140f) 28 else 32
    val plot = powerPlotHeight(size.width.value, size.height.value, padding, preferred, !timeOnTop, scale)
    Card(OrbitWidgetKind.POWER, tone, description, padding.dp) {
        Column(GlanceModifier.fillMaxSize()) {
            Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Image(ImageProvider(R.drawable.ic_widget_bolt), null, GlanceModifier.size(18.dp),
                    colorFilter = ColorFilter.tint(widgetColor(tone.text)))
                Spacer(GlanceModifier.width(6.dp))
                Label(title, 14, tone.text, modifier = GlanceModifier.defaultWeight())
                if (timeOnTop) Label(time, 12, tone.muted)
            }
            Spacer(GlanceModifier.defaultWeight())
            if (plot > 0f && data.trace.any { it != null }) {
                Mask(WidgetBitmaps.trace(LocalContext.current, data.trace, inner, plot), tone.text,
                    GlanceModifier.fillMaxWidth().height(plot.dp))
                Spacer(GlanceModifier.defaultWeight())
            }
            Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                Label(value, widgetHeadlineSize(value, inner - 22f * scale, scale, preferred), tone.text, strong = true)
                Label(" W", 16, tone.text, strong = true, modifier = GlanceModifier.padding(bottom = 3.dp))
                if (battery != null && widgetExtraFits(inner, scale, value to preferred, " W" to 16, battery to 13)) {
                    Spacer(GlanceModifier.defaultWeight())
                    Label(battery, 13, tone.muted, modifier = GlanceModifier.padding(bottom = 4.dp))
                }
            }
            if (!timeOnTop) Label(time, 12, tone.muted)
        }
    }
}

// ---- 5. Summary -----------------------------------------------------------------------------

@Composable
private fun SummaryBody(data: OrbitWidgetData) {
    val reading = data.cache.reading
    val status = data.status(reading?.at, reading?.connected == true)
    if (reading == null || status.isMessage) return MessageCard(OrbitWidgetKind.SUMMARY, status, R.string.widget_summary_title)
    val locale = locale()
    val stale = status == WidgetDishStatus.STALE
    val offline = status == WidgetDishStatus.OFFLINE
    val tone = when { stale -> CardTone.STALE; offline -> CardTone.ALERT; else -> CardTone.BLUE }
    // Each value has its own time; one from another moment is left out instead of borrowed.
    fun together(at: Long) = kotlin.math.abs(at - reading.at) <= WIDGET_STALE_MS
    val sky = data.cache.obstruction?.takeIf { together(it.at) }?.let {
        if (obstructionLevel(it.percent) == ObstructionLevel.CLEAR && !it.active) text(R.string.widget_clear_sky)
        else text(R.string.widget_obstruction_value, widgetPercent(it.percent, locale))
    }
    val latency = reading.latencyMs?.let { "${widgetWhole(it, locale)} ms" }
    val power = data.cache.power?.takeIf { together(it.at) }?.let { "${widgetNumber(it.watts, locale)} W" }
    // Last, so that a narrow widget cuts it before the readings every dish has.
    val battery = batteryText(data.cache.batteryReading(reading.at))
    val detail = (if (offline) listOf(offlineSince(reading, data.now), dishCause(reading), battery)
        else listOf(sky, latency, power, battery)).filterNotNull().joinToString(" · ")
    val title = when {
        stale -> lastReading(reading.at, data.now)
        offline -> text(R.string.widget_offline)
        else -> text(R.string.widget_connected)
    }
    val time = clock(reading.at, data.now)
    val size = LocalSize.current
    val scale = fontScale()
    Card(OrbitWidgetKind.SUMMARY, tone, if (stale) "$title. $detail" else
        text(R.string.widget_description_reading, title, detail, time), 14.dp, vertical = 6.dp) {
        Row(GlanceModifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            val wide = size.width.value / scale >= 270f
            if (!stale && size.width.value / scale >= 220f) {
                Image(ImageProvider(if (offline) R.drawable.ic_widget_offline else R.drawable.ic_widget_synced), null,
                    GlanceModifier.size(min(44f, size.height.value - 16f).coerceAtLeast(20f).dp),
                    colorFilter = ColorFilter.tint(widgetColor(tone.text)))
                Spacer(GlanceModifier.width(12.dp))
            }
            Column(GlanceModifier.defaultWeight()) {
                val roomy = size.height.value - 12f >= widgetLines(scale, 18, 14)
                val titleSize = if (stale || !roomy) 15 else 18
                Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Label(title, titleSize, tone.text, strong = true, modifier = GlanceModifier.defaultWeight())
                    if (!wide && !stale) Label(time, 13, tone.muted)
                }
                // The values are the point of this widget, so the texts shrink before they are left out.
                if (size.height.value - 12f >= widgetLines(scale, 15, 12)) Label(detail, if (roomy) 14 else 12, tone.muted)
            }
            if (stale) RefreshButton(data)
            else if (wide) {
                Spacer(GlanceModifier.width(8.dp))
                Label(time, 13, tone.muted)
            }
        }
    }
}

// ---- 6. Beacon ------------------------------------------------------------------------------

@Composable
private fun BeaconBody(data: OrbitWidgetData) {
    val beacon = data.cache.beacon
    val hostOnly = !beacon.configured && beacon.hostActive
    val phase = if (beacon.configured) beaconSyncPhase(beacon, data.now) else BeaconSyncPhase.IDLE
    val pending = if (hostOnly) beacon.hostPending else beacon.pending
    val pendingAt = if (hostOnly) beacon.hostPendingAt else beacon.pendingAt
    val resources = LocalContext.current.resources
    val numbers = NumberFormat.getIntegerInstance(locale())
    fun quantity(value: Long) = value.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val detail = when {
        !beacon.configured && !hostOnly -> text(R.string.widget_beacon_missing)
        phase == BeaconSyncPhase.RUNNING && beacon.total > 0L -> text(R.string.widget_beacon_progress,
            numbers.format(beacon.processed), numbers.format(beacon.total))
        phase == BeaconSyncPhase.RUNNING -> text(R.string.widget_beacon_syncing)
        phase == BeaconSyncPhase.SUCCESS && beacon.imported == 0 -> text(R.string.widget_beacon_received_zero)
        phase == BeaconSyncPhase.SUCCESS -> resources.getQuantityString(R.plurals.widget_beacon_received, beacon.imported,
            numbers.format(beacon.imported))
        phase == BeaconSyncPhase.FAILED -> text(R.string.widget_beacon_failed)
        pending == null -> text(R.string.widget_beacon_unread)
        pending == 0L && !hostOnly -> text(R.string.widget_beacon_pending_zero)
        else -> resources.getQuantityString(if (hostOnly) R.plurals.widget_beacon_unsent else R.plurals.widget_beacon_pending,
            quantity(pending), numbers.format(pending))
    }
    val title = text(if (hostOnly) R.string.widget_beacon_mode else R.string.widget_beacon_title)
    val stale = phase == BeaconSyncPhase.IDLE && pendingAt != null && data.now - pendingAt > WIDGET_STALE_MS
    val tone = if (stale) CardTone.STALE else CardTone.NORMAL
    val linked = beacon.configured || hostOnly
    // Time of the fact being shown: the finished sync or the last count. Nothing when neither exists.
    val at = when {
        !linked || phase == BeaconSyncPhase.RUNNING -> null
        phase == BeaconSyncPhase.IDLE -> pendingAt.takeIf { pending != null }
        else -> beacon.phaseAt
    }
    val time = at?.let { clock(it, data.now) }
    val badge = beaconBadge(phase, linked, pending)
    val size = LocalSize.current
    val scale = fontScale()
    val height = size.height.value
    val inner = height - if (height < 58f) 0f else 8f
    val roomy = inner >= widgetLines(scale, 18, 14)
    val titleSize = if (roomy) 18 else 15
    val detailSize = if (roomy) 14 else 12
    val button = if (height >= 72f) 56f else 48f
    val showBadge = linked && size.width.value / scale >= 270f
    val room = size.width.value - 32f - (if (showBadge) 56f else 0f) - (if (beacon.configured) button + 12f else 0f)
    val timeBeside = time != null && widgetTextWidth(title, titleSize, scale) + 8f + widgetTextWidth(time, 13, scale) <= room
    val progress = if (phase == BeaconSyncPhase.RUNNING && beacon.total > 0L)
        (beacon.processed.toFloat() / beacon.total).coerceIn(0f, 1f) else null
    Card(OrbitWidgetKind.BEACON, tone, listOfNotNull(title, detail, time).joinToString(". "), 16.dp,
        vertical = if (height < 58f) 0.dp else 4.dp) {
        Row(GlanceModifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            if (showBadge) {
                StatusBadge(badge, stale, min(44f, inner - 4f))
                Spacer(GlanceModifier.width(12.dp))
            }
            Column(GlanceModifier.defaultWeight()) {
                if (inner >= widgetLines(scale, titleSize, detailSize)) Row(verticalAlignment = Alignment.Bottom) {
                    Label(title, titleSize, tone.text, strong = true)
                    if (time != null && timeBeside) {
                        Spacer(GlanceModifier.width(8.dp))
                        Label(time, 13, tone.muted, modifier = GlanceModifier.padding(bottom = 1.dp))
                    }
                }
                Label(detail, detailSize, tone.muted, maxLines = if (inner >= widgetLines(scale, titleSize, detailSize, detailSize)) 2 else 1)
                if (progress != null && inner >= widgetLines(scale, titleSize, detailSize) + 10f) {
                    Spacer(GlanceModifier.height(6.dp))
                    LinearProgressIndicator(progress, GlanceModifier.fillMaxWidth().height(4.dp),
                        widgetColor(R.color.widget_accent), widgetColor(R.color.widget_lavender))
                }
            }
            if (beacon.configured) {
                Spacer(GlanceModifier.width(12.dp))
                // Filled when there is something to fetch, tonal when a sync would find nothing new.
                RoundButton(phase == BeaconSyncPhase.RUNNING, text(R.string.widget_beacon_sync),
                    text(R.string.widget_beacon_syncing), actionRunCallback<SyncBeaconWidgetAction>(), button.dp,
                    strong = phase != BeaconSyncPhase.RUNNING && badge != BeaconBadge.SYNCED)
            }
        }
    }
}

@Composable
private fun StatusBadge(badge: BeaconBadge, stale: Boolean, side: Float) {
    val (background, foreground) = when {
        badge == BeaconBadge.FAILED -> R.color.widget_alert to R.color.widget_on_alert
        stale || badge == BeaconBadge.UNKNOWN -> R.color.widget_unread to R.color.widget_stale_text
        else -> R.color.widget_blue to R.color.widget_on_blue
    }
    val icon = when (badge) {
        BeaconBadge.SYNCED -> R.drawable.ic_widget_synced
        BeaconBadge.FAILED -> R.drawable.ic_widget_offline
        else -> R.drawable.ic_widget_beacon
    }
    Box(GlanceModifier.size(side.dp), contentAlignment = Alignment.Center) {
        Image(ImageProvider(R.drawable.widget_dot), null, GlanceModifier.size(side.dp),
            colorFilter = ColorFilter.tint(widgetColor(background)))
        Image(ImageProvider(icon), null, GlanceModifier.size((side * .55f).dp), colorFilter = ColorFilter.tint(widgetColor(foreground)))
    }
}

// ---- Shared pieces --------------------------------------------------------------------------

@Composable
private fun Card(kind: OrbitWidgetKind, tone: CardTone, description: String, horizontal: Dp, vertical: Dp = horizontal,
    content: @Composable () -> Unit) {
    Box(GlanceModifier.fillMaxSize().background(ImageProvider(tone.background)).appWidgetBackground()
        .cornerRadius(R.dimen.widget_outer_radius).clickable(actionStartActivity(widgetOpen(LocalContext.current, kind)))
        .semantics { contentDescription = description }.padding(horizontal = horizontal, vertical = vertical),
        contentAlignment = Alignment.CenterStart) { content() }
}

/** States without a value to show. "Out of range" never uses the outage wording or color. */
@Composable
private fun MessageCard(kind: OrbitWidgetKind, status: WidgetDishStatus, name: Int) {
    val size = LocalSize.current
    val scale = fontScale()
    val title = text(when (status) {
        WidgetDishStatus.LOADING -> R.string.widget_loading
        WidgetDishStatus.NOT_CONFIGURED -> R.string.widget_no_dish
        WidgetDishStatus.OUT_OF_RANGE -> R.string.widget_out_of_range
        else -> R.string.widget_no_reading
    })
    val detail = when (status) {
        WidgetDishStatus.LOADING -> null
        WidgetDishStatus.NOT_CONFIGURED -> text(R.string.widget_no_dish_detail)
        WidgetDishStatus.OUT_OF_RANGE -> text(R.string.widget_out_of_range_detail)
        else -> text(R.string.widget_no_reading_detail)
    }
    val short = size.height.value < 110f
    val narrow = size.width.value < 200f
    Card(kind, CardTone.NORMAL, listOfNotNull(text(name), title, detail).joinToString(". "), if (narrow) 14.dp else 18.dp,
        vertical = if (short) 6.dp else 14.dp) {
        Column(GlanceModifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
            if (status == WidgetDishStatus.LOADING) Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(GlanceModifier.size(24.dp), widgetColor(R.color.widget_accent))
                Spacer(GlanceModifier.width(12.dp))
                Label(title, 16, R.color.widget_text)
            } else {
                val button = size.height.value >= 28f + 48f + (if (narrow) 66f else 78f) * scale
                Label(title, if (short || narrow) 17 else 22, R.color.widget_text, strong = true, maxLines = if (short) 1 else 2)
                if (detail != null && !(narrow && button)) Label(detail, if (short) 13 else 15, R.color.widget_muted,
                    maxLines = if (short) (if (size.height.value >= 72f * scale) 2 else 1) else 3)
                if (button) {
                    Spacer(GlanceModifier.defaultWeight())
                    Box(GlanceModifier.height(48.dp).background(ImageProvider(R.drawable.widget_button))
                        .clickable(actionStartActivity(widgetOpen(LocalContext.current, kind))).padding(horizontal = 20.dp),
                        contentAlignment = Alignment.Center) {
                        Label(text(R.string.widget_open_app), 15, R.color.widget_on_accent, strong = true)
                    }
                }
            }
        }
    }
}

@Composable
private fun StaleCompact(kind: OrbitWidgetKind, data: OrbitWidgetData, at: Long, value: String, name: String, description: String) {
    val size = LocalSize.current
    Card(kind, CardTone.STALE, description, 14.dp) {
        Column(GlanceModifier.fillMaxSize()) {
            Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Label(lastReading(at, data.now), 13, CardTone.STALE.text, strong = true, maxLines = 3, modifier = GlanceModifier.defaultWeight())
                RefreshButton(data)
            }
            Spacer(GlanceModifier.defaultWeight())
            Label(value, widgetHeadlineSize(value, size.width.value - 28f, fontScale(), 30), CardTone.STALE.muted, strong = true)
            Label(name, 13, CardTone.STALE.muted)
        }
    }
}

@Composable
private fun StaleHeader(data: OrbitWidgetData, at: Long) {
    Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val narrow = LocalSize.current.width.value / fontScale() < 230f
        Label(lastReading(at, data.now), if (narrow) 13 else 18, CardTone.STALE.text, strong = true, maxLines = if (narrow) 3 else 2,
            modifier = GlanceModifier.defaultWeight())
        RefreshButton(data)
    }
}

@Composable
private fun ReadingHeader(data: OrbitWidgetData, at: Long, stale: Boolean, tone: CardTone, title: String) {
    Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Label(if (stale) lastReading(at, data.now) else title, 13, tone.muted, maxLines = if (stale) 2 else 1,
            modifier = GlanceModifier.defaultWeight())
        if (stale) RefreshButton(data) else Label(clock(at, data.now), 13, tone.muted)
    }
}

@Composable
private fun RefreshButton(data: OrbitWidgetData) = RoundButton(
    data.cache.refreshStartedAt?.let { data.now - it in 0..60_000L } == true,
    text(R.string.editorial_refresh), text(R.string.widget_refreshing), actionRunCallback<RefreshOrbitWidgetsAction>(), 48.dp)

@Composable
private fun RoundButton(busy: Boolean, label: String, busyLabel: String, action: Action, size: Dp,
    strong: Boolean = false) {
    val base = GlanceModifier.size(size).background(ImageProvider(
        if (strong) R.drawable.widget_round_button_strong else R.drawable.widget_round_button))
    Box(if (busy) base.semantics { contentDescription = busyLabel }
        else base.clickable(action).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        if (busy) CircularProgressIndicator(GlanceModifier.size(24.dp), widgetColor(R.color.widget_on_lavender))
        else Image(ImageProvider(R.drawable.ic_widget_refresh), null, GlanceModifier.size(24.dp),
            colorFilter = ColorFilter.tint(widgetColor(if (strong) R.color.widget_on_accent else R.color.widget_on_lavender)))
    }
}

@Composable
private fun Mask(bitmap: android.graphics.Bitmap, color: Int, modifier: GlanceModifier) = Image(ImageProvider(bitmap), null,
    modifier, contentScale = ContentScale.FillBounds, colorFilter = ColorFilter.tint(widgetColor(color)))

@Composable
private fun Label(text: String, size: Int, color: Int, strong: Boolean = false, maxLines: Int = 1,
    modifier: GlanceModifier = GlanceModifier) {
    Text(text, modifier = modifier, maxLines = maxLines, style = TextStyle(color = widgetColor(color), fontSize = size.sp,
        fontWeight = if (strong) FontWeight.Medium else FontWeight.Normal))
}

@Composable
private fun batteryText(reading: WidgetReading?): String? = reading?.batteryPercent?.let {
    text(if (reading.batteryCharging == true) R.string.widget_battery_charging else R.string.widget_battery, it)
}

@Composable private fun fontScale(): Float = LocalConfiguration.current.fontScale
@Composable private fun locale(): Locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
@Composable private fun text(id: Int, vararg args: Any): String = LocalContext.current.getString(id, *args)
@Composable private fun clock(at: Long, now: Long): String = widgetClock(at, now, text(R.string.widget_date_pattern), locale())

@Composable
private fun lastReading(at: Long, now: Long): String =
    if (widgetSameDay(at, now, ZoneId.systemDefault())) text(R.string.widget_last_reading_at, widgetTime(at))
    else text(R.string.widget_last_reading_on, widgetDate(at, text(R.string.widget_date_pattern), locale()), widgetTime(at))

@Composable
private fun offlineSince(reading: WidgetReading, now: Long): String =
    text(R.string.widget_since, clock(reading.offlineSince ?: reading.at, now))

@Composable
private fun dishCause(reading: WidgetReading): String = when (reading.state) {
    io.github.strongsand.lshell.core.model.DishState.UNKNOWN -> text(R.string.widget_cause_unknown)
    io.github.strongsand.lshell.core.model.DishState.SEARCHING -> text(R.string.widget_searching)
    else -> LocalContext.current.telemetryText(reading.state.displayName)
}

@Composable
private fun duration(ms: Long): String {
    val seconds = (ms + 500L) / 1_000L
    return when {
        seconds < 60L -> text(R.string.ui_duration_seconds_short, seconds.toInt())
        seconds < 3_600L -> text(R.string.ui_duration_minutes_seconds, (seconds / 60L).toInt(), (seconds % 60L).toInt())
        else -> text(R.string.ui_duration_hours_minutes, (seconds / 3_600L).toInt(), (seconds % 3_600L / 60L).toInt())
    }
}

/** Axis labels are rounded to the nearest hour, as in "13h". */
@Composable
private fun axisHour(at: Long): String = text(R.string.widget_axis_hour,
    String.format(Locale.ROOT, "%02d", Instant.ofEpochMilli(at + 30 * 60_000L).atZone(ZoneId.systemDefault()).hour))
