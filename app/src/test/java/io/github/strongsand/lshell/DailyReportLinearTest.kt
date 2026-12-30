package io.github.strongsand.lshell

import io.github.strongsand.lshell.beacon.BeaconSampleSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The single-pass calculations must give exactly what the previous repeated scans gave. */
class DailyReportLinearTest {
    private fun previousChart(entries: List<HistoryEntry>, start: Long, end: Long,
        value: (HistoryEntry) -> Float): List<ReportChartBucket> {
        val finite = entries.filter { value(it).isFinite() }
        val width = ((end - start).coerceAtLeast(48L) / 48).coerceAtLeast(1L)
        return (0 until 48).map { index ->
            val from = start + index * width
            val until = if (index == 47) end else from + width
            val rows = finite.filter { it.timestamp >= from && it.timestamp < until }
            ReportChartBucket(start = from, end = until,
                value = rows.map(value).takeIf { it.isNotEmpty() }?.average()?.toFloat(), sampleCount = rows.size,
                localCount = rows.count { it.source == BeaconSampleSource.LOCAL_PHONE },
                beaconCount = rows.count { it.source == BeaconSampleSource.BEACON })
        }
    }

    private fun previousAlerts(events: List<HistoryEntry>): List<Pair<Long, Long?>> = events
        .map { it to HistoryEventCodec.parse(it.label) }
        .filter { it.second.type == CanonicalHistoryEventType.ALERT_RAISED }.map { (alert, parsed) ->
            alert.timestamp to events.firstOrNull { candidate ->
                val resolution = HistoryEventCodec.parse(candidate.label)
                candidate.timestamp >= alert.timestamp &&
                    resolution.type == CanonicalHistoryEventType.ALERT_RESOLVED && resolution.alertKey == parsed.alertKey
            }?.timestamp
        }

    private fun previousOutOfRange(events: List<HistoryEntry>, coverage: List<Pair<Long, Long>>, reportEnd: Long): List<ReportInterruption> {
        val result = mutableListOf<ReportInterruption>()
        var until = Long.MIN_VALUE
        events.forEachIndexed { index, event ->
            if (event.timestamp < until ||
                HistoryEventCodec.parse(event.label).type != CanonicalHistoryEventType.CONNECTION_LOST) return@forEachIndexed
            val recovery = events.drop(index + 1).firstOrNull {
                HistoryEventCodec.parse(it.label).type == CanonicalHistoryEventType.CONNECTION_RESTORED
            }
            until = recovery?.timestamp ?: reportEnd
            var from = event.timestamp
            fun add(to: Long, resolved: Boolean) {
                if (to - from >= WidgetDropAccumulator.CONTIGUOUS_MS)
                    result += ReportInterruption(from, to, ReportLabels.OUT_OF_RANGE, resolved)
            }
            coverage.forEach { (heardFrom, heardTo) ->
                if (heardTo > from && heardFrom < until) { add(heardFrom, true); from = maxOf(from, heardTo) }
            }
            add(until, recovery != null)
        }
        return result
    }

    private fun previousCoverage(timestamps: List<Long>): List<Pair<Long, Long>> {
        val times = timestamps.distinctBy { it / 1_000L }.sorted()
        return times.mapIndexed { index, time ->
            val gap = if (index < times.lastIndex) times[index + 1] - time else 1_000L
            time to time + if (gap in 0L..HistoryRetention.contiguityMs(END - time)) gap.coerceAtLeast(1_000L) else 1_000L
        }
    }

    @Test fun `charts match the previous scan for any period, order and missing value`() {
        val random = Random(48)
        listOf(0L, 1L, 30L, 47L, 48L, 49L, 95L, 1_000L, 86_400_000L, 86_400_037L).forEach { length ->
            val start = 1_800_000_000_000L
            val entries = List(4_000) {
                HistoryEntry(start - 100L + random.nextLong(length + 200L), "reading", "",
                    latencyMs = if (random.nextInt(8) == 0) Float.NaN else random.nextFloat() * 90f,
                    source = if (random.nextBoolean()) BeaconSampleSource.BEACON else BeaconSampleSource.LOCAL_PHONE)
            }
            assertEquals("period of $length ms", previousChart(entries, start, start + length) { it.latencyMs },
                aggregateReportChart(entries, start, start + length) { it.latencyMs })
        }
    }

    @Test fun `alerts and time out of range match the previous scan`() {
        val random = Random(7)
        val labels = listOf("Alerta: IS_HEATING", "Alerta resolvido: IS_HEATING", "Alerta: MOTORS_STUCK",
            "Alerta resolvido: MOTORS_STUCK", "Conexão com a antena perdida", "Conexão com a antena restabelecida")
        var resolved = 0
        var away = 0
        repeat(150) {
            // Few distinct times, so events also share the same instant.
            val events = List(random.nextInt(1, 40)) {
                HistoryEntry(START + random.nextLong(60) * 60_000L, "event", labels[random.nextInt(labels.size)])
            }
            val readings = List(random.nextInt(0, 200)) {
                HistoryEntry(START + random.nextLong(END - START), "reading", "", latencyMs = 30f, dropPercent = 0f, dishState = "CONNECTED")
            }
            val report = DailyReportGenerator.generate((events + readings).shuffled(random), START, END)
            // Shuffling only reorders equal instants; use the order the report received after its stable sort.
            val alerts = report.alerts.map { it.timestamp }
            assertEquals(events.filter { it.label.startsWith("Alerta: ") }.map { it.timestamp }.sorted(), alerts)

            val ordered = (events + readings)
            val direct = DailyReportGenerator.generate(ordered, START, END)
            val sorted = events.sortedBy { it.timestamp }
            val expected = previousAlerts(sorted)
            assertEquals(expected.size, direct.alerts.size)
            expected.zip(direct.alerts).forEach { (old, new) ->
                assertEquals(old.first, new.timestamp)
                val delay = old.second?.minus(old.first)
                if (delay == null) assertEquals("Sem resolução registrada", new.detail)
                else {
                    resolved++
                    val text = when {
                        delay < 60_000L -> "${delay / 1_000L} s"
                        else -> "${delay / 60_000L} min ${delay / 1_000L % 60L} s"
                    }
                    assertEquals("Resolvido após $text", new.detail)
                }
            }
            val gone = previousOutOfRange(sorted, previousCoverage(readings.map { it.timestamp }), END)
            away += gone.size
            assertEquals(gone, direct.outOfRange)
        }
        assertTrue("the random days must exercise both rules", resolved > 50 && away > 50)
    }

    private companion object {
        const val START = 1_800_000_000_000L
        const val END = START + 3_600_000L
    }
}
