package io.github.strongsand.lshell

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToLong

data class ReportMetric(
    val count: Int,
    val minimum: Float,
    val maximum: Float,
    val average: Float,
    val median: Float,
    val p95: Float,
    val minimumAt: Long,
    val maximumAt: Long
)

data class ReportInterruption(
    val start: Long,
    val end: Long,
    val reason: String,
    val resolved: Boolean
) { val durationMs: Long get() = (end - start).coerceAtLeast(0L) }

data class ReportMoment(val timestamp: Long, val title: String, val detail: String = "")

enum class ReportBucketOrigin { NONE, LOCAL, BEACON, MIXED }

data class ReportChartBucket(
    val start: Long,
    val end: Long,
    val value: Float?,
    val sampleCount: Int,
    val localCount: Int,
    val beaconCount: Int
) {
    val origin: ReportBucketOrigin
        get() = when {
            sampleCount == 0 -> ReportBucketOrigin.NONE
            localCount > 0 && beaconCount > 0 -> ReportBucketOrigin.MIXED
            beaconCount > 0 -> ReportBucketOrigin.BEACON
            else -> ReportBucketOrigin.LOCAL
        }
}

data class ReportChartCoverage(val filled: Int, val total: Int) {
    val percent: Float get() = if (total == 0) 0f else filled.toFloat() / total * 100f
}

internal fun reportChartCoverage(values: List<ReportChartBucket>) = ReportChartCoverage(
    filled = values.count { it.value?.isFinite() == true },
    total = values.size
)

data class DailyReport(
    val start: Long,
    val end: Long,
    val createdAt: Long,
    val summary: String,
    val monitoredMs: Long,
    val onlineMs: Long,
    val offlineMs: Long,
    val availabilityPercent: Float?,
    val sampleCount: Int,
    val trafficDownload: ReportMetric?,
    val trafficUpload: ReportMetric?,
    val latency: ReportMetric?,
    val latencyAbove100Ms: Long,
    val packetLoss: ReportMetric?,
    val packetLossPeriods: Int,
    val packetLossDurationMs: Long,
    val obstruction: ReportMetric?,
    val interruptions: List<ReportInterruption>,
    val alerts: List<ReportMoment>,
    val hardwareEvents: List<ReportMoment>,
    val timeline: List<ReportMoment>,
    val latencyChart: List<ReportChartBucket>,
    val lossChart: List<ReportChartBucket>,
    val obstructionChart: List<ReportChartBucket>,
    val trafficChart: List<ReportChartBucket>,
    val formatVersion: Int = CURRENT_REPORT_FORMAT,
    val dishTelemetry: DishTelemetryReport? = null,
    /**
     * Time without data after the phone lost the dish. Null identifies a report made when that time
     * still counted as an interruption; it keeps its original numbers.
     */
    val outOfRange: List<ReportInterruption>? = null,
    /** Null in a report made before antennas had profiles, or without an identified dish. */
    val dishId: String? = null
)

/** Stored labels, translated only for display. */
internal object ReportLabels {
    const val LINK_LOST = "Starlink sem conexão"
    const val LINK_RESTORED = "Conexão da Starlink restaurada"
    const val OUT_OF_RANGE = "Antena fora de alcance"
}

data class DishTelemetryReport(
    val snr: List<ReportChartBucket>,
    val batteryCharge: List<ReportChartBucket>,
    val batteryTemperature: List<ReportChartBucket>,
    val batteryCharging: List<ReportChartBucket>,
    val consumption: List<ReportChartBucket>,
    val consumptionWh: Double?,
    val consumptionSeconds: Int
)

