package io.github.strongsand.lshell

import io.github.strongsand.lshell.core.model.DishState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal const val WIDGET_STALE_MS = 30 * 60_000L
internal const val WIDGET_MIN_UPDATE_MS = 60_000L
/** One lost poll is not "out of range"; the last reading stays until contact has failed this long. */
internal const val WIDGET_CONTACT_GRACE_MS = 60_000L

/** Destinations reuse the routes MainActivity already resolves; Home needs an explicit request token. */
internal enum class OrbitWidgetKind(val tab: String) {
    OBSTRUCTION("DISH"),
    NOW(AppLaunchNavigation.ROUTE_HOME),
    DROPS("HISTORY"),
    POWER(AppLaunchNavigation.ROUTE_HOME),
    SUMMARY(AppLaunchNavigation.ROUTE_HOME),
    BEACON("BEACON")
}

// ---- Dish state -----------------------------------------------------------------------------

internal enum class WidgetDishStatus { LOADING, NOT_CONFIGURED, NO_DATA, OUT_OF_RANGE, STALE, OFFLINE, CONNECTED }

/**
 * [readingAt] is the time of the metric being shown and [failureAt] the last time the phone could
 * not reach the dish. OFFLINE is an answer from the dish; OUT_OF_RANGE is the absence of one.
 */
internal fun widgetDishStatus(
    readingAt: Long?, connected: Boolean, failureAt: Long?, everRead: Boolean, now: Long
): WidgetDishStatus = when {
    !everRead && readingAt == null ->
        if (failureAt == null) WidgetDishStatus.LOADING else WidgetDishStatus.NOT_CONFIGURED
    failureAt != null && failureAt - (readingAt ?: Long.MIN_VALUE / 2) >= WIDGET_CONTACT_GRACE_MS ->
        WidgetDishStatus.OUT_OF_RANGE
    readingAt == null -> WidgetDishStatus.NO_DATA
    // A reading "from the future" means the clock moved: its age is unknown, so it is not current.
    now - readingAt > WIDGET_STALE_MS || readingAt - now > WIDGET_MIN_UPDATE_MS -> WidgetDishStatus.STALE
    !connected -> WidgetDishStatus.OFFLINE
    else -> WidgetDishStatus.CONNECTED
}

/**
 * Start of the current offline period. Continuity needs consecutive offline readings or a proven
 * run in the stored history; otherwise only the first offline reading is known.
 */
internal fun widgetOfflineSince(
    state: DishState, at: Long, previousAt: Long?, previousSince: Long?, provenStart: Long? = null
): Long? {
    if (state == DishState.CONNECTED) return null
    val continued = previousSince?.takeIf { previousAt != null && at - previousAt in 0..WIDGET_MIN_UPDATE_MS * 2 }
    return listOfNotNull(continued, provenStart?.takeIf { it <= at }, at).min()
}

// ---- Obstruction ----------------------------------------------------------------------------

/** Same 1/5/10% limits as the Antenna screen (AntennaFieldOfViewCard). */
internal enum class ObstructionLevel { CLEAR, CAUTION, HIGH, CRITICAL }

internal fun obstructionLevel(percent: Float?): ObstructionLevel? {
    val value = percent?.takeIf { it.isFinite() && it in 0f..100f } ?: return null
    return when {
        value >= 10f -> ObstructionLevel.CRITICAL
        value >= 5f -> ObstructionLevel.HIGH
        value >= 1f -> ObstructionLevel.CAUTION
        else -> ObstructionLevel.CLEAR
    }
}

internal fun validSkyGrid(rows: Int, columns: Int, values: List<Float>): Boolean =
    rows > 1 && columns > 1 && rows.toLong() * columns == values.size.toLong()

/**
 * Compass sector (0 = N, clockwise, 45 degrees each) that concentrates the blocked cells.
 * Null when nothing is blocked or the blocks surround the dish without a dominant side.
 */
internal fun blockedSector(cells: List<RevealSkyPoint>): Int? {
    val blocked = cells.filter { it.kind == SkyCellClass.BLOCKED }
    if (blocked.isEmpty()) return null
    val east = blocked.sumOf { it.east.toDouble() } / blocked.size
    val north = blocked.sumOf { it.north.toDouble() } / blocked.size
    if (sqrt(east * east + north * north) < 0.2) return null
    val degrees = (atan2(east, north) * 180.0 / PI + 360.0) % 360.0
    return (degrees / 45.0).roundToInt() % 8
}

