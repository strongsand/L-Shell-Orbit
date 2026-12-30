package io.github.strongsand.lshell

import java.util.Locale
import kotlin.math.floor

/** Periods of the energy card. One-second detail is kept for one day, so no window goes beyond it. */
internal object EnergyWindow {
    const val DEFAULT_MINUTES = 60
    const val MAX_MINUTES = 24 * 60
    /** Below this the card says that part of the period was not measured. */
    const val PARTIAL_BELOW_PERCENT = 90.0
    val presets = listOf(5, 15, 30, 60, 120, 720, 1_440)

    /** Typed amount to minutes; null when it is not a whole number inside the last 24 hours. */
    fun customMinutes(text: String, hours: Boolean): Int? {
        val amount = text.trim().takeIf { it.length in 1..4 }?.toIntOrNull() ?: return null
        return (if (hours) amount * 60 else amount).takeIf { it in 1..MAX_MINUTES }
    }

    /** Short windows follow every history answer; long ones read up to 86,400 rows. */
    fun refreshMs(minutes: Int): Long = when {
        minutes <= 30 -> 5_000L
        minutes <= 120 -> 30_000L
        else -> 60_000L
    }
}

/** Every figure is null when nothing was measured: an empty window is not a window of 0 Wh. */
internal data class EnergyWindowUsage(val series: MetricHistorySeries, val wattHours: Double?,
    val averageWatts: Double?, val minimumWatts: Double?, val peakWatts: Double?, val peakAt: Long?) {
    val measuredMs get() = series.coveredMs
    val coveragePercent get() = series.coveragePercent
    val partial get() = coveragePercent < EnergyWindow.PARTIAL_BELOW_PERCENT
}

internal object EnergyWindowCalculator {
    /**
     * Energy of [start, end) from the same points and bounded support the power chart draws. Each
     * reading counts only for its own support, up to the next observation. Nothing joins two
     * readings across a gap, and the average is over measured time, not over the whole window.
     */
    fun calculate(rows: List<HistoryEntry>, start: Long, end: Long): EnergyWindowUsage {
        // Status polls never carry input power, so their silence does not end a power reading.
        val observations = rows.filter { it.kind != "reading" || it.powerWatts != null }
        val series = MetricHistorySeriesBuilder.build(observations, HistoricalMetric.POWER, start, end)
        var wattMs = 0.0
        var minimum = Double.POSITIVE_INFINITY
        var peak = Double.NEGATIVE_INFINITY
        var peakAt = 0L
        series.points.forEachIndexed { index, point ->
            val watts = point.measurement?.value ?: return@forEachIndexed
            val measured = MetricHistorySeriesBuilder.measuredMs(series.points, index, start, end)
            if (measured <= 0L) return@forEachIndexed
            wattMs += watts * measured
            if (watts < minimum) minimum = watts
            if (watts > peak) { peak = watts; peakAt = maxOf(start, point.time) }
        }
        if (series.coveredMs <= 0L) return EnergyWindowUsage(series, null, null, null, null, null)
        return EnergyWindowUsage(series, wattMs / 3_600_000.0, wattMs / series.coveredMs, minimum, peak, peakAt)
    }
}

/** Two decimals under 10 Wh, where a five-minute window lives; kWh from 1,000 Wh. */
internal fun energyAmount(wattHours: Double, locale: Locale = Locale.getDefault()): String = when {
    wattHours < 9.995 -> String.format(locale, "%.2f Wh", wattHours)
    wattHours < 999.95 -> String.format(locale, "%.1f Wh", wattHours)
    else -> String.format(locale, "%.2f kWh", wattHours / 1_000.0)
}

/** Rounded down, so a window with a missing second is never shown as complete. */
internal fun energyCoverage(percent: Double): String =
    if (percent > 0.0 && percent < 1.0) "<1%" else "${floor(percent).toInt()}%"