internal fun dishTelemetryReport(entries: List<HistoryEntry>, start: Long, end: Long): DishTelemetryReport? {
    fun series(read: (HistoryEntry) -> Float?): List<ReportChartBucket> {
        val rows = entries.asSequence().filter { it.timestamp in start until end && read(it)?.isFinite() == true }
            .distinctBy { it.timestamp / 1_000L }.toList()
        return if (rows.isEmpty()) emptyList() else aggregateReportChart(rows, start, end) { read(it)!! }
    }
    val consumption = entries.asSequence().filter { it.timestamp in start until end }
        .mapNotNull { row -> row.consumptionWatts?.takeIf { it.isFinite() && it >= 0f }
            ?.let { row.timestamp / 1_000L to it } }.distinctBy { it.first }.toList()
    val result = DishTelemetryReport(
        series { it.signalQuality?.times(10f) },
        series { it.batteryPercent },
        series { it.batteryTemperatureC },
        series { it.batteryCharging?.let { charging -> if (charging) 100f else 0f } },
        series { it.consumptionWatts },
        consumption.takeIf { it.isNotEmpty() }?.sumOf { it.second.toDouble() }?.div(3600.0),
        consumption.size
    )
    return result.takeIf { listOf(it.snr, it.batteryCharge, it.batteryTemperature, it.batteryCharging, it.consumption).any { series -> series.isNotEmpty() } }
}

internal const val CURRENT_REPORT_FORMAT = 2
internal const val REPORT_CHART_BUCKETS = 48

object DailyReportGenerator {
    fun generate(context: Context, start: Long, end: Long, scope: AntennaScope): DailyReport {
        val entries = HistoryStore(context).use { it.between(start, end, scope) }
        return generate(entries, start, end, System.currentTimeMillis()).copy(dishId = scope.dishId)
    }

