package io.github.strongsand.lshell

import io.github.strongsand.lshell.beacon.BeaconSampleSource
import io.github.strongsand.lshell.core.model.DishSignalQuality

enum class HistoricalMetric { POWER, LATENCY, LOSS, DOWNLOAD, UPLOAD, SIGNAL_QUALITY }
data class MetricHistoryPoint(val time: Long, val measurement: TrafficValue?)
data class MetricHistorySeries(val start: Long, val end: Long, val points: List<MetricHistoryPoint>,
    val coveredMs: Long, val plot: List<TrafficPlotPoint>) {
    val values get() = points.filter { it.time >= start }.mapNotNull { it.measurement?.value }
    val coveragePercent get() = if (end > start) coveredMs * 100.0 / (end - start) else 0.0
}

/** Optional metrics use the same per-second priority and bounded support as the traffic monitor. */
object MetricHistorySeriesBuilder {
    /** Time a point measures inside the period: its own support, cut by the next observation. */
    internal fun measuredMs(points: List<MetricHistoryPoint>, index: Int, start: Long, end: Long): Long {
        val point = points[index]
        val support = point.measurement?.supportMs ?: return 0L
        return (minOf(end, point.time + support, points.getOrNull(index + 1)?.time ?: end) -
            maxOf(start, point.time)).coerceAtLeast(0L)
    }

    fun build(rows: List<HistoryEntry>, metric: HistoricalMetric, start: Long, end: Long,
        limit: Int = 300): MetricHistorySeries {
        require(end >= start && limit > 0)
        fun reading(row: HistoryEntry): Float? = when (metric) {
            HistoricalMetric.POWER -> row.powerWatts
            HistoricalMetric.LATENCY -> row.latencyMs
            HistoricalMetric.LOSS -> row.dropPercent
            HistoricalMetric.DOWNLOAD -> row.downloadMbps
            HistoricalMetric.UPLOAD -> row.uploadMbps
            HistoricalMetric.SIGNAL_QUALITY -> DishSignalQuality.fromWire(row.signalQuality)?.percent
        }?.takeIf { it.isFinite() && when (metric) {
            HistoricalMetric.LOSS, HistoricalMetric.SIGNAL_QUALITY -> it in 0f..100f
            HistoricalMetric.LATENCY -> it > 0f
            HistoricalMetric.POWER -> it >= 0f
            HistoricalMetric.DOWNLOAD, HistoricalMetric.UPLOAD -> it >= 0f
        } }
        val isSignal = metric == HistoricalMetric.SIGNAL_QUALITY
        val kinds = if (isSignal) setOf("reading") else setOf("reading", "terminal_history", "beacon_history")
        val seconds = rows.asSequence().filter { it.timestamp >= start - 5_000 && it.timestamp < end && it.kind in kinds &&
                NativeHistoryContinuity.observes(it) }
            .groupBy { it.timestamp / 1_000 }.entries.sortedBy { it.key }
        val points = seconds.mapIndexed { index, (second, group) ->
                val following = seconds.getOrNull(index + 1)
                val row = if (isSignal) group.maxByOrNull { it.timestamp }?.takeIf { reading(it) != null }
                else group.sortedWith(NativeHistoryContinuity.priority).firstOrNull { reading(it) != null }
                MetricHistoryPoint(second * 1_000, row?.let {
                    TrafficValue(reading(it)!!.toDouble(),
                        if (it.source == BeaconSampleSource.BEACON) TrafficOrigin.BEACON else TrafficOrigin.LOCAL_PHONE,
                        NativeHistoryContinuity.support(it, second * 1_000, following?.key?.times(1_000),
                            following?.value) { next -> reading(next) != null })
                })
            }
        val covered = points.indices.sumOf { measuredMs(points, it, start, end) }
        val width = maxOf(1L, (end - start + limit - 1) / limit)
        val plot = mutableListOf<TrafficPlotPoint>()
        var previous: MetricHistoryPoint? = null
        points.filter { it.time >= start }.groupBy { (it.time - start) / width }.values.forEach { group ->
            var disconnected = false
            group.forEach { point ->
                val before = previous
                if (point.measurement == null || (before != null && (before.measurement == null ||
                        point.time > before.time + before.measurement.supportMs))) disconnected = true
                previous = point
            }
            val valid = group.filter { it.measurement != null }
            if (valid.isEmpty()) plot += TrafficPlotPoint(group.first().time, null, connect = false)
            else {
                // A gap inside a reduced bucket remains a break; reduction never fabricates continuity.
                if (disconnected && plot.lastOrNull()?.value != null)
                    plot += TrafficPlotPoint(group.first().time, null, connect = false)
                val values = valid.map { it.measurement!!.value }
                val origins = valid.map { it.measurement!!.origin }.distinct()
                plot += TrafficPlotPoint(valid[valid.size / 2].time, values.average(), values.min(), values.max(),
                    if (origins.size == 1) origins.single() else TrafficOrigin.MIXED, connect = !disconnected)
            }
        }
        return MetricHistorySeries(start, end, points, covered, plot)
    }
}
