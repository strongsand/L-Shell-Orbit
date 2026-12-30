package io.github.strongsand.lshell

import io.github.strongsand.lshell.proto.DishGetStatusResponse
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import org.json.JSONArray
import org.json.JSONObject

data class TechnicalField(val group: String, val name: String, val source: String, val value: String?)

/** An allowlist, not a protobuf dump. No device ID, country, network names or unknown fields. */
object TechnicalTelemetry {
    fun status(proto: DishGetStatusResponse): List<TechnicalField> = buildList {
        fun field(group: String, name: String, value: Any?) {
            add(TechnicalField(group, name, "DishGetStatus", value?.toString()))
        }
        fun number(value: Float): Float? = value.takeIf { it.isFinite() && it != 0f }
        val device = proto.deviceInfo
        field("terminal", "hardware_version", device.hardwareVersion.takeIf { it.isNotBlank() })
        field("terminal", "software_version", device.softwareVersion.takeIf { it.isNotBlank() })
        field("terminal", "manufactured_version", device.manufacturedVersion.takeIf { it.isNotBlank() })
        field("terminal", "uptime_s", if (proto.hasDeviceState()) proto.deviceState.uptimeS.takeIf { it > 0L } else null)
        field("terminal", "bootcount", device.bootcount.takeIf { it > 0 })
        field("terminal", "last_boot_reason", if (device.hasBoot()) device.boot.lastReason else null)
        field("terminal", "outage_cause", if (proto.hasOutage()) proto.outage.cause.name else null)
        field("terminal", "seconds_to_first_nonempty_slot", number(proto.secondsToFirstNonemptySlot))
        field("terminal", "eth_speed_mbps", proto.ethSpeedMbps.takeIf { it > 0 })
        field("rf", "pop_ping_latency_ms", number(proto.popPingLatencyMs))
        field("rf", "pop_ping_drop_rate", number(proto.popPingDropRate))
        field("rf", "downlink_throughput_bps", number(proto.downlinkThroughputBps))
        field("rf", "uplink_throughput_bps", number(proto.uplinkThroughputBps))
        // Proto3 scalar presence was not retained by the generated binding. False/zero
        // cannot be distinguished from absence here; report them conservatively.
        field("rf", "is_snr_above_noise_floor", true.takeIf { proto.isSnrAboveNoiseFloor })
        field("rf", "is_snr_persistently_low", true.takeIf { proto.isSnrPersistentlyLow })
        field("rf", "signal_quality", proto.signalQuality.takeIf { proto.hasSignalQuality() && it in 0f..1f })
        field("terminal", "reboot_reason", proto.rebootReason.takeIf { proto.hasRebootReason() })
        if (proto.hasDeviceInfo() || proto.hasDeviceState()) {
            val mapped = io.github.strongsand.lshell.core.network.grpc.DishyTelemetryMapper.map(proto)
            mapped.powerSave?.let { save ->
                field("energy", "power_save_mode", save.enabled)
                field("energy", "power_save_start_minutes", save.startMinutes)
                field("energy", "power_save_duration_minutes", save.durationMinutes)
            }
            mapped.powerSource?.let { power ->
                field("energy", "power_sources", power.supplies.joinToString().ifBlank { null })
                field("energy", "unknown_power_source", true.takeIf { power.hasUnknownSupply })
                field("energy", "battery_attached", power.battery?.attached)
                field("energy", "battery_charging", power.battery?.charging)
                field("energy", "state_of_charge_raw", power.battery?.stateOfChargeRaw)
                field("energy", "battery_power_w", power.battery?.powerWatts)
                field("energy", "battery_temperature_c", power.battery?.temperatureC)
                field("energy", "battery_time_to_charge_minutes", power.battery?.minutesToCharge)
                field("energy", "battery_time_to_empty_minutes", power.battery?.minutesToEmpty)
                field("energy", "usbc_power_w", power.usbC?.powerWatts)
                field("energy", "usbc_max_power_w", power.usbC?.maxPowerWatts)
                field("energy", "usbc_source_detected", power.usbC?.sourceDetected)
                field("energy", "usbc_sink_detected", power.usbC?.sinkDetected)
                field("energy", "battery_ut_power_off_rf_idle_active", power.rfIdlePowerOffActive)
                field("energy", "loss_of_ext_power_auto_off_enabled", power.externalPowerAutoOff)
                field("energy", "loss_of_ext_power_auto_off_timeout_seconds", power.externalPowerTimeoutSeconds)
                field("energy", "no_burst_auto_off_enabled", power.noBurstAutoOff)
                field("energy", "no_burst_auto_off_timeout_seconds", power.noBurstTimeoutSeconds)
            }
        }
        field("obstruction", "boresight_azimuth_deg", number(proto.boresightAzimuthDeg))
        field("obstruction", "boresight_elevation_deg", number(proto.boresightElevationDeg))
        field("obstruction", "fraction_obstructed", number(proto.obstructionStats.fractionObstructed))
        field("obstruction", "time_obstructed", number(proto.obstructionStats.timeObstructed))
        field("obstruction", "valid_s", number(proto.obstructionStats.validS))
        field("obstruction", "avg_prolonged_obstruction_interval_s", number(proto.obstructionStats.avgProlongedObstructionIntervalS))
        if (proto.hasAlerts()) {
            // An explicit message of alerts may legitimately have no active flags.
            field("terminal", "alerts", io.github.strongsand.lshell.core.network.grpc.DishyTelemetryMapper
                .map(proto).alerts.getActiveAlertsList().joinToString("; ").ifBlank { "[]" })
        }
    }