    /** [now] tells how much detail retention has already reduced; the default is a report made on time. */
    internal fun generate(entries: List<HistoryEntry>, start: Long, end: Long, now: Long = end): DailyReport {
        // UNREACHABLE is a collector without contact, not an answer from the dish.
        val heard = entries.filter { it.dishState != "UNREACHABLE" }
        val samples = heard.filter { it.kind == "reading" || it.kind == "beacon_history" ||
            (it.kind == "terminal_history" && (it.consumptionWatts == null ||
                it.downloadMbps.isFinite() || it.uploadMbps.isFinite() || it.latencyMs.isFinite() ||
                it.dropPercent.isFinite() || it.powerWatts != null)) }
            .distinctBy { it.timestamp / 1_000L }
        val stateReadings = heard.filter { it.kind == "reading" ||
            (it.kind == "beacon_history" && it.dishState != null) }
        val events = entries.filter { it.kind == "event" }.sortedBy { it.timestamp }
            .map { it to HistoryEventCodec.parse(it.label) }
        val interruptions = interruptions(heard, start, end, now)
        val coverage = observedCoverage(samples.map { it.timestamp }, now)
        val outOfRange = outOfRange(events, coverage, end)
        val offlineMs = interruptions.sumOf { it.durationMs }
        val onlineMs = (coverage.sumOf { it.second - it.first } - offlineMs).coerceAtLeast(0L)
        val monitoredMs = (onlineMs + offlineMs).coerceAtMost((end - start).coerceAtLeast(0L))
        val availability = if (monitoredMs > 0L)
            onlineMs.toDouble().div(monitoredMs).times(100.0).coerceIn(0.0, 100.0).toFloat() else null

        // These are traffic samples from the terminal, not speed-test capacity. Zero values are
        // excluded so an idle connection is never presented as the day's "minimum speed".
        val down = metric(samples.filter { it.downloadMbps.isFinite() && it.downloadMbps > 0f }
            .map { it.timestamp to it.downloadMbps })
        val up = metric(samples.filter { it.uploadMbps.isFinite() && it.uploadMbps > 0f }
            .map { it.timestamp to it.uploadMbps })
        val latencySamples = samples.filter { it.latencyMs.isFinite() && it.latencyMs > 0f }
        val latency = metric(latencySamples.map { it.timestamp to it.latencyMs })
        val lossSamples = samples.filter { it.dropPercent.isFinite() && it.dropPercent >= 0f }
        val loss = metric(lossSamples.map { it.timestamp to it.dropPercent })
        val obstruct = metric(stateReadings.filter { it.obstructionPercent.isFinite() }
            .map { it.timestamp to it.obstructionPercent.coerceAtLeast(0f) })

        val highLoss = lossSamples.filter { it.dropPercent >= 1f }
        val lossMoments = highLoss.groupByContiguous().map { period ->
            val peak = period.maxBy { it.dropPercent }
            ReportMoment(peak.timestamp, "Perda elevada de pacotes", "${one(peak.dropPercent)}%")
        }
        // Both lists are in time order, so each alert only advances through its own resolutions.
        val resolutions = events.filter { it.second.type == CanonicalHistoryEventType.ALERT_RESOLVED }
            .groupBy({ it.second.alertKey }, { it.first })
        val nextResolution = HashMap<String, Int>()
        val alerts = events
            .filter { it.second.type == CanonicalHistoryEventType.ALERT_RAISED }.map { (alert, parsed) ->
                val candidates = resolutions[parsed.alertKey].orEmpty()
                var next = nextResolution[parsed.alertKey] ?: 0
                while (next < candidates.size && candidates[next].timestamp < alert.timestamp) next++
                nextResolution[parsed.alertKey] = next
                val resolved = candidates.getOrNull(next)
                ReportMoment(alert.timestamp, parsed.payload, resolved?.let {
                    "Resolvido após ${durationText(it.timestamp - alert.timestamp)}"
                } ?: "Sem resolução registrada")
            }
        val hardware = (hardwareEvents(stateReadings) +
            events.filter { it.second.type == CanonicalHistoryEventType.POWER_OFF }
                .map { (event, _) -> ReportMoment(event.timestamp, event.label) }).sortedBy { it.timestamp }
        val timeline = buildList {
            interruptions.forEach {
                add(ReportMoment(it.start, ReportLabels.LINK_LOST, durationText(it.durationMs)))
                if (it.resolved) add(ReportMoment(it.end, ReportLabels.LINK_RESTORED, "Falha durou ${durationText(it.durationMs)}"))
            }
            addAll(alerts)
            addAll(hardware)
            addAll(lossMoments)
            events.filter { it.second.type == CanonicalHistoryEventType.EXTREME_TEST }.forEach { (it, _) ->
                add(ReportMoment(it.timestamp, "Teste Extremo", it.label.substringAfter(": ", "Concluído")))
            }
            down?.let { add(ReportMoment(it.maximumAt, "Maior tráfego de download observado", "${one(it.maximum)} Mbps")) }
            latency?.takeIf { it.maximum >= 100f }?.let {
                add(ReportMoment(it.maximumAt, "Pico de latência", "${one(it.maximum)} ms"))
            }
            obstruct?.takeIf { it.maximum >= 0.1f }?.let {
                add(ReportMoment(it.maximumAt, "Maior obstrução", "${one(it.maximum)}%"))
            }
        }.distinctBy { Triple(it.timestamp, it.title, it.detail) }.sortedBy { it.timestamp }

        val summary = when {
            samples.isEmpty() -> "Não houve dados suficientes neste período"
            availability == null -> "O período teve monitoramento parcial"
            availability >= 99.9f && interruptions.isEmpty() && alerts.isEmpty() ->
                "Conexão estável durante o período monitorado"
            availability >= 99f -> "Conexão estável, com pequenas interrupções"
            availability >= 95f -> "Foram detectadas interrupções relevantes"
            else -> "A conexão apresentou instabilidade no período monitorado"
        }
        return DailyReport(
            start, end, System.currentTimeMillis(), summary, monitoredMs, onlineMs, offlineMs,
            availability, samples.size, down, up, latency,
            latencySamples.count { it.latencyMs > 100f } * 1_000L,
            loss, contiguousPeriods(highLoss.map { it.timestamp }), highLoss.size * 1_000L,
            obstruct, interruptions, alerts, hardware, timeline,
            chart(samples.filter { it.latencyMs.isFinite() && it.latencyMs > 0f }, start, end) { it.latencyMs },
            chart(lossSamples, start, end) { it.dropPercent },
            chart(stateReadings.filter { it.obstructionPercent.isFinite() }, start, end) { it.obstructionPercent },
            chart(samples.filter { it.downloadMbps.isFinite() }, start, end) { it.downloadMbps },
            dishTelemetry = dishTelemetryReport(entries, start, end), outOfRange = outOfRange
        )
    }

