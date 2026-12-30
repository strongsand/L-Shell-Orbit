package io.github.strongsand.lshell

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import io.github.strongsand.lshell.beaconprotocol.DishIdentity
import io.github.strongsand.lshell.core.model.DishModel

/** One physical dish, identified by the hardware id it reports. */
data class AntennaProfile(
    val dishId: String,
    /** Chosen by the user; no automatic update ever changes it. */
    val displayName: String? = null,
    /** Null while only an Android Beacon has seen this dish: its rows carry the id alone. */
    val hardwareVersion: String? = null,
    val generationLabel: String? = null,
    val firstSeenMs: Long,
    val lastSeenMs: Long
)

/**
 * Whose rows a query reads. A series never joins two dishes, and rows without an identified dish
 * ([Legacy]) are a timeline of their own until the user says which dish they belong to.
 */
sealed interface AntennaScope {
    /** Only for totals and lists that are not a series, such as the results of every speed test. */
    data object All : AntennaScope
    data object Legacy : AntennaScope
    data class Dish(val id: String) : AntennaScope

    val dishId: String? get() = (this as? Dish)?.id

    fun includes(dishId: String?): Boolean = when (this) {
        All -> true
        Legacy -> dishId == null
        is Dish -> dishId == id
    }

    /** Appended to an existing WHERE; [arguments] follow the arguments already there. */
    val condition: String get() = when (this) {
        All -> ""
        Legacy -> " AND dish_id IS NULL"
        is Dish -> " AND dish_id = ?"
    }
    val arguments: Array<String> get() = dishId?.let { arrayOf(it) } ?: emptyArray()

    /** Suffix of the stored keys that existed before profiles. Without a dish they stay unchanged. */
    val keySuffix: String get() = dishId?.let { "|$it" }.orEmpty()

    companion object { fun of(dishId: String?): AntennaScope = dishId?.let(::Dish) ?: Legacy }
}

/** Additive schema 9 -> 10. Existing rows keep a null dish: nothing in them says which one it was. */
internal object AntennaSchema {
    val tables = listOf("history", "connection_tests", "observation_days", "connection_reports")
    private val statements = listOf(
        "CREATE TABLE IF NOT EXISTS antenna_profiles (dish_id TEXT NOT NULL PRIMARY KEY, display_name TEXT, " +
            "hardware_version TEXT, generation_label TEXT, first_seen_ms INTEGER NOT NULL, last_seen_ms INTEGER NOT NULL)",
        // sequence: newest one ever stored, kept when the rows of a dish are removed.
        // dish_id: the user's explicit answer for a Beacon that does not report the dish.
        "CREATE TABLE IF NOT EXISTS antenna_beacons (beacon_id TEXT NOT NULL PRIMARY KEY, sequence INTEGER, dish_id TEXT)",
        "CREATE INDEX history_dish_time ON history(dish_id, time_ms)",
        // Two dishes may share a boot second and a counter. NULLs stay unique among themselves.
        "DROP INDEX IF EXISTS history_source",
        "CREATE UNIQUE INDEX history_source ON history(source_boot, source_counter, COALESCE(dish_id, '')) " +
            "WHERE kind = 'terminal_history'"
    )

    fun addTo(db: SQLiteDatabase) {
        tables.forEach { db.execSQL("ALTER TABLE $it ADD COLUMN dish_id TEXT") }
        statements.forEach(db::execSQL)
    }
}

/** Stable, language-neutral family name; null for a revision this app cannot name. */
internal fun dishGenerationLabel(hardwareVersion: String?): String? = when (DishModel.fromHardware(hardwareVersion.orEmpty())) {
    DishModel.REV4 -> "Rev4"
    DishModel.MINI -> "Mini"
    DishModel.MINI_2 -> "Mini 2"
    DishModel.UNKNOWN -> null
}

internal const val MAX_ANTENNA_NAME = 40

/** Null removes the name. Control characters would break a one-line label. */
internal fun antennaNameOrNull(raw: String?): String? =
    raw?.filterNot { it.isISOControl() }?.trim()?.take(MAX_ANTENNA_NAME)?.trim()?.takeIf { it.isNotEmpty() }

/** What the "previous history" profile holds, for the screen that manages the profiles. */
internal data class LegacyHistory(val lastSeenMs: Long?, val beaconIds: List<String>)

internal object AntennaProfileSql {
    private const val LAST_SEEN_STEP_MS = 60_000L

