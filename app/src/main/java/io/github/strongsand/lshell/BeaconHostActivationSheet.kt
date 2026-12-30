package io.github.strongsand.lshell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The sheet touches the bottom edge of the screen, so only its top corners are rounded. */
internal val BeaconHostSheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)

private enum class WifiProbeState { IDLE, PROBING, REACHABLE, UNREACHABLE }

/**
 * 3-step activation checklist sheet for embedded Android Beacon Host mode:
 * 1. Starlink Wi-Fi (bounded single on-tap gRPC probe, never background polling)
 * 2. Charger recommended (WakeLock only while charging)
 * 3. Notifications (POST_NOTIFICATIONS on Android 13+)
 * Plus expressive switch to enable/disable [BeaconHostEngine].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BeaconHostActivationSheet(
    enabled: Boolean,
    busy: Boolean,
    isCharging: Boolean,
    notificationsAllowed: Boolean,
    onRequestNotifications: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var probeState by remember { mutableStateOf(WifiProbeState.IDLE) }
    val switchLabel = stringResource(R.string.beacon_host_switch_label)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = BeaconHostSheetShape,
        scrimColor = MaterialTheme.colorScheme.scrim.copy(alpha = 0.48f),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.beacon_host_activation_title),
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = stringResource(R.string.beacon_host_activation_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Step 1: Starlink Wi-Fi + single on-tap gRPC probe
            ChecklistStepCard(
                icon = OrbitSymbols.Wifi,
                title = stringResource(R.string.beacon_host_step_wifi_title),
                body = stringResource(R.string.beacon_host_step_wifi_body),
                statusLabel = when (probeState) {
                    WifiProbeState.IDLE -> null
                    WifiProbeState.PROBING -> stringResource(R.string.beacon_host_step_wifi_probing)
                    WifiProbeState.REACHABLE -> stringResource(R.string.beacon_host_step_wifi_ok)
                    WifiProbeState.UNREACHABLE -> stringResource(R.string.beacon_host_step_wifi_fail)
                },
                tone = when (probeState) {
                    WifiProbeState.REACHABLE -> HealthTone.GOOD
                    WifiProbeState.UNREACHABLE -> HealthTone.CAUTION
                    else -> HealthTone.UNKNOWN
                },
                statusHelp = if (probeState == WifiProbeState.UNREACHABLE) {
                    stringResource(R.string.beacon_host_step_wifi_fail_help)
                } else null,
                action = {
                    FilledTonalButton(
                        onClick = hapticClick {
                            if (probeState == WifiProbeState.PROBING) return@hapticClick
                            probeState = WifiProbeState.PROBING
                            scope.launch {
                                val reachable = withContext(Dispatchers.IO) {
                                    try {
                                        DishyGrpcClient().use { client ->
                                            client.fetchTechnicalStatus().isSuccess
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        false
                                    }
                                }
                                probeState = if (reachable) WifiProbeState.REACHABLE else WifiProbeState.UNREACHABLE
                            }
                        },
                        enabled = probeState != WifiProbeState.PROBING,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.beacon_host_step_wifi_probe_action))
                    }
                },
            )

            // Step 2: Charger recommended
            ChecklistStepCard(
                icon = OrbitSymbols.Bolt,
                title = stringResource(R.string.beacon_host_step_charger_title),
                body = stringResource(R.string.beacon_host_step_charger_body),
                statusLabel = stringResource(
                    if (isCharging) R.string.beacon_host_step_charger_plugged
                    else R.string.beacon_host_step_charger_battery
                ),
                tone = if (isCharging) HealthTone.GOOD else HealthTone.CAUTION,
            )

            // Step 3: Notifications
            ChecklistStepCard(
                icon = OrbitSymbols.Notifications,
                title = stringResource(R.string.beacon_host_step_notifications_title),
                body = stringResource(R.string.beacon_host_step_notifications_body),
                statusLabel = stringResource(
                    if (notificationsAllowed) R.string.beacon_host_step_notifications_ok
                    else R.string.beacon_host_step_notifications_missing
                ),
                tone = if (notificationsAllowed) HealthTone.GOOD else HealthTone.DANGER,
                action = if (!notificationsAllowed) {
                    {
                        FilledTonalButton(
                            onClick = hapticClick(action = onRequestNotifications),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(R.string.beacon_host_step_notifications_allow))
                        }
                    }
                } else null,
            )

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = DashDesign.section,
                color = amoledCardColor(
                    if (enabled) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                contentColor = amoledCardContent(
                    if (enabled) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.onSurface
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.beacon_host_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = stringResource(
                                if (enabled) R.string.beacon_host_switch_enabled
                                else R.string.beacon_host_switch_disabled
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = hapticToggle(onToggleEnabled),
                        enabled = !busy,
                        modifier = Modifier.semantics { contentDescription = switchLabel },
                    )
                }
            }

            Text(
                text = stringResource(R.string.beacon_host_battery_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // Only useful before the switch: the old app must be synced first.
            if (!enabled) Text(
                text = stringResource(R.string.beacon_host_migration_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChecklistStepCard(
    icon: ImageVector,
    title: String,
    body: String,
    statusLabel: String?,
    tone: HealthTone,
    statusHelp: String? = null,
    action: (@Composable () -> Unit)? = null,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = DashDesign.section,
        color = amoledCardColor(MaterialTheme.colorScheme.surfaceContainerLow),
        contentColor = amoledCardContent(MaterialTheme.colorScheme.onSurface),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ExpressiveIcon(
                    icon = icon,
                    container = MaterialTheme.colorScheme.secondaryContainer,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { heading() },
                )
            }
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // Chip and button share a line when they fit and wrap whole when they do not.
            if (statusLabel != null || action != null) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    if (statusLabel != null) {
                        HealthChip(
                            label = statusLabel,
                            tone = tone,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    action?.invoke()
                }
            }
            if (statusHelp != null) {
                Text(
                    text = statusHelp,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