    private fun metric(values: List<Pair<Long, Float>>): ReportMetric? {
        if (values.isEmpty()) return null
        val sorted = values.sortedBy { it.second }
        fun q(fraction: Float): Float = sorted[((sorted.lastIndex * fraction).roundToLong().toInt())
            .coerceIn(0, sorted.lastIndex)].second
        val min = sorted.first()
        val max = sorted.last()
        return ReportMetric(values.size, min.second, max.second,
            values.sumOf { it.second.toDouble() }.div(values.size).toFloat(), q(.5f), q(.95f),
            min.first, max.first)
    }

    /** Same rule as the home-screen widgets: only answers from the dish can prove an outage. */
    private fun interruptions(heard: List<HistoryEntry>, start: Long, end: Long, now: Long): List<ReportInterruption> {
        val drops = WidgetDropAccumulator(start, end) { time -> HistoryRetention.contiguityMs(now - time) }
        heard.sortedBy { it.timestamp }.forEach {
            drops.add(it.timestamp, it.kind, it.dishState, it.dropPercent.takeIf(Float::isFinite))
        }
        val spans = drops.finish().spans
        return spans.mapIndexedNotNull { index, span ->
            if (!span.down) null
            else ReportInterruption(span.start, span.end, ReportLabels.LINK_LOST, index < spans.lastIndex)
        }
    }

    /**
     * Leaving home is not an outage. What remains between losing and reaching the dish again, once
     * the native buffer or a Beacon filled its part, is time without data.
     */
    private fun outOfRange(events: List<Pair<HistoryEntry, ParsedHistoryEvent>>, coverage: List<Pair<Long, Long>>,
        reportEnd: Long): List<ReportInterruption> {
        val result = mutableListOf<ReportInterruption>()
        var until = Long.MIN_VALUE
        // Events and coverage are in time order: neither position ever moves back.
        var next = 0
        var heard = 0
        events.forEachIndexed { index, (event, parsed) ->
            if (event.timestamp < until || parsed.type != CanonicalHistoryEventType.CONNECTION_LOST) return@forEachIndexed
            next = maxOf(next, index + 1)
            while (next < events.size && events[next].second.type != CanonicalHistoryEventType.CONNECTION_RESTORED) next++
            val recovery = events.getOrNull(next)?.first
            until = recovery?.timestamp ?: reportEnd
            var from = event.timestamp
            fun add(to: Long, resolved: Boolean) {
                if (to - from >= WidgetDropAccumulator.CONTIGUOUS_MS)
                    result += ReportInterruption(from, to, ReportLabels.OUT_OF_RANGE, resolved)
            }
            while (heard < coverage.size && coverage[heard].second <= from) heard++
            var piece = heard
            while (piece < coverage.size && coverage[piece].first < until) {
                val (heardFrom, heardTo) = coverage[piece++]
                if (heardTo > from) { add(heardFrom, true); from = maxOf(from, heardTo) }
            }
            add(until, recovery != null)
        }
        return result
    }

    private fun hardwareEvents(readings: List<HistoryEntry>): List<ReportMoment> {
        val result = mutableListOf<ReportMoment>()
        var previousUptime: Long? = null
        var previousEthernet: Int? = null
        readings.sortedBy { it.timestamp }.forEach { entry ->
            val uptime = entry.uptimeSeconds
            if (uptime != null && previousUptime != null && uptime + 60L < previousUptime!!)
                result += ReportMoment(entry.timestamp, "Dishy reiniciada")
            if (uptime != null) previousUptime = uptime
            val ethernet = entry.ethernetMbps
            if (ethernet != null && previousEthernet != null && ethernet != previousEthernet)
                result += ReportMoment(entry.timestamp, "Velocidade Ethernet alterada", "$ethernet Mbps")
            if (ethernet != null) previousEthernet = ethernet
        }
        return result
    }

