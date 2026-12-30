package io.github.strongsand.lshell.beaconhost

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import io.github.strongsand.lshell.core.network.grpc.TerminalHistoryClock
import java.util.UUID
import android.os.SystemClock
import io.github.strongsand.lshell.beaconprotocol.BeaconProtocol
import io.github.strongsand.lshell.beaconprotocol.DishIdentity
import org.json.JSONObject
import org.json.JSONArray

internal class BeaconStore(private val app: Context) : SQLiteOpenHelper(app, "beacon-host.db", null, 5), HostApiStorage {
    init { setWriteAheadLoggingEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        app.assets.open("schema.sql").bufferedReader().use { it.readText() }.split(';')
            .map(String::trim).filter(String::isNotEmpty).forEach(db::execSQL)
        db.execSQL("INSERT INTO host_state(id, beacon_id, dish_generation) VALUES(1, ?, ?)",
            arrayOf(UUID.randomUUID().toString(), UUID.randomUUID().toString()))
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        require(oldVersion in 1..4 && newVersion == 5)
        if (oldVersion == 1) migrate(db, "migration_1_2.sql")
        if (oldVersion <= 2) migrate(db, "migration_2_3.sql")
        if (oldVersion <= 3) migrate(db, "migration_3_4.sql")
        migrate(db, "migration_4_5.sql")
    }
    private fun migrate(db: SQLiteDatabase, asset: String) {
        app.assets.open(asset).bufferedReader().use { it.readText() }.split(';')
            .map(String::trim).filter(String::isNotEmpty).forEach(db::execSQL)
    }
    private val captureSession = UUID.randomUUID().toString()
    private val timeStorage = HostTimeStorage(HostDirectClock(SystemClock.elapsedRealtime()))
    private val bootIdentity by lazy { AndroidBootIdentity.provider(app, ::persistBootGeneration) }
    @Synchronized fun captureClock(): HostClockObservation {
        val elapsed = SystemClock.elapsedRealtime()
        val identity = bootIdentity.identity(elapsed)
        val count = identity.value?.removePrefix("count:")?.toIntOrNull()
            ?.takeIf { identity.source == BootIdentitySource.BOOT_COUNT }
        return HostClockObservation(System.currentTimeMillis(), elapsed, count, identity)
    }
    @Synchronized fun bootCompleted() = bootIdentity.bootCompleted(SystemClock.elapsedRealtime())

