package io.github.strongsand.lshell.ar

/** What decides between two fixes. [elapsedNanos] is monotonic, like Location.elapsedRealtimeNanos. */
internal data class ArFix(val gps: Boolean, val accuracyMeters: Float?, val elapsedNanos: Long)

internal object ArLocationPolicy {
    /** The candidate policy rejects a location older than this. */
    const val STALE_MS = 30_000L

    /**
     * GPS always wins. A network fix wins when it is at least as accurate, or when the current
     * one is too old to be used: indoors, an approximate position now beats an exact old one.
     */
    fun accepts(current: ArFix?, candidate: ArFix, nowNanos: Long): Boolean = when {
        current == null || candidate.gps -> true
        candidate.elapsedNanos < current.elapsedNanos -> false
        (nowNanos - current.elapsedNanos) / 1_000_000L > STALE_MS -> true
        else -> (candidate.accuracyMeters ?: Float.MAX_VALUE) <= (current.accuracyMeters ?: Float.MAX_VALUE)
    }
}