    /** Time supported by samples, one piece per sample. */
    private fun observedCoverage(timestamps: List<Long>, now: Long): List<Pair<Long, Long>> {
        val times = timestamps.distinctBy { it / 1_000L }.sorted()
        return times.mapIndexed { index, time ->
            val gap = if (index < times.lastIndex) times[index + 1] - time else 1_000L
            time to time + if (gap in 0L..HistoryRetention.contiguityMs(now - time)) gap.coerceAtLeast(1_000L) else 1_000L
        }
    }

    private fun contiguousPeriods(timestamps: List<Long>): Int {
        val sorted = timestamps.distinctBy { it / 1_000L }.sorted()
        if (sorted.isEmpty()) return 0
        return 1 + sorted.zipWithNext().count { (a, b) -> b - a > 5_000L }
    }

    private fun List<HistoryEntry>.groupByContiguous(): List<List<HistoryEntry>> {
        if (isEmpty()) return emptyList()
        val groups = mutableListOf<MutableList<HistoryEntry>>()
        sortedBy { it.timestamp }.forEach { entry ->
            val current = groups.lastOrNull()
            if (current == null || entry.timestamp - current.last().timestamp > 5_000L)
                groups += mutableListOf(entry)
            else current += entry
        }
        return groups
    }

    private fun chart(
        entries: List<HistoryEntry>,
        start: Long,
        end: Long,
        value: (HistoryEntry) -> Float
    ): List<ReportChartBucket> = aggregateReportChart(entries, start, end, value)
}

internal fun aggregateReportChart(
    entries: List<HistoryEntry>,
    start: Long,
    end: Long,
    value: (HistoryEntry) -> Float
): List<ReportChartBucket> {
            val width = ((end - start).coerceAtLeast(REPORT_CHART_BUCKETS.toLong()) /
            REPORT_CHART_BUCKETS).coerceAtLeast(1L)
        val last = REPORT_CHART_BUCKETS - 1
        val sums = DoubleArray(REPORT_CHART_BUCKETS)
        val counts = IntArray(REPORT_CHART_BUCKETS)
        val local = IntArray(REPORT_CHART_BUCKETS)
        val beacon = IntArray(REPORT_CHART_BUCKETS)
        for (entry in entries) {
            val reading = value(entry)
            if (!reading.isFinite() || entry.timestamp < start) continue
            val index = ((entry.timestamp - start) / width).coerceAtMost(last.toLong()).toInt()
            // The last bucket takes the remainder of the division, up to the exact end.
            if (index == last && entry.timestamp >= end) continue
            sums[index] += reading.toDouble()
            counts[index]++
            when (entry.source) {
                io.github.strongsand.lshell.beacon.BeaconSampleSource.LOCAL_PHONE -> local[index]++
                io.github.strongsand.lshell.beacon.BeaconSampleSource.BEACON -> beacon[index]++
            }
        }
        return List(REPORT_CHART_BUCKETS) { index ->
            val from = start + index * width
            ReportChartBucket(
                start = from,
                end = if (index == last) end else from + width,
                value = if (counts[index] == 0) null else (sums[index] / counts[index]).toFloat(),
                sampleCount = counts[index],
                localCount = local[index],
                beaconCount = beacon[index]
            )
        }
}

private fun one(value: Float) = String.format(java.util.Locale.getDefault(), "%.1f", value)
private fun durationText(ms: Long): String = when {
        ms < 60_000L -> "${ms / 1_000L} s"
        ms < 3_600_000L -> "${ms / 60_000L} min ${ms / 1_000L % 60L} s"
        else -> "${ms / 3_600_000L} h ${ms / 60_000L % 60L} min"
}

class DailyReportStore internal constructor(private val directory: File, private val context: Context? = null) {
    constructor(context: Context) : this(File(context.filesDir, "daily_reports"), context.applicationContext)

    init { context?.let(BackupGate::ensureRecovered); directory.mkdirs() }

    fun save(report: DailyReport) = synchronized(BackupGate.monitor) {
        if (frozenFile(report.end, report.dishId).exists()) return@synchronized
        write(report)
        context?.let { app ->
            runCatching { ReportArchiveSchedule.enqueue(app, report.end, report.dishId) }
                .onFailure { ReportArchivePreferences(app).failed() }
        }
    }

