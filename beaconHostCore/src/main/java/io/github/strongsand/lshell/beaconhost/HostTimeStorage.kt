package io.github.strongsand.lshell.beaconhost

import android.database.sqlite.SQLiteDatabase

internal data class HostCaptureTime(val generation: String?, val anchor: HostTimeAnchor?, val direct: HostDirectTime? = null) {
    fun timestamp(capture: HostClockObservation, age: Long): Long? {
        if (!capture.identity.verified) return HostDirectClock.timestamp(direct, capture, age)
        return HostTimePolicy.resolve(anchor, generation, HostTimePolicy.sampleElapsed(capture.elapsed, age))
    }
}

/** Called under BeaconStore's transaction/monitor. Anchors are insert-once, confirmed rows immutable. */
internal class HostTimeStorage(private val directClock: HostDirectClock) {
    fun observe(db: SQLiteDatabase, capture: HostClockObservation): HostCaptureTime {
        val old = db.rawQuery("SELECT host_boot_generation,system_boot_count,last_wall_ms,last_elapsed_ms,boot_identity,boot_source,boot_confidence FROM host_clock_state WHERE id=1", null).use {
            check(it.moveToFirst())
            HostBootState(it.getString(0), if (it.isNull(1)) null else it.getInt(1),
                if (it.isNull(2)) null else it.getLong(2), if (it.isNull(3)) null else it.getLong(3),
                BootIdentity(it.getString(4), BootIdentitySource.valueOf(it.getString(5)),
                    BootIdentityConfidence.valueOf(it.getString(6))))
        }
        val generation = HostTimePolicy.generation(old, capture)
        var anchor = generation?.let { anchor(db, it) }
        if (generation != null && anchor == null) {
            HostTimePolicy.firstAnchor(generation, old, capture)?.let {
                db.execSQL("INSERT OR IGNORE INTO host_boot_anchors(host_boot_generation,anchor_wall_clock_ms,anchor_elapsed_realtime_ms) VALUES(?,?,?)",
                    arrayOf<Any>(it.generation, it.wall, it.elapsed))
                anchor = anchor(db, generation)
            }
        }
        anchor?.let {
            if (HostTimePolicy.changed(it, capture)) db.execSQL(
                "UPDATE host_boot_anchors SET clock_changed=1 WHERE host_boot_generation=? AND clock_changed=0", arrayOf(it.generation))
        }
        db.execSQL("UPDATE host_clock_state SET host_boot_generation=?,system_boot_count=?,last_wall_ms=?,last_elapsed_ms=?,boot_identity=?,boot_source=?,boot_confidence=? WHERE id=1",
            arrayOf<Any?>(generation, capture.bootCount, capture.wall, capture.elapsed,
                capture.identity.value, capture.identity.source.name, capture.identity.confidence.name))
        val direct = directClock.observe(capture).takeIf { generation == null }
        return HostCaptureTime(generation, anchor, direct)
    }
    fun state(db: SQLiteDatabase): HostTimeState = db.rawQuery(
        "SELECT s.host_boot_generation,a.anchor_wall_clock_ms,a.clock_changed FROM host_clock_state s LEFT JOIN host_boot_anchors a ON a.host_boot_generation=s.host_boot_generation WHERE s.id=1", null).use {
        check(it.moveToFirst())
        when {
            it.isNull(0) -> HostTimeState.BOOT_UNAVAILABLE
            it.isNull(1) -> HostTimeState.WAITING
            it.getInt(2) != 0 -> HostTimeState.CLOCK_CHANGED
            else -> HostTimeState.VERIFIED
        }
    }
    fun repairCurrentBoot(db: SQLiteDatabase, time: HostCaptureTime) {
        if (time.anchor == null || time.generation == null) return
        repair(db, "SELECT sequence,timestamp_ms,captured_ms,capture_elapsed_ms,capture_boot,capture_elapsed_realtime_ms,host_boot_generation FROM samples WHERE host_boot_generation=? AND time_valid=0 AND capture_elapsed_realtime_ms>=0 ORDER BY sequence LIMIT 500",
            arrayOf(time.generation))
    }
    /** Repair only the requested page, including old proven process sessions. No whole-history load. */
    fun preparePage(db: SQLiteDatabase, after: Long, limit: Int) = repair(db,
        "SELECT sequence,timestamp_ms,captured_ms,capture_elapsed_ms,capture_boot,capture_elapsed_realtime_ms,host_boot_generation FROM samples WHERE sequence IN (SELECT sequence FROM samples WHERE sequence>? ORDER BY sequence LIMIT ?) AND time_valid=0 ORDER BY sequence",
        arrayOf(after.toString(), limit.toString()))

    private data class Pending(val sequence: Long, val timestamp: Long, val captured: Long,
        val rpcElapsed: Long?, val legacySession: String?, val sampleElapsed: Long?, val boot: String?)
    private fun repair(db: SQLiteDatabase, sql: String, args: Array<String>) {
        val rows = db.rawQuery(sql, args).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(Pending(cursor.getLong(0), cursor.getLong(1), cursor.getLong(2),
                    if (cursor.isNull(3)) null else cursor.getLong(3), cursor.getString(4),
                    if (cursor.isNull(5)) null else cursor.getLong(5), cursor.getString(6)))
            }
        }
        val bootAnchors = mutableMapOf<String, HostTimeAnchor?>()
        val legacyAnchors = mutableMapOf<String, HostTimeAnchor?>()
        rows.forEach { row ->
            val resolved = if (row.boot != null) {
                if (row.boot !in bootAnchors) bootAnchors[row.boot] = anchor(db, row.boot)
                HostTimePolicy.resolve(bootAnchors[row.boot], row.boot, row.sampleElapsed)
            } else {
                // Phase 2's capture_boot was a process-session UUID, not an Android boot ID.
                // An anchor inside that identical process session proves same boot without
                // inventing a host_boot_generation or borrowing the currently running boot.
                val session = row.legacySession
                if (session != null && session !in legacyAnchors) legacyAnchors[session] = legacyAnchor(db, session)
                val age = HostTimePolicy.legacyAge(row.captured, row.timestamp)
                val sampleElapsed = if (age != null && row.rpcElapsed != null) HostTimePolicy.sampleElapsed(row.rpcElapsed, age) else null
                HostTimePolicy.resolve(legacyAnchors[session], session, sampleElapsed)
            }
            if (resolved != null) db.execSQL("UPDATE samples SET timestamp_ms=?,time_valid=1,time_origin='ANCHOR' WHERE sequence=? AND time_valid=0",
                arrayOf(resolved, row.sequence))
        }
    }
    private fun anchor(db: SQLiteDatabase, generation: String): HostTimeAnchor? = db.rawQuery(
        "SELECT anchor_wall_clock_ms,anchor_elapsed_realtime_ms FROM host_boot_anchors WHERE host_boot_generation=?",
        arrayOf(generation)).use { if (it.moveToFirst()) HostTimeAnchor(generation, it.getLong(0), it.getLong(1)) else null }
    private fun legacyAnchor(db: SQLiteDatabase, session: String): HostTimeAnchor? = db.rawQuery(
        "SELECT anchor_wall_clock_ms,anchor_elapsed_realtime_ms FROM legacy_capture_anchors WHERE capture_boot=?",
        arrayOf(session)).use { if (it.moveToFirst()) HostTimeAnchor(session, it.getLong(0), it.getLong(1)) else null }
}
