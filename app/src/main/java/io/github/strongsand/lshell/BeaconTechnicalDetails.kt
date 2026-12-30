package io.github.strongsand.lshell

import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.strongsand.lshell.beacon.BeaconDevice
import io.github.strongsand.lshell.beacon.BeaconErrorCode
import io.github.strongsand.lshell.beacon.BeaconRuntimeStatus
import io.github.strongsand.lshell.beacon.BeaconState
import io.github.strongsand.lshell.beacon.BeaconUiEvent
import io.github.strongsand.lshell.beacon.BeaconUiEventKind
import io.github.strongsand.lshell.beacon.runtimeStatusOrNull
import io.github.strongsand.lshell.beaconhost.BeaconUiState
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun BeaconState.beaconDeviceOrNull(): BeaconDevice? = runtimeStatusOrNull()?.device ?: when (this) {
    is BeaconState.BeaconOffline -> device
    is BeaconState.DiscoveringLan -> device
    is BeaconState.SetupComplete -> device
    is BeaconState.Error -> device
    else -> null
}

/** Screen C. [deviceExtra] sits inside the last technical group; events are absent for the local Beacon. */
@Composable
internal fun BeaconTechnicalDetails(
    groups: List<BeaconTechGroup>,
    events: List<BeaconUiEvent>?,
    deviceExtra: (@Composable () -> Unit)? = null,
) {
    val context = LocalContext.current
    val unknown = stringResource(R.string.beacon_unknown)
    val copied = stringResource(R.string.beacon_copied)
    val copyLabel = stringResource(R.string.beacon_copy_diagnostic)
    val eventsTitle = stringResource(R.string.beacon_recent_events)
    val timeFormat = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    val eventRows = events?.let { list ->
        groupBeaconEvents(list).takeLast(6).asReversed().map { group ->
            val label = beaconEventLabel(group.event)
            BeaconTechRow(timeFormat.format(Date(group.event.timestamp)),
                if (group.times > 1) stringResource(R.string.beacon_event_repeated, label, group.times) else label)
        }
    }
    val version = remember(context) {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        groups.forEachIndexed { index, group ->
            BeaconDisclosure(group.title, initiallyOpen = index == 0) {
                group.rows.forEach { row ->
                    BeaconTechRowView(row, unknown) { copyBeaconText(context, row.label, row.value.orEmpty(), copied) }
                }
                if (index == groups.lastIndex) deviceExtra?.invoke()
            }
        }
        eventRows?.let { rows ->
            BeaconDisclosure(eventsTitle) {
                Text(stringResource(R.string.beacon_events_session), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (rows.isEmpty()) Text(stringResource(R.string.beacon_events_none), style = MaterialTheme.typography.bodyMedium)
                rows.forEach { InfoRow(it.label, it.value.orEmpty()) }
            }
        }
        OutlinedButton(
            onClick = hapticClick(DashFeedback.CONFIRM) {
                val all = if (eventRows.isNullOrEmpty()) groups else groups + BeaconTechGroup(eventsTitle, eventRows)
                copyBeaconText(context, copyLabel,
                    beaconDiagnosticText("L-Shell Beacon · Orbit $version".trim(), all, unknown), copied)
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(copyLabel) }
        Text(stringResource(R.string.beacon_copy_diagnostic_note), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun BeaconTechRowView(row: BeaconTechRow, unknown: String, onCopy: () -> Unit) {
    if (row.copyable && row.value != null) {
        val hint = stringResource(R.string.beacon_tap_to_copy)
        Column(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(onClickLabel = hint, role = Role.Button, onClick = hapticClick(DashFeedback.CONFIRM, onCopy)),
        ) {
            InfoRow(row.label, row.value)
            Text(hint, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else InfoRow(row.label, row.value ?: unknown,
        valueColor = if (row.value == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
}

@Composable
private fun beaconEventLabel(event: BeaconUiEvent): String = stringResource(when (event.kind) {
    BeaconUiEventKind.ONLINE -> R.string.beacon_event_online
    BeaconUiEventKind.SYNC_COMPLETE -> R.string.beacon_event_sync
    BeaconUiEventKind.ACK -> R.string.beacon_event_ack
    BeaconUiEventKind.ERROR -> R.string.beacon_event_error
    BeaconUiEventKind.NEW_COLLECTION -> R.string.beacon_event_collection
    BeaconUiEventKind.STORAGE_RECOVERED -> R.string.beacon_event_recovered
}) + (event.count?.let { " · $it" } ?: "")

/** The one source for retention: a capacity estimate when the collector allows it, otherwise its actual rule. */
@Composable
internal fun beaconRetentionText(implementation: String?, estimatedHours: Int?): String? = when {
    implementation == "android" -> stringResource(R.string.beacon_retention_until_sent)
    estimatedHours == null || estimatedHours <= 0 -> null
    estimatedHours < 48 -> pluralStringResource(R.plurals.beacon_retention_estimate_hours, estimatedHours, estimatedHours)
    else -> (estimatedHours / 24).let { pluralStringResource(R.plurals.beacon_retention_estimate_days, it, it) }
}

@Composable
internal fun beaconUptimeText(seconds: Long?): String? = seconds?.takeIf { it >= 0L }?.let {
    when {
        it >= 86_400 -> "${it / 86_400} d"
        it >= 3_600 -> "${it / 3_600} h"
        else -> "${it / 60} min"
    }
}

@Composable
internal fun beaconClientTechGroups(state: BeaconState, now: Long): List<BeaconTechGroup> {
    val locale = beaconLocale()
    val integers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val status = state.runtimeStatusOrNull()
    val device = state.beaconDeviceOrNull()
    val error = state as? BeaconState.Error
    fun count(value: Long?) = value?.let(integers::format)
    val connection = buildList {
        add(BeaconTechRow(stringResource(R.string.beacon_address),
            device?.host?.takeIf { it.isNotBlank() }?.let { host -> if (device.port in 1..65535) "$host:${device.port}" else host },
            private = true, copyable = true))
        add(BeaconTechRow(stringResource(R.string.beacon_wifi), status?.let {
            stringResource(if (it.wifiConnected) R.string.beacon_connected else R.string.beacon_no) }))
        status?.wifiName?.let { add(BeaconTechRow(stringResource(R.string.beacon_wifi_ssid), it, private = true)) }
        add(BeaconTechRow(stringResource(R.string.beacon_wifi_rssi), status?.wifiRssi?.let { "$it dBm" }))
        add(BeaconTechRow(stringResource(R.string.beacon_contact), beaconAgeText(status?.lastContactAtMillis, now)))
        add(BeaconTechRow(stringResource(R.string.beacon_dishy), status?.dishyAvailable?.let {
            stringResource(if (it) R.string.beacon_yes else R.string.beacon_no) }))
        add(BeaconTechRow(stringResource(R.string.beacon_discovery_service), stringResource(R.string.beacon_mdns_service)))
        error?.let {
            add(BeaconTechRow(stringResource(R.string.beacon_error_code), it.code.name))
            // Free text from the transport: visible here, never part of the copied diagnostic.
            it.technicalDetail?.takeIf(String::isNotBlank)?.let { detail ->
                add(BeaconTechRow(stringResource(R.string.beacon_error_detail), detail, private = true))
            }
        }
    }
    val data = buildList {
        add(BeaconTechRow(stringResource(R.string.beacon_last_sample), beaconAgeText(status?.lastSampleAtMillis, now)))
        add(BeaconTechRow(stringResource(R.string.beacon_last_collection), beaconAgeText(status?.lastCollectionAtMillis, now)))
        add(BeaconTechRow(stringResource(R.string.beacon_last_sync), beaconAgeText(status?.lastSyncAtMillis, now)))
        add(BeaconTechRow(stringResource(R.string.beacon_pending_records), count(status?.pendingRecords)))
        add(BeaconTechRow(stringResource(R.string.beacon_stored_records), count(status?.recordCount)))
        add(BeaconTechRow(stringResource(R.string.beacon_sequence_range),
            if (status?.oldestSequence != null && status.newestSequence != null)
                "${status.oldestSequence}–${status.newestSequence}" else null))
        add(BeaconTechRow(stringResource(R.string.beacon_ack), status?.acknowledgedSequence?.toString()))
        if (state is BeaconState.Syncing)
            add(BeaconTechRow(stringResource(R.string.beacon_pages_confirmed), state.acknowledgedPages.toString()))
        add(BeaconTechRow(stringResource(R.string.beacon_imported), count(status?.lastImportedRecords?.toLong())))
        addAll(beaconDishRows(status))
    }
    val used = status?.storageUsedBytes
    val capacity = status?.storageCapacityBytes
    val storage = listOf(
        BeaconTechRow(stringResource(R.string.beacon_free_storage), if (used != null && capacity != null)
            formatBeaconBytes((capacity - used).coerceAtLeast(0L), locale) else null),
        BeaconTechRow(stringResource(R.string.beacon_storage), formatBeaconBytes(used, locale)?.let { text ->
            if (used != null && capacity != null && capacity > 0L) stringResource(R.string.beacon_storage_used_percent, text,
                NumberFormat.getPercentInstance(locale).format(used.toDouble() / capacity)) else text }),
        BeaconTechRow(stringResource(R.string.beacon_retention),
            beaconRetentionText(device?.implementation, status?.estimatedRetentionHours)),
    )
    val hardware = listOf(
        BeaconTechRow(stringResource(R.string.beacon_device_type), device?.implementation?.takeIf { it.isNotBlank() }
            ?.let { stringResource(beaconImplementationLabel(it)) }),
        BeaconTechRow(stringResource(R.string.beacon_firmware), device?.firmwareVersion),
        BeaconTechRow(stringResource(R.string.beacon_uptime), beaconUptimeText(status?.uptimeSeconds)),
        BeaconTechRow(stringResource(R.string.beacon_boot_id), status?.bootId?.toString()),
        BeaconTechRow(stringResource(R.string.beacon_host_clock_section),
            if (error?.code == BeaconErrorCode.HISTORY_TIME_UNAVAILABLE)
                stringResource(R.string.beacon_host_clock_boot_unavailable) else null),
    )
    return listOf(
        BeaconTechGroup(stringResource(R.string.beacon_group_connection), connection),
        BeaconTechGroup(stringResource(R.string.beacon_group_data), data),
        BeaconTechGroup(stringResource(R.string.beacon_group_storage), storage),
        BeaconTechGroup(stringResource(R.string.beacon_group_device), hardware),
    )
}

/** Dish readings relayed by the Beacon, only while their own age is still known and recent. */
@Composable
private fun beaconDishRows(status: BeaconRuntimeStatus?): List<BeaconTechRow> = buildList {
    status?.dishPower?.let { power ->
        val age = power.ageMillis + SystemClock.elapsedRealtime() - power.receivedElapsedMillis
        if (age in 0L..360_000L) {
            dishBatteryValue(power.source.battery)?.let {
                add(BeaconTechRow(stringResource(R.string.dish_supply_battery),
                    stringResource(R.string.dish_beacon_observation, it, age / 1000L)))
            }
            dishUsbValue(power.source)?.let {
                add(BeaconTechRow(stringResource(R.string.dish_supply_usbc),
                    stringResource(R.string.dish_beacon_observation, it, age / 1000L)))
            }
        }
    }
    val telemetry = status?.dishTelemetry ?: return@buildList
    val elapsed = SystemClock.elapsedRealtime() - telemetry.receivedElapsedMillis
    val signalAge = telemetry.signalAgeMillis?.plus(elapsed)?.takeIf { it in 0L..360_000L }
    val consumptionAge = telemetry.consumptionAgeMillis?.plus(elapsed)?.takeIf { it in 0L..360_000L }
    if (signalAge != null) telemetry.signalQuality?.let { quality ->
        val snr = when (quality.raw) {
            0f -> stringResource(R.string.dish_snr_lower_bound)
            1f -> stringResource(R.string.dish_snr_upper_bound)
            else -> stringResource(R.string.dish_snr_value, quality.snrDb)
        }
        add(BeaconTechRow(stringResource(R.string.dish_snr_report),
            stringResource(R.string.dish_beacon_observation, snr, signalAge / 1000L)))
    }
    if (consumptionAge != null) telemetry.consumptionWatts?.let { watts ->
        add(BeaconTechRow(stringResource(R.string.dish_consumption), stringResource(R.string.dish_beacon_observation,
            stringResource(R.string.dish_watts, watts), consumptionAge / 1000L)))
    }
}

/** Same groups for this device acting as the Beacon; only what the local engine actually exposes. */
@Composable
internal fun beaconHostTechGroups(state: BeaconUiState, now: Long): List<BeaconTechGroup> {
    val context = LocalContext.current
    val locale = beaconLocale()
    val integers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val loaded = hostStatsLoaded(state)
    val stats = state.stats
    val free by produceState<Long?>(null, context, stats.storageBytes) {
        value = withContext(Dispatchers.IO) { runCatching { context.filesDir.usableSpace }.getOrNull() }
    }
    val version = remember(context) {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
    }
    val network = state.lanAddress == null && state.serviceActive
    return listOf(
        BeaconTechGroup(stringResource(R.string.beacon_group_connection), listOf(
            BeaconTechRow(stringResource(R.string.beacon_host_lan_label), state.lanAddress ?: if (network) stringResource(
                if (state.lanError) R.string.beacon_host_lan_error else R.string.beacon_host_lan_waiting) else null,
                private = true, copyable = state.lanAddress != null),
            BeaconTechRow(stringResource(R.string.beacon_dishy), state.reachable?.let {
                stringResource(if (it) R.string.beacon_yes else R.string.beacon_no) }),
            BeaconTechRow(stringResource(R.string.beacon_paired_phone), if (loaded) stringResource(
                if (stats.paired) R.string.beacon_host_bg_autostart_on else R.string.beacon_host_bg_autostart_off) else null),
        )),
        BeaconTechGroup(stringResource(R.string.beacon_group_data), listOf(
            BeaconTechRow(stringResource(R.string.beacon_last_collection), beaconAgeText(stats.lastCollection, now)),
            BeaconTechRow(stringResource(R.string.beacon_last_sync), beaconAgeText(stats.lastSync, now)),
            BeaconTechRow(stringResource(R.string.beacon_host_pending_ack_label), if (loaded) integers.format(stats.pending) else null),
            BeaconTechRow(stringResource(R.string.beacon_host_records_label), if (loaded) integers.format(stats.records) else null),
            BeaconTechRow(stringResource(R.string.beacon_ack), if (loaded) stats.acknowledged.toString() else null),
        )),
        BeaconTechGroup(stringResource(R.string.beacon_group_storage), listOf(
            BeaconTechRow(stringResource(R.string.beacon_free_storage), formatBeaconBytes(free, locale)),
            BeaconTechRow(stringResource(R.string.beacon_host_storage_used_label),
                if (loaded) formatBeaconBytes(stats.storageBytes, locale) else null),
            BeaconTechRow(stringResource(R.string.beacon_retention), beaconRetentionText("android", null)),
        )),
        BeaconTechGroup(stringResource(R.string.beacon_group_device), listOf(
            BeaconTechRow(stringResource(R.string.beacon_device_type), stringResource(R.string.general_beacon_android)),
            BeaconTechRow(stringResource(R.string.beacon_app_version), version),
            BeaconTechRow(stringResource(R.string.beacon_uptime), beaconUptimeText(remember(now) { SystemClock.elapsedRealtime() / 1_000L })),
            BeaconTechRow(stringResource(R.string.beacon_host_clock_section),
                if (loaded) stringResource(hostClockPresentation(stats.timeState).first) else null),
        )),
    )
}