// ---- Layout ---------------------------------------------------------------------------------

internal enum class ObstructionWidgetLayout { RING, WIDE, LARGE }

/** Decided from usable dp, never from launcher cell counts. Larger fonts need more height. */
internal fun obstructionWidgetLayout(width: Float, height: Float, fontScale: Float = 1f): ObstructionWidgetLayout {
    val extra = (fontScale - 1f).coerceAtLeast(0f)
    return when {
        width < 220f -> ObstructionWidgetLayout.RING
        height >= 250f + 90f * extra -> ObstructionWidgetLayout.LARGE
        else -> ObstructionWidgetLayout.WIDE
    }
}

/** Height of stacked single-line texts. Launchers clip what does not fit, so every size is budgeted. */
internal fun widgetLines(fontScale: Float, vararg sizes: Int): Float = sizes.sum() * 1.36f * fontScale

/** Average width of a text line, a little above Roboto's so that a match really fits. */
internal fun widgetTextWidth(text: String, size: Int, fontScale: Float): Float = text.length * size * 0.56f * fontScale

/** FULL, MEDIUM and SMALL are three tiles side by side; ROWS stacks one metric per line. */
internal enum class NowTiles(val title: Int, val value: Int, val unit: Int, val inset: Float) {
    FULL(13, 30, 13, 12f), MEDIUM(12, 24, 12, 8f), SMALL(12, 20, 0, 6f), ROWS(13, 13, 0, 0f);
    fun height(fontScale: Float): Float =
        if (this == ROWS) widgetLines(fontScale, title) * 3 else widgetLines(fontScale, title, value, unit) + inset * 2f
}

internal data class NowWidgetLayout(val tiles: NowTiles, val header: Boolean, val padding: Float, val headerSize: Int, val gap: Float) {
    fun tileHeight(height: Float, fontScale: Float): Float = height - padding * 2f -
        if (header) widgetLines(fontScale, headerSize).coerceAtLeast(20f) + gap else 0f
    fun slot(width: Float): Float = (width - padding * 2f - 16f) / 3f
    fun textInset(width: Float): Float = if (slot(width) < 100f) 8f else 14f
}

/** Width of a value with its unit beside it, as the SMALL tiles show it. */
private fun widgetValueWithUnit(value: String, fontScale: Float): Float =
    widgetTextWidth(value, NowTiles.SMALL.value, fontScale) + 3f + widgetTextWidth("Mbps", 11, fontScale)

/**
 * Picks the largest layout in which the three titles, values and units fit. None of them is ever
 * dropped: a number without "Download" or "Upload" does not say what it is. The header goes first.
 */
internal fun nowWidgetLayout(width: Float, height: Float, fontScale: Float, longestTitle: String, longestValue: String): NowWidgetLayout {
    val candidates = listOf(true, false).flatMap { header ->
        listOf(NowWidgetLayout(NowTiles.FULL, header, 16f, 18, 12f), NowWidgetLayout(NowTiles.FULL, header, 14f, 18, 8f),
            NowWidgetLayout(NowTiles.MEDIUM, header, 14f, 18, 8f), NowWidgetLayout(NowTiles.SMALL, header, 12f, 16, 6f),
            NowWidgetLayout(NowTiles.ROWS, header, 12f, 16, 6f))
    }
    return candidates.firstOrNull { layout ->
        layout.tileHeight(height, fontScale) >= layout.tiles.height(fontScale) && (layout.tiles == NowTiles.ROWS ||
            maxOf(widgetTextWidth(longestTitle, layout.tiles.title, fontScale),
                if (layout.tiles == NowTiles.SMALL) widgetValueWithUnit(longestValue, fontScale) else 0f) <=
            layout.slot(width) - layout.textInset(width) * 2f)
    } ?: NowWidgetLayout(NowTiles.ROWS, false, 8f, 16, 0f)
}

/** Height left for the power chart, at most as tall as the design proportion allows. Zero hides it. */
internal fun powerPlotHeight(width: Float, height: Float, padding: Float, valueSize: Int, timeBelow: Boolean, fontScale: Float): Float {
    val texts = widgetLines(fontScale, 14, valueSize) + if (timeBelow) widgetLines(fontScale, 12) else 0f
    val room = height - padding * 2f - texts - 8f
    return if (room < 20f) 0f else room.coerceAtMost(((width - padding * 2f) * .5f).coerceAtLeast(20f))
}