    private fun write(report: DailyReport) {
        val name = reportFileName(report.end, report.dishId)
        val destination = File(directory, "$name.json")
        val temporary = File(directory, "$name.tmp")
        temporary.writeText(report.toJson().toString())
        if (!temporary.renameTo(destination)) {
            destination.writeText(temporary.readText())
            temporary.delete()
        }
        staleFile(report.end, report.dishId).delete()
    }

    fun get(end: Long, dishId: String? = null): DailyReport? = runCatching {
        File(directory, "${reportFileName(end, dishId)}.json").takeIf { it.exists() }?.readText()?.let {
            reportFromJson(JSONObject(it))
        }
    }.getOrNull()

    fun all(scope: AntennaScope = AntennaScope.All): List<DailyReport> = directory.listFiles { file ->
        file.name.startsWith("report_") && file.extension == "json"
    }.orEmpty().mapNotNull { runCatching { reportFromJson(JSONObject(it.readText())) }.getOrNull() }
        .filter { scope.includes(it.dishId) }.sortedByDescending { it.end }

    /** [dishIds] limits it to the dishes of the new rows. A null in it may be a linked dish, so it limits nothing. */
    fun markStaleForRange(start: Long, endExclusive: Long, dishIds: Set<String?>? = null) = synchronized(BackupGate.monitor) {
        if (endExclusive <= start) return@synchronized
        affectedReports(all(), start, endExclusive)
            .filter { dishIds == null || null in dishIds || it.dishId in dishIds }
            .filterNot { frozenFile(it.end, it.dishId).exists() }
            .forEach { staleFile(it.end, it.dishId).writeText("beacon_history") }
    }

    fun isStale(report: DailyReport): Boolean =
        !frozenFile(report.end, report.dishId).exists() && (report.formatVersion < CURRENT_REPORT_FORMAT ||
            // A report closed under the previous outage rule is not rewritten with the current one.
            report.outOfRange != null && staleFile(report.end, report.dishId).exists())

    fun refreshIfStale(end: Long, dishId: String? = null, generator: (start: Long, end: Long) -> DailyReport): DailyReport? {
        val existing = get(end, dishId) ?: return null
        if (frozenFile(end, dishId).exists()) return existing
        val refreshed = refreshReportIfStale(existing, isStale(existing), generator)
        if (refreshed !== existing) save(refreshed)
        return refreshed
    }

    fun prune(keepHistory: Boolean, retentionDays: Int?) = synchronized(BackupGate.monitor) {
        val reports = all()
        if (!keepHistory) reports.filter { it.end != reports.first().end }.forEach(::delete)
        else if (retentionDays != null) {
            val cutoff = System.currentTimeMillis() - retentionDays * 86_400_000L
            reports.filter { it.end < cutoff }.forEach(::delete)
        }
    }

    fun remove(scope: AntennaScope) = synchronized(BackupGate.monitor) { all(scope).forEach(::delete) }

    /**
     * The user said the reports without a dish belong to [dishId]. Their numbers stay as they were.
     * When the dish already has a report of the same day, both parts are read again as one, and the
     * old ones leave only if nothing they had measured is missing from it.
     */
    fun attributeLegacy(dishId: String, generator: (start: Long, end: Long) -> DailyReport) = synchronized(BackupGate.monitor) {
        all(AntennaScope.Legacy).forEach { old ->
            val known = get(old.end, dishId)
            if (known == null) {
                val frozen = frozenFile(old.end, null).takeIf { it.exists() }?.readText()
                val stale = staleFile(old.end, null).takeIf { it.exists() }?.readText()
                write(old.copy(dishId = dishId)) // Same report, so nothing new to archive.
                frozen?.let { frozenFile(old.end, dishId).writeText(it) }
                stale?.let { staleFile(old.end, dishId).writeText(it) }
                delete(old)
            } else if (!frozenFile(old.end, null).exists() && !frozenFile(old.end, dishId).exists()) {
                val joined = generator(minOf(old.start, known.start), old.end)
                if (joined.monitoredMs >= maxOf(old.monitoredMs, known.monitoredMs)) { save(joined.copy(dishId = dishId)); delete(old) }
            }
        }
    }

