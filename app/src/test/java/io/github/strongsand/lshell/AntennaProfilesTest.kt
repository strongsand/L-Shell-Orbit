package io.github.strongsand.lshell

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.github.strongsand.lshell.beacon.*
import io.github.strongsand.lshell.core.model.*
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import java.io.File
import java.time.ZoneOffset
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real SQLite: two synthetic dishes, plus rows from before profiles existed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AntennaProfilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val a = AntennaScope.Dish("ut-synthetic-A")
    private val b = AntennaScope.Dish("ut-synthetic-B")
    // Recent, because every write applies the 30-day retention; whole seconds, because reports count by second.
    private val start = System.currentTimeMillis() / 60_000L * 60_000L - 3_600_000L
    private lateinit var store: HistoryStore

    @Before fun open() { store = HistoryStore(context) }
    @After fun close() { store.close() }

    private fun history(vararg power: Float, current: Long = power.size.toLong()) = DishyGrpcClient.HistoryReading(
        current, power.map { it }, power.map { 1f }, power.map { 20f }, power.map { 0f }, power.toList())
    private fun snapshot(dish: AntennaScope.Dish, time: Long = start, hardware: String = "rev4_prod3") = DishySnapshot(
        timestamp = time, state = DishState.CONNECTED, isOnline = true,
        deviceInfo = DishDeviceInfo(id = dish.id, hardwareVersion = hardware))
    private fun beacon(sequence: Long, time: Long, dish: String?, id: String = "synthetic-beacon") =
        BeaconSample(id, sequence, time, downloadMbps = 5f, powerWatts = 30f, dishId = dish)
    private fun count(where: String = "1") = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM history WHERE $where", null)
        .use { it.moveToFirst(); it.getLong(0) }
    private fun energy(scope: AntennaScope, end: Long = start + 60_000L) =
        EnergyWindowCalculator.calculate(store.powerObservationsBetween(start, end, scope), start, end)

    // ---- Migration -----------------------------------------------------------------------------

    /** Frozen copy of schema 9, so that a later change to the app cannot silently change this test. */
    private fun createVersion9(fill: (SQLiteDatabase) -> Unit) {
        val path = context.getDatabasePath("dish_history.db").apply { parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            listOf(
                "CREATE TABLE history (id INTEGER PRIMARY KEY AUTOINCREMENT, time_ms INTEGER NOT NULL, kind TEXT NOT NULL, label TEXT NOT NULL, download REAL, upload REAL, latency REAL, drop_rate REAL, obstruction REAL, source_counter INTEGER, source_boot INTEGER, uptime_seconds INTEGER, ethernet_mbps INTEGER, dish_state TEXT, active_alerts TEXT, power_watts REAL, signal REAL, source TEXT NOT NULL DEFAULT 'LOCAL_PHONE', beacon_id TEXT, beacon_sequence INTEGER)",
                "CREATE INDEX history_time ON history(time_ms)",
                "CREATE UNIQUE INDEX history_source ON history(source_boot, source_counter) WHERE kind = 'terminal_history'",
                "CREATE UNIQUE INDEX history_beacon_source ON history(beacon_id, beacon_sequence) WHERE source = 'BEACON'",
                "CREATE TABLE connection_tests (test_id TEXT PRIMARY KEY, started_at INTEGER NOT NULL, payload TEXT NOT NULL)",
                "CREATE INDEX connection_tests_time ON connection_tests(started_at)",
                "CREATE TABLE observation_days (day_key TEXT PRIMARY KEY, start_ms INTEGER NOT NULL, payload TEXT NOT NULL)",
                "CREATE TABLE connection_reports (report_key TEXT PRIMARY KEY, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, kind TEXT NOT NULL, zone TEXT NOT NULL, grade TEXT NOT NULL, generated_ms INTEGER NOT NULL, payload TEXT NOT NULL)",
                "CREATE INDEX connection_reports_time ON connection_reports(start_ms)",
                "CREATE TABLE backup_restore_receipts (restore_id TEXT PRIMARY KEY, backup_id TEXT NOT NULL, committed_ms INTEGER NOT NULL)",
                "ALTER TABLE history ADD COLUMN signal_quality REAL", "ALTER TABLE history ADD COLUMN battery_percent REAL",
                "ALTER TABLE history ADD COLUMN battery_temperature_c REAL", "ALTER TABLE history ADD COLUMN battery_charging INTEGER",
                "ALTER TABLE history ADD COLUMN consumption_watts REAL"
            ).forEach(db::execSQL)
            fill(db)
            db.version = 9
        }
    }

    private val legacyTables = listOf("history", "connection_tests", "observation_days", "connection_reports", "backup_restore_receipts")
    /** Every value of every row with its storage type, without the new column. */
    private fun dump(db: SQLiteDatabase) = legacyTables.associateWith { table ->
        db.rawQuery("SELECT * FROM $table ORDER BY rowid", null).use { c -> buildList {
            while (c.moveToNext()) add(c.columnNames.indices.filter { c.getColumnName(it) != "dish_id" }
                .map { "${c.getColumnName(it)}:${c.getType(it)}:${if (c.isNull(it)) null else c.getString(it)}" })
        } }
    }

    @Test fun migrationFrom9KeepsEveryRowAndAttributesNoneOfThem() {
        lateinit var before: Map<String, List<List<String>>>
        createVersion9 { db ->
            db.execSQL("INSERT INTO history(time_ms,kind,label,download,dish_state) VALUES($start,'reading','Synthetic',0,'CONNECTED')")
            db.execSQL("INSERT INTO history(time_ms,kind,label,power_watts,source_boot,source_counter) VALUES($start,'terminal_history','Synthetic',41.5,1,7)")
            db.execSQL("INSERT INTO history(time_ms,kind,label,source,beacon_id,beacon_sequence) VALUES($start,'beacon_history','Synthetic','BEACON','old-beacon',9)")
            db.execSQL("INSERT INTO history(time_ms,kind,label) VALUES($start,'event','Conexão perdida')")
            db.execSQL("INSERT INTO connection_tests VALUES('11',$start,'{\"id\":\"11\"}')")
            db.execSQL("INSERT INTO observation_days VALUES('$start:UTC',$start,'{\"signature\":\"x\"}')")
            db.execSQL("INSERT INTO connection_reports VALUES('WEEK:1:2:UTC',1,2,'WEEK','UTC','GOOD',3,'{}')")
            db.execSQL("INSERT INTO backup_restore_receipts VALUES('r','b',4)")
            before = dump(db)
        }
        val db = store.writableDatabase
        assertEquals(10, db.version)
        assertEquals(before, dump(db))
        AntennaSchema.tables.forEach { table -> db.rawQuery("SELECT COUNT(*) FROM $table WHERE dish_id IS NOT NULL", null)
            .use { it.moveToFirst(); assertEquals(table, 0, it.getInt(0)) } }
        assertTrue(AntennaProfileSql.list(db).isEmpty())
        assertEquals(LegacyHistory(start, listOf("old-beacon")), AntennaProfileSql.legacy(db))
        assertEquals(listOf(AntennaScope.Legacy), store.scopes())
        assertEquals(4, store.between(start, start + 1, AntennaScope.Legacy).size)
        assertEquals(9L, store.latestBeaconSequence("old-beacon"))

        // A new dish starts its own timeline and the old rows remain exactly the same.
        store.addReading(snapshot(a, start + 1_000))
        assertEquals(4, store.between(start, start + 5_000, AntennaScope.Legacy).size)
        assertEquals(1, store.between(start, start + 5_000, a).size)
    }

    @Test fun migratedAndNewDatabasesHaveTheSameSchema() {
        fun schema(db: SQLiteDatabase) = db.rawQuery("SELECT name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' AND name != 'android_metadata' ORDER BY name", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } } to AntennaSchema.tables.associateWith { table ->
                db.rawQuery("PRAGMA table_info($table)", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(1) to c.getString(2)) } }
            }
        val fresh = schema(store.writableDatabase)
        store.close(); context.deleteDatabase("dish_history.db")
        createVersion9 { }
        store = HistoryStore(context)
        assertEquals(fresh, schema(store.writableDatabase))
    }

    @Test fun historyOfOneDishIsReadThroughTheIndex() {
        store.readableDatabase.rawQuery("EXPLAIN QUERY PLAN SELECT * FROM history WHERE time_ms >= 1 AND time_ms < 2 AND dish_id = 'x'", null)
            .use { it.moveToFirst(); assertTrue(it.getString(3), "history_dish_time" in it.getString(3)) }
    }

    // ---- Profiles ------------------------------------------------------------------------------

    @Test fun answersCreateTheProfileAndNeverChangeTheChosenName() {
        store.addReading(snapshot(a))
        AntennaProfileSql.rename(store.writableDatabase, a.id, "  Casa · Rev4 ")
        store.addReading(snapshot(a, start + 120_000))
        assertEquals(AntennaProfile(a.id, "Casa · Rev4", "rev4_prod3", "Rev4", start, start + 120_000),
            AntennaProfileSql.list(store.readableDatabase).single())
        AntennaProfileSql.rename(store.writableDatabase, a.id, " ")
        assertNull(AntennaProfileSql.get(store.readableDatabase, a.id)!!.displayName)
    }

    @Test fun noIdOrNoRealAnswerCreatesNoProfile() {
        store.addReading(snapshot(AntennaScope.Dish("  ")))
        store.addReading(snapshot(a).copy(isOnline = false))
        store.addReading(snapshot(a).copy(isFromCache = true))
        assertTrue(AntennaProfileSql.list(store.readableDatabase).isEmpty())
    }

    @Test fun selectionFollowsTheConnectedDishAndKeepsAManualChoice() {
        fun profile(scope: AntennaScope.Dish, seen: Long) = AntennaProfile(scope.id, firstSeenMs = 1, lastSeenMs = seen)
        val one = AntennaState(listOf(profile(a, 9)), loaded = true).connected(a.id)
        assertFalse(one.selectable)
        assertEquals(a, one.viewed)
        assertTrue(one.copy(legacy = LegacyHistory(1, emptyList())).selectable)

        val two = one.copy(profiles = listOf(profile(a, 9), profile(b, 5)))
        val chosen = two.choose(b)
        assertEquals(b, chosen.viewed)
        assertEquals(a, chosen.home) // Live screens stay with the connected dish.
        assertEquals(b, chosen.connected(a.id).viewed) // Reconnecting the same dish keeps the choice.
        val moved = two.choose(AntennaScope.Legacy).connected(b.id)
        assertEquals(b, moved.viewed)
        assertEquals(b, moved.home)
        assertEquals(a, chosen.copy(profiles = listOf(profile(a, 9))).viewed) // A removed profile is no choice.
        assertEquals(b, moved.copy(connectedId = null).viewed) // Offline: the last connected one.
    }

    // ---- Isolation -----------------------------------------------------------------------------

    @Test fun sameBootCounterAndSecondOfTwoDishesAreBothKept() {
        assertEquals(3, store.importTerminalHistory(history(40f, 40f, 40f), -1, 77, start, a.id))
        assertEquals(3, store.importTerminalHistory(history(90f, 90f, 90f), -1, 77, start, b.id))
        assertEquals(0, store.importTerminalHistory(history(90f, 90f, 90f), -1, 77, start, b.id))
        assertEquals(listOf(40f, 40f, 40f), store.between(start, start + 60_000, a).map { it.powerWatts })
        assertEquals(listOf(90f, 90f, 90f), store.between(start, start + 60_000, b).map { it.powerWatts })
        assertEquals(6, store.between(start, start + 60_000).size)
    }

    @Test fun energyWindowNeverAddsTwoDishes() {
        store.importTerminalHistory(history(*FloatArray(60) { 36f }), -1, 1, start, a.id)
        store.importTerminalHistory(history(*FloatArray(30) { 72f }), -1, 2, start, b.id)
        assertEquals(36.0, energy(a).averageWatts!!, 1e-6)
        assertEquals(36.0 / 60, energy(a).wattHours!!, 0.02)
        assertEquals(72.0, energy(b).averageWatts!!, 1e-6)
        assertEquals(72.0, energy(b).peakWatts!!, 1e-6)
        assertTrue(energy(b).coveragePercent < energy(a).coveragePercent)
        assertNull(energy(AntennaScope.Legacy).wattHours) // Nothing measured is not 0 Wh.
    }

    @Test fun outagesBelongToOneDish() {
        store.addEvent("Conexão perdida", start, a.id)
        store.addEvent("Conexão perdida", start, b.id)
        store.addEvent("Conexão restabelecida", start + 5_000, b.id)
        assertEquals(1, store.eventsBetween(start, start + 60_000, a).size)
        assertEquals(2, store.eventsBetween(start, start + 60_000, b).size)
        assertTrue(store.eventsBetween(start, start + 60_000, AntennaScope.Legacy).isEmpty())
        val now = start + 60_000
        val alert = listOf(DishBatteryEvent(DishBatteryAlert.BATTERY_NEAR_TEMP_SHUTDOWN, now))
        assertEquals(alert, store.importDishBatteryEvents(alert, a.id))
        assertEquals(alert, store.importDishBatteryEvents(alert, b.id))
        assertTrue(store.importDishBatteryEvents(alert, b.id).isEmpty())
    }

    @Test fun dailyReportsOfTwoDishesCoexist() {
        store.importTerminalHistory(history(*FloatArray(600) { 10f }), -1, 1, start, a.id)
        store.importTerminalHistory(history(*FloatArray(60) { 99f }), -1, 1, start, b.id)
        val end = start + 600_000
        val reports = DailyReportStore(temp.newFolder())
        listOf(a, b).forEach { reports.save(DailyReportGenerator.generate(context, start, end, it)) }
        assertEquals(10f, reports.get(end, a.id)!!.trafficDownload!!.maximum)
        assertEquals(99f, reports.get(end, b.id)!!.trafficDownload!!.maximum)
        assertTrue(reports.get(end, a.id)!!.monitoredMs > reports.get(end, b.id)!!.monitoredMs)
        assertNull(reports.get(end))
        reports.markStaleForRange(start, end, setOf(b.id))
        assertFalse(reports.isStale(reports.get(end, a.id)!!))
        assertTrue(reports.isStale(reports.get(end, b.id)!!))
        reports.remove(b)
        assertEquals(listOf(a.id), reports.all().map { it.dishId })
    }

    @Test fun reportNamesFromBeforeProfilesAreUnchangedAndNewOnesAreRestorable() {
        assertEquals("report_123", reportFileName(123, null))
        assertNotEquals(reportFileName(123, a.id), reportFileName(123, b.id))
        assertTrue(BackupRestoreEngine.validTarget("daily_reports/${reportFileName(123, a.id)}.json"))
        assertTrue(BackupRestoreEngine.validTarget("daily_reports/report_123.json"))
        assertFalse(BackupRestoreEngine.validTarget("daily_reports/report_123_../../x.json"))
    }

    @Test fun healthReportsReadOneDish() = runBlocking {
        store.importTerminalHistory(history(*FloatArray(600) { 10f }), -1, 1, start, a.id)
        store.importTerminalHistory(history(*FloatArray(60) { 99f }), -1, 1, start, b.id)
        val now = System.currentTimeMillis()
        val ofA = ConnectionHealthStore.current(context, HealthPeriodKind.MONTH, a, now)
        val ofB = ConnectionHealthStore.current(context, HealthPeriodKind.MONTH, b, now)
        assertTrue(ofA.total.observedMs > ofB.total.observedMs)
        assertTrue(ofB.total.observedMs > 0)
        assertEquals(0L, ConnectionHealthStore.current(context, HealthPeriodKind.MONTH, AntennaScope.Legacy, now).total.observedMs)
        val period = HealthPeriod.containing(HealthPeriodKind.WEEK, start - 14 * 86_400_000L, ZoneOffset.UTC)
        val report = ConnectionHealthAnalyzer.report(period, emptyList(), null, now, emptyList())
        listOf(a, b, AntennaScope.Legacy).forEach { assertTrue(ConnectionHealthStore.install(store.writableDatabase, report, it)) }
        assertFalse(ConnectionHealthStore.install(store.writableDatabase, report, a))
        assertEquals(1, ConnectionHealthStore.all(context, b).size)
    }

    @Test fun trafficRecordingAnalysesOnlyItsOwnDish() {
        store.importTerminalHistory(history(*FloatArray(60) { 10f }), -1, 1, start, a.id)
        store.importTerminalHistory(history(*FloatArray(60) { 99f }), -1, 1, start, b.id)
        val sessions = TrafficSessionStore(context)
        val session = sessions.start("Synthetic", start, "UTC", null, false, dishId = a.id)
        val analysis = TrafficSessionAnalyzer.analyze(
            store.between(start - 5_000, start + 60_000, AntennaScope.of(session.dishId)), start, start + 60_000)
        assertEquals(10.0, TrafficSessionAnalyzer.plot(analysis, TrafficMetric.DOWNLOAD).mapNotNull { it.value }.max(), 1e-6)
        sessions.identify(session.id, b.id)
        assertEquals(a.id, sessions.read().single().dishId) // A known dish is never replaced.
        assertThrows(RecordingInProgressException::class.java) { sessions.remove(a) }
        sessions.finish(session.id, start + 60_000)
        sessions.remove(b)
        assertEquals(1, sessions.read().size)
        sessions.remove(a)
        assertTrue(sessions.read().isEmpty())
    }

    @Test fun recordingsFromBeforeProfilesStillOpenWithoutADish() {
        val old = TrafficSessionMetadata.json(TrafficSessionMetadata.start("Synthetic", start, "UTC"))
        assertFalse(old.has("dish_id"))
        assertNull(TrafficSessionMetadata.decode("""{"version":1,"sessions":[$old]}""").single().dishId)
    }

    // ---- Beacon --------------------------------------------------------------------------------

    @Test fun beaconRowsKeepTheirDishAndCreateItsProfileWithoutThePhone() {
        assertEquals(3, store.importBeaconSamples(listOf(beacon(1, start, a.id), beacon(2, start + 1_000, b.id), beacon(3, start + 2_000, null))))
        assertEquals(setOf(a.id, b.id), AntennaProfileSql.list(store.readableDatabase).map { it.dishId }.toSet())
        assertEquals(1, store.between(start, start + 60_000, a).size)
        assertEquals(1, store.between(start, start + 60_000, b).size)
        assertEquals(1, store.between(start, start + 60_000, AntennaScope.Legacy).size)
        assertEquals(3L, store.latestBeaconSequence("synthetic-beacon"))
        assertEquals(0, store.importBeaconSamples(listOf(beacon(2, start + 1_000, b.id)))) // Retry after a lost ACK.
    }

    @Test fun phoneRowsHideOnlyBeaconRowsOfTheSameDish() {
        store.importTerminalHistory(history(40f), -1, 1, start, a.id)
        assertEquals(1, store.importBeaconSamples(listOf(beacon(1, start, a.id), beacon(2, start, b.id))))
        assertEquals(1, store.between(start, start + 1, b).size)
    }

    @Test fun synchronizationKeepsBothDishesAndAcceptsABeaconWithoutId() = runBlocking {
        listOf(listOf(a.id, b.id, a.id), listOf<String?>(null, null, null)).forEachIndexed { index, dishes ->
            val device = BeaconDevice("beacon-$index", "Beacon", "example.local", 80, protocolVersion = 1)
            val rows = dishes.mapIndexed { i, dish -> beacon(i + 1L, start + index * 10_000L + i * 1_000L, dish, device.id) }
            var cursor = 0L; val acknowledged = mutableListOf<Long>()
            val result = BeaconSyncManager(store, object : BeaconSyncCursor {
                override fun configuredBeacon() = device
                override fun pairedBeacon(): PairedBeacon? = null
                override fun lastSyncedSequence(beaconId: String) = cursor
                override fun setLastSyncedSequence(beaconId: String, sequence: Long) { cursor = sequence }
            }, object : BeaconSyncTransport {
                override suspend fun historyInfo(device: BeaconDevice) = Result.success(BeaconHistoryInfo(1, 1, 1, 3, 3, 10))
                override suspend fun recordsAfter(device: BeaconDevice, sequence: Long, limit: Int) =
                    Result.success(BeaconSyncPage(rows.filter { it.sequence > sequence }, 3, false))
                override suspend fun acknowledge(device: BeaconDevice, sequence: Long): Result<Unit> {
                    assertEquals(sequence, store.latestBeaconSequence(device.id)) // Stored before the ACK.
                    acknowledged += sequence; return Result.success(Unit)
                }
            }, log = {}).synchronize(device)
            assertTrue(result.isSuccess)
            assertEquals(3L, cursor)
            assertEquals(listOf(3L), acknowledged)
        }
        assertEquals(2, store.between(start, start + 60_000, a).size)
        assertEquals(1, store.between(start, start + 60_000, b).size)
        assertEquals(3, store.between(start, start + 60_000, AntennaScope.Legacy).size)
    }

    /** The production client and parser over loopback, with the rows of a new and of an older Beacon. */
    @Test fun historyPageIsReadWithAndWithoutTheDish() = runBlocking {
        fun row(sequence: Int) = JSONObject().put("sequence", sequence).put("timestamp_ms", start + sequence * 1_000L).put("power_watts", 30)
        val body = JSONObject().put("records", org.json.JSONArray(listOf(row(1).put("dish_id", a.id), row(2),
            row(3).put("dish_id", JSONObject.NULL), row(4).put("dish_id", "")))).put("next_sequence", 4).put("has_more", false)
            .toString().toByteArray()
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val answer = kotlin.concurrent.thread {
                server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) { /* request headers */ }
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(body); flush()
                    }
                }
            }
            val device = BeaconDevice("synthetic-beacon", "Beacon", "127.0.0.1", server.localPort, protocolVersion = 1,
                capabilities = setOf("absolute_timestamp_v1"))
            val page = AndroidBeaconLanClient().recordsAfter(device, 0, 500).getOrThrow()
            answer.join(5_000)
            assertEquals(listOf(a.id, null, null, null), page.records.map { it.dishId })
            assertEquals(4, store.importBeaconSamples(page.records))
            assertEquals(3, store.between(start, start + 60_000, AntennaScope.Legacy).size)
        }
    }

    // ---- Removing and joining ------------------------------------------------------------------

    @Test fun removingOneDishLeavesTheOthersAndTheBeaconPosition() {
        store.importBeaconSamples(listOf(beacon(1, start, a.id), beacon(2, start + 1_000, null), beacon(9, start + 2_000, b.id)))
        AntennaProfileSql.remove(store.writableDatabase, b)
        assertEquals(1, store.between(start, start + 60_000, a).size)
        assertEquals(1, store.between(start, start + 60_000, AntennaScope.Legacy).size)
        assertEquals(listOf(a.id), AntennaProfileSql.list(store.readableDatabase).map { it.dishId })
        assertEquals(9L, store.latestBeaconSequence("synthetic-beacon")) // Removed rows are not downloaded again.
        AntennaProfileSql.remove(store.writableDatabase, AntennaScope.Legacy)
        assertEquals(1L, count())
    }

    @Test fun onlyAnExplicitLinkGivesOldRowsADish() {
        store.importTerminalHistory(history(40f, 41f), -1, 1, start)
        store.importBeaconSamples(listOf(beacon(1, start + 30_000, null), beacon(2, start + 40_000, null)))
        store.addReading(snapshot(a))
        store.addReading(snapshot(b))
        store.importTerminalHistory(history(40f), -1, 1, start, a.id) // The same second, already read again with its id.
        store.importTerminalHistory(history(50f), -1, 8, start + 40_000, a.id)
        assertNotNull(AntennaProfileSql.legacy(store.readableDatabase))

        AntennaProfileSql.attributeLegacy(store.writableDatabase, a.id, listOf("synthetic-beacon"), start)
        assertNull(AntennaProfileSql.legacy(store.readableDatabase))
        // Status + 2 terminal seconds + Beacon at 30 s + phone at 40 s: no second is counted twice.
        assertEquals(5, store.between(start, start + 60_000, a).size)
        assertEquals(1, store.between(start, start + 60_000, b).size)
        assertEquals(2L, store.latestBeaconSequence("synthetic-beacon"))
        store.importBeaconSamples(listOf(beacon(3, start + 50_000, null), beacon(4, start + 51_000, b.id)))
        assertEquals(6, store.between(start, start + 60_000, a).size) // Future rows of the linked Beacon.
        assertEquals(2, store.between(start, start + 60_000, b).size) // A reported id wins over the link.
    }

    @Test fun beaconRowsWithoutDishNotifyTheProfiles() {
        store.addReading(snapshot(a))
        val before = AntennaProfiles.changes.value
        assertEquals(1, store.importBeaconSamples(listOf(beacon(1, start + 30_000, null))))
        assertEquals(before + 1, AntennaProfiles.changes.value)
        assertEquals(0, store.importBeaconSamples(listOf(beacon(1, start + 30_000, null)))) // Nothing new was stored.
        assertEquals(before + 1, AntennaProfiles.changes.value)
        AntennaProfileSql.link(store.writableDatabase, "synthetic-beacon", a.id)
        assertEquals(1, store.importBeaconSamples(listOf(beacon(2, start + 40_000, null))))
        assertEquals(before + 1, AntennaProfiles.changes.value) // Linked: nothing joined the previous history.
    }

    @Test fun linkingOneBeaconMovesStoredRowsOnlyWhenAsked() = runBlocking {
        val id = "synthetic-beacon"
        store.addReading(snapshot(a))
        store.importBeaconSamples(listOf(beacon(1, start + 30_000, null), beacon(1, start + 35_000, null, "other-beacon")))
        AntennaProfiles.reload(context)
        assertTrue(beaconNeedsAntenna(id, AntennaProfiles.state.value))

        AntennaProfiles.linkBeacon(context, id, a.id, moveLegacy = false)
        assertFalse(beaconNeedsAntenna(id, AntennaProfiles.state.value))
        assertTrue(beaconNeedsAntenna("other-beacon", AntennaProfiles.state.value))
        assertEquals(2L, count("dish_id IS NULL"))
        store.importBeaconSamples(listOf(beacon(2, start + 40_000, null)))
        assertEquals(1L, count("dish_id = '${a.id}' AND beacon_sequence = 2"))

        AntennaProfiles.linkBeacon(context, id, a.id, moveLegacy = true)
        assertEquals(0L, count("dish_id IS NULL"))
        assertEquals(mapOf(id to a.id), AntennaProfiles.state.value.beaconLinks) // The other Beacon was not linked.
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { AntennaProfiles.linkBeacon(context, "other-beacon", "unknown", moveLegacy = false) }
        }
        assertFalse("other-beacon" in AntennaProfiles.state.value.beaconLinks)
    }

    @Test fun linkedReportsKeepTheirNumbers() {
        val reports = DailyReportStore(temp.newFolder())
        val end = start + 600_000
        store.importTerminalHistory(history(*FloatArray(600) { 10f }), -1, 1, start)
        val old = DailyReportGenerator.generate(context, start, end, AntennaScope.Legacy)
        reports.save(old)
        reports.attributeLegacy(a.id) { _, _ -> throw AssertionError("A single report is not calculated again") }
        assertEquals(old.copy(dishId = a.id), reports.all().single())
    }

    @Test fun retentionReducesEachDishOnItsOwn() {
        val db = store.writableDatabase
        val old = start - 3 * 86_400_000L
        listOf(a, b).forEach { scope -> repeat(5) { second -> db.insertOrThrow("history", null, ContentValues().apply {
            put("time_ms", old / 60_000 * 60_000 + second * 1_000); put("kind", "reading"); put("label", "Synthetic"); put("dish_id", scope.id)
        }) } }
        HistoryRetention.clean(SqliteHistoryRetentionRows(db), System.currentTimeMillis())
        assertEquals(1L, count("dish_id = '${a.id}'"))
        assertEquals(1L, count("dish_id = '${b.id}'"))
    }

    // ---- Backup --------------------------------------------------------------------------------

    private fun backup(): ValidatedBackup {
        val writer = BackupWriter(temp.newFolder())
        BackupDatabaseAdapter(store.writableDatabase).export(writer, null)
        writer.settings(BackupSettingsCodec.encode(emptyList()))
        val zip = File(temp.newFolder(), "backup.zip")
        writer.finish(zip, "synthetic", 2, BackupDatabaseSchema.VERSION)
        return BackupValidator.validate(zip, temp.newFolder())
    }
    private fun reset() { store.close(); context.deleteDatabase("dish_history.db"); store = HistoryStore(context) }
    private fun merge(backup: ValidatedBackup, id: String) = BackupDatabaseAdapter(store.writableDatabase).merge(backup, id)

    @Test fun backupRestoresSeveralProfilesWithSeparateHistories() {
        store.addReading(snapshot(a)); store.addReading(snapshot(b, hardware = "mini_prod1"))
        AntennaProfileSql.rename(store.writableDatabase, a.id, "Casa")
        store.importTerminalHistory(history(40f, 41f), -1, 1, start, a.id)
        store.importTerminalHistory(history(90f, 91f), -1, 1, start, b.id)
        store.importBeaconSamples(listOf(beacon(1, start + 30_000, null)))
        val profiles = AntennaProfileSql.list(store.readableDatabase)
        val rows = dump(store.readableDatabase).getValue("history").map { it.drop(1) }.toSet()
        backup().use { archive ->
            reset()
            assertEquals(2L, merge(archive, "one")[BackupCategory.ANTENNAS]!!.added)
            assertEquals(profiles, AntennaProfileSql.list(store.readableDatabase))
            assertEquals(rows, dump(store.readableDatabase).getValue("history").map { it.drop(1) }.toSet())
            assertEquals(3, store.between(start, start + 60_000, a).size)
            assertEquals(3, store.between(start, start + 60_000, b).size)
            assertEquals(1, store.between(start, start + 60_000, AntennaScope.Legacy).size)

            // A name given on this phone wins over the archive, and nothing is added twice.
            AntennaProfileSql.rename(store.writableDatabase, a.id, "Sítio")
            assertTrue(merge(archive, "two").values.all { it.added == 0L })
            assertEquals("Sítio", AntennaProfileSql.get(store.readableDatabase, a.id)!!.displayName)
            assertEquals(7L, count())
        }
    }

    @Test fun backupWithoutDishRestoresAsPreviousHistory() {
        store.importTerminalHistory(history(40f, 41f), -1, 1, start)
        store.addEvent("Conexão perdida", start)
        store.importBeaconSamples(listOf(beacon(1, start + 30_000, null)))
        val writer = BackupWriter(temp.newFolder())
        val work = temp.newFolder()
        BackupDatabaseAdapter(store.writableDatabase).export(writer, null)
        writer.settings(BackupSettingsCodec.encode(emptyList()))
        val zip = File(work, "backup.zip"); writer.finish(zip, "synthetic", 2, 9)
        ZipFile(zip).use { archive -> archive.entries().asSequence().filter { "readings" in it.name || "events" in it.name }.forEach { entry ->
            assertFalse("dish_id" in archive.getInputStream(entry).bufferedReader().readText()) // Same rows as earlier versions wrote.
        } }
        BackupValidator.validate(zip, temp.newFolder()).use { archive ->
            // Restored over the same data, before and after the user links it: still the same rows.
            assertTrue(merge(archive, "one").values.all { it.added == 0L })
            store.addReading(snapshot(a))
            AntennaProfileSql.attributeLegacy(store.writableDatabase, a.id, emptyList(), start)
            assertTrue(merge(archive, "two").values.all { it.added == 0L })
            assertNull(AntennaProfileSql.legacy(store.readableDatabase))
            reset()
            merge(archive, "three")
            assertEquals(4, store.between(start, start + 60_000, AntennaScope.Legacy).size)
            assertTrue(AntennaProfileSql.list(store.readableDatabase).isEmpty())
        }
    }
}
