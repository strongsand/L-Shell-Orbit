package io.github.strongsand.lshell

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class AntennaDialog { NONE, DISH, LEGACY, LINK, REMOVE }

/** Every antenna this phone knows, with its nickname and the option to remove only its history. */
@Composable
internal fun AntennaSettings() {
    val context = LocalContext.current
    val tasks = rememberCoroutineScope()
    val haptics = rememberDashHaptics()
    val state by AntennaProfiles.state.collectAsState()
    var dialog by rememberSaveable { mutableStateOf(AntennaDialog.NONE) }
    // Null is the history without a dish.
    var target by rememberSaveable { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(Unit) {
        try { AntennaProfiles.reload(context) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { error = R.string.antenna_profiles_error }
    }
    fun change(action: suspend () -> Unit) {
        if (working) return
        working = true; error = null; dialog = AntennaDialog.NONE
        tasks.launch {
            try { action(); haptics.perform(DashFeedback.CONFIRM) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: RecordingInProgressException) { error = R.string.antenna_profiles_remove_recording }
            catch (_: Exception) { error = R.string.antenna_profiles_error }
            finally { working = false }
        }
    }
    SettingsSection(stringResource(R.string.antenna_profiles_title), OrbitSymbols.SettingsInputAntenna) {
        Text(stringResource(if (state.loaded && state.choices.isEmpty()) R.string.antenna_profiles_empty else R.string.antenna_profiles_note),
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        state.profiles.forEach { profile ->
            val scope = AntennaScope.Dish(profile.dishId)
            val connected = profile.dishId == state.connectedId
            SettingsActionRow(antennaName(scope, state), value = if (connected) stringResource(R.string.antenna_profiles_connected) else null,
                supporting = listOfNotNull(antennaModel(profile), stringResource(R.string.antenna_profiles_id, shortDishId(profile.dishId)),
                    antennaLastSeen(scope, state)).joinToString(" · "), enabled = !working) {
                target = profile.dishId; error = null; dialog = AntennaDialog.DISH
            }
        }
        if (state.legacy != null) SettingsActionRow(stringResource(R.string.antenna_profiles_legacy),
            supporting = antennaLastSeen(AntennaScope.Legacy, state), enabled = !working) {
            target = null; error = null; dialog = AntennaDialog.LEGACY
        }
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
        error?.let { Text(stringResource(it), Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
    }
    val close = { dialog = AntennaDialog.NONE }
    when (dialog) {
        AntennaDialog.NONE -> Unit
        AntennaDialog.DISH -> target?.let(state::profile)?.let { profile ->
            AntennaDetailDialog(profile, state, onDismiss = close,
                onSave = { name -> change { AntennaProfiles.rename(context, profile.dishId, name) } },
                onUnlink = { change { AntennaProfiles.unlinkBeacons(context, profile.dishId) } },
                onRemove = { dialog = AntennaDialog.REMOVE })
        }
        AntennaDialog.LEGACY -> AlertDialog(onDismissRequest = close,
            title = { Text(stringResource(R.string.antenna_profiles_legacy)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.antenna_profiles_legacy_detail))
                    if (state.profiles.isNotEmpty()) FilledTonalButton(onClick = hapticClick { dialog = AntennaDialog.LINK },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.antenna_profiles_link)) }
                    RemoveButton { dialog = AntennaDialog.REMOVE }
                }
            }, confirmButton = { TextButton(onClick = hapticClick(action = close)) { Text(stringResource(R.string.backup_close)) } })
        AntennaDialog.LINK -> LinkLegacyDialog(state, onDismiss = close) { dish, beacons ->
            change { AntennaProfiles.attributeLegacy(context, dish, beacons) }
        }
        AntennaDialog.REMOVE -> {
            val scope = AntennaScope.of(target)
            AlertDialog(onDismissRequest = close,
                title = { Text(stringResource(R.string.antenna_profiles_remove_title, antennaName(scope, state))) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.antenna_profiles_remove_text))
                        if (target != null && target == state.connectedId) Text(stringResource(R.string.antenna_profiles_remove_connected))
                    }
                },
                confirmButton = { TextButton(onClick = hapticClick(DashFeedback.DESTRUCTIVE) {
                    change { AntennaProfiles.remove(context, scope) }
                }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text(stringResource(R.string.antenna_profiles_remove))
                } },
                dismissButton = { TextButton(onClick = hapticClick(action = close)) { Text(stringResource(R.string.traffic_cancel)) } })
        }
    }
}

@Composable
private fun antennaModel(profile: AntennaProfile): String? =
    profile.hardwareVersion?.let { dishModelLabel(it) ?: it }

@Composable
private fun RemoveButton(onClick: () -> Unit) = TextButton(onClick = hapticClick(action = onClick),
    modifier = Modifier.heightIn(min = 48.dp),
    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
    Icon(OrbitSymbols.DeleteOutline, null, Modifier.size(18.dp))
    Spacer(Modifier.width(8.dp))
    Text(stringResource(R.string.antenna_profiles_remove))
}