    private fun persistBootGeneration(elapsed: Long, bootCompleted: Boolean): PersistedBootGeneration {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val old = db.rawQuery("SELECT generation,last_elapsed_ms FROM host_boot_fallback WHERE id=1", null).use {
                check(it.moveToFirst())
                PersistedBootGeneration(it.getLong(0), if (it.isNull(1)) null else it.getLong(1))
            }
            val next = BootIdentityProvider.fallback(old, elapsed, bootCompleted)
            db.execSQL("UPDATE host_boot_fallback SET generation=?,last_elapsed_ms=? WHERE id=1",
                arrayOf(next.generation, next.lastElapsed))
            db.setTransactionSuccessful()
            return next
        } finally { db.endTransaction() }
    }
    @Synchronized fun enabled(): Boolean = readableDatabase.rawQuery("SELECT enabled FROM host_state WHERE id=1", null)
        .use { it.moveToFirst(); it.getInt(0) == 1 }
    @Synchronized fun setEnabled(enabled: Boolean) {
        writableDatabase.execSQL("UPDATE host_state SET enabled=?, start_issue=0 WHERE id=1", arrayOf(if (enabled) 1 else 0))
    }
    @Synchronized fun startIssue(code: Int) {
        writableDatabase.execSQL("UPDATE host_state SET start_issue=? WHERE id=1", arrayOf(code))
    }
    @Synchronized fun stats(): HostStats {
        val db = readableDatabase
        val path = app.getDatabasePath("beacon-host.db")
        val bytes = listOf(path, java.io.File(path.path + "-wal"), java.io.File(path.path + "-shm")).sumOf { it.length() }
        return db.rawQuery("SELECT beacon_id,enabled,records,last_collection_ms,start_issue,acknowledged_sequence,last_sync_ms,paired_at_ms,unacked_records FROM host_state WHERE id=1", null).use {
            check(it.moveToFirst())
            HostStats(it.getString(0), it.getInt(1) == 1, it.getLong(2),
                if (it.isNull(3)) null else it.getLong(3).takeIf(BeaconProtocol::absoluteTime), bytes, it.getInt(4), it.getLong(5),
                it.getLong(8),
                if (it.isNull(6)) null else it.getLong(6),
                spaceWarning(), scalar(db, "SELECT count(*) FROM samples WHERE time_valid=0"), !it.isNull(7), timeStorage.state(db))
        }
    }
    @Synchronized fun ingest(history: DishyGrpcClient.HistoryReading, status: DishObservation, capture: HostClockObservation): HostSample? {
        val now = capture.wall
        val db = writableDatabase
        db.beginTransaction()
        try {
            val time = timeStorage.observe(db, capture)
            var generation = ""
            var known: String? = null
            fun cursor(it: android.database.Cursor): DishCursor {
                generation = it.getString(0)
                return DishCursor(if (it.isNull(1)) null else it.getLong(1), if (it.isNull(2)) null else it.getLong(2),
                    if (it.isNull(3)) null else it.getInt(3))
            }
            val last = db.rawQuery("SELECT dish_generation,last_counter,last_uptime,last_boot_count,dish_id FROM host_state WHERE id=1", null).use {
                check(it.moveToFirst()); known = it.getString(4); cursor(it)
            }
            // Another dish starts, or continues, its own series: counters of two dishes are never compared.
            val old = if (!HostPolicy.otherDish(known, status.dishId)) last
                else db.rawQuery("SELECT dish_generation,last_counter,last_uptime,last_boot_count FROM dish_cursors WHERE dish_id=?",
                    arrayOf(status.dishId)).use { if (it.moveToFirst()) cursor(it) else null }
            val reset = old == null || HostPolicy.newGeneration(old, history.current, status)
            if (reset) generation = UUID.randomUUID().toString()
            val origin = HostPolicy.elapsedOrigin(history, capture.elapsed, elapsedOrigin(db, generation, history.current, time))
            val samples = HostPolicy.project(history, status, now, if (reset) 0L else old!!.current,
                capture.elapsed - TerminalHistoryClock.time(origin, history.current - 1L))
            var inserted = 0L
            samples.forEach { if (insert(db, generation, it, capture, time, status.dishId) != -1L) inserted++ }
            timeStorage.repairCurrentBoot(db, time)
            if (samples.isNotEmpty()) {
                val uptime = status.uptime ?: old?.uptime.takeUnless { reset }
                val bootCount = status.bootCount ?: old?.bootCount.takeUnless { reset }
                db.execSQL("""UPDATE host_state SET dish_generation=?, last_counter=?, last_uptime=?,
                    last_boot_count=?, records=records+?, unacked_records=unacked_records+?, last_collection_ms=?,
                    dish_id=COALESCE(?, dish_id) WHERE id=1""",
                    arrayOf<Any?>(generation, history.current, uptime, bootCount, inserted, inserted,
                        time.timestamp(capture, 0), status.dishId))
                if (status.dishId != null) db.execSQL("INSERT OR REPLACE INTO dish_cursors VALUES(?,?,?,?,?)",
                    arrayOf<Any?>(status.dishId, generation, history.current, uptime, bootCount))
            }
            db.setTransactionSuccessful()
            return samples.lastOrNull()?.let { sample ->
                val age = HostTimePolicy.legacyAge(sample.capturedAt, sample.timestamp)
                val timestamp = age?.let { time.timestamp(capture, it) }
                sample.copy(timestamp = timestamp ?: sample.timestamp, capturedElapsed = capture.elapsed,
                    timeConfirmed = timestamp != null)
            }
        } finally { db.endTransaction() }
    }
    /** Elapsed time is comparable only inside one proven boot, or inside this same process. */
    private fun elapsedOrigin(db: SQLiteDatabase, dishGeneration: String, current: Long, time: HostCaptureTime): Long? =
        db.rawQuery("SELECT dish_counter,capture_elapsed_realtime_ms FROM samples WHERE dish_generation=? AND dish_counter<? " +
            "AND capture_elapsed_realtime_ms IS NOT NULL AND (host_boot_generation=? OR capture_boot=?) ORDER BY dish_counter DESC LIMIT 1",
            arrayOf(dishGeneration, current.toString(), time.generation.orEmpty(), captureSession)).use {
            if (it.moveToFirst()) TerminalHistoryClock.origin(null, it.getLong(0), it.getLong(1)) else null
        }
    @Synchronized fun unavailable(capture: HostClockObservation) {
        val now = capture.wall
        val db = writableDatabase
        db.beginTransaction()
        try {
            // It says that the dish being observed did not answer, so it belongs to that dish's timeline.
            val (generation, dish) = db.rawQuery("SELECT dish_generation,dish_id FROM host_state WHERE id=1", null)
                .use { it.moveToFirst(); it.getString(0) to it.getString(1) }
            val time = timeStorage.observe(db, capture)
            if (insert(db, generation, HostSample(now, now, connectivity = "UNREACHABLE"), capture, time, dish) != -1L)
                db.execSQL("UPDATE host_state SET records=records+1,unacked_records=unacked_records+1 WHERE id=1")
            timeStorage.repairCurrentBoot(db, time)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    private fun insert(db: SQLiteDatabase, generation: String, sample: HostSample,
        capture: HostClockObservation, time: HostCaptureTime, dishId: String?): Long {
        val age = HostTimePolicy.legacyAge(sample.capturedAt, sample.timestamp)
        if (!HostTimePolicy.canPersist(capture, time, age)) return -1L
        val elapsed = HostTimePolicy.sampleElapsed(capture.elapsed, age!!)
        val timestamp = time.timestamp(capture, age)
        return db.insertOrThrow("samples", null, ContentValues().apply {
            put("timestamp_ms", timestamp ?: sample.timestamp); put("captured_ms", sample.capturedAt)
            put("download_mbps", sample.download); put("upload_mbps", sample.upload)
            put("latency_ms", sample.latency); put("loss_percent", sample.loss)
            put("signal_snr", sample.signal); put("power_watts", sample.power)
            put("connectivity", sample.connectivity); put("dish_uptime", sample.uptime)
            put("dish_generation", generation); put("dish_id", dishId); put("dish_counter", sample.counter)
            put("capture_elapsed_ms", capture.elapsed); put("capture_boot", captureSession)
            put("capture_elapsed_realtime_ms", elapsed); put("host_boot_generation", time.generation)
            put("time_valid", if (timestamp != null) 1 else 0)
            put("time_origin", if (timestamp == null) null else if (time.anchor != null) "ANCHOR" else "DIRECT_OBSERVATION")
        })
    }

    /** Indexed bounded batches, at most hourly normally; overdue batches drain over later polls. */
    @Synchronized fun maybeTrim(now: Long) {
        val db = writableDatabase
        if (!BeaconProtocol.absoluteTime(now)) return
        val last = db.rawQuery("SELECT last_trim_ms FROM host_state WHERE id=1", null).use { it.moveToFirst(); it.getLong(0) }
        if (now >= last && now - last < HostPolicy.TRIM_INTERVAL_MS) return
        db.beginTransaction()
        try {
            // Delete only an ACKed, old contiguous prefix; never create holes across clock changes.
            val deleted = db.delete("samples", "sequence IN (SELECT sequence FROM samples WHERE sequence <= (SELECT acknowledged_sequence FROM host_state WHERE id=1) AND sequence < COALESCE((SELECT min(sequence) FROM samples WHERE timestamp_ms >= ? OR time_valid=0),9223372036854775807) ORDER BY sequence LIMIT ?)",
                arrayOf(HostPolicy.cutoff(now).toString(), HostPolicy.TRIM_BATCH.toString()))
            db.execSQL("UPDATE host_state SET records=records-? WHERE id=1", arrayOf(deleted))
            if (deleted < HostPolicy.TRIM_BATCH)
                db.execSQL("UPDATE host_state SET last_trim_ms=? WHERE id=1", arrayOf(now))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    override fun identity(): String = stats().beaconId
    private fun scalar(db: SQLiteDatabase, sql: String, args: Array<String>? = null): Long =
        db.rawQuery(sql, args).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L }
    fun spaceWarning(): Boolean {
        val file = app.getDatabasePath("beacon-host.db").parentFile ?: return true
        return file.usableSpace < maxOf(50L * 1024 * 1024, file.totalSpace / 100)
    }
    @Synchronized override fun historyInfo(): JSONObject {
        val db = readableDatabase
        val ack = scalar(db, "SELECT acknowledged_sequence FROM host_state WHERE id=1")
        val newest = scalar(db, "SELECT seq FROM sqlite_sequence WHERE name='samples'")
        return JSONObject().put("protocol_version", 1).put("record_version", 1)
            .put("oldest_sequence", scalar(db, "SELECT min(sequence) FROM samples"))
            .put("newest_sequence", newest).put("record_count", scalar(db, "SELECT records FROM host_state WHERE id=1"))
            .put("capacity", Long.MAX_VALUE).put("next_sequence", newest + 1)
            .put("acknowledged_sequence", ack)
            .put("pending_records", scalar(db, "SELECT unacked_records FROM host_state WHERE id=1"))
    }
    @Synchronized fun discardUnrecoverable(): Long {
        val capture = captureClock()
        val db = writableDatabase
        db.beginTransaction()
        try {
            val time = timeStorage.observe(db, capture)
            timeStorage.repairCurrentBoot(db, time)
            val maxInvalid = scalar(db, "SELECT max(sequence) FROM samples WHERE time_valid=0")
            if (maxInvalid <= 0L) {
                db.setTransactionSuccessful()
                return 0L
            }
            val deleted = db.delete("samples", "sequence <= ?", arrayOf(maxInvalid.toString())).toLong()
            val ack = maxOf(scalar(db, "SELECT acknowledged_sequence FROM host_state WHERE id=1"), maxInvalid)
            val records = scalar(db, "SELECT count(*) FROM samples")
            val unacked = scalar(db, "SELECT count(*) FROM samples WHERE sequence > ?", arrayOf(ack.toString()))
            db.execSQL("UPDATE host_state SET records=?, acknowledged_sequence=?, unacked_records=? WHERE id=1",
                arrayOf(records, ack, unacked))
            db.setTransactionSuccessful()
            return deleted
        } finally { db.endTransaction() }
    }

    @Synchronized override fun history(after: Long, limit: Int): JSONObject {
        require(after >= 0 && limit in 1..500)
        val db = writableDatabase
        db.beginTransaction()
        try {
            timeStorage.preparePage(db, after, limit)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val records = JSONArray()
        var next = after
        db.rawQuery("SELECT * FROM samples WHERE sequence > ? ORDER BY sequence ASC LIMIT ?",
            arrayOf(after.toString(), limit.toString())).use { cursor ->
            while (cursor.moveToNext()) {
                fun value(name: String): Any {
                    val index = cursor.getColumnIndexOrThrow(name)
                    if (cursor.isNull(index)) return JSONObject.NULL
                    return when (cursor.getType(index)) {
                        android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                        android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
                        else -> cursor.getString(index)
                    }
                }
                // Never skip an invalid row and ACK past it. Fail the entire page before import.
                if (value("time_valid") != 1L || !BeaconProtocol.absoluteTime(value("timestamp_ms") as Long)) throw InvalidHostTime()
                val row = JSONObject()
                listOf("sequence", "timestamp_ms", "dish_counter", "download_mbps", "upload_mbps", "latency_ms", "power_watts",
                    "capture_elapsed_ms", "capture_boot", "capture_elapsed_realtime_ms", "host_boot_generation").forEach { row.put(it, value(it)) }
                row.put("dish_state", value("connectivity"))
                // Omitted, not null, so a row without a dish stays exactly as earlier versions sent it.
                value("dish_id").let { if (it != JSONObject.NULL) row.put(DishIdentity.KEY, it) }
                row.put("drop_rate", value("loss_percent")).put("signal", value("signal_snr"))
                row.put("connectivity", when (value("connectivity")) {
                    "CONNECTED" -> 1; "OFFLINE", "UNREACHABLE", "DISCONNECTED" -> 0; else -> JSONObject.NULL
                })
                records.put(row); next = cursor.getLong(cursor.getColumnIndexOrThrow("sequence"))
            }
        }
        val more = scalar(db, "SELECT EXISTS(SELECT 1 FROM samples WHERE sequence > ?)", arrayOf(next.toString())) == 1L
        return JSONObject().put("records", records).put("next_sequence", next).put("has_more", more)
            .put("current_session", stats().beaconId).put("absolute_timestamp_v1", true)
    }
    @Synchronized override fun paired() {
        writableDatabase.execSQL("UPDATE host_state SET paired_at_ms=? WHERE id=1 AND paired_at_ms IS NULL", arrayOf(System.currentTimeMillis()))
    }
    @Synchronized override fun acknowledge(sequence: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val newest = scalar(db, "SELECT seq FROM sqlite_sequence WHERE name='samples'")
            val ack = scalar(db, "SELECT acknowledged_sequence FROM host_state WHERE id=1")
            require(sequence in 1..newest) { "Future ACK" }
            require(scalar(db, "SELECT EXISTS(SELECT 1 FROM samples WHERE sequence > ? AND sequence <= ? AND time_valid=0)",
                arrayOf(ack.toString(), sequence.toString())) == 0L) { "Invalid time prefix" }
            val newlyAcked = if (sequence > ack) scalar(db,
                "SELECT count(*) FROM samples WHERE sequence > ? AND sequence <= ?", arrayOf(ack.toString(), sequence.toString())) else 0L
            db.execSQL("UPDATE host_state SET acknowledged_sequence=max(acknowledged_sequence,?),unacked_records=unacked_records-?,last_sync_ms=? WHERE id=1",
                arrayOf(sequence, newlyAcked, System.currentTimeMillis()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
}
internal class InvalidHostTime : IllegalStateException("Unverified sample clock")