    /**
     * Called for every valid answer, so an unchanged profile costs one indexed read. True when the
     * profile is new or its model became known, which is when an open list must be read again.
     */
    fun observe(db: SQLiteDatabase, dishId: String, hardware: String?, first: Long, last: Long = first): Boolean {
        if (first <= 0L || last < first) return false
        val version = hardware?.trim()?.takeIf { it.isNotEmpty() }
        val known = get(db, dishId)
        if (known != null && (version == null || version == known.hardwareVersion) &&
            first >= known.firstSeenMs && last - known.lastSeenMs < LAST_SEEN_STEP_MS) return false
        db.insertWithOnConflict("antenna_profiles", null, ContentValues().apply {
            put("dish_id", dishId); put("first_seen_ms", first); put("last_seen_ms", last)
        }, SQLiteDatabase.CONFLICT_IGNORE)
        db.execSQL("UPDATE antenna_profiles SET first_seen_ms = MIN(first_seen_ms, ?), last_seen_ms = MAX(last_seen_ms, ?) " +
            "WHERE dish_id = ?", arrayOf<Any>(first, last, dishId))
        if (version != null) db.update("antenna_profiles", ContentValues().apply {
            put("hardware_version", version); put("generation_label", dishGenerationLabel(version))
        }, "dish_id = ?", arrayOf(dishId))
        return known == null || version != null && version != known.hardwareVersion
    }

    fun get(db: SQLiteDatabase, dishId: String): AntennaProfile? = read(db, " WHERE dish_id = ?", arrayOf(dishId)).firstOrNull()
    fun list(db: SQLiteDatabase): List<AntennaProfile> = read(db, " ORDER BY last_seen_ms DESC, dish_id", null)

    private fun read(db: SQLiteDatabase, clause: String, args: Array<String>?): List<AntennaProfile> = db.rawQuery(
        "SELECT dish_id, display_name, hardware_version, generation_label, first_seen_ms, last_seen_ms FROM antenna_profiles$clause",
        args).use { c -> buildList {
            while (c.moveToNext()) add(AntennaProfile(c.getString(0), c.getString(1), c.getString(2), c.getString(3),
                c.getLong(4), c.getLong(5)))
        } }

    fun rename(db: SQLiteDatabase, dishId: String, name: String?) {
        db.update("antenna_profiles", ContentValues().apply { put("display_name", antennaNameOrNull(name)) },
            "dish_id = ?", arrayOf(dishId))
    }

