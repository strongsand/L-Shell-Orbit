package io.github.strongsand.lshell

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.strongsand.lshell.beacon.*

@Composable
internal fun BeaconOperatingModeCard(status: BeaconRuntimeStatus?, busy: Boolean, failed: Boolean,
    onSelect: (BeaconOperatingMode) -> Unit, onRefresh: () -> Unit) {
    val operation = status?.operation
    Surface(shape = DashDesign.section, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.beacon_mode_title), Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge)
            if (operation?.energyOrigin == BeaconPowerOrigin.SIMULATED)
                Text(stringResource(R.string.power_simulated), color = MaterialTheme.colorScheme.tertiary,
                    style = MaterialTheme.typography.titleMedium)
            BeaconOperatingMode.entries.forEach { mode ->
                OutlinedButton(
                    onClick = hapticClick { onSelect(mode) },
                    enabled = !busy && operation != null && operation.pending == null &&
                        mode in operation.available && mode != operation.active,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    RadioButton(selected = operation?.active == mode, onClick = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(when (mode) {
                        BeaconOperatingMode.STARLINK -> R.string.beacon_mode_starlink
                        BeaconOperatingMode.ENERGY_ONLY -> R.string.beacon_mode_energy
                        BeaconOperatingMode.COMPLETE -> R.string.beacon_mode_complete
                    }), Modifier.weight(1f))
                }
            }
            if (operation?.energyOrigin == BeaconPowerOrigin.UNAVAILABLE)
                Text(stringResource(R.string.beacon_mode_no_sensor), style = MaterialTheme.typography.bodySmall)
            if (busy || operation?.pending != null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.beacon_mode_confirming))
            }
            if (failed || operation?.error?.let { it != "none" } == true)
                Text(stringResource(R.string.beacon_mode_failed), color = MaterialTheme.colorScheme.error)
            TextButton(enabled = !busy, onClick = hapticClick(action = onRefresh)) {
                Text(stringResource(R.string.beacon_mode_refresh))
            }
        }
    }
}