    private fun delete(report: DailyReport) {
        File(directory, "${reportFileName(report.end, report.dishId)}.json").delete()
        staleFile(report.end, report.dishId).delete()
        frozenFile(report.end, report.dishId).delete()
    }

    private fun frozenFile(end: Long, dishId: String?) = File(directory, "${reportFileName(end, dishId)}.snapshot")
    private fun staleFile(end: Long, dishId: String?) = File(directory, "${reportFileName(end, dishId)}.stale")
}

/** Unchanged for the reports that existed before profiles. The digest keeps any dish id a valid file name. */
internal fun reportFileName(end: Long, dishId: String?): String =
    "report_$end" + dishId?.let { "_" + backupHash(it.toByteArray(Charsets.UTF_8)).take(16) }.orEmpty()

internal fun reportRangesOverlap(reportStart: Long, reportEnd: Long, dataStart: Long, dataEnd: Long): Boolean =
    reportStart < dataEnd && dataStart < reportEnd

internal fun affectedReports(reports: List<DailyReport>, dataStart: Long, dataEnd: Long): List<DailyReport> =
    reports.filter { reportRangesOverlap(it.start, it.end, dataStart, dataEnd) }

internal fun refreshReportIfStale(
    report: DailyReport,
    stale: Boolean,
    generator: (start: Long, end: Long) -> DailyReport
): DailyReport = if (stale || report.formatVersion < CURRENT_REPORT_FORMAT)
    generator(report.start, report.end) else report

internal fun DailyReport.toJson() = JSONObject().apply {
    put("formatVersion", formatVersion)
    dishId?.let { put("dishId", it) }
    put("start", start); put("end", end); put("created", createdAt); put("summary", summary)
    put("monitored", monitoredMs); put("online", onlineMs); put("offline", offlineMs)
    put("availability", availabilityPercent ?: JSONObject.NULL); put("samples", sampleCount)
    put("down", trafficDownload?.toJson() ?: JSONObject.NULL)
    put("up", trafficUpload?.toJson() ?: JSONObject.NULL)
    put("latency", latency?.toJson() ?: JSONObject.NULL); put("latencyHigh", latencyAbove100Ms)
    put("loss", packetLoss?.toJson() ?: JSONObject.NULL); put("lossPeriods", packetLossPeriods)
    put("lossDuration", packetLossDurationMs); put("obstruction", obstruction?.toJson() ?: JSONObject.NULL)
    put("interruptions", JSONArray().apply { interruptions.forEach { put(it.toJson()) } })
    put("alerts", momentsToJson(alerts)); put("hardware", momentsToJson(hardwareEvents))
    put("timeline", momentsToJson(timeline)); put("latencyChart", chartToJson(latencyChart))
    put("lossChart", chartToJson(lossChart)); put("obstructionChart", chartToJson(obstructionChart))
    put("trafficChart", chartToJson(trafficChart))
    outOfRange?.let { ranges -> put("outOfRange", JSONArray().apply { ranges.forEach { put(it.toJson()) } }) }
    dishTelemetry?.let {
        put("dishTelemetry", JSONObject().put("snr", chartToJson(it.snr))
            .put("batteryCharge", chartToJson(it.batteryCharge))
            .put("batteryTemperature", chartToJson(it.batteryTemperature))
            .put("batteryCharging", chartToJson(it.batteryCharging))
            .put("consumption", chartToJson(it.consumption))
            .put("consumptionWh", it.consumptionWh ?: JSONObject.NULL)
            .put("consumptionSeconds", it.consumptionSeconds))
    }
}

