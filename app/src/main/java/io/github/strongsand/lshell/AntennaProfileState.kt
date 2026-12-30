package io.github.strongsand.lshell

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.github.strongsand.lshell.core.data.DishyRepository
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Which antenna is connected, which one the user is looking at, and what else can be chosen. */
internal data class AntennaState(
    /** Most recently seen first. */
    val profiles: List<AntennaProfile> = emptyList(),
    val legacy: LegacyHistory? = null,
    /** Beacons that do not report their dish, linked to one by the user. */
    val beaconLinks: Map<String, String> = emptyMap(),
    /** Only while the dish itself answers. A cached reading is not a connection. */
    val connectedId: String? = null,
    val lastConnectedId: String? = null,
    /** Null follows the connected antenna. */
    val chosen: AntennaScope? = null,
    val loaded: Boolean = false
) {
    val choices: List<AntennaScope> get() =
        profiles.map { AntennaScope.Dish(it.dishId) } + listOfNotNull(legacy?.let { AntennaScope.Legacy })

    /** One antenna needs no selector. */
    val selectable: Boolean get() = choices.size > 1

    /** The antenna of the live screens, widgets and notifications. */
    val home: AntennaScope get() = when {
        connectedId != null -> AntennaScope.Dish(connectedId)
        lastConnectedId != null && (!loaded || profile(lastConnectedId) != null) -> AntennaScope.Dish(lastConnectedId)
        else -> AntennaScope.of(profiles.firstOrNull()?.dishId)
    }

    /** The antenna of the history and analysis screens. */
    val viewed: AntennaScope get() = chosen?.takeIf { !loaded || it in choices } ?: home

    fun profile(dishId: String): AntennaProfile? = profiles.firstOrNull { it.dishId == dishId }

    fun connected(dishId: String): AntennaState = if (dishId == lastConnectedId) copy(connectedId = dishId)
        else copy(connectedId = dishId, lastConnectedId = dishId, chosen = null)

    fun choose(scope: AntennaScope): AntennaState = copy(chosen = scope.takeIf { it != home })
}

/** Process-wide owner of [AntennaState]. The database holds the profiles; preferences hold the choice. */
internal object AntennaProfiles {
    private const val FILE = "antenna_profiles"
    private const val LAST_CONNECTED = "last_connected"
    private const val CHOSEN = "chosen"
    private const val CHOSEN_LEGACY = "|legacy"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val lock = Any()
    private val revision = MutableStateFlow(0L)
    private var restored = false
    private val _state = MutableStateFlow(AntennaState())
    val state = _state.asStateFlow()

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Called once, by the process-wide telemetry runtime. */
    fun observe(context: Context, repository: DishyRepository) {
        val app = context.applicationContext
        restore(app)
        scope.launch {
            repository.telemetryFlow.map { it.takeIf { reading -> reading.isOnline && !reading.isFromCache }?.dishId }
                .distinctUntilChanged().collect { dish ->
                    if (dish != null) connected(app, dish) else _state.update { it.copy(connectedId = null) }
                }
        }
        scope.launch {
            combine(revision, BackupGate.revision, TrafficSessionStore.revision) { a, b, c -> Triple(a, b, c) }.collect {
                try { reload(app) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* The previous list stays; the next change reads it again. */ }
            }
        }
    }

    private fun restore(context: Context) = synchronized(lock) {
        if (restored) return@synchronized
        restored = true
        val stored = prefs(context)
        _state.update { it.copy(lastConnectedId = stored.getString(LAST_CONNECTED, null),
            chosen = when (val chosen = stored.getString(CHOSEN, null)) {
                null -> null
                CHOSEN_LEGACY -> AntennaScope.Legacy
                else -> AntennaScope.Dish(chosen)
            }) }
    }

    private fun change(context: Context, action: (AntennaState) -> AntennaState): AntennaState = synchronized(lock) {
        restore(context)
        _state.update(action)
        _state.value.also { next ->
            prefs(context).edit().putString(LAST_CONNECTED, next.lastConnectedId)
                .putString(CHOSEN, when (val chosen = next.chosen) {
                    null, AntennaScope.All -> null
                    AntennaScope.Legacy -> CHOSEN_LEGACY
                    is AntennaScope.Dish -> chosen.id
                }).apply()
        }
    }

    /** A different dish answered: every screen follows it and nothing of the previous one stays live. */
    fun connected(context: Context, dishId: String) {
        restore(context)
        val before = _state.value
        if (before.connectedId == dishId && before.lastConnectedId == dishId) return
        change(context) { it.connected(dishId) }
        if (before.lastConnectedId != null && before.lastConnectedId != dishId) OrbitWidgetUpdates.onDishChanged(context)
    }

    /** A widget read the dish with the app closed: it is known, but nothing is connected afterwards. */
    fun answered(context: Context, dishId: String) {
        connected(context, dishId)
        _state.update { if (it.connectedId == dishId) it.copy(connectedId = null) else it }
    }

