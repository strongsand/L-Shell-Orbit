package io.github.strongsand.lshell

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.util.concurrent.atomic.AtomicBoolean

/** Row operations needed by the retention policy. Every call is its own short transaction. */
internal interface HistoryRetentionRows {
    fun deleteBefore(time: Long, keep: Set<Long>, limit: Int): Int
    fun deleteTerminalDetail(before: Long, step: Int, limit: Int): Int
    fun deleteReadingDetail(before: Long, bucketMs: Long, limit: Int): Int
    /** Ordered by time, then sequence. Stops when [visit] returns false. */
    fun visitBeaconRows(from: Long, before: Long, visit: (id: Long, beaconId: String, time: Long) -> Boolean)
    /** Newest stored sequence of each Beacon: the durable sync cursor must survive compaction. */
    fun newestBeaconRows(): Set<Long>
    fun delete(ids: List<Long>)
    fun count(): Long
    fun deleteOldest(keep: Set<Long>, limit: Int): Int
}

/**
 * One-second detail for one day, 10-second detail through seven days and one-minute detail through
 * 30 days, for the phone's history and for Beacon rows alike. Status polls carry state, alerts and
 * obstruction absent from get_history, so they keep one row per minute after the first day and one
 * per five minutes after the first week. The row ceiling is a last resort and removes the oldest
 * readings by their own time, never by insertion order.
 */
internal object HistoryRetention {
    const val DAY_MS = 86_400_000L
    const val INTERVAL_MS = 6 * 3_600_000L
    const val MAX_AGE_MS = 30 * DAY_MS
    const val MAX_ROWS = 500_000L
    const val BATCH_ROWS = 1_000
    /** One write never pays for more than this; the next writes continue an unfinished cleanup. */
    const val ROWS_PER_PASS = 10_000

    /** A large import does not wait for the next interval. */
    const val GROWTH_ROWS = 200_000L

    /** A clock moved back also makes the cleanup due, instead of postponing it until it catches up. */
    fun due(lastFinishedAt: Long, now: Long, rowsSince: Long = 0L): Boolean =
        lastFinishedAt <= 0L || now - lastFinishedAt !in 0L until INTERVAL_MS || rowsSince >= GROWTH_ROWS

    /** Largest step between neighbouring rows that is not a gap, given the detail kept at that age. */
    fun contiguityMs(ageMs: Long): Long = when {
        ageMs > 7 * DAY_MS -> 65_000L
        ageMs > DAY_MS -> 15_000L
        else -> 5_000L
    }

    /**
     * [compactUpToId] exempts Beacon rows imported since the previous cleanup, so reports can read a
     * late backlog in full detail before it is reduced. Above the ceiling nothing is exempt: reducing
     * detail always comes before losing whole days. Returns true when nothing is left to do.
     */
    fun clean(rows: HistoryRetentionRows, now: Long, compactUpToId: Long = Long.MAX_VALUE,
        maxRows: Long = MAX_ROWS, budget: Int = ROWS_PER_PASS): Boolean {
        var remaining = budget
        val keep = rows.newestBeaconRows()
        val compactable = if (rows.count() > maxRows) Long.MAX_VALUE else compactUpToId
        fun drain(delete: (Int) -> Int): Boolean {
            while (remaining > 0) {
                val limit = minOf(BATCH_ROWS, remaining)
                val deleted = delete(limit)
                remaining -= deleted
                if (deleted < limit) return true
            }
            return false
        }
        fun compactBeacon(from: Long, before: Long, bucketMs: Long): Boolean {
            if (remaining <= 0) return false
            val redundant = mutableListOf<Long>()
            val lastBucket = mutableMapOf<String, Long>()
            rows.visitBeaconRows(from, before) { id, beaconId, time ->
                val bucket = Math.floorDiv(time, bucketMs)
                if (lastBucket.put(beaconId, bucket) == bucket && id <= compactable && id !in keep) redundant += id
                redundant.size < remaining
            }
            redundant.chunked(BATCH_ROWS).forEach(rows::delete)
            remaining -= redundant.size
            return remaining > 0
        }
        val day = now - DAY_MS
        val week = now - 7 * DAY_MS
        return drain { rows.deleteBefore(now - MAX_AGE_MS, keep, it) } &&
            drain { rows.deleteTerminalDetail(week, 60, it) } &&
            drain { rows.deleteTerminalDetail(day, 10, it) } &&
            drain { rows.deleteReadingDetail(week, 300_000L, it) } &&
            drain { rows.deleteReadingDetail(day, 60_000L, it) } &&
            compactBeacon(Long.MIN_VALUE, week, 60_000L) &&
            compactBeacon(week, day, 10_000L) &&
            run {
                // Only after compaction: detail that would be reduced anyway must not cost old days.
                var excess = rows.count() - maxRows
                drain { limit ->
                    if (excess <= 0L) 0
                    else rows.deleteOldest(keep, minOf(excess, limit.toLong()).toInt()).also { excess -= it }
                }
            }
    }
}