private fun ReportMetric.toJson() = JSONObject().apply {
    put("count", count); put("min", minimum.toDouble()); put("max", maximum.toDouble())
    put("avg", average.toDouble()); put("median", median.toDouble()); put("p95", p95.toDouble())
    put("minAt", minimumAt); put("maxAt", maximumAt)
}
private fun ReportInterruption.toJson() = JSONObject().apply {
    put("start", start); put("end", end); put("reason", reason); put("resolved", resolved)
}
private fun ReportMoment.toJson() = JSONObject().apply {
    put("time", timestamp); put("title", title); put("detail", detail)
}
private fun momentsToJson(values: List<ReportMoment>) = JSONArray().apply { values.forEach { put(it.toJson()) } }
private fun chartToJson(values: List<ReportChartBucket>) = JSONArray().apply {
    values.forEach { bucket -> put(JSONObject().apply {
        put("start", bucket.start); put("end", bucket.end)
        put("value", bucket.value?.toDouble() ?: JSONObject.NULL)
        put("count", bucket.sampleCount); put("local", bucket.localCount); put("beacon", bucket.beaconCount)
    }) }
}

internal fun reportFromJson(json: JSONObject) = DailyReport(
    json.getLong("start"), json.getLong("end"), json.getLong("created"), json.getString("summary"),
    json.getLong("monitored"), json.getLong("online"), json.getLong("offline"),
    json.optDouble("availability").takeUnless { it.isNaN() }?.toFloat(), json.getInt("samples"),
    json.optJSONObject("down")?.toMetric(), json.optJSONObject("up")?.toMetric(),
    json.optJSONObject("latency")?.toMetric(), json.optLong("latencyHigh"),
    json.optJSONObject("loss")?.toMetric(), json.optInt("lossPeriods"), json.optLong("lossDuration"),
    json.optJSONObject("obstruction")?.toMetric(), json.getJSONArray("interruptions").interruptions(), json.getJSONArray("alerts").moments(), json.getJSONArray("hardware").moments(),
    json.getJSONArray("timeline").moments(), json.getJSONArray("latencyChart").chart(),
    json.getJSONArray("lossChart").chart(), json.getJSONArray("obstructionChart").chart(),
    json.getJSONArray("trafficChart").chart(), json.optInt("formatVersion", 1),
    json.optJSONObject("dishTelemetry")?.let {
        DishTelemetryReport(
            it.getJSONArray("snr").chart(), it.getJSONArray("batteryCharge").chart(),
            it.getJSONArray("batteryTemperature").chart(), it.getJSONArray("batteryCharging").chart(),
            it.getJSONArray("consumption").chart(), it.optDouble("consumptionWh").takeIf(Double::isFinite),
            it.getInt("consumptionSeconds")
        )
    },
    json.optJSONArray("outOfRange")?.interruptions(),
    if (json.isNull("dishId")) null else json.getString("dishId")
)

private fun JSONArray.interruptions() = mapObjects {
    ReportInterruption(it.getLong("start"), it.getLong("end"), it.getString("reason"), it.getBoolean("resolved"))
}

private fun JSONObject.toMetric() = ReportMetric(getInt("count"), getDouble("min").toFloat(),
    getDouble("max").toFloat(), getDouble("avg").toFloat(), getDouble("median").toFloat(),
    getDouble("p95").toFloat(), getLong("minAt"), getLong("maxAt"))
private fun JSONArray.moments() = mapObjects {
    ReportMoment(it.getLong("time"), it.getString("title"), it.optString("detail"))
}
private fun JSONArray.chart() = (0 until length()).map { index ->
    optJSONObject(index)?.let { bucket ->
        ReportChartBucket(
            bucket.optLong("start"), bucket.optLong("end"),
            bucket.optDouble("value").takeUnless { it.isNaN() }?.toFloat(),
            bucket.optInt("count"), bucket.optInt("local"), bucket.optInt("beacon")
        )
    } ?: ReportChartBucket(0L, 0L,
        if (isNull(index)) null else getDouble(index).toFloat(),
        if (isNull(index)) 0 else 1, if (isNull(index)) 0 else 1, 0)
}
private inline fun <T> JSONArray.mapObjects(block: (JSONObject) -> T): List<T> =
    (0 until length()).map { block(getJSONObject(it)) }
