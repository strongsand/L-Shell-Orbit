package io.github.strongsand.lshell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.strongsand.lshell.beacon.BeaconManagementState
import io.github.strongsand.lshell.beacon.BeaconOperatingMode
import io.github.strongsand.lshell.beacon.BeaconRuntimeStatus
import io.github.strongsand.lshell.beacon.BeaconSettings
import io.github.strongsand.lshell.beacon.BeaconSyncSchedule
import io.github.strongsand.lshell.beaconhost.BackgroundConditions

/** The preferences exist and are backed up, but nothing in the app posts these alerts yet. */
private const val BEACON_ALERTS_AVAILABLE = false

internal data class BeaconHostSettingsUi(
    val enabled: Boolean,
    val conditions: BackgroundConditions,
    val redundantMonitor: Boolean,
    val onAppSettings: () -> Unit,
    val onDisableMonitor: () -> Unit,
)

/** Null actions do not apply to the current role and are not shown. */
internal data class BeaconDeviceActions(
    val onPairBeacon: (() -> Unit)? = null,
    val onPairPhone: (() -> Unit)? = null,
    val onUseAsHost: (() -> Unit)? = null,
    val onUseAsClient: (() -> Unit)? = null,
    val onPrepareHost: (() -> Unit)? = null,
    val onSetupGuide: (() -> Unit)? = null,
    val onHostDetails: (() -> Unit)? = null,
)

/** Screen D. [maintenance] is the ESP32 reset card; it reports when its own request is the one that failed. */
@Composable
internal fun BeaconSettingsPage(
    showClient: Boolean,
    hasBeacon: Boolean,
    initial: BeaconSettings,
    onSave: (BeaconSettings) -> Unit,
    status: BeaconRuntimeStatus?,
    management: BeaconManagementState,
    onSelectMode: (BeaconOperatingMode) -> Unit,
    onRefreshMode: () -> Unit,
    host: BeaconHostSettingsUi?,
    devices: BeaconDeviceActions,
    onPower: () -> Unit,
    onForget: () -> Unit,
    maintenance: @Composable (showFailure: Boolean, onRequested: () -> Unit) -> Unit = { _, _ -> },
) {
    var settings by remember(initial) { mutableStateOf(initial) }
    var resetRequested by rememberSaveable { mutableStateOf(false) }
    var confirmForget by rememberSaveable { mutableStateOf(false) }
    fun save(next: BeaconSettings) { settings = next; onSave(next) }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (showClient) {
            BeaconSyncSettings(settings, ::save)
            BeaconAlertSettings(settings, BEACON_ALERTS_AVAILABLE, ::save)
            if (hasBeacon) {
                if (status?.operation != null) BeaconOperatingModeCard(status, management.busy,
                    management.failed && !resetRequested,
                    onSelect = { resetRequested = false; onSelectMode(it) },
                    onRefresh = { resetRequested = false; onRefreshMode() })
                else BeaconSection(stringResource(R.string.beacon_mode_title)) {
                    Text(stringResource(if (status == null) R.string.beacon_mode_unknown else R.string.beacon_mode_unavailable),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        host?.let { BeaconContinuousSettings(it) }
        BeaconDeviceSettings(devices, hasBeacon)
        BeaconSection(stringResource(R.string.beacon_section_advanced)) {
            if (showClient) BeaconLinkRow(OrbitSymbols.ElectricBolt, stringResource(R.string.power_title),
                supporting = stringResource(R.string.power_diagnostic_help), onClick = onPower)
            // The full mode card carries its own refresh action.
            if (showClient && hasBeacon && status?.operation == null) BeaconLinkRow(OrbitSymbols.Refresh,
                stringResource(R.string.beacon_mode_refresh), enabled = !management.busy,
                onClick = { resetRequested = false; onRefreshMode() })
            InfoRow(stringResource(R.string.beacon_protocol_version), "v1")
        }
        if (hasBeacon) {
            maintenance(management.failed && resetRequested) { resetRequested = true }
            OutlinedButton(onClick = hapticClick { confirmForget = true }, enabled = !management.busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.error)) {
                Icon(OrbitSymbols.DeleteOutline, null, Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.beacon_forget))
            }
        }
    }
    if (confirmForget) AlertDialog(
        onDismissRequest = { confirmForget = false },
        title = { Text(stringResource(R.string.beacon_forget)) },
        text = { Text(stringResource(R.string.beacon_forget_body)) },
        confirmButton = {
            TextButton(onClick = hapticClick(DashFeedback.DESTRUCTIVE) { confirmForget = false; onForget() }) {
                Text(stringResource(R.string.beacon_forget), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = hapticClick { confirmForget = false }) { Text(stringResource(R.string.beacon_not_now)) }
        },
    )
}

@Composable
private fun BeaconSyncSettings(settings: BeaconSettings, onSave: (BeaconSettings) -> Unit) {
    var chooseInterval by remember { mutableStateOf(false) }
    BeaconSection(stringResource(R.string.beacon_section_sync)) {
        BeaconSwitchRow(stringResource(R.string.beacon_auto_sync), settings.automaticSync) {
            onSave(settings.copy(automaticSync = it))
        }
        BeaconSwitchRow(stringResource(R.string.beacon_wifi_only), settings.wifiOnly) {
            onSave(settings.copy(wifiOnly = it))
        }
        BeaconSwitchRow(stringResource(R.string.beacon_background_sync), settings.backgroundSync) {
            onSave(settings.copy(backgroundSync = it))
        }
        Text(stringResource(R.string.beacon_background_explanation),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (settings.backgroundSync) OutlinedButton(onClick = hapticClick { chooseInterval = true },
            modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.beacon_background_interval, settings.syncIntervalMinutes))
        }
    }
    if (chooseInterval) AlertDialog(
        onDismissRequest = { chooseInterval = false },
        title = { Text(stringResource(R.string.beacon_background_sync)) },
        text = {
            Column {
                BeaconSyncSchedule.intervals.forEach { minutes ->
                    TextButton(onClick = hapticClick {
                        onSave(settings.copy(syncIntervalMinutes = minutes)); chooseInterval = false
                    }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.beacon_background_interval, minutes))
                    }
                }
            }
        },
        confirmButton = {},
    )
}