internal object HistoryRetentionSql {
    private fun delete(condition: String) =
        "DELETE FROM history WHERE id IN (SELECT id FROM history WHERE $condition ORDER BY time_ms, id LIMIT ?)"
    private fun except(ids: Set<Long>) = "id NOT IN (${ids.joinToString(",")})"

    fun before(keep: Set<Long>) = delete("time_ms < ? AND ${except(keep)}")
    val terminalDetail = delete("time_ms < ? AND kind = 'terminal_history' AND source_counter % ? != 0")
    val readingDetail = delete("time_ms < ? AND kind = 'reading' AND id NOT IN " +
        "(SELECT MAX(id) FROM history WHERE kind = 'reading' AND time_ms < ? GROUP BY dish_id, time_ms / ?)")
    /** One Beacon moved between dishes has one timeline per dish, each reduced on its own. */
    const val BEACON_ROWS = "SELECT id, beacon_id || '|' || COALESCE(dish_id, ''), time_ms FROM history WHERE kind = 'beacon_history' " +
        "AND beacon_id IS NOT NULL AND time_ms >= ? AND time_ms < ? ORDER BY time_ms, beacon_sequence"
    const val NEWEST_BEACON_ROWS = "SELECT h.id FROM history h JOIN (SELECT beacon_id, MAX(beacon_sequence) AS newest " +
        "FROM history WHERE source = 'BEACON' GROUP BY beacon_id) n " +
        "ON h.source = 'BEACON' AND h.beacon_id = n.beacon_id AND h.beacon_sequence = n.newest"
    fun ids(ids: List<Long>) = "DELETE FROM history WHERE id IN (${ids.joinToString(",")})"
    fun oldest(keep: Set<Long>) = delete(except(keep))
}

internal class SqliteHistoryRetentionRows(private val db: SQLiteDatabase) : HistoryRetentionRows {
    private fun update(sql: String, vararg args: Long): Int = db.compileStatement(sql).use { statement ->
        args.forEachIndexed { index, value -> statement.bindLong(index + 1, value) }
        statement.executeUpdateDelete()
    }
    override fun deleteBefore(time: Long, keep: Set<Long>, limit: Int) =
        update(HistoryRetentionSql.before(keep), time, limit.toLong())
    override fun deleteTerminalDetail(before: Long, step: Int, limit: Int) =
        update(HistoryRetentionSql.terminalDetail, before, step.toLong(), limit.toLong())
    override fun deleteReadingDetail(before: Long, bucketMs: Long, limit: Int) =
        update(HistoryRetentionSql.readingDetail, before, before, bucketMs, limit.toLong())
    override fun visitBeaconRows(from: Long, before: Long, visit: (Long, String, Long) -> Boolean) {
        db.rawQuery(HistoryRetentionSql.BEACON_ROWS, arrayOf(from.toString(), before.toString())).use { cursor ->
            while (cursor.moveToNext()) if (!visit(cursor.getLong(0), cursor.getString(1), cursor.getLong(2))) return
        }
    }
    override fun newestBeaconRows(): Set<Long> = db.rawQuery(HistoryRetentionSql.NEWEST_BEACON_ROWS, null).use { cursor ->
        buildSet { while (cursor.moveToNext()) add(cursor.getLong(0)) }
    }
    override fun delete(ids: List<Long>) { update(HistoryRetentionSql.ids(ids)) }
    override fun count(): Long = db.rawQuery("SELECT COUNT(*) FROM history", null).use { it.moveToFirst(); it.getLong(0) }
    override fun deleteOldest(keep: Set<Long>, limit: Int) = update(HistoryRetentionSql.oldest(keep), limit.toLong())
}

/** Remembers the last cleanup across processes: widgets open and close the database for a single write. */
internal object HistoryCleanup {
    private const val LAST_FINISHED = "last_finished_ms"
    private const val COMPACT_UP_TO = "compact_up_to_id"
    private val running = AtomicBoolean()

    /** Called after a write is already committed, so a failed cleanup never undoes or repeats it. */
    fun afterWrite(context: Context, db: SQLiteDatabase, now: Long = System.currentTimeMillis()) {
        val state = context.applicationContext.getSharedPreferences("history_retention", Context.MODE_PRIVATE)
        if (!running.compareAndSet(false, true)) return
        try {
            val compactUpTo = state.getLong(COMPACT_UP_TO, Long.MAX_VALUE)
            val newest = db.rawQuery("SELECT COALESCE(MAX(id), 0) FROM history", null).use { it.moveToFirst(); it.getLong(0) }
            val rowsSince = if (compactUpTo == Long.MAX_VALUE) 0L else newest - compactUpTo
            if (!HistoryRetention.due(state.getLong(LAST_FINISHED, 0L), now, rowsSince)) return
            if (HistoryRetention.clean(SqliteHistoryRetentionRows(db), now, compactUpTo)) {
                state.edit().putLong(LAST_FINISHED, now).putLong(COMPACT_UP_TO, newest).apply()
            }
        } catch (_: android.database.SQLException) {
            // Still due: a later write tries again.
        } finally { running.set(false) }
    }
}
