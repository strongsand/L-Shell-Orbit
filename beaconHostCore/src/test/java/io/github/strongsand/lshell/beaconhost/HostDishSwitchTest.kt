package io.github.strongsand.lshell.beaconhost

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Real SQLite and synthetic dishes: one Beacon moved between two antennas. The very first answer of a
 * new Beacon stores only its newest counter; a dish that appears later brings its whole ring.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HostDishSwitchTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var store: BeaconStore
    private val utc = 1_790_000_000_000L
    private val elapsed = 10_000_000L

    @Before fun open() { store = BeaconStore(context) }
    @After fun close() { store.close() }

    private fun capture(second: Long) = HostClockObservation(utc + second * 1_000, elapsed + second * 1_000, 7)
    private fun ingest(second: Long, current: Long, dish: String?, uptime: Long = current, watts: Float = 40f): HostSample? {
        val ring = List(10) { watts }
        return store.ingest(DishyGrpcClient.HistoryReading(current, ring, ring, ring, List(10) { 0f }, ring),
            DishObservation("CONNECTED", uptime, 1, dish), capture(second))
    }
    private fun rows(sql: String): List<List<String?>> = store.readableDatabase.rawQuery(sql, null).use { c ->
        buildList { while (c.moveToNext()) add(List(c.columnCount) { c.getString(it) }) }
    }

    @Test fun returningToADishContinuesItsSeriesWithoutMixing() {
        ingest(0, 100, "dish-A")
        ingest(100, 5_000, "dish-B", watts = 90f)
        ingest(103, 5_003, "dish-B", watts = 90f)
        ingest(200, 300, "dish-A")
        val counters = rows("SELECT dish_id, COUNT(*), COUNT(DISTINCT dish_generation), MIN(power_watts), MAX(power_watts) FROM samples GROUP BY dish_id ORDER BY dish_id")
        assertEquals(listOf("dish-A", "11", "1"), counters[0].take(3)) // Same generation after coming back.
        assertEquals(listOf("dish-B", "13", "1"), counters[1].take(3))
        assertEquals(40f, counters[0][4]!!.toFloat())
        assertEquals(90f, counters[1][3]!!.toFloat())
        assertEquals(2, rows("SELECT DISTINCT dish_generation FROM samples").size)
        assertEquals(24L, store.stats().records)
    }

    @Test fun missingIdContinuesTheKnownSeriesButIsNotAttributed() {
        ingest(0, 100, "dish-A")
        ingest(3, 103, null)
        assertEquals(listOf(listOf<String?>(null, "3"), listOf("dish-A", "1")),
            rows("SELECT dish_id, COUNT(*) FROM samples GROUP BY dish_id ORDER BY dish_id"))
        assertEquals("1", rows("SELECT COUNT(DISTINCT dish_generation) FROM samples").single().single())
    }

    @Test fun lostContactBelongsToTheDishBeingObserved() {
        store.unavailable(capture(0))
        ingest(10, 100, "dish-A")
        store.unavailable(capture(20))
        assertEquals(listOf(null, "dish-A"), rows("SELECT dish_id FROM samples WHERE connectivity='UNREACHABLE' ORDER BY sequence").map { it.single() })
    }

    @Test fun historyCarriesTheDishAndOmitsItWhenUnknown() {
        ingest(0, 100, null)
        ingest(5, 105, null) // Second verified observation: the clock is confirmed.
        ingest(100, 5_000, "dish-B")
        val records = store.history(0, 500).getJSONArray("records")
        val dishes = (0 until records.length()).map { records.getJSONObject(it) }
        assertEquals(6, dishes.count { !it.has("dish_id") })
        assertEquals(10, dishes.count { it.optString("dish_id") == "dish-B" })
    }

    @Test fun migrationFrom4KeepsRowsSequenceAndAcknowledgement() {
        store.close(); context.deleteDatabase("beacon-host.db")
        val path = context.getDatabasePath("beacon-host.db").apply { parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            SCHEMA_4.split(';').map(String::trim).filter(String::isNotEmpty).forEach(db::execSQL)
            db.execSQL("INSERT INTO host_state(id,beacon_id,dish_generation,last_counter,last_uptime,last_boot_count,records,acknowledged_sequence,unacked_records) VALUES(1,'synthetic','g',100,100,1,2,1,1)")
            repeat(2) { db.execSQL("INSERT INTO samples(timestamp_ms,captured_ms,power_watts,dish_generation,dish_counter,time_valid) VALUES($utc,$utc,40,'g',${98 + it},1)") }
            db.version = 4
        }
        store = BeaconStore(context)
        assertEquals("synthetic", store.identity())
        assertEquals(1L, store.stats().acknowledged)
        assertEquals(2L, store.stats().records)
        assertEquals(listOf(listOf("1", "98", null), listOf("2", "99", null)), rows("SELECT sequence,dish_counter,dish_id FROM samples ORDER BY sequence"))
        assertEquals(5, store.readableDatabase.version)

        // The first identified answer continues the series that was open; old rows stay without a dish.
        ingest(0, 103, "dish-A", uptime = 103)
        assertEquals(listOf("3", "1"), rows("SELECT COUNT(*), COUNT(DISTINCT dish_generation) FROM samples WHERE dish_id='dish-A' AND dish_generation='g'").single())
        assertEquals("2", rows("SELECT COUNT(*) FROM samples WHERE dish_id IS NULL").single().single())
    }

    @Test fun migratedAndNewDatabasesHaveTheSameColumns() {
        fun columns() = listOf("samples", "host_state", "dish_cursors").associateWith { table ->
            rows("PRAGMA table_info($table)").map { it[1] to it[2] }.toSet() }
        val fresh = columns()
        store.close(); context.deleteDatabase("beacon-host.db")
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("beacon-host.db"), null).use { db ->
            SCHEMA_4.split(';').map(String::trim).filter(String::isNotEmpty).forEach(db::execSQL); db.version = 4
        }
        store = BeaconStore(context)
        assertEquals(fresh, columns())
    }

    private companion object {
        /** Frozen copy of schema 4. */
        val SCHEMA_4 = """
            CREATE TABLE host_state (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                beacon_id TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 0 CHECK (enabled IN (0, 1)),
                dish_generation TEXT NOT NULL,
                last_counter INTEGER,
                last_uptime INTEGER,
                last_boot_count INTEGER,
                records INTEGER NOT NULL DEFAULT 0,
                last_collection_ms INTEGER,
                last_trim_ms INTEGER NOT NULL DEFAULT 0,
                start_issue INTEGER NOT NULL DEFAULT 0,
                acknowledged_sequence INTEGER NOT NULL DEFAULT 0,
                last_sync_ms INTEGER,
                paired_at_ms INTEGER,
                unacked_records INTEGER NOT NULL DEFAULT 0
            );
            CREATE TABLE samples (
                sequence INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp_ms INTEGER NOT NULL,
                captured_ms INTEGER NOT NULL,
                download_mbps REAL,
                upload_mbps REAL,
                latency_ms REAL,
                loss_percent REAL,
                signal_snr REAL,
                power_watts REAL,
                connectivity TEXT,
                dish_uptime INTEGER,
                dish_generation TEXT NOT NULL,
                dish_counter INTEGER,
                capture_elapsed_ms INTEGER,
                capture_boot TEXT,
                time_valid INTEGER NOT NULL DEFAULT 0 CHECK (time_valid IN (0,1)),
                capture_elapsed_realtime_ms INTEGER,
                host_boot_generation TEXT,
                time_origin TEXT
            );
            CREATE INDEX samples_time ON samples(timestamp_ms);
            CREATE UNIQUE INDEX samples_dish_counter ON samples(dish_generation, dish_counter)
                WHERE dish_counter IS NOT NULL;
            CREATE INDEX samples_time_valid ON samples(time_valid,sequence);

            CREATE INDEX samples_host_boot_time ON samples(host_boot_generation,time_valid,sequence);
            CREATE INDEX samples_capture_session_time ON samples(capture_boot,time_valid,sequence);
            CREATE TABLE host_clock_state (
                id INTEGER PRIMARY KEY CHECK (id=1),
                host_boot_generation TEXT,
                system_boot_count INTEGER,
                last_wall_ms INTEGER,
                last_elapsed_ms INTEGER,
                boot_identity TEXT,
                boot_source TEXT NOT NULL DEFAULT 'UNVERIFIED',
                boot_confidence TEXT NOT NULL DEFAULT 'UNVERIFIED'
            );
            INSERT INTO host_clock_state(id) VALUES(1);
            CREATE TABLE host_boot_anchors (
                host_boot_generation TEXT PRIMARY KEY,
                anchor_wall_clock_ms INTEGER NOT NULL,
                anchor_elapsed_realtime_ms INTEGER NOT NULL,
                clock_changed INTEGER NOT NULL DEFAULT 0
            );
            CREATE TABLE legacy_capture_anchors (
                capture_boot TEXT PRIMARY KEY,
                anchor_wall_clock_ms INTEGER NOT NULL,
                anchor_elapsed_realtime_ms INTEGER NOT NULL
            );
            CREATE TABLE host_boot_fallback (
                id INTEGER PRIMARY KEY CHECK (id=1),
                generation INTEGER NOT NULL DEFAULT 0 CHECK (generation>=0),
                last_elapsed_ms INTEGER
            );
            INSERT INTO host_boot_fallback(id) VALUES(1);
        """
    }
}
