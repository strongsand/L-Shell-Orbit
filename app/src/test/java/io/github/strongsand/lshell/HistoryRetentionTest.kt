package io.github.strongsand.lshell

import org.junit.Assert.*
import org.junit.Test

class HistoryRetentionTest {
    private data class Row(val id: Long, val time: Long, val kind: String, val counter: Long = 0,
        val beacon: String? = null, val sequence: Long = 0)

    /** In-memory equivalent of the SQL operations, including the per-call limits. */
    private class Rows(rows: List<Row>) : HistoryRetentionRows {
        val rows = rows.associateBy { it.id }.toMutableMap()
        var largestDelete = 0
        private fun remove(limit: Int, match: (Row) -> Boolean): Int {
            val ids = rows.values.filter(match).sortedWith(compareBy({ it.time }, { it.id })).take(limit).map { it.id }
            delete(ids); return ids.size
        }
        override fun deleteBefore(time: Long, keep: Set<Long>, limit: Int) = remove(limit) { it.time < time && it.id !in keep }
        override fun deleteTerminalDetail(before: Long, step: Int, limit: Int) =
            remove(limit) { it.kind == "terminal_history" && it.time < before && it.counter % step != 0L }
        override fun deleteReadingDetail(before: Long, bucketMs: Long, limit: Int): Int {
            val kept = rows.values.filter { it.kind == "reading" && it.time < before }.groupBy { it.time / bucketMs }
                .values.map { group -> group.maxOf { it.id } }.toSet()
            return remove(limit) { it.kind == "reading" && it.time < before && it.id !in kept }
        }
        override fun visitBeaconRows(from: Long, before: Long, visit: (Long, String, Long) -> Boolean) {
            rows.values.filter { it.kind == "beacon_history" && it.time >= from && it.time < before }
                .sortedWith(compareBy({ it.time }, { it.sequence })).forEach { if (!visit(it.id, it.beacon!!, it.time)) return }
        }
        override fun newestBeaconRows() = rows.values.filter { it.beacon != null }.groupBy { it.beacon }
            .values.map { group -> group.maxBy { it.sequence }.id }.toSet()
        override fun delete(ids: List<Long>) { largestDelete = maxOf(largestDelete, ids.size); ids.forEach(rows::remove) }
        override fun count() = rows.size.toLong()
        override fun deleteOldest(keep: Set<Long>, limit: Int) = remove(limit) { it.id !in keep }
    }

    private val day = HistoryRetention.DAY_MS
    private val now = 1_800_000_000_000L
    private fun beacon(id: Long, time: Long, sequence: Long = id, name: String = "A") =
        Row(id, time, "beacon_history", beacon = name, sequence = sequence)
    private fun cleanAll(rows: Rows, compactUpTo: Long = Long.MAX_VALUE, maxRows: Long = HistoryRetention.MAX_ROWS) {
        var passes = 0
        while (!HistoryRetention.clean(rows, now, compactUpTo, maxRows)) assertTrue(++passes < 1_000)
    }

    @Test fun cleanupIsDueByPersistedTimeAndNotByInsertCount() {
        assertTrue(HistoryRetention.due(0L, now))
        assertFalse(HistoryRetention.due(now - 1, now))
        assertTrue(HistoryRetention.due(now - HistoryRetention.INTERVAL_MS, now))
        assertTrue(HistoryRetention.due(now + day, now)) // The clock was moved back.
        assertTrue(HistoryRetention.due(now - 1, now, HistoryRetention.GROWTH_ROWS))
    }

    @Test fun beaconHistoryIsReducedLikeLocalHistoryAndRecentRowsKeepEverySecond() {
        // One hour of 1 Hz rows in each tier.
        val ages = listOf(0L to 3600, 3 * day to 360, 20 * day to 60)
        var id = 0L
        val rows = Rows(ages.reversed().flatMap { (age, _) ->
            val start = (now - age - 3_600_000L) / 3_600_000L * 3_600_000L
            (0 until 3_600).map { beacon(++id, start + it * 1_000L) }
        })
        cleanAll(rows)
        for ((age, expected) in ages) {
            val start = (now - age - 3_600_000L) / 3_600_000L * 3_600_000L
            assertEquals("age $age", expected, rows.rows.values.count { it.time in start until start + 3_600_000L })
        }
    }

