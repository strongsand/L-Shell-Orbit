package io.github.strongsand.lshell

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import io.github.strongsand.lshell.core.model.DishState
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient.ObstructionMapReading
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream

internal data class WidgetObstruction(val percent: Float, val active: Boolean, val at: Long)

internal data class WidgetReading(
    val at: Long, val state: DishState,
    val downloadMbps: Float?, val uploadMbps: Float?, val latencyMs: Float?,
    val offlineSince: Long? = null,
    /** Null on a dish without a battery or without a charge in this answer. It is never kept from an older one. */
    val batteryPercent: Int? = null, val batteryCharging: Boolean? = null
) { val connected: Boolean get() = state == DishState.CONNECTED }

internal data class WidgetPower(val watts: Float, val at: Long)

/** The dish map as read, plus the azimuth the Antenna screen uses to rotate terminal-frame maps. */
internal data class WidgetSkyMap(val map: ObstructionMapReading, val azimuth: Float?, val at: Long) {
    val oriented: Boolean get() = map.referenceFrame == ObstructionMapReading.ReferenceFrame.EARTH ||
        (map.referenceFrame == ObstructionMapReading.ReferenceFrame.USER_TERMINAL && azimuth != null)
    fun cells(): List<RevealSkyPoint> = ObstructionRevealPolicy.cells(map.columns, map.rows, map.usableFractions,
        map.referenceFrame == ObstructionMapReading.ReferenceFrame.USER_TERMINAL, azimuth ?: 0f)
}

internal data class WidgetCache(
    val reading: WidgetReading? = null, val obstruction: WidgetObstruction? = null, val power: WidgetPower? = null,
    val failureAt: Long? = null, val refreshStartedAt: Long? = null, val beacon: BeaconWidgetState = BeaconWidgetState()
)

/** Last reading on disk. Widgets render from here and never touch the network. */
internal class WidgetReadingStore(context: Context) {
    private val app = context.applicationContext ?: context
    private val prefs = app.getSharedPreferences("orbit_widget_reading", Context.MODE_PRIVATE)

    fun load(): WidgetCache {
        val beacon = BeaconWidgetState(
            configured = prefs.getBoolean("beacon_configured", false),
            pending = prefs.long("beacon_pending"), pendingAt = prefs.long("beacon_pending_at"),
            hostActive = prefs.getBoolean("host_active", false),
            hostPending = prefs.long("host_pending"), hostPendingAt = prefs.long("host_pending_at"),
            phase = BeaconSyncPhase.entries.firstOrNull { it.name == prefs.getString("sync_phase", null) } ?: BeaconSyncPhase.IDLE,
            phaseAt = prefs.long("sync_at"), processed = prefs.getLong("sync_processed", 0L),
            total = prefs.getLong("sync_total", 0L), imported = prefs.getInt("sync_imported", 0))
        val at = prefs.long("reading_at")
        val state = DishState.entries.firstOrNull { it.name == prefs.getString("state", null) }
        return WidgetCache(
            reading = if (at == null || state == null) null else WidgetReading(at, state,
                prefs.float("download"), prefs.float("upload"), prefs.float("latency"), prefs.long("offline_since"),
                prefs.long("battery_percent")?.toInt()?.takeIf { it in 0..100 },
                if (prefs.contains("battery_charging")) prefs.getBoolean("battery_charging", false) else null),
            obstruction = prefs.float("obstruction")?.let { value ->
                prefs.long("obstruction_at")?.let { WidgetObstruction(value, prefs.getBoolean("obstruction_active", false), it) } },
            power = prefs.float("power")?.let { watts -> prefs.long("power_at")?.let { WidgetPower(watts, it) } },
            failureAt = prefs.long("failure_at"), refreshStartedAt = prefs.long("refresh_at"), beacon = beacon)
    }

    fun saveDish(cache: WidgetCache) = prefs.edit().apply {
        cache.reading?.let {
            putLong("reading_at", it.at); putString("state", it.state.name)
            put("download", it.downloadMbps); put("upload", it.uploadMbps); put("latency", it.latencyMs)
            put("offline_since", it.offlineSince)
            put("battery_percent", it.batteryPercent?.toLong())
            if (it.batteryCharging == null) remove("battery_charging") else putBoolean("battery_charging", it.batteryCharging)
        }
        cache.obstruction?.let {
            putFloat("obstruction", it.percent); putBoolean("obstruction_active", it.active); putLong("obstruction_at", it.at)
        }
        cache.power?.let { putFloat("power", it.watts); putLong("power_at", it.at) }
        put("failure_at", cache.failureAt)
    }.apply()

