package io.github.strongsand.lshell

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import io.github.strongsand.lshell.beaconprotocol.DishIdentity
import org.json.JSONObject

/**
 * Visits rows in key order, one bounded page at a time. No statement or lock outlives [fetch], so the
 * consumer may be slow; a row removed between pages is simply absent and none is visited twice.
 */
internal fun <T> visitPages(size: Int, fetch: (last: T?, limit: Int) -> List<T>, visit: (T) -> Unit) {
    var last: T? = null
    do {
        val page = fetch(last, size)
        page.forEach(visit)
        last = page.lastOrNull() ?: last
    } while (page.size == size)
}

internal object BackupHistorySql {
    /** Arguments: newest id at the start, then the time (twice) and id of the last exported row. */
    fun page(fields: List<String>, category: BackupCategory?): String = "SELECT id, ${fields.joinToString(",")} FROM history " +
        "WHERE id <= ? AND time_ms >= ? AND (time_ms > ? OR id > ?)" + when (category) {
            null -> ""
            BackupCategory.EVENTS -> " AND kind = 'event'"
            else -> " AND kind != 'event'"
        } + " ORDER BY time_ms, id LIMIT ?"
}

/** Explicit logical projection. Neither SQLite IDs nor files from the database directory leave the app. */
internal class BackupDatabaseAdapter(private val db: SQLiteDatabase) {
    fun export(writer: BackupWriter, lastTest: JSONObject?, restoredDetail: (String) -> JSONObject? = { null },
        fallbackTests: ((JSONObject) -> Unit) -> Unit = {}, progress: (BackupCategory) -> Unit = {}) {
        // No transaction: collection keeps writing during a long export. Rows newer than this id wait
        // for the next backup, and every page is read completely before its records are encoded.
        val newest = newestHistoryId()
        listOf(BackupCategory.READINGS, BackupCategory.EVENTS).forEach { category -> writer.records(category) { emit ->
            progress(category)
            history(category, newest) { emit(BackupRecordCodec.wrap(category, it)) }
        } }
        writer.records(BackupCategory.TESTS) { emit ->
            progress(BackupCategory.TESTS)
            var foundLast = false
            stored("connection_tests", "test_id", "started_at, test_id", DISH) { row, payload ->
                val data = JSONObject(payload)
                row.getString(2)?.let { data.put(DISH, it) }
                if (lastTest?.getString("id") == data.getString("id")) {
                    if (!data.has("detail")) data.put("detail", lastTest.getJSONObject("detail"))
                    foundLast = true
                }
                if (!data.has("detail")) restoredDetail(data.getString("id"))?.let { data.put("detail", it) }
                emit(BackupRecordCodec.wrap(BackupCategory.TESTS, data))
            }
            if (lastTest != null && !foundLast) emit(BackupRecordCodec.wrap(BackupCategory.TESTS, lastTest))
            fallbackTests { data -> if (data.getString("id") != lastTest?.getString("id") && !exists("connection_tests", "test_id", data.getString("id")))
                emit(BackupRecordCodec.wrap(BackupCategory.TESTS, data)) }
        }
        writer.records(BackupCategory.DAYS) { emit ->
            progress(BackupCategory.DAYS)
            stored("observation_days", "day_key", "start_ms", "start_ms, $DISH") { row, payload ->
                val data = JSONObject().put("key", row.getString(1)).put("start", row.getLong(2))
                    .put("day", JSONObject(payload).getJSONObject("day"))
                row.getString(3)?.let { data.put(DISH, it) }
                if (BackupRecordCodec.hasRestorableData(BackupCategory.DAYS, data))
                    emit(BackupRecordCodec.wrap(BackupCategory.DAYS, data))
            }
        }
        listOf(BackupCategory.WEEKLY, BackupCategory.MONTHLY).forEach { category -> writer.records(category) { emit ->
            progress(category)
            stored("connection_reports", "report_key", "start_ms", DISH,
                where = "kind = '${if (category == BackupCategory.WEEKLY) "WEEK" else "MONTH"}'") { row, payload ->
                val data = JSONObject(payload)
                row.getString(2)?.let { data.put(DISH, it) }
                if (row.getString(1) != BackupRecordCodec.identity(category, data)) data.put(BackupRecordCodec.REPORT_KEY, row.getString(1))
                emit(BackupRecordCodec.wrap(category, data))
            }
        } }
        writer.records(BackupCategory.ANTENNAS) { emit ->
            progress(BackupCategory.ANTENNAS)
            AntennaProfileSql.list(db).forEach { emit(BackupRecordCodec.wrap(BackupCategory.ANTENNAS, it.backupJson())) }
        }
    }

