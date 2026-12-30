package io.github.strongsand.lshell
import io.github.strongsand.lshell.core.network.grpc.TerminalHistoryClock
import io.github.strongsand.lshell.core.network.grpc.terminalHistorySize
import io.github.strongsand.lshell.core.network.grpc.terminalHistoryValue

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.strongsand.lshell.beaconprotocol.DishIdentity
import io.github.strongsand.lshell.core.model.DishState
import io.github.strongsand.lshell.core.model.DishySnapshot
import io.github.strongsand.lshell.core.model.DishBatteryEvent
import io.github.strongsand.lshell.core.model.DishPowerOff
import io.github.strongsand.lshell.core.data.TerminalHistoryKey
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import io.github.strongsand.lshell.beacon.BeaconSample
import io.github.strongsand.lshell.beacon.BeaconSampleSource

data class HistoryEntry(
    val timestamp: Long,
    val kind: String,
    val label: String,
    val downloadMbps: Float = Float.NaN,
    val uploadMbps: Float = Float.NaN,
    val latencyMs: Float = Float.NaN,
    val dropPercent: Float = Float.NaN,
    val obstructionPercent: Float = Float.NaN,
    val uptimeSeconds: Long? = null,
    val ethernetMbps: Int? = null,
    val dishState: String? = null,
    val activeAlerts: String? = null,
    val powerWatts: Float? = null,
    val signal: Float? = null,
    val source: BeaconSampleSource = BeaconSampleSource.LOCAL_PHONE,
    val beaconId: String? = null,
    val beaconSequence: Long? = null,
    val signalQuality: Float? = null,
    val batteryPercent: Float? = null,
    val batteryTemperatureC: Float? = null,
    val batteryCharging: Boolean? = null,
    val consumptionWatts: Float? = null,
    val historyKey: TerminalHistoryKey? = null,
    /** Hardware id of the dish. Null when the row does not say which dish it came from. */
    val dishId: String? = null
)

internal object AdvancedHistoryColumns {
    val definitions = linkedMapOf("signal_quality" to "REAL", "battery_percent" to "REAL",
        "battery_temperature_c" to "REAL", "battery_charging" to "INTEGER", "consumption_watts" to "REAL")

    fun addTo(db: SQLiteDatabase) {
        definitions.forEach { (field, type) -> db.execSQL("ALTER TABLE history ADD COLUMN $field $type") }
    }
}

