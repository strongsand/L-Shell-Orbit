package io.github.strongsand.lshell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

/** Enough to tell two dishes apart; the whole id is never needed on screen. */
internal fun shortDishId(dishId: String): String = if (dishId.length <= 8) dishId else "…" + dishId.takeLast(8)

/** The user's name, else the model when it is enough to tell this antenna from the others, else its id. */
@Composable
internal fun antennaName(scope: AntennaScope, state: AntennaState): String {
    val id = scope.dishId ?: return stringResource(R.string.antenna_profiles_legacy)
    val profile = state.profile(id)
    profile?.displayName?.let { return it }
    val model = profile?.generationLabel?.takeIf { label -> state.profiles.count { it.generationLabel == label } == 1 }
    return stringResource(R.string.antenna_profiles_default_name, model ?: shortDishId(id))
}

/** Adds nothing at all for a person with one antenna. */
internal fun LazyListScope.antennaSelector(state: AntennaState) {
    if (state.selectable) item(key = "antenna-profile") { AntennaSelector(state) }
}

@Composable
internal fun AntennaSelector(state: AntennaState, modifier: Modifier = Modifier) {
    if (!state.selectable) return
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    val viewed = state.viewed
    val connected = viewed.dishId != null && viewed.dishId == state.connectedId
    val name = antennaName(viewed, state)
    val spoken = stringResource(R.string.antenna_profiles_selector, name)
    val status = stringResource(if (connected) R.string.antenna_profiles_connected else R.string.antenna_profiles_viewing_saved)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box {
            val interaction = rememberPressSource()
            Surface(onClick = hapticClick { open = true }, interactionSource = interaction, shape = DashDesign.pill,
                color = if (connected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.pressMotion(interaction, .985f).heightIn(min = 48.dp)
                    .semantics(mergeDescendants = true) { contentDescription = "$spoken $status"; role = Role.DropdownList }) {
                Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 6.dp, bottom = 6.dp).clearAndSetSemantics {},
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(if (viewed == AntennaScope.Legacy) OrbitSymbols.History else OrbitSymbols.SettingsInputAntenna, null, Modifier.size(20.dp))
                    Column(Modifier.weight(1f, fill = false)) {
                        Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (connected) ConnectedDot()
                            Text(status, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    Icon(OrbitSymbols.ArrowDropDown, null)
                }
            }
            DropdownMenu(open, onDismissRequest = { open = false }, shape = DashDesign.section) {
                state.choices.forEach { choice ->
                    val current = choice == viewed
                    DropdownMenuItem(modifier = Modifier.heightIn(min = 56.dp).semantics { selected = current },
                        text = {
                            Column {
                                Text(antennaName(choice, state), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                AntennaStatus(choice, state)
                            }
                        },
                        leadingIcon = { Icon(if (choice == AntennaScope.Legacy) OrbitSymbols.History else OrbitSymbols.SettingsInputAntenna, null) },
                        trailingIcon = if (current) {{ Icon(OrbitSymbols.Check, null) }} else null,
                        onClick = hapticClick { open = false; AntennaProfiles.choose(context, choice) })
                }
            }
        }
        if (viewed == AntennaScope.Legacy) Text(stringResource(R.string.antenna_profiles_legacy_note),
            Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ConnectedDot() = Box(Modifier.size(8.dp).background(healthColors(HealthTone.GOOD).foreground, CircleShape))

/** Connected now, or when it was last seen. Without a date nothing is shown. */
@Composable
private fun AntennaStatus(scope: AntennaScope, state: AntennaState) {
    val connected = scope.dishId != null && scope.dishId == state.connectedId
    val text = if (connected) stringResource(R.string.antenna_profiles_connected) else antennaLastSeen(scope, state) ?: return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (connected) ConnectedDot()
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun antennaLastSeen(scope: AntennaScope, state: AntennaState): String? =
    (scope.dishId?.let { state.profile(it)?.lastSeenMs } ?: state.legacy?.lastSeenMs?.takeIf { scope == AntennaScope.Legacy })?.let {
        stringResource(R.string.antenna_profiles_last_seen,
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)))
    }