    fun choose(context: Context, scope: AntennaScope) { change(context) { it.choose(scope) } }

    /** A profile was created or named its model, or a Beacon delivered rows without a dish. */
    val changes = revision.asStateFlow()
    fun changed() { revision.update { it + 1 } }

    /** For workers and widgets, which may run before any screen or poll. */
    fun home(context: Context, store: HistoryStore): AntennaScope {
        restore(context)
        return _state.value.copy(profiles = AntennaProfileSql.list(store.readableDatabase), loaded = true).home
    }

    suspend fun reload(context: Context) = withContext(Dispatchers.IO) {
        mutex.withLock { read(context.applicationContext) }
    }

    private fun read(app: Context) {
        restore(app)
        HistoryStore(app).use { store ->
            val db = store.readableDatabase
            val profiles = AntennaProfileSql.list(db)
            val legacy = AntennaProfileSql.legacy(db) ?: LegacyHistory(null, emptyList()).takeIf {
                TrafficSessionStore(app).read().any { it.dishId == null } ||
                    DailyReportStore(app).all(AntennaScope.Legacy).isNotEmpty()
            }
            val links = AntennaProfileSql.links(db)
            _state.update { it.copy(profiles = profiles, legacy = legacy, beaconLinks = links, loaded = true) }
        }
    }

    suspend fun rename(context: Context, dishId: String, name: String?) =
        edit(context) { app -> HistoryStore(app).use { AntennaProfileSql.rename(it.writableDatabase, dishId, name) } }

    suspend fun unlinkBeacons(context: Context, dishId: String) = edit(context) { app ->
        HistoryStore(app).use { store ->
            val db = store.writableDatabase
            AntennaProfileSql.links(db).filterValues { it == dishId }.keys.forEach { AntennaProfileSql.link(db, it, null) }
        }
    }

    /** Only from an explicit, confirmed choice. [linkBeacons] also covers their future rows. */
    suspend fun attributeLegacy(context: Context, dishId: String, linkBeacons: Boolean) = edit(context) { app ->
        moveLegacy(app, dishId) { db -> if (linkBeacons) AntennaProfileSql.legacy(db)?.beaconIds.orEmpty() else emptyList() }
    }

    /**
     * Only from an explicit, confirmed choice. Covers the future rows of this Beacon that carry no dish;
     * [moveLegacy] also gives the dish every row stored without one, but links no other Beacon.
     */
    suspend fun linkBeacon(context: Context, beaconId: String, dishId: String, moveLegacy: Boolean) = edit(context) { app ->
        if (moveLegacy) moveLegacy(app, dishId) { listOf(beaconId) }
        else HistoryStore(app).use { store ->
            val db = store.writableDatabase
            require(AntennaProfileSql.get(db, dishId) != null) { "Unknown dish." }
            AntennaProfileSql.link(db, beaconId, dishId)
        }
    }

    private fun moveLegacy(app: Context, dishId: String, beacons: (SQLiteDatabase) -> List<String>) {
        HistoryStore(app).use { store ->
            val db = store.writableDatabase
            AntennaProfileSql.attributeLegacy(db, dishId, beacons(db), System.currentTimeMillis())
        }
        TrafficSessionStore(app).attributeLegacy(dishId)
        DailyReportStore(app).attributeLegacy(dishId) { start, end ->
            DailyReportGenerator.generate(app, start, end, AntennaScope.Dish(dishId))
        }
        change(app) { it.copy(chosen = null) }
    }

    /** Removes the whole timeline of one antenna. The others are not read nor written. */
    suspend fun remove(context: Context, scope: AntennaScope) = edit(context) { app ->
        TrafficSessionStore(app).remove(scope) // First: it refuses while a recording of this antenna runs.
        val tests = HistoryStore(app).use { store ->
            val db = store.writableDatabase
            val ids = db.rawQuery("SELECT test_id FROM connection_tests WHERE 1${scope.condition}", scope.arguments)
                .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            AntennaProfileSql.remove(db, scope)
            ids
        }
        DailyReportStore(app).remove(scope)
        tests.filter { it.matches(Regex("[A-Za-z0-9_-]{1,100}")) }.forEach { id ->
            File(app.filesDir, "extreme_tests/extreme_$id.json").delete()
            File(app.filesDir, "restored_tests/result_$id.json").delete()
        }
        ConnectionTestController.get(app).forget(tests.toSet())
        change(app) { state ->
            state.copy(chosen = state.chosen?.takeIf { it != scope },
                lastConnectedId = state.lastConnectedId?.takeIf { it != scope.dishId || it == state.connectedId })
        }
    }

    private suspend fun edit(context: Context, action: (Context) -> Unit) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!BackupGate.beginExecution()) throw BackupException(BackupException.Reason.BUSY)
        try {
            // A report being prepared must not store a day of a timeline that is changing.
            ConnectionHealthStore.exclusive { mutex.withLock { action(app); read(app) } }
        } finally { BackupGate.endExecution() }
        ConnectionHealthStore.revision.update { it + 1 }
    }
}
