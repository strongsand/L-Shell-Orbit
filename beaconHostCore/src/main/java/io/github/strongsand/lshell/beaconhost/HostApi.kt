package io.github.strongsand.lshell.beaconhost

import android.os.SystemClock
import io.github.strongsand.lshell.beaconprotocol.*
import java.net.URI
import java.net.URLDecoder
import org.json.JSONArray
import org.json.JSONObject

internal interface HostApiStorage {
    fun identity(): String
    fun historyInfo(): JSONObject
    fun history(after: Long, limit: Int): JSONObject
    fun paired()
    fun acknowledge(sequence: Long)
}

internal class HostApi(private val storage: HostApiStorage, private val token: String,
    private val version: String, private val runtimeStatus: () -> JSONObject,
    elapsed: () -> Long, private val changed: () -> Unit = {}) {
    private val id = storage.identity()
    private val auth = BeaconAckAuthenticator(id, token, elapsed)
    fun handle(request: LanRequest): LanResponse { return try {
        val uri = URI(request.target)
        require(uri.rawAuthority == null && uri.rawFragment == null)
        val fields = form(if (request.method == "POST") request.body else uri.rawQuery.orEmpty())
        val json = when (request.method to uri.path) {
            "GET" to "/v1/info" -> JSONObject().put("beacon_id", id).put("protocol_version", 1)
                .put("firmware_version", version)
                .put("app_version", version)
                .put("implementation", "android").put("hardware", "Android")
                .put("capabilities", JSONArray(BeaconProtocol.capabilities.toList()))
            "GET" to "/v1/status" -> runtimeStatus()
            "GET" to "/v1/history/info" -> storage.historyInfo()
            "GET" to "/v1/history" -> storage.history(fields["after"]?.toLong() ?: 0,
                fields["limit"]?.toInt() ?: 500)
            "GET" to "/v1/management/challenge" -> {
                require(fields["action"] == "ack")
                val clientNonce = fields.getValue("client_nonce")
                val nonce = auth.challenge(fields.getValue("beacon_id"), clientNonce, signature(request))
                storage.paired(); changed()
                val info = storage.historyInfo()
                val ack = info.getLong("acknowledged_sequence")
                val through = info.getLong("newest_sequence")
                val count = info.getLong("record_count")
                JSONObject().put("beacon_id", id).put("nonce", nonce).put("boot_id", 0)
                    .put("time_anchor_available", false).put("from_ack", ack)
                    .put("through_sequence", through).put("record_count", count)
                    .put("response_mac", BeaconProtocol.sign(token, BeaconProtocol.challengeResponse(
                        "ack", clientNonce, id, nonce, 0, false, ack, through, count)))
            }
            "POST" to "/v1/history/ack" -> {
                val sequence = fields.getValue("sequence").toLong()
                val nonce = fields.getValue("nonce")
                val mac = auth.acknowledge(fields.getValue("beacon_id"), nonce, sequence, signature(request), storage::acknowledge)
                changed()
                JSONObject().put("ok", true).put("through_sequence", sequence).put("response_mac", mac)
            }
            else -> return LanResponse(404, "{\"ok\":false,\"code\":\"NOT_FOUND\"}")
        }
        LanResponse(json = json.toString())
    } catch (_: InvalidHostTime) {
        LanResponse(409, "{\"ok\":false,\"code\":\"historical_time_unrecoverable\"}")
    } catch (_: android.database.sqlite.SQLiteException) {
        LanResponse(503, "{\"ok\":false,\"code\":\"STORAGE_ERROR\"}")
    } catch (_: Exception) {
        // No exception/body logging: requests can contain authentication material.
        LanResponse(400, "{\"ok\":false,\"code\":\"INVALID_REQUEST\"}")
    }
    }
    private fun signature(request: LanRequest): String {
        require(request.authorization.startsWith("Beacon-HMAC "))
        return request.authorization.removePrefix("Beacon-HMAC ")
    }
    private fun form(text: String): Map<String, String> {
        if (text.isEmpty()) return emptyMap()
        val pairs = text.split('&').map {
            val pieces = it.split('=', limit = 2); require(pieces.size == 2)
            URLDecoder.decode(pieces[0], "UTF-8") to URLDecoder.decode(pieces[1], "UTF-8")
        }
        require(pairs.map { it.first }.toSet().size == pairs.size)
        return pairs.toMap()
    }
    companion object {
        fun create(engine: BeaconHostEngine) = HostApi(engine.store, HostCredentials(engine.context).token(),
            engine.context.packageManager.getPackageInfo(engine.context.packageName, 0).versionName.orEmpty(), { status(engine) },
            SystemClock::elapsedRealtime, engine::refreshStats)
        private fun status(engine: BeaconHostEngine): JSONObject {
        val state = engine.state.value
        val stats = engine.store.stats()
        val info = engine.store.historyInfo()
        val latest = state.sample?.takeIf { state.reachable == true && HostPolicy.fresh(it, SystemClock.elapsedRealtime(), System.currentTimeMillis()) }
        return info.put("state", when {
            stats.storageWarning || state.storageError -> "STORAGE_WARNING"
            state.reachable == false -> "DISHY_UNAVAILABLE"
            state.serviceActive && latest != null -> "RECORDING"
            else -> "READY"
        }).put("beacon_id", stats.beaconId).put("wifi_connected", state.lanAddress != null)
            .put("uptime_seconds", SystemClock.elapsedRealtime() / 1000)
            .put("service_active", state.serviceActive).put("dish_reachable", state.reachable ?: JSONObject.NULL)
            .put("recording", state.serviceActive && latest != null).put("paired", stats.paired)
            .put("last_collect_ms", stats.lastCollection ?: JSONObject.NULL)
            .put("last_sample_ms", latest?.takeIf { it.timeConfirmed }?.timestamp ?: JSONObject.NULL).put("last_sync_ms", stats.lastSync ?: JSONObject.NULL)
            .put("storage_used_bytes", stats.storageBytes).put("storage_capacity_bytes", stats.storageBytes + engine.context.filesDir.usableSpace)
            .put("storage_healthy", !stats.storageWarning && !state.storageError)
            .put("invalid_time_records", stats.invalidTimes)
            .put("host_time_state", stats.timeState.name)
            .put("download_mbps", latest?.download ?: JSONObject.NULL).put("upload_mbps", latest?.upload ?: JSONObject.NULL)
            .put("latency_ms", latest?.latency ?: JSONObject.NULL).put("drop_rate", latest?.loss ?: JSONObject.NULL)
            .put("power_watts", latest?.power ?: JSONObject.NULL).put("signal", latest?.signal ?: JSONObject.NULL)
            .apply { state.dishPower?.let { dishPowerJson(it, SystemClock.elapsedRealtime()) }?.let { put(DishPowerStatus.OBJECT, it) } }
    }
}
}