    fun clearDishDetail() {
        prefs.edit().apply {
            listOf("power", "power_at", "obstruction", "obstruction_active", "obstruction_at").forEach { remove(it) }
        }.apply()
        synchronized(mapLock) { mapFile.delete() }
    }

    fun saveRefreshStarted(at: Long?) = prefs.edit().put("refresh_at", at).apply()

    fun saveBeaconPending(configured: Boolean, pending: Long?, at: Long?) = prefs.edit().apply {
        putBoolean("beacon_configured", configured)
        // An unreachable Beacon keeps its last count and time; it does not become zero.
        if (!configured) { put("beacon_pending", null as Long?); put("beacon_pending_at", null as Long?) }
        else if (pending != null && at != null) { putLong("beacon_pending", pending); putLong("beacon_pending_at", at) }
    }.apply()

    fun saveHost(active: Boolean, pending: Long?, at: Long) = prefs.edit().apply {
        putBoolean("host_active", active)
        if (pending != null) { putLong("host_pending", pending); putLong("host_pending_at", at) }
    }.apply()

    fun saveSync(phase: BeaconSyncPhase, at: Long, processed: Long = 0L, total: Long = 0L, imported: Int = 0) =
        prefs.edit().putString("sync_phase", phase.name).putLong("sync_at", at)
            .putLong("sync_processed", processed).putLong("sync_total", total).putInt("sync_imported", imported).apply()

    private val mapFile get() = AtomicFile(File(app.filesDir, "widget_obstruction_map.bin"))

    fun saveMap(value: WidgetSkyMap) = synchronized(mapLock) {
        val file = mapFile
        val output = file.startWrite()
        try { writeSkyMap(output, value); file.finishWrite(output) }
        catch (error: Exception) { file.failWrite(output); throw error }
    }

    fun loadMap(): WidgetSkyMap? = synchronized(mapLock) {
        try { mapFile.openRead().use(::readSkyMap) } catch (_: java.io.IOException) { null }
    }

    private fun SharedPreferences.long(key: String): Long? = if (contains(key)) getLong(key, 0L) else null
    private fun SharedPreferences.float(key: String): Float? =
        if (contains(key)) getFloat(key, Float.NaN).takeIf { it.isFinite() } else null
    private fun SharedPreferences.Editor.put(key: String, value: Float?) =
        if (value == null) remove(key) else putFloat(key, value)
    private fun SharedPreferences.Editor.put(key: String, value: Long?) =
        if (value == null) remove(key) else putLong(key, value)

    private companion object { val mapLock = Any() }
}

private const val SKY_MAP_VERSION = 1

internal fun writeSkyMap(output: OutputStream, value: WidgetSkyMap) {
    val data = DataOutputStream(output.buffered())
    data.writeInt(SKY_MAP_VERSION)
    data.writeLong(value.at)
    data.writeInt(value.map.rows)
    data.writeInt(value.map.columns)
    data.writeInt(value.map.referenceFrame.ordinal)
    data.writeFloat(value.map.maxThetaDegrees ?: Float.NaN)
    data.writeFloat(value.azimuth ?: Float.NaN)
    value.map.usableFractions.forEach(data::writeFloat)
    data.flush()
}

/** Null for any other version or an impossible size, so a damaged file is just a missing map. */
internal fun readSkyMap(input: InputStream): WidgetSkyMap? {
    val data = DataInputStream(input.buffered())
    if (data.readInt() != SKY_MAP_VERSION) return null
    val at = data.readLong()
    val rows = data.readInt()
    val columns = data.readInt()
    if (rows !in 2..4096 || columns !in 2..4096 || rows.toLong() * columns > 262_144L) return null
    val frame = ObstructionMapReading.ReferenceFrame.entries.getOrNull(data.readInt()) ?: return null
    val theta = data.readFloat().takeIf { it.isFinite() }
    val azimuth = data.readFloat().takeIf { it.isFinite() }
    val cells = List(rows * columns) { data.readFloat() }
    return WidgetSkyMap(ObstructionMapReading(rows, columns, cells, theta, frame), azimuth, at)
}