    @Test fun thirtyDaysOfContinuousBeaconRowsFitUnderTheCeiling() {
        val seconds = 86_400L + 6 * 86_400L / 10 + 23 * 86_400L / 60
        assertTrue(seconds * 2 < HistoryRetention.MAX_ROWS)
    }

    @Test fun ceilingRemovesTheOldestReadingsEvenWhenTheyWereImportedLast() {
        val recent = (1L..50L).map { Row(it, now - it * 1_000L, "event") }
        val imported = (51L..80L).map { beacon(it, now - 2 * day - it * 60_000L, sequence = it) }
        val rows = Rows(recent + imported)
        cleanAll(rows, maxRows = 60)
        assertEquals(60, rows.rows.size)
        assertTrue(rows.rows.keys.containsAll(recent.map { it.id }))
        // The sync cursor row survives even though it is the oldest.
        assertTrue(80L in rows.rows)
        assertEquals((51L..59L).toSet() + 80L, rows.rows.keys - recent.map { it.id }.toSet())
    }

    @Test fun rowsOlderThanThirtyDaysLeaveByTheirOwnTime() {
        val rows = Rows(listOf(Row(1, now - 1_000, "event"), Row(2, now - 31 * day, "event"),
            beacon(3, now - 40 * day, 1), beacon(4, now - 29 * day, 2)))
        cleanAll(rows)
        assertEquals(setOf(1L, 4L), rows.rows.keys)
    }

    @Test fun aLateBacklogKeepsItsDetailUntilTheNextCleanupUnlessTheCeilingIsReached() {
        val backlog = (1L..100L).map { beacon(it, now - 3 * day + it * 1_000L) }
        val rows = Rows(backlog)
        cleanAll(rows, compactUpTo = 0L)
        assertEquals(100, rows.rows.size)
        cleanAll(rows, compactUpTo = 0L, maxRows = 99)
        assertTrue(rows.rows.size in 10..12)
        val next = Rows(backlog)
        cleanAll(next, compactUpTo = 100L)
        assertTrue(next.rows.size in 10..12)
    }

    @Test fun compactionIsRepeatableAndNeverMixesTwoBeacons() {
        val rows = Rows((0L until 60L).flatMap { listOf(beacon(it * 2 + 1, now - 3 * day + it * 1_000L, it, "A"),
            beacon(it * 2 + 2, now - 3 * day + it * 1_000L, it, "B")) })
        cleanAll(rows)
        val once = rows.rows.keys.toSet()
        assertEquals(once.count { rows.rows[it]!!.beacon == "A" }, once.count { rows.rows[it]!!.beacon == "B" })
        cleanAll(rows)
        assertEquals(once, rows.rows.keys)
    }

    @Test fun oneWriteHasABoundedCostAndLaterWritesFinishTheJob() {
        val rows = Rows((1L..25_000L).map { Row(it, now - 40 * day + it, "event") })
        assertFalse(HistoryRetention.clean(rows, now))
        assertEquals(15_000, rows.rows.size)
        assertEquals(HistoryRetention.BATCH_ROWS, rows.largestDelete)
        cleanAll(rows)
        assertTrue(rows.rows.isEmpty())
    }

    @Test fun localTiersKeepTheirExistingRule() {
        val rows = Rows((0L until 120L).map { Row(it + 1, now - 8 * day + it * 1_000L, "terminal_history", counter = it) } +
            (0L until 120L).map { Row(it + 201, now - 2 * day + it * 1_000L, "terminal_history", counter = it) })
        cleanAll(rows)
        assertEquals(listOf(0L, 60L), rows.rows.values.filter { it.id <= 200 }.map { it.counter }.sorted())
        assertEquals(12, rows.rows.values.count { it.id > 200 })
    }

    @Test fun everyCutIsOrderedByTime() {
        for (sql in listOf(HistoryRetentionSql.before(setOf(1)), HistoryRetentionSql.oldest(emptySet()),
            HistoryRetentionSql.terminalDetail, HistoryRetentionSql.readingDetail))
            assertTrue(sql, "ORDER BY time_ms, id LIMIT ?" in sql)
    }
}
