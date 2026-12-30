package io.github.strongsand.lshell.beacon

import kotlinx.coroutines.delay
import org.json.JSONObject

internal const val BEACON_MODE_CAPABILITY = "operation_mode_v1"

enum class BeaconOperatingMode(val wire: String) {
    STARLINK("starlink"), ENERGY_ONLY("energy_only"), COMPLETE("complete");
    val energyEnabled: Boolean get() = this != STARLINK
    companion object { fun parse(value: String): BeaconOperatingMode? = entries.firstOrNull { it.wire == value } }
}

data class BeaconOperatingStatus(
    val active: BeaconOperatingMode,
    val pending: BeaconOperatingMode?,
    val available: Set<BeaconOperatingMode>,
    val energyOrigin: BeaconPowerOrigin,
    val sensorState: String,
    val error: String
)

internal object BeaconModeProtocol {
    val errors = setOf("none", "energy_unavailable", "storage_error", "transition_timeout")
    fun parse(status: JSONObject, capabilities: Set<String>): BeaconOperatingStatus? {
        if (BEACON_MODE_CAPABILITY !in capabilities) return null
        return runCatching {
            val json = status.getJSONObject("operation")
            require(json.opt("schema_version") is Number && json.getDouble("schema_version") == 1.0)
            val active = requireNotNull(BeaconOperatingMode.parse(json.getString("active_mode")))
            val pending = if (json.isNull("pending_mode")) null else
                requireNotNull(BeaconOperatingMode.parse(json.getString("pending_mode")))
            val modes = json.getJSONArray("available_modes")
            val available = (0 until modes.length()).map {
                requireNotNull(BeaconOperatingMode.parse(modes.getString(it)))
            }.toSet()
            require(BeaconOperatingMode.STARLINK in available)
            val origin = when (json.getString("energy_source")) {
                "simulated" -> BeaconPowerOrigin.SIMULATED
                "real" -> BeaconPowerOrigin.REAL // declared capability, not a usable reading
                "unavailable" -> BeaconPowerOrigin.UNAVAILABLE
                else -> error("origin")
            }
            if (origin == BeaconPowerOrigin.UNAVAILABLE) require(available == setOf(BeaconOperatingMode.STARLINK))
            val sensor = json.getJSONObject("sensor").getString("state")
            require(sensor in setOf("unconfigured", "absent", "disabled", "waiting", "ready", "invalid", "disconnected", "stale"))
            val error = json.getString("error").also { require(it in errors) }
            BeaconOperatingStatus(active, pending, available, origin, sensor, error)
        }.getOrNull() // Unknown/malformed extension never enables controls or breaks legacy telemetry.
    }

    fun requestMessage(id: String, nonce: String, boot: Long, mode: String): String {
        require(mode == "query" || BeaconOperatingMode.parse(mode) != null)
        require(boot > 0 && nonce.matches(Regex("[a-f0-9]{32}")))
        return "POST\noperation_mode\n$id\n$nonce\n$boot\n$mode"
    }

    data class Reply(val boot: Long, val active: BeaconOperatingMode, val pending: BeaconOperatingMode?, val error: String)

    fun verifyReply(json: JSONObject, id: String, nonce: String, boot: Long, requested: String, token: String): Reply {
        require(json.getBoolean("ok") && json.opt("boot_id") is Number && json.getDouble("boot_id") == boot.toDouble())
        val active = requireNotNull(BeaconOperatingMode.parse(json.getString("active_mode")))
        val pendingWire = json.getString("pending_mode")
        val pending = if (pendingWire == "none") null else requireNotNull(BeaconOperatingMode.parse(pendingWire))
        val error = json.getString("error").also { require(it in errors) }
        val message = "MODE\noperation_mode\n$id\n$nonce\n$boot\n$requested\n${active.wire}\n$pendingWire\n$error"
        BeaconManagementAuth.verify(token, message, json.getString("response_mac"))
        return Reply(boot, active, pending, error)
    }
}

/** Admission is not success. Only a signed effective result ends the operation. */
internal suspend fun confirmBeaconMode(
    desired: BeaconOperatingMode,
    exchange: suspend (String) -> BeaconModeProtocol.Reply,
    wait: suspend () -> Unit = { delay(1000) }
): BeaconModeProtocol.Reply {
    var reply = exchange(desired.wire)
    val boot = reply.boot
    repeat(26) {
        require(reply.boot == boot && reply.error == "none") { "Beacon mode failed or rebooted" }
        if (reply.pending == null) {
            require(reply.active == desired) { "Effective mode differs" }
            return reply
        }
        require(reply.pending == desired) { "Another mode transition is active" }
        wait()
        reply = exchange("query")
    }
    error("Mode confirmation timed out; state must be refreshed")
}
