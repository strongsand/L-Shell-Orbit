package io.github.strongsand.lshell.core.network.grpc

/** Independent 1 Hz ring arrays. `current` is the position after the newest sample. */
fun terminalHistorySize(data: DishyGrpcClient.HistoryReading): Int = maxOf(
    data.downloadMbps.size, data.uploadMbps.size, data.latencyMs.size,
    data.dropPercent.size, data.powerWatts.size, data.consumptionWatts.size)

fun terminalHistoryValue(values: List<Float>, current: Long, counter: Long): Float? {
    if (values.isEmpty() || current <= 0 || counter < maxOf(0L, current - values.size) || counter >= current) return null
    return values[(counter % values.size).toInt()].takeIf { it.isFinite() }
}

/**
 * Keeps one time line for the counters of one dish boot.
 *
 * A poll only shows when the newest counter was received, which moves by up to one counter tick
 * plus the RPC delay. Projecting every poll from its own receipt moves consecutive counters apart
 * or on top of each other. The first projection is kept while the next receipts are compatible
 * with it. Times remain projections, and a counter that was not received stays absent.
 */
object TerminalHistoryClock {
    /** One tick of counter phase plus the one-second steps used below. */
    const val TOLERANCE_MS = 2_000L

    /**
     * Time of counter zero, in the clock used by [newestAt] and [previous].
     * A receipt earlier than the projection moves it back by whole seconds, so no sample is placed
     * after its own receipt. Slow clock drift advances it one second at a time. Anything larger is
     * a real discontinuity and starts from the new receipt.
     */
    fun origin(previous: Long?, newestCounter: Long, newestAt: Long, roundTripMs: Long = 0L): Long {
        val observed = newestAt - newestCounter * 1_000L
        if (previous == null) return observed
        val ahead = observed - previous
        if (ahead < 0L) return previous - (-ahead + 999L) / 1_000L * 1_000L
        // The sample was read somewhere inside the round trip, so its duration proves no delay.
        val late = ahead - roundTripMs.coerceAtLeast(0L)
        return when {
            late <= TOLERANCE_MS -> previous
            late <= TOLERANCE_MS + 1_000L -> previous + 1_000L
            else -> observed
        }
    }

    fun time(origin: Long, counter: Long): Long = origin + counter * 1_000L
}