    /** Preview only: its keys live in a private scratch database, so it never locks the history. */
    fun plan(backup: ValidatedBackup) = SQLiteDatabase.create(null).use { databaseOperation(backup, null, it) }
    fun merge(backup: ValidatedBackup, restoreId: String) = databaseOperation(backup, restoreId, db)

    /** TEMP index lives on the transaction's pinned SQLite connection, not a giant Kotlin hash set. */
    private fun databaseOperation(backup: ValidatedBackup, restoreId: String?, keys: SQLiteDatabase): Map<BackupCategory, BackupMergeCount> {
        val counts = mutableMapOf<BackupCategory, BackupMergeCount>()
        keys.execSQL("PRAGMA temp_store=FILE")
        keys.beginTransactionNonExclusive()
        try {
            keys.execSQL("CREATE TEMP TABLE IF NOT EXISTS backup_history_keys (identity TEXT PRIMARY KEY)")
            keys.execSQL("DELETE FROM backup_history_keys")
            keys.compileStatement("INSERT OR IGNORE INTO backup_history_keys VALUES (?)").use { seed ->
                history(null, newestHistoryId()) { data ->
                    fun add(key: String) { seed.clearBindings(); seed.bindString(1, key); seed.executeInsert() }
                    val key = BackupRecordCodec.identity(BackupCategory.READINGS, data)
                    add(key)
                    // The dish of a row may become known between two backups. It is still the same row.
                    val unidentified = BackupRecordCodec.withoutDish(data)
                    if (unidentified == null) add("$UNIDENTIFIED$key")
                    else add(ANY_DISH + BackupRecordCodec.identity(BackupCategory.READINGS, unidentified))
                }
            }
            keys.compileStatement("INSERT OR IGNORE INTO backup_history_keys VALUES (?)").use { keyInsert ->
                listOf(BackupCategory.READINGS, BackupCategory.EVENTS, BackupCategory.TESTS,
                    BackupCategory.DAYS, BackupCategory.WEEKLY, BackupCategory.MONTHLY, BackupCategory.ANTENNAS).forEach { category ->
                    var added = 0L; var existing = 0L; var ignored = 0L
                    backup.records(category) { record ->
                        val key = record.getString("key"); val data = record.getJSONObject("data")
                        if (!BackupRecordCodec.hasRestorableData(category, data)) {
                            ignored++
                            return@records
                        }
                        val duplicate = when (category) {
                            BackupCategory.READINGS, BackupCategory.EVENTS -> {
                                val unidentified = BackupRecordCodec.withoutDish(data)
                                val other = if (unidentified == null) ANY_DISH + key
                                    else UNIDENTIFIED + BackupRecordCodec.identity(category, unidentified)
                                keyInsert.clearBindings(); keyInsert.bindString(1, key)
                                keyInsert.executeInsert() == -1L || seeded(keys, other)
                            }
                            BackupCategory.TESTS -> exists("connection_tests", "test_id", key)
                            BackupCategory.DAYS -> preservedDayExists(key) || data.isNull(DISH) && attributedDay(key, data)
                            BackupCategory.ANTENNAS -> exists("antenna_profiles", DISH, key)
                            else -> exists("connection_reports", "report_key", key) || data.isNull(DISH) && attributedReport(key, data)
                        }
                        val seenKey = "${if (category in setOf(BackupCategory.WEEKLY, BackupCategory.MONTHLY)) "report" else category.name}:$key"
                        keyInsert.clearBindings(); keyInsert.bindString(1, seenKey)
                        val repeated = keyInsert.executeInsert() == -1L
                        if (duplicate || repeated) {
                            existing++
                            if (restoreId != null && category == BackupCategory.ANTENNAS) completeProfile(data)
                        } else {
                            added++
                            if (restoreId != null) when (category) {
                                BackupCategory.READINGS, BackupCategory.EVENTS -> db.insertOrThrow("history", null, historyValues(data))
                                BackupCategory.TESTS -> {
                                    // Preserve future labels without breaking the existing current-analysis enum decoder.
                                    val origin = data.getString("origin")
                                    if (TestOrigin.entries.none { it.name == origin }) data.put("originalOrigin", origin).put("origin", TestOrigin.UNKNOWN.name)
                                    db.insertOrThrow("connection_tests", null, ContentValues().apply {
                                        put("test_id", key); put("started_at", data.getLong("start")); put(DISH, data.takeDish()); put("payload", data.toString())
                                    })
                                }
                                BackupCategory.DAYS -> check(db.insertWithOnConflict("observation_days", null, ContentValues().apply {
                                    put("day_key", key); put("start_ms", data.getLong("start")); put(DISH, data.takeDish())
                                    put("payload", JSONObject().put("signature", "restored:$restoreId").put("day", data.getJSONObject("day")).toString())
                                }, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
                                BackupCategory.ANTENNAS -> db.insertOrThrow("antenna_profiles", null, ContentValues().apply {
                                    put(DISH, key); put("first_seen_ms", data.getLong("first_seen_ms")); put("last_seen_ms", data.getLong("last_seen_ms"))
                                    PROFILE_TEXTS.forEach { if (!data.isNull(it)) put(it, data.getString(it)) }
                                })
                                else -> db.insertOrThrow("connection_reports", null, ContentValues().apply {
                                    put(DISH, data.takeDish()); data.remove(BackupRecordCodec.REPORT_KEY)
                                    put("report_key", key); put("start_ms", data.getLong("start")); put("end_ms", data.getLong("end"))
                                    put("kind", data.getString("kind")); put("zone", data.getString("zone")); put("grade", data.getString("grade"))
                                    put("generated_ms", data.getLong("generated")); put("payload", data.toString())
                                })
                            }
                        }
                    }
                    counts[category] = BackupMergeCount(added, existing, ignored)
                }
            }
            // Rows whose archive had no profile for them must still be reachable.
            if (restoreId != null) listOf("history" to "time_ms", "connection_tests" to "started_at",
                "observation_days" to "start_ms", "connection_reports" to "start_ms").forEach { (table, time) ->
                db.execSQL("INSERT OR IGNORE INTO antenna_profiles($DISH, first_seen_ms, last_seen_ms) " +
                    "SELECT $DISH, MIN($time), MAX($time) FROM $table WHERE $DISH IS NOT NULL GROUP BY $DISH")
            }
            if (restoreId != null) db.insertOrThrow("backup_restore_receipts", null, ContentValues().apply {
                put("restore_id", restoreId); put("backup_id", backup.manifest.id); put("committed_ms", System.currentTimeMillis())
            })
            keys.execSQL("DROP TABLE backup_history_keys")
            keys.setTransactionSuccessful()
        } finally { keys.endTransaction() }
        return counts
    }
    private fun JSONObject.takeDish(): String? = (if (isNull(DISH)) null else getString(DISH)).also { remove(DISH) }
    private fun AntennaProfile.backupJson() = JSONObject().put(DISH, dishId).put("display_name", displayName ?: JSONObject.NULL)
        .put("hardware_version", hardwareVersion ?: JSONObject.NULL).put("generation_label", generationLabel ?: JSONObject.NULL)
        .put("first_seen_ms", firstSeenMs).put("last_seen_ms", lastSeenMs)
    /** What this phone already knows wins, above all the name the user gave; the archive only fills blanks. */
    private fun completeProfile(data: JSONObject) {
        val dish = data.getString(DISH)
        db.execSQL("UPDATE antenna_profiles SET first_seen_ms = MIN(first_seen_ms, ?), last_seen_ms = MAX(last_seen_ms, ?) WHERE $DISH = ?",
            arrayOf<Any>(data.getLong("first_seen_ms"), data.getLong("last_seen_ms"), dish))
        PROFILE_TEXTS.forEach { field -> if (!data.isNull(field))
            db.execSQL("UPDATE antenna_profiles SET $field = COALESCE($field, ?) WHERE $DISH = ?", arrayOf<Any>(data.getString(field), dish)) }
    }
    private fun seeded(keys: SQLiteDatabase, key: String) = keys.rawQuery(
        "SELECT 1 FROM backup_history_keys WHERE identity = ?", arrayOf(key)).use { it.moveToFirst() }
    /** The same summary may already be here under the dish the user gave it. */
    private fun attributedDay(key: String, data: JSONObject): Boolean {
        val day = backupCanonical(data.getJSONObject("day"))
        return attributed("observation_days", "day_key", key).any { backupCanonical(it.getJSONObject("day")) == day }
    }
    private fun attributedReport(key: String, data: JSONObject): Boolean =
        attributed("connection_reports", "report_key", key).any { it.getLong("generated") == data.getLong("generated") }
    private fun attributed(table: String, field: String, key: String): List<JSONObject> = db.rawQuery(
        "SELECT payload FROM $table WHERE $DISH IS NOT NULL AND start_ms = ? AND substr($field, 1, length(?)) = ?",
        arrayOf(Regex("[0-9]{4,}").find(key)!!.value, "$key|", "$key|")).use { c ->
        buildList { while (c.moveToNext()) add(JSONObject(c.getString(0))) }
    }
    // A legacy empty placeholder must not suppress a real summary imported under the same key.
    private fun preservedDayExists(key: String): Boolean = db.rawQuery(
        "SELECT payload FROM observation_days WHERE day_key = ?", arrayOf(key)).use { c ->
        c.moveToFirst() && ConnectionHealthJson.day(JSONObject(c.getString(0)).getJSONObject("day")).hasPreservedData
    }
    private fun exists(table: String, field: String, key: String) = db.rawQuery(
        "SELECT 1 FROM $table WHERE $field = ? LIMIT 1", arrayOf(key)).use { it.moveToFirst() }
    private fun newestHistoryId() = db.rawQuery("SELECT COALESCE(MAX(id), 0) FROM history", null)
        .use { it.moveToFirst(); it.getLong(0) }
    private class HistoryRow(val id: Long, val time: Long, val data: JSONObject)
    private fun history(category: BackupCategory?, newest: Long, visit: (JSONObject) -> Unit) {
        val sql = BackupHistorySql.page(BackupRecordCodec.historyFields, category)
        visitPages<HistoryRow>(PAGE_ROWS, { last, limit ->
            val time = (last?.time ?: Long.MIN_VALUE).toString()
            db.rawQuery(sql, arrayOf(newest.toString(), time, time, (last?.id ?: Long.MIN_VALUE).toString(), limit.toString())).use { c ->
                val timeColumn = c.getColumnIndexOrThrow("time_ms")
                buildList { while (c.moveToNext()) add(HistoryRow(c.getLong(0), c.getLong(timeColumn), c.historyData())) }
            }
        }) { visit(it.data) }
    }
    /** Small tables with large payloads: keys first, then one short read per row. A deleted row is skipped. */
    private fun stored(table: String, key: String, order: String, extra: String? = null, where: String = "1",
        visit: (Cursor, String) -> Unit) {
        val keys = db.rawQuery("SELECT $key FROM $table WHERE $where ORDER BY $order", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        keys.forEach { value ->
            db.rawQuery("SELECT payload, ${listOfNotNull(key, extra).joinToString(",")} FROM $table WHERE $key = ?",
                arrayOf(value)).use { c -> if (c.moveToFirst()) visit(c, c.getString(0)) }
        }
    }
    private fun Cursor.historyData() = JSONObject().apply {
        BackupRecordCodec.historyFields.forEachIndexed { field, name ->
            val index = field + 1 // The row id, used only to continue the page, comes first.
            if (isNull(index) && name in BackupRecordCodec.historyOptional) return@forEachIndexed
            put(name, if (isNull(index)) JSONObject.NULL else when (name) {
                in BackupRecordCodec.historyTexts -> getString(index)
                in BackupRecordCodec.historyIntegers -> getLong(index)
                else -> getDouble(index)
            })
        }
    }
    private fun historyValues(data: JSONObject) = ContentValues().apply {
        BackupRecordCodec.historyFields.forEach { field ->
            if (data.isNull(field)) putNull(field) else when (field) {
                in BackupRecordCodec.historyTexts -> put(field, data.getString(field))
                in BackupRecordCodec.historyIntegers -> put(field, data.getLong(field))
                else -> put(field, data.getDouble(field))
            }
        }
    }
    private companion object {
        const val PAGE_ROWS = 1_000
        const val DISH = DishIdentity.KEY
        const val ANY_DISH = "any:"
        const val UNIDENTIFIED = "unidentified:"
        val PROFILE_TEXTS = listOf("display_name", "hardware_version", "generation_label")
    }
}