@Composable
private fun AntennaDetailDialog(profile: AntennaProfile, state: AntennaState, onDismiss: () -> Unit,
    onSave: (String) -> Unit, onUnlink: () -> Unit, onRemove: () -> Unit) {
    var name by rememberSaveable(profile.dishId) { mutableStateOf(profile.displayName.orEmpty()) }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(antennaName(AntennaScope.Dish(profile.dishId), state)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { name = it.take(MAX_ANTENNA_NAME) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.antenna_profiles_name)) },
                    placeholder = { Text(stringResource(R.string.antenna_profiles_name_hint)) },
                    supportingText = { Text(stringResource(R.string.antenna_profiles_name_help)) })
                Text(listOfNotNull(antennaModel(profile), stringResource(R.string.antenna_profiles_id, shortDishId(profile.dishId)))
                    .joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (profile.dishId in state.beaconLinks.values) TextButton(onClick = hapticClick(action = onUnlink),
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.antenna_profiles_unlink_beacon)) }
                RemoveButton(onRemove)
            }
        },
        confirmButton = { TextButton(onClick = hapticClick { onSave(name) }) { Text(stringResource(R.string.settings_save)) } },
        dismissButton = { TextButton(onClick = hapticClick(action = onDismiss)) { Text(stringResource(R.string.traffic_cancel)) } })
}

/** Nothing is selected in advance: which dish these readings came from is only the user's answer. */
@Composable
private fun LinkLegacyDialog(state: AntennaState, onDismiss: () -> Unit, onLink: (String, Boolean) -> Unit) {
    var dish by rememberSaveable { mutableStateOf<String?>(null) }
    val hasBeacon = state.legacy?.beaconIds?.isNotEmpty() == true
    var beacons by rememberSaveable { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.antenna_profiles_link_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.antenna_profiles_link_warning))
                AntennaChoice(state, dish) { dish = it }
                if (hasBeacon) SettingsSwitchRow(stringResource(R.string.antenna_profiles_link_beacon), beacons,
                    stringResource(R.string.antenna_profiles_link_beacon_note)) { beacons = it }
            }
        },
        confirmButton = { TextButton(enabled = dish != null, onClick = hapticClick(DashFeedback.CONFIRM) {
            dish?.let { onLink(it, hasBeacon && beacons) }
        }) { Text(stringResource(R.string.antenna_profiles_link_confirm)) } },
        dismissButton = { TextButton(onClick = hapticClick(action = onDismiss)) { Text(stringResource(R.string.traffic_cancel)) } })
}

@Composable
private fun AntennaChoice(state: AntennaState, selected: String?, enabled: Boolean = true, onSelect: (String) -> Unit) {
    Column(Modifier.selectableGroup()) {
        state.profiles.forEach { profile ->
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .selectable(selected == profile.dishId, enabled = enabled, role = Role.RadioButton,
                    onClick = hapticClick { onSelect(profile.dishId) }),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RadioButton(selected == profile.dishId, onClick = null, enabled = enabled)
                Text(antennaName(AntennaScope.Dish(profile.dishId), state), Modifier.weight(1f))
            }
        }
    }
}

/** Opened from the Beacon page. Neither the dish nor moving the stored readings is chosen in advance. */
@Composable
internal fun LinkBeaconDialog(beaconId: String, state: AntennaState, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val tasks = rememberCoroutineScope()
    val haptics = rememberDashHaptics()
    var dish by rememberSaveable(beaconId) { mutableStateOf<String?>(null) }
    var moveLegacy by rememberSaveable(beaconId) { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val chosen = dish?.takeIf { state.profile(it) != null }
    fun link(dishId: String) {
        if (working) return
        working = true; failed = false
        tasks.launch {
            try {
                AntennaProfiles.linkBeacon(context, beaconId, dishId, moveLegacy)
                haptics.perform(DashFeedback.CONFIRM)
                onDismiss()
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed = true }
            finally { working = false }
        }
    }
    AlertDialog(onDismissRequest = { if (!working) onDismiss() },
        title = { Text(stringResource(R.string.beacon_link_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.beacon_link_body))
                AntennaChoice(state, chosen, enabled = !working) { dish = it }
                SettingsSwitchRow(stringResource(R.string.beacon_link_move), moveLegacy,
                    stringResource(R.string.beacon_link_move_note)) { if (!working) moveLegacy = it }
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (failed) Text(stringResource(R.string.antenna_profiles_error),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(enabled = chosen != null && !working, onClick = hapticClick {
            chosen?.let(::link)
        }) { Text(stringResource(R.string.beacon_link_confirm)) } },
        dismissButton = { TextButton(enabled = !working, onClick = hapticClick(action = onDismiss)) {
            Text(stringResource(R.string.traffic_cancel))
        } })
}