    fun history(history: DishyGrpcClient.HistoryReading): List<TechnicalField> = buildList {
        add(TechnicalField("history", "current", "DishGetHistory", history.current.toString()))
        history.batteryEvents.forEach {
            add(TechnicalField("energy", it.alert.name, "DishGetHistory.event_log", it.startEpochMillis.toString()))
        }
        val arrays = listOf("download_mbps" to history.downloadMbps, "upload_mbps" to history.uploadMbps,
            "latency_ms" to history.latencyMs, "drop_percent" to history.dropPercent,
            "power_in_watts" to history.powerWatts, "power_consumption_watts" to history.consumptionWatts)
        arrays.forEach { (name, values) ->
            val ordered = historyValues(values, history.current)
            val valid = ordered.filter { it.isFinite() && it >= 0f && (name != "power_in_watts" || it > 0f) }
            val group = if (name.startsWith("power_")) "energy" else "history"
            add(TechnicalField(group, "${name}_valid_count", "DishGetHistory", valid.size.toString()))
            add(TechnicalField(group, "${name}_mean", "DishGetHistory", valid.takeIf { it.isNotEmpty() }?.average()?.toString()))
            add(TechnicalField(group, "${name}_min", "DishGetHistory", valid.minOrNull()?.toString()))
            add(TechnicalField(group, "${name}_max", "DishGetHistory", valid.maxOrNull()?.toString()))
            add(TechnicalField(group, "${name}_recent_12", "DishGetHistory",
                ordered.takeLast(12).takeIf { it.isNotEmpty() }?.joinToString(", ") { if (it.isFinite()) it.toString() else "—" }))
            add(TechnicalField(group, "${name}_latest", "DishGetHistory", ordered.lastOrNull { it.isFinite() && it >= 0f && (name != "power_in_watts" || it > 0f) }?.toString()))
        }
        // power_in is a 1-second circular history; sum valid durations only, no extrapolation.
        val power = historyValues(history.powerWatts, history.current).filter { it.isFinite() && it > 0f }
        add(TechnicalField("energy", "energy_in_history_wh", "DishGetHistory / app integration",
            power.takeIf { it.isNotEmpty() }?.sumOf { it.toDouble() }?.div(3600.0)?.toString()))
    }

    internal fun historyValues(values: List<Float>, current: Long): List<Float> {
        if (values.isEmpty() || current <= 0L) return emptyList()
        val count = minOf(current, values.size.toLong()).toInt()
        return List(count) { offset -> values[((current - count + offset) % values.size).toInt()] }
    }

    fun json(fields: List<TechnicalField>): String = JSONObject().put("format_version", 1)
        .put("fields", JSONArray().apply { fields.forEach { field ->
            put(JSONObject().put("group", field.group).put("field", field.name)
                .put("source", field.source).put("value", field.value ?: JSONObject.NULL))
        } }).toString(2)
}
