package io.github.strongsand.lshell

import io.github.strongsand.lshell.core.data.TelemetrySample
import io.github.strongsand.lshell.core.data.TerminalHistoryKey

internal fun TelemetrySample.toHistoryEntry() = HistoryEntry(
    timestamp, if (isHistory) "terminal_history" else "reading", "",
    downloadMbps, uploadMbps, latencyMs, dropPercent, powerWatts = powerWatts, historyKey = historyKey,
    dishId = dishId
)

/** The durable row owns the projected time. Fill optional metrics only from the same native sample. */
internal fun mergeTelemetryHistory(stored: List<HistoryEntry>, live: List<HistoryEntry>): List<HistoryEntry> {
    val positions = HashMap<TerminalHistoryKey, Int>()
    val rows = stored.toMutableList()
    stored.forEachIndexed { index, row -> row.historyKey?.let { positions[it] = index } }
    for (row in live) {
        val key = row.historyKey
        val index = key?.let { positions.putIfAbsent(it, rows.size) }
        if (index == null) {
            rows += row
        } else {
            val first = rows[index]
            rows[index] = first.copy(
                downloadMbps = first.downloadMbps.takeIf { it.isFinite() } ?: row.downloadMbps,
                uploadMbps = first.uploadMbps.takeIf { it.isFinite() } ?: row.uploadMbps,
                latencyMs = first.latencyMs.takeIf { it.isFinite() } ?: row.latencyMs,
                dropPercent = first.dropPercent.takeIf { it.isFinite() } ?: row.dropPercent,
                powerWatts = first.powerWatts ?: row.powerWatts
            )
        }
    }
    return rows
}

/**
 * Charts are rebuilt when a history response arrives. Following the status poll that precedes it
 * would leave the last seconds without their 1 Hz samples until the next rebuild.
 */
internal fun historyRefreshTime(statusAt: Long, samples: List<TelemetrySample>): Long =
    samples.lastOrNull { it.isHistory }?.timestamp?.takeIf { statusAt - it in -1_000L..10_000L } ?: statusAt
