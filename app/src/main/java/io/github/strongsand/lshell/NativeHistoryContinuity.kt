package io.github.strongsand.lshell

import io.github.strongsand.lshell.core.data.TerminalHistoryKey

/**
 * Support of a native 1 Hz sample. Rows saved before the shared time line, and its one-second
 * corrections, can place two consecutive counters a couple of seconds apart. The counters prove
 * that nothing is missing between them, so the first one holds until the second.
 * Any absent counter, other boot or invalid metric keeps the one-second support and the gap.
 */
internal object NativeHistoryContinuity {
    const val SUPPORT_MS = 1_000L
    /** One counter tick plus RPC delay, each rounded down to a second. */
    const val MAX_STEP_MS = 3_000L

    /** Native rows first, newest counter first: a shared second must end on its last known counter. */
    val priority: Comparator<HistoryEntry> = compareByDescending<HistoryEntry> {
        when (it.kind) { "terminal_history" -> 2; "beacon_history" -> 1; else -> 0 }
    }.thenByDescending { it.timestamp }.thenByDescending { it.historyKey?.counter ?: -1L }

    /** Internal consumption saved beside a Beacon row says nothing about traffic or input power. */
    fun observes(row: HistoryEntry): Boolean = row.kind != "terminal_history" || row.consumptionWatts == null ||
        row.downloadMbps.isFinite() || row.uploadMbps.isFinite() || row.latencyMs.isFinite() ||
        row.dropPercent.isFinite() || row.powerWatts != null

    fun support(row: HistoryEntry, time: Long, nextTime: Long?, next: List<HistoryEntry>?,
        valid: (HistoryEntry) -> Boolean): Long {
        when (row.kind) { "terminal_history" -> Unit; "beacon_history" -> return 5_000L; else -> return 2_000L }
        val key = row.historyKey ?: return SUPPORT_MS
        val step = (nextTime ?: return SUPPORT_MS) - time
        if (step !in SUPPORT_MS + 1..MAX_STEP_MS) return SUPPORT_MS
        val following = TerminalHistoryKey(key.boot, key.counter + 1L)
        return if (next.orEmpty().any { it.historyKey == following && valid(it) }) step else SUPPORT_MS
    }
}