/** JSONObject.put with null leaves the key out, so an unreported value never becomes zero. */
internal fun dishPowerJson(reading: HostDishPower, elapsedNow: Long): JSONObject? {
    val age = elapsedNow - reading.capturedElapsed
    val source = reading.source
    if (age !in 0L..DishPowerStatus.MAX_AGE_MS || !source.reportsBatteryOrUsbC) return null
    val battery = source.battery
    val usb = source.usbC
    return JSONObject().put(DishPowerStatus.AGE_MS, age)
        .put("sources", JSONArray(source.supplies.map { it.name }))
        .put("battery_attached", battery?.attached).put("battery_charging", battery?.charging)
        .put("battery_percent", battery?.stateOfChargePercent)
        .put("battery_power_w", battery?.powerWatts?.toDouble())
        .put("battery_temperature_c", battery?.temperatureC?.toDouble())
        .put("battery_minutes_to_charge", battery?.minutesToCharge)
        .put("battery_minutes_to_empty", battery?.minutesToEmpty)
        .put("usbc_power_w", usb?.powerWatts?.toDouble()).put("usbc_max_power_w", usb?.maxPowerWatts?.toDouble())
        .put("usbc_source_detected", usb?.sourceDetected).put("usbc_sink_detected", usb?.sinkDetected)
        .put("rf_idle_power_off_active", source.rfIdlePowerOffActive)
}