/** Optional texts join a line only when everything already on it keeps its place. */
internal fun widgetExtraFits(availableDp: Float, fontScale: Float, vararg texts: Pair<String, Int>): Boolean =
    texts.sumOf { (text, size) -> widgetTextWidth(text, size, fontScale).toDouble() } + 12.0 * (texts.size - 1) <= availableDp

/** The reading whose battery belongs beside a value read at [at]; null without a reported charge. */
internal fun WidgetCache.batteryReading(at: Long): WidgetReading? =
    reading?.takeIf { it.batteryPercent != null && kotlin.math.abs(it.at - at) <= WIDGET_STALE_MS }

/** Only headlines shrink to fit a narrow slot; body text keeps the system font size. */
internal fun widgetHeadlineSize(value: String, availableDp: Float, fontScale: Float, preferred: Int): Int =
    (availableDp / (value.length.coerceAtLeast(1) * 0.6f * fontScale.coerceAtLeast(0.85f)))
        .toInt().coerceIn(12, preferred)

/**
 * RemoteViews rejects updates whose bitmaps exceed 1.5 screens of ARGB pixels. Half of that budget
 * is shared by [layers] images across the two orientations the launcher asks for.
 */
internal fun widgetBitmapScale(
    widthPx: Int, heightPx: Int, layers: Int, screenWidthPx: Int, screenHeightPx: Int
): Float {
    val pixels = widthPx.toDouble() * heightPx
    if (pixels <= 0.0) return 1f
    val budget = screenWidthPx.toDouble() * screenHeightPx * 1.5 * 0.5 / (layers.coerceAtLeast(1) * 2)
    return sqrt(budget / pixels).coerceAtMost(1.0).toFloat()
}

// ---- Text -----------------------------------------------------------------------------------

internal fun widgetSameDay(at: Long, now: Long, zone: ZoneId): Boolean =
    Instant.ofEpochMilli(at).atZone(zone).toLocalDate() == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()

internal fun widgetTime(at: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT).format(Instant.ofEpochMilli(at).atZone(zone))

internal fun widgetDate(at: Long, datePattern: String, locale: Locale, zone: ZoneId = ZoneId.systemDefault()): String =
    DateTimeFormatter.ofPattern(datePattern, locale).format(Instant.ofEpochMilli(at).atZone(zone))

/** `HH:mm`, preceded by the date when the reading belongs to another day. */
internal fun widgetClock(at: Long, now: Long, datePattern: String, locale: Locale,
    zone: ZoneId = ZoneId.systemDefault()): String =
    if (widgetSameDay(at, now, zone)) widgetTime(at, zone)
    else "${widgetDate(at, datePattern, locale, zone)} ${widgetTime(at, zone)}"

internal fun widgetPercent(value: Float, locale: Locale): String =
    String.format(locale, if (value < 10f) "%.1f%%" else "%.0f%%", value)

/** Missing stays a dash; a measured zero stays zero. */
internal fun widgetNumber(value: Float?, locale: Locale): String = when {
    value == null || !value.isFinite() || value < 0f -> "—"
    value < 100f -> String.format(locale, "%.1f", value)
    else -> String.format(locale, "%.0f", value)
}

internal fun widgetWhole(value: Float?, locale: Locale): String =
    if (value == null || !value.isFinite() || value < 0f) "—" else String.format(locale, "%.0f", value)

// ---- Update throttle ------------------------------------------------------------------------

/** Monotonic clock in, wait out. Manual actions publish directly and do not consult it. */
internal class WidgetThrottle(private val intervalMs: Long = WIDGET_MIN_UPDATE_MS) {
    private var last: Long? = null
    @Synchronized fun remaining(now: Long): Long =
        last?.let { (intervalMs - (now - it)).coerceIn(0L, intervalMs) } ?: 0L
    @Synchronized fun mark(now: Long) { last = now }
}

// ---- Power trace ----------------------------------------------------------------------------

