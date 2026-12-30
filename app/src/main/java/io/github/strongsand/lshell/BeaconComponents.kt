package io.github.strongsand.lshell

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.ripple
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.core.os.ConfigurationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.util.Locale
import kotlinx.coroutines.delay

internal data class BeaconUiAction(val label: String, val onClick: () -> Unit)
internal data class BeaconWarningUi(
    val kind: BeaconWarningKind,
    val text: String,
    val action: BeaconUiAction? = null,
    val secondary: BeaconUiAction? = null,
)

@Composable
internal fun beaconLocale(): Locale =
    ConfigurationCompat.getLocales(LocalConfiguration.current)[0] ?: Locale.getDefault()

/** Wall clock for relative times; paused while the screen is stopped. */
@Composable
internal fun rememberBeaconNow(vararg keys: Any?): Long {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var now by remember(*keys) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(lifecycle, *keys) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = System.currentTimeMillis()
                delay(15_000L)
            }
        }
    }
    return now
}

@Composable
internal fun beaconAgeText(timestamp: Long?, now: Long): String? = beaconAge(timestamp, now)?.let { age ->
    when (age.unit) {
        BeaconAgeUnit.NOW -> stringResource(R.string.beacon_now)
        BeaconAgeUnit.MINUTES -> stringResource(R.string.beacon_host_sample_age_minutes, age.value)
        BeaconAgeUnit.HOURS -> stringResource(R.string.beacon_host_sample_age_hours, age.value)
        BeaconAgeUnit.DAYS -> pluralStringResource(R.plurals.beacon_age_days, age.value, age.value)
    }
}

@Composable
internal fun BeaconSection(
    title: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = DashDesign.section,
        color = amoledCardColor(MaterialTheme.colorScheme.surfaceContainerLow),
        contentColor = amoledCardContent(MaterialTheme.colorScheme.onSurface),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            title?.let { SectionHeading(it) }
            content()
        }
    }
}

/** A row that opens something else; never a filled button. */
@Composable
internal fun BeaconLinkRow(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val interaction = rememberPressSource()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .pressMotion(interaction, .985f)
            .clickable(interaction, ripple(), enabled = enabled, role = Role.Button, onClick = hapticClick(action = onClick))
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            supporting?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Icon(OrbitSymbols.KeyboardArrowRight, contentDescription = null, modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun BeaconDetailsLink(onClick: () -> Unit) {
    Surface(
        shape = DashDesign.section,
        color = amoledCardColor(MaterialTheme.colorScheme.surfaceContainerLow),
        contentColor = amoledCardContent(MaterialTheme.colorScheme.onSurface),
    ) {
        BeaconLinkRow(OrbitSymbols.ListAlt, stringResource(R.string.beacon_details_title),
            Modifier.padding(horizontal = 18.dp), onClick = onClick)
    }
}

/** The whole row is the switch, so the target stays large and TalkBack reads one control. */
@Composable
internal fun BeaconSwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = hapticToggle(onChange))
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(checked = checked, onCheckedChange = null)
    }
}

/**
 * Shows the most severe warning and folds the rest behind "+N".
 * [filled] is only for screens where no other filled button is visible.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BeaconWarnings(warnings: List<BeaconWarningUi>, filled: Boolean, modifier: Modifier = Modifier) {
    val first = warnings.firstOrNull() ?: return
    val others = warnings.drop(1)
    var expanded by rememberSaveable { mutableStateOf(false) }
    val colors = healthColors(first.kind.tone)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = DashDesign.section,
        color = amoledCardColor(colors.container),
        contentColor = amoledCardContent(colors.foreground),
    ) {
        Column(Modifier.padding(18.dp)) {
            BeaconWarningItem(first, filled, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (others.isNotEmpty()) {
                OrbitDisclosureBody(expanded, 12.dp) { others.forEach { BeaconWarningItem(it, filled = false) } }
                Spacer(Modifier.height(12.dp))
                val label = if (expanded) stringResource(R.string.beacon_warnings_fewer)
                    else pluralStringResource(R.plurals.beacon_warnings_more, others.size, others.size)
                TextButton(
                    onClick = hapticClick { expanded = !expanded },
                    modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current),
                ) {
                    OrbitChevron(expanded, Modifier.size(18.dp))
                    Text(label, Modifier.padding(start = 6.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BeaconWarningItem(warning: BeaconWarningUi, filled: Boolean, modifier: Modifier = Modifier) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(OrbitSymbols.Warning, contentDescription = null, modifier = Modifier.size(22.dp))
            Text(warning.text, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        }
        if (warning.action != null || warning.secondary != null) FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            warning.action?.let { action ->
                if (filled) Button(hapticClick(action = action.onClick), Modifier.heightIn(min = 48.dp)) { Text(action.label) }
                else OutlinedButton(hapticClick(action = action.onClick), Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = LocalContentColor.current)) { Text(action.label) }
            }
            warning.secondary?.let { action ->
                TextButton(hapticClick(action = action.onClick), Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current)) { Text(action.label) }
            }
        }
    }
}

@Composable
internal fun BeaconDisclosure(
    title: String,
    initiallyOpen: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    var open by rememberSaveable(title) { mutableStateOf(initiallyOpen) }
    val interaction = rememberPressSource()
    val motion = LocalOrbitMotion.current
    val spoken = stringResource(if (open) R.string.antenna_expanded else R.string.antenna_collapsed)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = DashDesign.section,
        color = amoledCardColor(MaterialTheme.colorScheme.surfaceContainerLow),
        contentColor = amoledCardContent(MaterialTheme.colorScheme.onSurface),
    ) {
        Column {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .pressMotion(interaction, .99f)
                    .clickable(interaction, ripple(), role = Role.Button, onClick = hapticClick { open = !open })
                    .semantics { heading(); stateDescription = spoken }
                    .padding(horizontal = 18.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                OrbitChevron(open, Modifier.size(22.dp))
            }
            AnimatedVisibility(open, enter = OrbitMotion.disclosureEnter(motion), exit = OrbitMotion.disclosureExit(motion)) {
                Column(
                    Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    content = content,
                )
            }
        }
    }
}

/** Android 13+ shows its own confirmation; older versions need one. */
internal fun copyBeaconText(context: Context, label: String, text: String, confirmation: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, confirmation, Toast.LENGTH_SHORT).show()
}