@Composable
internal fun BeaconAlertSettings(settings: BeaconSettings, available: Boolean, onSave: (BeaconSettings) -> Unit) {
    BeaconSection(stringResource(R.string.beacon_section_alerts)) {
        if (!available) {
            Text(stringResource(R.string.beacon_alerts_unavailable), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@BeaconSection
        }
        BeaconSwitchRow(stringResource(R.string.beacon_notifications), settings.notifications) {
            onSave(settings.copy(notifications = it))
        }
        if (settings.notifications) {
            BeaconSwitchRow(stringResource(R.string.beacon_notify_offline), settings.notifyOffline) {
                onSave(settings.copy(notifyOffline = it))
            }
            BeaconSwitchRow(stringResource(R.string.beacon_notify_dishy), settings.notifyDishyUnavailable) {
                onSave(settings.copy(notifyDishyUnavailable = it))
            }
        }
    }
}

@Composable
private fun BeaconContinuousSettings(host: BeaconHostSettingsUi) {
    BeaconSection(stringResource(R.string.beacon_host_background_title)) {
        InfoRow(stringResource(R.string.beacon_host_bg_autostart), stringResource(
            if (host.enabled) R.string.beacon_host_bg_autostart_on else R.string.beacon_host_bg_autostart_off))
        InfoRow(stringResource(R.string.beacon_host_bg_notifications), stringResource(
            if (host.conditions.notifications) R.string.beacon_host_bg_allowed else R.string.beacon_host_bg_blocked))
        InfoRow(stringResource(R.string.beacon_host_bg_battery), stringResource(when {
            host.conditions.restricted -> R.string.beacon_host_bg_battery_restricted
            host.conditions.optimized || host.conditions.powerSave -> R.string.beacon_host_bg_battery_optimized
            else -> R.string.beacon_host_bg_battery_unrestricted
        }))
        listOf(R.string.beacon_host_battery_note, R.string.beacon_host_bg_help).forEach {
            Text(stringResource(it), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        BeaconLinkRow(OrbitSymbols.Settings, stringResource(R.string.beacon_host_app_settings), onClick = host.onAppSettings)
        if (host.redundantMonitor) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text(stringResource(R.string.beacon_host_redundancy_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.beacon_host_redundancy_body), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(onClick = hapticClick(DashFeedback.CONFIRM, host.onDisableMonitor),
                modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.beacon_host_redundancy_action))
            }
        }
    }
}

@Composable
private fun BeaconDeviceSettings(actions: BeaconDeviceActions, hasBeacon: Boolean) {
    if (actions == BeaconDeviceActions()) return
    BeaconSection(stringResource(R.string.beacon_section_devices)) {
        actions.onPairBeacon?.let {
            BeaconLinkRow(OrbitSymbols.Add, stringResource(R.string.beacon_pair_other), onClick = it)
        }
        actions.onPairPhone?.let {
            BeaconLinkRow(OrbitSymbols.Devices, stringResource(R.string.beacon_host_pair_action), onClick = it)
        }
        actions.onUseAsHost?.let {
            BeaconLinkRow(OrbitSymbols.SettingsInputAntenna, stringResource(R.string.beacon_choice_host_title),
                supporting = if (hasBeacon) stringResource(R.string.beacon_switch_to_host_note) else null, onClick = it)
        }
        actions.onUseAsClient?.let {
            BeaconLinkRow(OrbitSymbols.Wifi, stringResource(R.string.beacon_role_connect),
                supporting = stringResource(R.string.beacon_switch_to_client_note), onClick = it)
        }
        actions.onPrepareHost?.let {
            BeaconLinkRow(OrbitSymbols.ListAlt, stringResource(R.string.beacon_host_activation_title), onClick = it)
        }
        actions.onSetupGuide?.let {
            BeaconLinkRow(OrbitSymbols.Info, stringResource(R.string.beacon_setup),
                supporting = stringResource(R.string.general_beacon_esp32), onClick = it)
        }
        actions.onHostDetails?.let {
            BeaconLinkRow(OrbitSymbols.Memory, stringResource(R.string.beacon_details_title),
                supporting = stringResource(R.string.beacon_host_title), onClick = it)
        }
    }
}
