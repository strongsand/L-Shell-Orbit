package io.github.strongsand.lshell

import org.junit.Assert.*
import org.junit.Test

class BackupPagingTest {
    private data class Row(val id: Long, val time: Long)
    private fun fetch(rows: Collection<Row>, newest: Long): (Row?, Int) -> List<Row> = { last, limit ->
        rows.filter { it.id <= newest && (last == null || it.time > last.time || it.time == last.time && it.id > last.id) }
            .sortedWith(compareBy({ it.time }, { it.id })).take(limit)
    }

    @Test fun everyRowIsVisitedOnceInTimeOrderIncludingEqualTimes() {
        for (count in listOf(0, 1, 9, 10, 11, 20, 57)) {
            val rows = (1..count).map { Row(it.toLong(), (count - it) / 3L) }
            val seen = mutableListOf<Row>()
            visitPages(10, fetch(rows, Long.MAX_VALUE)) { seen += it }
            assertEquals(rows.sortedWith(compareBy({ it.time }, { it.id })), seen)
        }
    }

    @Test fun writesDuringTheExportNeitherRepeatNorHideOlderRows() {
        val rows = (1L..50L).map { Row(it, it) }.toMutableList()
        val seen = mutableListOf<Long>()
        visitPages(10, { last: Row?, limit -> fetch(rows, 50L)(last, limit) }) {
            seen += it.id
            if (it.id == 10L) {
                rows += Row(51, 5) // An old Beacon row arrives late.
                rows += Row(52, 60)
                rows.removeAll { row -> row.id == 3L || row.id == 30L } // Retention runs meanwhile.
            }
        }
        assertEquals((1L..50L).filter { it != 30L }, seen)
    }

    @Test fun pagesContinueByTimeAndIdAndKeepCategoriesApart() {
        val events = BackupHistorySql.page(listOf("time_ms", "kind"), BackupCategory.EVENTS)
        assertTrue(events, events.startsWith("SELECT id, time_ms,kind FROM history WHERE id <= ?"))
        assertTrue(events, events.endsWith("AND kind = 'event' ORDER BY time_ms, id LIMIT ?"))
        assertTrue("kind != 'event'" in BackupHistorySql.page(listOf("time_ms"), BackupCategory.READINGS))
        assertFalse("kind" in BackupHistorySql.page(listOf("time_ms"), null))
    }
}
