package io.github.strongsand.lshell

internal data class WidgetDrop(val start: Long, val end: Long) { val durationMs: Long get() = end - start }

/** Time the dish was heard, online or offline. Anything not covered by a span is "no data". */
internal data class WidgetDropSpan(val start: Long, val end: Long, val down: Boolean)

internal data class WidgetDropSummary(
    val start: Long, val end: Long, val spans: List<WidgetDropSpan>, val drops: List<WidgetDrop>,
    val firstDataAt: Long?, val lastDataAt: Long?
) {
    val totalMs: Long get() = drops.sumOf { it.durationMs }
    val longest: WidgetDrop? get() = drops.maxByOrNull { it.durationMs }
    /** Set only when history starts well after the window does. */
    val dataSince: Long? get() = firstDataAt?.takeIf { it - start > SINCE_TOLERANCE_MS }
    val noDataMs: Long get() = (end - start - spans.sumOf { it.end - it.start }).coerceAtLeast(0L)

    companion object { const val SINCE_TOLERANCE_MS = 30 * 60_000L }
}

/**
 * Streams history rows in time order. Only answers from the dish count: an outage state, or 100%
 * ping loss for at least [MIN_LOSS_MS]. UNREACHABLE rows and "connection lost" events say that a
 * collector lost the dish, so they add neither an outage nor connected time.
 */
internal class WidgetDropAccumulator(private val start: Long, private val end: Long,
    private val contiguityMs: (time: Long) -> Long = { CONTIGUOUS_MS }) {
    private class Run(var start: Long, var last: Long, var end: Long, val down: Boolean, var state: Boolean)

    private val runs = mutableListOf<Run>()
    private var second = Long.MIN_VALUE
    private var stateRow: Observation? = null
    private var lossRow: Observation? = null

    private class Observation(val time: Long, val down: Boolean, val supportMs: Long)

    fun add(time: Long, kind: String, dishState: String?, lossPercent: Float?) {
        val support = when (kind) {
            "terminal_history" -> 1_000L
            "beacon_history" -> 5_000L
            "reading" -> 2_000L
            else -> return
        }
        if (time + support <= start || time >= end) return
        if (time / 1_000L != second) { flush(); second = time / 1_000L }
        when {
            dishState == "CONNECTED" -> stateRow = Observation(time, false, support)
            dishState in OFFLINE_STATES -> stateRow = Observation(time, true, support)
            // A collector without contact stores no metrics; never read its row as a measurement.
            dishState == "UNREACHABLE" -> Unit
            lossPercent != null && lossPercent.isFinite() && lossPercent in 0f..100f ->
                lossRow = Observation(time, lossPercent >= 100f, support)
        }
    }

    private fun flush() {
        // The dish's own state outranks a ping counter from the same second.
        val fromState = stateRow != null
        val row = stateRow ?: lossRow ?: return
        stateRow = null
        lossRow = null
        val previous = runs.lastOrNull()
        val until = row.time + row.supportMs
        if (previous != null && previous.down == row.down && row.time - previous.last <= contiguityMs(previous.last)) {
            previous.last = row.time
            previous.end = maxOf(previous.end, until)
            previous.state = previous.state || fromState
        } else {
            if (previous != null) previous.end = minOf(previous.end, row.time)
            runs += Run(row.time, row.time, until, row.down, fromState)
        }
    }

    fun finish(): WidgetDropSummary {
        flush()
        val spans = mutableListOf<WidgetDropSpan>()
        runs.forEach { run ->
            val from = maxOf(start, run.start)
            val until = minOf(end, run.end)
            if (until <= from) return@forEach
            // A single lost ping second is still an answer from a connected dish.
            val down = run.down && (run.state || run.end - run.start >= MIN_LOSS_MS)
            val last = spans.lastOrNull()
            if (last != null && last.down == down && from - last.end <= 0L)
                spans[spans.lastIndex] = last.copy(end = maxOf(last.end, until))
            else spans += WidgetDropSpan(from, until, down)
        }
        return WidgetDropSummary(start, end, spans, spans.filter { it.down }.map { WidgetDrop(it.start, it.end) },
            spans.firstOrNull()?.start, spans.lastOrNull()?.end)
    }

    companion object {
        const val WINDOW_MS = 24 * 3_600_000L
        const val MIN_LOSS_MS = 2_000L
        /** Same contiguity limit used by the daily report. */
        const val CONTIGUOUS_MS = 5_000L
        val OFFLINE_STATES = TrafficSessionAnalyzer.outageStates - "UNREACHABLE"
    }
}