/** One local row per background poll plus state/alert events; never stores location. The only identifier is the dish id, which keeps antennas apart. */
class HistoryStore(private val context: Context) : SQLiteOpenHelper(context, "dish_history.db", null, BackupDatabaseSchema.VERSION),
    io.github.strongsand.lshell.beacon.BeaconHistorySink {
    init { BackupGate.ensureRecovered(context) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE history (id INTEGER PRIMARY KEY AUTOINCREMENT, time_ms INTEGER NOT NULL, kind TEXT NOT NULL, label TEXT NOT NULL, download REAL, upload REAL, latency REAL, drop_rate REAL, obstruction REAL, source_counter INTEGER, source_boot INTEGER, uptime_seconds INTEGER, ethernet_mbps INTEGER, dish_state TEXT, active_alerts TEXT, power_watts REAL, signal REAL, source TEXT NOT NULL DEFAULT 'LOCAL_PHONE', beacon_id TEXT, beacon_sequence INTEGER)")
        db.execSQL("CREATE INDEX history_time ON history(time_ms)")
        db.execSQL("CREATE UNIQUE INDEX history_source ON history(source_boot, source_counter) WHERE kind = 'terminal_history'")
        db.execSQL("CREATE UNIQUE INDEX history_beacon_source ON history(beacon_id, beacon_sequence) WHERE source = 'BEACON'")
        ObservabilitySchema.statements.forEach(db::execSQL)
        db.execSQL(BackupDatabaseSchema.RECEIPT_SQL)
        AdvancedHistoryColumns.addTo(db)
        AntennaSchema.addTo(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE history ADD COLUMN source_counter INTEGER")
            db.execSQL("ALTER TABLE history ADD COLUMN source_boot INTEGER")
            db.execSQL("CREATE UNIQUE INDEX history_source ON history(source_boot, source_counter) WHERE kind = 'terminal_history'")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE history ADD COLUMN uptime_seconds INTEGER")
            db.execSQL("ALTER TABLE history ADD COLUMN ethernet_mbps INTEGER")
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE history ADD COLUMN dish_state TEXT")
            db.execSQL("ALTER TABLE history ADD COLUMN active_alerts TEXT")
            db.execSQL("ALTER TABLE history ADD COLUMN power_watts REAL")
        }
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE history ADD COLUMN source TEXT NOT NULL DEFAULT 'LOCAL_PHONE'")
            db.execSQL("ALTER TABLE history ADD COLUMN beacon_id TEXT")
            db.execSQL("ALTER TABLE history ADD COLUMN beacon_sequence INTEGER")
            db.execSQL("CREATE UNIQUE INDEX history_beacon_source ON history(beacon_id, beacon_sequence) WHERE source = 'BEACON'")
        }
        if (oldVersion < 6) db.execSQL("ALTER TABLE history ADD COLUMN signal REAL")
        if (oldVersion < 7) ObservabilitySchema.statements.forEach(db::execSQL)
        if (oldVersion < 8) db.execSQL(BackupDatabaseSchema.RECEIPT_SQL)
        if (oldVersion < 9) AdvancedHistoryColumns.addTo(db)
        if (oldVersion < 10) AntennaSchema.addTo(db)
    }

    fun addReading(snapshot: DishySnapshot) {
        // First, so that a retried reading finds the event already stored.
        dishPowerOffEvent(snapshot)?.let(::importPowerOff)
        observeDish(snapshot)
        addStatus(snapshot)
    }

    /** Creates or refreshes the profile of the dish that just answered. A cached answer proves nothing. */
    internal fun observeDish(snapshot: DishySnapshot) {
        if (!snapshot.isOnline || snapshot.isFromCache) return
        val dish = snapshot.dishId ?: return
        if (AntennaProfileSql.observe(writableDatabase, dish, snapshot.deviceInfo.hardwareVersion, snapshot.timestamp))
            AntennaProfiles.changed()
    }

    /** The same start of the dish is estimated again at every answer: one event per start. */
    private fun importPowerOff(event: HistoryEntry) {
        // A row from before profiles may be this same start, so it also counts as already stored.
        writableDatabase.execSQL("INSERT INTO history(time_ms, kind, label, dish_id) SELECT ?, 'event', ?, ? " +
            "WHERE NOT EXISTS (SELECT 1 FROM history WHERE kind = 'event' AND label = ? AND time_ms BETWEEN ? AND ? " +
            "AND (dish_id IS NULL OR dish_id = ?))",
            arrayOf<Any?>(event.timestamp, event.label, event.dishId, event.label,
                event.timestamp - POWER_OFF_TOLERANCE_MS, event.timestamp + POWER_OFF_TOLERANCE_MS, event.dishId))
    }

    private fun addStatus(snapshot: DishySnapshot) = insert(HistoryEntry(
        timestamp = snapshot.timestamp,
        kind = "reading",
        label = snapshot.state.displayName,
        downloadMbps = snapshot.throughput.downlinkMbps,
        uploadMbps = snapshot.throughput.uplinkMbps,
        latencyMs = snapshot.latency.popPingLatencyMs,
        dropPercent = snapshot.latency.popPingDropRate * 100f,
        obstructionPercent = snapshot.obstruction.obstructionPercentage,
        uptimeSeconds = snapshot.deviceInfo.uptimeSeconds.takeIf { it > 0L },
        ethernetMbps = snapshot.deviceInfo.ethSpeedMbps,
        dishState = snapshot.state.name,
        activeAlerts = snapshot.alerts.getActiveAlertsList().joinToString("|").takeIf { it.isNotBlank() },
        signalQuality = snapshot.signalQuality?.raw,
        batteryPercent = snapshot.powerSource?.battery?.stateOfChargePercent?.toFloat(),
        batteryTemperatureC = snapshot.powerSource?.battery?.temperatureC,
        batteryCharging = snapshot.powerSource?.battery?.charging,
        dishId = snapshot.dishId
    ))

    fun addEvent(label: String, timestamp: Long = System.currentTimeMillis(), dishId: String? = null) =
        insert(HistoryEntry(timestamp, "event", label, dishId = dishId))

    internal fun importDishBatteryEvents(events: List<DishBatteryEvent>, dishId: String? = null): List<DishBatteryEvent> {
        if (events.isEmpty()) return emptyList()
        val db = writableDatabase
        db.beginTransaction()
        return try {
            val inserted = db.compileStatement("""
                INSERT INTO history(time_ms, kind, label, dish_id)
                SELECT ?, 'event', ?, ?
                WHERE NOT EXISTS (SELECT 1 FROM history WHERE time_ms = ? AND kind = 'event' AND label = ?
                    AND (dish_id IS NULL OR dish_id = ?))
            """.trimIndent()).use { statement ->
                events.filter { event ->
                    val label = "Alerta: ${event.alert.name}"
                    statement.bindLong(1, event.startEpochMillis)
                    statement.bindString(2, label)
                    if (dishId == null) statement.bindNull(3) else statement.bindString(3, dishId)
                    statement.bindLong(4, event.startEpochMillis)
                    statement.bindString(5, label)
                    if (dishId == null) statement.bindNull(6) else statement.bindString(6, dishId)
                    statement.executeInsert() != -1L
                }
            }
            db.setTransactionSuccessful()
            inserted
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Imports missing Beacon rows into the same history used by reports and charts. Sequence IDs
     * make retries idempotent; a nearby valid phone/terminal row wins to avoid double samples.
     * Each row keeps the dish the Beacon reported; without one it takes only a dish the user linked.
     */
    override fun importBeaconSamples(samples: List<BeaconSample>): Int {
        if (samples.isEmpty()) return 0
        val ordered = samples.filter { sample ->
            sample.beaconId.isNotBlank() && sample.sequence >= 0L && sample.timestampMillis > 0L &&
                listOfNotNull(sample.downloadMbps, sample.uploadMbps, sample.latencyMs,
                    sample.dropPercent, sample.obstructionPercent, sample.powerWatts, sample.signal).all { it.isFinite() }
        }.sortedBy { it.sequence }
        if (ordered.isEmpty()) return 0
        val db = writableDatabase
        var inserted = 0
        var created = false
        var withoutDish = false
        db.beginTransaction()
        try {
            val bounds = historyOverlapBounds(ordered.minOf { it.timestampMillis }, ordered.maxOf { it.timestampMillis })
            // This transaction cannot change the opposite-source candidate set: new rows are beacon_history.
            // Rows of another dish at the same moment are not duplicates.
            val phoneTimes = HashMap<String?, HistoryTimestampIndex>()
            val links = AntennaProfileSql.links(db)
            val seen = HashMap<String, LongArray>()
            ordered.forEach { sample ->
                val dish = DishIdentity.normalize(sample.dishId) ?: links[sample.beaconId]
                // No contact is not a sighting, but its row still needs a profile to be found again.
                if (dish != null && (sample.dishState != DishState.UNREACHABLE.name || AntennaProfileSql.get(db, dish) == null))
                    seen.getOrPut(dish) { longArrayOf(sample.timestampMillis, sample.timestampMillis) }
                        .let { it[0] = minOf(it[0], sample.timestampMillis); it[1] = maxOf(it[1], sample.timestampMillis) }
                if (phoneTimes.getOrPut(dish) { overlapTimestamps(db, AntennaProfileSql.PHONE_SAMPLE, bounds, AntennaScope.of(dish)) }
                        .overlaps(sample.timestampMillis)) return@forEach
                val values = ContentValues().apply {
                    put("time_ms", sample.timestampMillis)
                    put("kind", "beacon_history")
                    put("label", "Histórico do Beacon")
                    sample.downloadMbps?.let { put("download", it.coerceAtLeast(0f)) }
                    sample.uploadMbps?.let { put("upload", it.coerceAtLeast(0f)) }
                    sample.latencyMs?.let { put("latency", it.coerceAtLeast(0f)) }
                    sample.dropPercent?.let { put("drop_rate", it.coerceIn(0f, 100f)) }
                    sample.obstructionPercent?.let { put("obstruction", it.coerceIn(0f, 100f)) }
                    sample.powerWatts?.takeIf { it > 0f }?.let { put("power_watts", it) }
                    sample.signal?.let { put("signal", it) }
                    sample.dishCounter?.let { put("source_counter", it) }
                    sample.dishState?.let { put("dish_state", it) }
                    sample.activeAlerts.joinToString("|").takeIf { it.isNotBlank() }
                        ?.let { put("active_alerts", it) }
                    put("source", sample.source.name)
                    put("beacon_id", sample.beaconId)
                    put("beacon_sequence", sample.sequence)
                    dish?.let { put("dish_id", it) }
                }
                if (db.insertWithOnConflict("history", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L) {
                    inserted++
                    if (dish == null) withoutDish = true
                }
            }
            // The dish of a Beacon has a profile even if this phone was never connected to it.
            seen.forEach { (dish, times) -> if (AntennaProfileSql.observe(db, dish, null, times[0], times[1])) created = true }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (inserted > 0) HistoryCleanup.afterWrite(context, db)
        if (created || withoutDish) AntennaProfiles.changed()
        return inserted
    }

    override fun latestBeaconSequence(beaconId: String): Long = readableDatabase.rawQuery(
        "SELECT MAX(beacon_sequence) FROM history WHERE source = 'BEACON' AND beacon_id = ?",
        arrayOf(beaconId)
    ).use { cursor -> if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L }
        .coerceAtLeast(AntennaProfileSql.beaconSequence(readableDatabase, beaconId))

    /** Continues the time line of the newest stored counter of this boot, also after a restart. */
    internal fun terminalHistoryOrigin(data: DishyGrpcClient.HistoryReading, boot: Long, receivedAt: Long,
        dishId: String? = null): Long {
        val scope = AntennaScope.of(dishId)
        val previous = readableDatabase.rawQuery("SELECT time_ms, source_counter FROM history " +
            "WHERE kind = 'terminal_history' AND source_boot = ? AND source_counter < ?${scope.condition} " +
            "ORDER BY source_counter DESC LIMIT 1", arrayOf(boot.toString(), data.current.toString()) + scope.arguments).use {
            if (it.moveToFirst()) TerminalHistoryClock.origin(null, it.getLong(1), it.getLong(0)) else null
        }
        return TerminalHistoryClock.origin(previous, data.current - 1L, receivedAt / 1_000L * 1_000L, data.roundTripMs)
    }

    /** The terminal's 1 Hz circular buffer; `current` points past its newest sample. */
    fun importTerminalHistory(data: DishyGrpcClient.HistoryReading, afterCounter: Long, boot: Long,
        origin: Long, dishId: String? = null): Int {
        val size = terminalHistorySize(data)
        if (size == 0 || data.current <= 0L) return 0
        val first = maxOf(0L, data.current - size, afterCounter + 1)
        val db = writableDatabase
        var inserted = 0
        db.beginTransaction()
        try {
            val firstTimestamp = TerminalHistoryClock.time(origin, first)
            val lastTimestamp = TerminalHistoryClock.time(origin, data.current - 1L)
            // Inserts remain LOCAL_PHONE; the BEACON overlap set is unchanged within this transaction.
            val beaconTimes by lazy(LazyThreadSafetyMode.NONE) {
                overlapTimestamps(db, "source = 'BEACON'", historyOverlapBounds(firstTimestamp, lastTimestamp), AntennaScope.of(dishId))
            }
            for (counter in first until data.current) {
                val down = terminalHistoryValue(data.downloadMbps, data.current, counter)?.takeIf { it >= 0f }
                val up = terminalHistoryValue(data.uploadMbps, data.current, counter)?.takeIf { it >= 0f }
                val latency = terminalHistoryValue(data.latencyMs, data.current, counter)?.takeIf { it > 0f }
                val drop = terminalHistoryValue(data.dropPercent, data.current, counter)?.takeIf { it in 0f..100f }
                val power = terminalHistoryValue(data.powerWatts, data.current, counter)?.takeIf { it > 0f }
                val consumption = terminalHistoryValue(data.consumptionWatts, data.current, counter)?.takeIf { it >= 0f }
                if (down == null && up == null && latency == null && drop == null && power == null && consumption == null) continue
                val timestamp = TerminalHistoryClock.time(origin, counter)
                val overlapsBeacon = beaconTimes.overlaps(timestamp)
                if (overlapsBeacon && consumption == null) continue
                val values = ContentValues().apply {
                    put("time_ms", timestamp)
                    put("kind", "terminal_history")
                    put("label", "Histórico da antena")
                    if (!overlapsBeacon) {
                        down?.let { put("download", it) }
                        up?.let { put("upload", it) }
                        latency?.let { put("latency", it) }
                        drop?.let { put("drop_rate", it) }
                        power?.let { put("power_watts", it) }
                    }
                    put("source_counter", counter)
                    put("source_boot", boot)
                    consumption?.let { put("consumption_watts", it) }
                    dishId?.let { put("dish_id", it) }
                }
                if (db.insertWithOnConflict("history", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L)
                    inserted++
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (inserted > 0) HistoryCleanup.afterWrite(context, db)
        return inserted
    }

    private fun overlapTimestamps(db: SQLiteDatabase, selection: String, bounds: LongRange,
        scope: AntennaScope): HistoryTimestampIndex =
        db.rawQuery("SELECT time_ms FROM history WHERE $selection AND time_ms BETWEEN ? AND ?${scope.condition} ORDER BY time_ms ASC",
            arrayOf(bounds.first.toString(), bounds.last.toString()) + scope.arguments).use { cursor ->
            HistoryTimestampIndex(LongArray(cursor.count) { cursor.moveToNext(); cursor.getLong(0) })
        }

    private fun insert(entry: HistoryEntry) {
        val values = ContentValues().apply {
            put("time_ms", entry.timestamp)
            put("kind", entry.kind)
            put("label", entry.label)
            entry.downloadMbps.takeIf { it.isFinite() }?.let { put("download", it) }
            entry.uploadMbps.takeIf { it.isFinite() }?.let { put("upload", it) }
            entry.latencyMs.takeIf { it.isFinite() }?.let { put("latency", it) }
            entry.dropPercent.takeIf { it.isFinite() }?.let { put("drop_rate", it) }
            entry.obstructionPercent.takeIf { it.isFinite() }?.let { put("obstruction", it) }
            entry.uptimeSeconds?.let { put("uptime_seconds", it) }
            entry.ethernetMbps?.let { put("ethernet_mbps", it) }
            entry.dishState?.let { put("dish_state", it) }
            entry.activeAlerts?.let { put("active_alerts", it) }
            entry.powerWatts?.let { put("power_watts", it) }
            entry.signal?.let { put("signal", it) }
            entry.signalQuality?.let { put("signal_quality", it) }
            entry.batteryPercent?.let { put("battery_percent", it) }
            entry.batteryTemperatureC?.let { put("battery_temperature_c", it) }
            entry.batteryCharging?.let { put("battery_charging", if (it) 1 else 0) }
            entry.consumptionWatts?.let { put("consumption_watts", it) }
            put("source", entry.source.name)
            entry.beaconId?.let { put("beacon_id", it) }
            entry.beaconSequence?.let { put("beacon_sequence", it) }
            entry.dishId?.let { put("dish_id", it) }
        }
        // A busy or full database reaches the caller, which reports it, instead of losing the row silently.
        writableDatabase.insertOrThrow("history", null, values)
        HistoryCleanup.afterWrite(context, writableDatabase)
    }

    /** Every timeline with stored rows: each dish, then the rows without one. */
    internal fun scopes(): List<AntennaScope> = AntennaProfileSql.list(readableDatabase).map { AntennaScope.Dish(it.dishId) } +
        listOfNotNull(AntennaProfileSql.legacy(readableDatabase)?.let { AntennaScope.Legacy })

    internal fun hasRows(start: Long, end: Long, scope: AntennaScope): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM history WHERE time_ms >= ? AND time_ms < ?${scope.condition} LIMIT 1",
        arrayOf(start.toString(), end.toString()) + scope.arguments).use { it.moveToFirst() }

    fun recent(limit: Int = 300, scope: AntennaScope = AntennaScope.All): List<HistoryEntry> {
        val entries = mutableListOf<HistoryEntry>()
        readableDatabase.query("history", null, "1" + scope.condition, scope.arguments, null, null, "time_ms DESC, id DESC", limit.coerceIn(1, 10000).toString()).use { cursor ->
            entries += cursor.readHistoryEntries()
        }
        return entries
    }

    /** Read-only, day-bounded occurrences; routine telemetry never fills this result. */
    fun eventsBetween(start: Long, end: Long, scope: AntennaScope = AntennaScope.All): List<HistoryEntry> = readableDatabase.query(
        "history", null, "kind = 'event' AND time_ms >= ? AND time_ms < ?" + scope.condition,
        arrayOf(start.toString(), end.toString()) + scope.arguments, null, null, "time_ms DESC, id DESC"
    ).use { it.readHistoryEntries() }

    /** Home-screen widget reads: only the needed columns, streamed in time order. */
    internal fun widgetDrops(start: Long, end: Long, scope: AntennaScope): WidgetDropSummary {
        val drops = WidgetDropAccumulator(start, end)
        readableDatabase.rawQuery("SELECT time_ms, kind, dish_state, drop_rate FROM history " +
            "WHERE time_ms >= ? AND time_ms < ? AND kind IN ('reading','terminal_history','beacon_history')${scope.condition} " +
            "ORDER BY time_ms ASC, id ASC", arrayOf((start - 5_000L).toString(), end.toString()) + scope.arguments).use { cursor ->
            while (cursor.moveToNext()) drops.add(cursor.getLong(0), cursor.getString(1),
                if (cursor.isNull(2)) null else cursor.getString(2), cursor.floatOrNull(3))
        }
        return drops.finish()
    }

    internal fun powerBetween(start: Long, end: Long, scope: AntennaScope): List<Pair<Long, Float>> = readableDatabase.rawQuery(
        "SELECT time_ms, power_watts FROM history WHERE time_ms >= ? AND time_ms < ? AND power_watts IS NOT NULL${scope.condition} " +
            "ORDER BY time_ms ASC", arrayOf(start.toString(), end.toString()) + scope.arguments).use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getFloat(1)) }
    }

    internal fun latestStatusReading(scope: AntennaScope): HistoryEntry? = readableDatabase.query("history", null,
        "kind = 'reading' AND dish_state IS NOT NULL" + scope.condition, scope.arguments, null, null, "time_ms DESC, id DESC", "1")
        .use { it.readHistoryEntries().firstOrNull() }

    /** Charts and reports; [HistoryEntry.signal] and the Beacon identity are not read here. */
    fun between(start: Long, end: Long, scope: AntennaScope = AntennaScope.All): List<HistoryEntry> =
        readableDatabase.query("history", CHART_COLUMNS, "time_ms >= ? AND time_ms < ?" + scope.condition,
            arrayOf(start.toString(), end.toString()) + scope.arguments, null, null, "time_ms ASC, id ASC").use { it.readHistoryEntries() }

    /** The rows of [between] with an electrical reading, for the power cards. */
    internal fun poweredBetween(start: Long, end: Long, scope: AntennaScope): List<HistoryEntry> =
        readableDatabase.query("history", CHART_COLUMNS,
            "time_ms >= ? AND time_ms < ? AND (power_watts IS NOT NULL OR consumption_watts IS NOT NULL)" + scope.condition,
            arrayOf(start.toString(), end.toString()) + scope.arguments, null, null, "time_ms ASC, id ASC").use { it.readHistoryEntries() }

    /**
     * Input power for the energy window, up to 86,400 rows with only the columns it needs. History
     * rows without power are kept, because they end the previous reading; status polls and internal
     * consumption saved beside a Beacon row say nothing about input power.
     */
    internal fun powerObservationsBetween(start: Long, end: Long, scope: AntennaScope): List<HistoryEntry> = readableDatabase.rawQuery(
        "SELECT time_ms, kind, power_watts, source, source_boot, source_counter FROM history " +
            "WHERE time_ms >= ? AND time_ms < ? AND (power_watts IS NOT NULL OR kind = 'beacon_history' OR " +
            "(kind = 'terminal_history' AND (consumption_watts IS NULL OR download IS NOT NULL OR " +
            "upload IS NOT NULL OR latency IS NOT NULL OR drop_rate IS NOT NULL)))${scope.condition} ORDER BY time_ms ASC, id ASC",
        arrayOf(start.toString(), end.toString()) + scope.arguments).use { cursor ->
        val kinds = HashMap<String, String>()
        buildList {
            while (cursor.moveToNext()) {
                val kind = cursor.getString(1).let { kinds.getOrPut(it) { it } }
                add(HistoryEntry(cursor.getLong(0), kind, "", powerWatts = cursor.floatOrNull(2),
                    source = if (cursor.getString(3) == BeaconSampleSource.BEACON.name) BeaconSampleSource.BEACON
                        else BeaconSampleSource.LOCAL_PHONE,
                    historyKey = if (kind == "terminal_history" && !cursor.isNull(4) && !cursor.isNull(5))
                        TerminalHistoryKey(cursor.getLong(4), cursor.getLong(5)) else null))
            }
        }
    }

    private fun android.database.Cursor.readHistoryEntries(): List<HistoryEntry> {
        val entries = ArrayList<HistoryEntry>(count)
        // A day has 86,400 rows and a handful of different texts: keep one copy of each.
        val texts = HashMap<String, String>()
        fun text(index: Int): String = getString(index).let { texts.getOrPut(it) { it } }
        run {
            val cursor = this
            val time = cursor.getColumnIndexOrThrow("time_ms")
            val kind = cursor.getColumnIndexOrThrow("kind")
            val label = cursor.getColumnIndexOrThrow("label")
            val download = cursor.getColumnIndexOrThrow("download")
            val upload = cursor.getColumnIndexOrThrow("upload")
            val latency = cursor.getColumnIndexOrThrow("latency")
            val drop = cursor.getColumnIndexOrThrow("drop_rate")
            val obstruction = cursor.getColumnIndexOrThrow("obstruction")
            val uptime = cursor.getColumnIndex("uptime_seconds")
            val ethernet = cursor.getColumnIndex("ethernet_mbps")
            val state = cursor.getColumnIndex("dish_state")
            val alerts = cursor.getColumnIndex("active_alerts")
            val power = cursor.getColumnIndex("power_watts")
            val signal = cursor.getColumnIndex("signal")
            val source = cursor.getColumnIndex("source")
            val beaconId = cursor.getColumnIndex("beacon_id")
            val beaconSequence = cursor.getColumnIndex("beacon_sequence")
            val quality = cursor.getColumnIndexOrThrow("signal_quality")
            val battery = cursor.getColumnIndexOrThrow("battery_percent")
            val temperature = cursor.getColumnIndexOrThrow("battery_temperature_c")
            val charging = cursor.getColumnIndexOrThrow("battery_charging")
            val consumption = cursor.getColumnIndexOrThrow("consumption_watts")
            val historyBoot = cursor.getColumnIndexOrThrow("source_boot")
            val historyCounter = cursor.getColumnIndexOrThrow("source_counter")
            val dish = cursor.getColumnIndex("dish_id")
            while (cursor.moveToNext()) entries += HistoryEntry(
                cursor.getLong(time), text(kind), text(label),
                cursor.metricOrMissing(download), cursor.metricOrMissing(upload), cursor.metricOrMissing(latency),
                cursor.metricOrMissing(drop), cursor.metricOrMissing(obstruction),
                if (uptime >= 0 && !cursor.isNull(uptime)) cursor.getLong(uptime) else null,
                if (ethernet >= 0 && !cursor.isNull(ethernet)) cursor.getInt(ethernet) else null,
                if (state >= 0 && !cursor.isNull(state)) text(state) else null,
                if (alerts >= 0 && !cursor.isNull(alerts)) text(alerts) else null,
                if (power >= 0 && !cursor.isNull(power)) cursor.getFloat(power) else null,
                if (signal >= 0 && !cursor.isNull(signal)) cursor.getFloat(signal) else null,
                if (source >= 0 && !cursor.isNull(source) &&
                    cursor.getString(source) == BeaconSampleSource.BEACON.name) BeaconSampleSource.BEACON
                    else BeaconSampleSource.LOCAL_PHONE,
                if (beaconId >= 0 && !cursor.isNull(beaconId)) text(beaconId) else null,
                if (beaconSequence >= 0 && !cursor.isNull(beaconSequence)) cursor.getLong(beaconSequence) else null,
                signalQuality = cursor.floatOrNull(quality),
                batteryPercent = cursor.floatOrNull(battery),
                batteryTemperatureC = cursor.floatOrNull(temperature),
                batteryCharging = if (cursor.isNull(charging)) null else cursor.getInt(charging) == 1,
                consumptionWatts = cursor.floatOrNull(consumption),
                historyKey = if (!cursor.isNull(historyBoot) && !cursor.isNull(historyCounter) &&
                    cursor.getString(kind) == "terminal_history")
                    TerminalHistoryKey(cursor.getLong(historyBoot), cursor.getLong(historyCounter)) else null,
                dishId = if (dish >= 0 && !cursor.isNull(dish)) text(dish) else null
            )
        }
        return entries
    }

    private fun android.database.Cursor.metricOrMissing(index: Int): Float =
        storedMetricValue(isNull(index), if (isNull(index)) 0f else getFloat(index))

    private fun android.database.Cursor.floatOrNull(index: Int): Float? =
        if (isNull(index)) null else getFloat(index)

    private companion object {
        val CHART_COLUMNS = arrayOf("time_ms", "kind", "label", "download", "upload", "latency", "drop_rate",
            "obstruction", "uptime_seconds", "ethernet_mbps", "dish_state", "active_alerts", "power_watts", "source",
            "source_boot", "source_counter", "dish_id") + AdvancedHistoryColumns.definitions.keys
    }
}

private const val POWER_OFF_TOLERANCE_MS = 120_000L

/**
 * A reported power-off, dated at the start of the current boot (answer time minus uptime). When the
 * dish went off is not reported; without uptime there is no date and no event.
 */
internal fun dishPowerOffEvent(snapshot: DishySnapshot): HistoryEntry? {
    val reason = DishPowerOff.fromWire(snapshot.rebootReason) ?: return null
    val uptime = snapshot.deviceInfo.uptimeSeconds
    if (!snapshot.isOnline || snapshot.isFromCache || uptime !in 1L..30L * 86_400L) return null
    return HistoryEntry(snapshot.timestamp - uptime * 1_000L, "event", HistoryEventCodec.powerOffLabel(reason),
        dishId = snapshot.dishId)
}

internal fun storedMetricValue(isNull: Boolean, value: Float): Float =
    if (isNull) Float.NaN else value