    /** Null when every stored row has its dish. */
    fun legacy(db: SQLiteDatabase): LegacyHistory? {
        if (AntennaSchema.tables.none { table -> db.rawQuery("SELECT 1 FROM $table WHERE dish_id IS NULL LIMIT 1", null)
            .use { it.moveToFirst() } }) return null
        val last = db.rawQuery("SELECT MAX(time_ms) FROM history WHERE dish_id IS NULL", null)
            .use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
        val beacons = db.rawQuery("SELECT DISTINCT beacon_id FROM history WHERE dish_id IS NULL AND source = 'BEACON' " +
            "AND beacon_id IS NOT NULL", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        return LegacyHistory(last, beacons)
    }

    /**
     * The user's own answer to "which dish was this?". Nothing calls it automatically. Phone rows win
     * over a Beacon row within the usual tolerance, exactly as if both had arrived with this dish.
     */
    fun attributeLegacy(db: SQLiteDatabase, dishId: String, beacons: List<String>, now: Long) = transaction(db) {
        require(get(db, dishId) != null) { "Unknown dish." }
        rememberCursors(db, " AND dish_id IS NULL", emptyArray())
        val target = arrayOf<Any>(dishId)
        db.execSQL("DELETE FROM history WHERE dish_id IS NULL AND kind = 'terminal_history' AND EXISTS (SELECT 1 FROM history h " +
            "WHERE h.kind = 'terminal_history' AND h.source_boot = history.source_boot AND h.source_counter = history.source_counter " +
            "AND h.dish_id = ?)", target)
        db.execSQL("DELETE FROM history WHERE dish_id IS NULL AND source = 'BEACON' AND EXISTS (SELECT 1 FROM history h " +
            "WHERE h.dish_id = ? AND h.time_ms BETWEEN history.time_ms - $HISTORY_OVERLAP_MS AND history.time_ms + $HISTORY_OVERLAP_MS " +
            "AND $PHONE_SAMPLE)", target)
        db.execSQL("UPDATE antenna_profiles SET first_seen_ms = MIN(first_seen_ms, " +
            "COALESCE((SELECT MIN(time_ms) FROM history WHERE dish_id IS NULL), first_seen_ms)) WHERE dish_id = ?", target)
        db.execSQL("UPDATE history SET dish_id = ? WHERE dish_id IS NULL", target)
        db.execSQL("UPDATE connection_tests SET dish_id = ? WHERE dish_id IS NULL", target)
        // A closed summary is never recalculated: one with the same period keeps a key of its own.
        listOf("observation_days" to "day_key", "connection_reports" to "report_key").forEach { (table, key) ->
            db.execSQL("UPDATE $table SET $key = $key || '|' || ? || CASE WHEN EXISTS (SELECT 1 FROM $table o " +
                "WHERE o.$key = $table.$key || '|' || ?) THEN '|$now' ELSE '' END, dish_id = ? WHERE dish_id IS NULL",
                arrayOf<Any>(dishId, dishId, dishId))
        }
        beacons.forEach { link(db, it, dishId) }
    }

    /** Removes one timeline. Neither another dish nor the Beacon sync position is affected. */
    fun remove(db: SQLiteDatabase, scope: AntennaScope) = transaction(db) {
        require(scope != AntennaScope.All)
        rememberCursors(db, scope.condition, scope.arguments)
        val where = scope.condition.removePrefix(" AND ")
        AntennaSchema.tables.forEach { db.delete(it, where, scope.arguments) }
        scope.dishId?.let {
            db.delete("antenna_profiles", "dish_id = ?", arrayOf(it))
            db.execSQL("UPDATE antenna_beacons SET dish_id = NULL WHERE dish_id = ?", arrayOf<Any>(it))
        }
    }

    private fun rememberCursors(db: SQLiteDatabase, condition: String, arguments: Array<String>) {
        val newest = db.rawQuery("SELECT beacon_id, MAX(beacon_sequence) FROM history WHERE source = 'BEACON' " +
            "AND beacon_id IS NOT NULL AND beacon_sequence IS NOT NULL$condition GROUP BY beacon_id", arguments).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0) to c.getLong(1)) }
        }
        newest.forEach { (beacon, sequence) ->
            ensureBeacon(db, beacon)
            db.execSQL("UPDATE antenna_beacons SET sequence = MAX(COALESCE(sequence, -1), ?) WHERE beacon_id = ?",
                arrayOf<Any>(sequence, beacon))
        }
    }

    fun beaconSequence(db: SQLiteDatabase, beaconId: String): Long = db.rawQuery(
        "SELECT sequence FROM antenna_beacons WHERE beacon_id = ?", arrayOf(beaconId))
        .use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else -1L }

    /** Null [dishId] undoes the link; rows already stored keep their dish. */
    fun link(db: SQLiteDatabase, beaconId: String, dishId: String?) {
        ensureBeacon(db, beaconId)
        db.update("antenna_beacons", ContentValues().apply { put("dish_id", dishId) }, "beacon_id = ?", arrayOf(beaconId))
    }

    /** Beacons without dish identification that the user linked to a dish. */
    fun links(db: SQLiteDatabase): Map<String, String> = db.rawQuery(
        "SELECT beacon_id, dish_id FROM antenna_beacons WHERE dish_id IS NOT NULL", null).use { c ->
        buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) }
    }

    private fun ensureBeacon(db: SQLiteDatabase, beaconId: String) {
        db.insertWithOnConflict("antenna_beacons", null, ContentValues().apply { put("beacon_id", beaconId) },
            SQLiteDatabase.CONFLICT_IGNORE)
    }

    private inline fun transaction(db: SQLiteDatabase, block: () -> Unit) {
        db.beginTransaction()
        try { block(); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    /** A phone row that carries more than the internal consumption saved beside a Beacon row. */
    const val PHONE_SAMPLE = "source = 'LOCAL_PHONE' AND (kind = 'reading' OR (kind = 'terminal_history' AND " +
        "(consumption_watts IS NULL OR download IS NOT NULL OR upload IS NOT NULL OR " +
        "latency IS NOT NULL OR drop_rate IS NOT NULL OR power_watts IS NOT NULL)))"
}

internal val io.github.strongsand.lshell.core.model.DishySnapshot.dishId: String?
    get() = DishIdentity.normalize(deviceInfo.id)