/** Averages per slot; a slot without samples stays null and breaks the line. */
internal fun powerTrace(samples: List<Pair<Long, Float>>, start: Long, end: Long, slots: Int = 60): List<Float?> {
    if (end <= start || slots <= 0) return emptyList()
    val sums = DoubleArray(slots)
    val counts = IntArray(slots)
    samples.forEach { (time, watts) ->
        if (time < start || time >= end || !watts.isFinite() || watts < 0f) return@forEach
        val slot = ((time - start) * slots / (end - start)).toInt().coerceIn(0, slots - 1)
        sums[slot] += watts.toDouble()
        counts[slot]++
    }
    return List(slots) { if (counts[it] == 0) null else (sums[it] / counts[it]).toFloat() }
}

/**
 * Visible range of the power chart. A scale from zero flattens a dish that varies a few watts, and
 * a pure min/max turns noise into peaks; the minimum span avoids both. Values are not changed.
 */
internal fun powerTraceRange(values: List<Float?>): ClosedFloatingPointRange<Float>? {
    val known = values.filterNotNull()
    if (known.isEmpty()) return null
    val low = known.min()
    val high = known.max()
    val span = maxOf(high - low, 5f, high * .2f)
    val start = ((low + high - span) / 2f).coerceAtLeast(0f)
    return start..(start + span)
}

internal data class TracePoint(val x: Float, val y: Float)

/** One list per run of consecutive slots with data, so a gap is never drawn over. */
internal fun powerTraceRuns(values: List<Float?>, width: Float, height: Float, stroke: Float): List<List<TracePoint>> {
    val range = powerTraceRange(values) ?: return emptyList()
    val runs = mutableListOf<MutableList<TracePoint>>()
    values.forEachIndexed { index, value ->
        if (value == null) return@forEachIndexed
        val point = TracePoint(stroke + index * (width - stroke * 2f) / (values.size - 1).coerceAtLeast(1),
            height - stroke - (value - range.start) / (range.endInclusive - range.start) * (height - stroke * 2f))
        if (index > 0 && values[index - 1] != null) runs.last() += point else runs += mutableListOf(point)
    }
    return runs
}

// ---- Beacon ---------------------------------------------------------------------------------

internal enum class BeaconSyncPhase { IDLE, RUNNING, SUCCESS, FAILED }

internal data class BeaconWidgetState(
    val configured: Boolean = false,
    /** Null means the count was never reported, which is different from zero pending records. */
    val pending: Long? = null,
    val pendingAt: Long? = null,
    /** This phone is the collector: another phone starts the sync, so there is nothing to press. */
    val hostActive: Boolean = false,
    val hostPending: Long? = null,
    val hostPendingAt: Long? = null,
    val phase: BeaconSyncPhase = BeaconSyncPhase.IDLE,
    val phaseAt: Long? = null,
    val processed: Long = 0L,
    val total: Long = 0L,
    val imported: Int = 0
)

internal enum class BeaconBadge { PENDING, SYNCED, FAILED, UNKNOWN }

/** Icon of the Beacon widget. "Synced" needs a count of zero or a finished sync, never a missing count. */
internal fun beaconBadge(phase: BeaconSyncPhase, linked: Boolean, pending: Long?): BeaconBadge = when {
    !linked -> BeaconBadge.UNKNOWN
    phase == BeaconSyncPhase.FAILED -> BeaconBadge.FAILED
    phase == BeaconSyncPhase.SUCCESS -> BeaconBadge.SYNCED
    phase == BeaconSyncPhase.RUNNING -> BeaconBadge.PENDING
    pending == null -> BeaconBadge.UNKNOWN
    pending == 0L -> BeaconBadge.SYNCED
    else -> BeaconBadge.PENDING
}

internal const val BEACON_SYNC_LIMIT_MS = 10 * 60_000L

/** A process killed mid-sync must not leave the widget spinning, and a newer count replaces an old result. */
internal fun beaconSyncPhase(state: BeaconWidgetState, now: Long): BeaconSyncPhase {
    val at = state.phaseAt ?: return BeaconSyncPhase.IDLE
    return when (state.phase) {
        BeaconSyncPhase.IDLE -> BeaconSyncPhase.IDLE
        BeaconSyncPhase.RUNNING ->
            if (now - at in 0..BEACON_SYNC_LIMIT_MS) BeaconSyncPhase.RUNNING else BeaconSyncPhase.FAILED
        else -> if ((state.pendingAt ?: 0L) > at + WIDGET_MIN_UPDATE_MS) BeaconSyncPhase.IDLE else state.phase
    }
}
