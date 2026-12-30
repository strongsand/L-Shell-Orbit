package io.github.strongsand.lshell

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.strongsand.lshell.core.data.TelemetrySample
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Immutable
internal class EnergyWindowState(val minutes: Int, val usage: EnergyWindowUsage?, val failed: Boolean,
    val select: (Int) -> Unit, val retry: () -> Unit)

/** Reads and calculates off the main thread, only while the screen is visible. No new dish request. */
@Composable
internal fun rememberEnergyWindow(samples: List<TelemetrySample>, statusAt: Long?, scope: AntennaScope): EnergyWindowState {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestSamples by rememberUpdatedState(samples)
    var minutes by rememberSaveable { mutableIntStateOf(EnergyWindow.DEFAULT_MINUTES) }
    var retry by remember { mutableIntStateOf(0) }
    // Keyed by window and antenna: the figures of another one never appear under this selection.
    var usage by remember(minutes, scope) { mutableStateOf<EnergyWindowUsage?>(null) }
    var failed by remember(minutes, scope) { mutableStateOf(false) }
    val refreshAt = remember(statusAt, samples) {
        historyRefreshTime(statusAt ?: samples.lastOrNull()?.timestamp ?: 0L, samples)
    }
    LaunchedEffect(scope, minutes, refreshAt / EnergyWindow.refreshMs(minutes), retry, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try {
                    val end = System.currentTimeMillis()
                    val start = end - minutes * 60_000L
                    val stored = withContext(Dispatchers.IO) {
                        HistoryStore(context).use { it.powerObservationsBetween(start - 5_000L, end, scope) }
                    }
                    val recent = latestSamples
                    usage = withContext(Dispatchers.Default) {
                        val live = recent.filter { it.timestamp in (start - 5_000L) until end && scope.includes(it.dishId) }.map { it.toHistoryEntry() }
                        EnergyWindowCalculator.calculate(mergeTelemetryHistory(stored, live), start, end)
                    }
                    failed = false
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { failed = true }
                // Without new readings the window still moves on, so old use leaves it.
                delay(60_000L)
            }
        }
    }
    return EnergyWindowState(minutes, usage, failed, select = { minutes = it }, retry = { retry++ })
}

/** Energy used in the last minutes or hours, with the power chart of exactly the same window. */
@Composable
internal fun EnergyWindowSection(state: EnergyWindowState) {
    var customizing by rememberSaveable { mutableStateOf(false) }
    val minutes = state.minutes
    val current = state.usage
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Surface(Modifier.fillMaxWidth(), shape = DashDesign.hero, color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.padding(vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionHeading(stringResource(R.string.energy_window_title), modifier = Modifier.padding(horizontal = 20.dp))
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EnergyWindow.presets.forEach { preset ->
                        OrbitFilterChip(minutes == preset,
                            onClick = if (minutes == preset) ({}) else hapticClick { state.select(preset) },
                            modifier = Modifier.heightIn(min = 48.dp),
                            label = { Text(energyWindowLabel(preset)) })
                    }
                    val custom = minutes !in EnergyWindow.presets
                    OrbitFilterChip(custom, onClick = hapticClick { customizing = true },
                        modifier = Modifier.heightIn(min = 48.dp),
                        label = { Text(stringResource(R.string.auto_custom) +
                            if (custom) " · " + energyWindowLabel(minutes) else "") })
                }
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (state.failed) {
                        Text(stringResource(R.string.metric_detail_load_error), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = hapticClick(action = state.retry)) { Text(stringResource(R.string.health_retry)) }
                    }
                    if (current != null) EnergyWindowFigures(current, minutes)
                    else if (!state.failed) {
                        Text(stringResource(R.string.ux_power_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            }
        }
        if (current?.wattHours != null) MetricDetailChart(current.series,
            stringResource(R.string.energy_window_chart), "W", showCoverage = false)
    }
    if (customizing) EnergyWindowDialog(minutes, onDismiss = { customizing = false }) {
        state.select(it); customizing = false
    }
}

@Composable
private fun EnergyWindowFigures(usage: EnergyWindowUsage, minutes: Int) {
    val total = usage.wattHours
    if (total == null) {
        Text(stringResource(R.string.energy_window_empty), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.energy_window_empty_detail), color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    Column(Modifier.expressiveReveal("energy-window-$minutes", distance = 6.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Column(Modifier.semantics(mergeDescendants = true) {}) {
            Text(energyAmount(total), style = MaterialTheme.typography.displaySmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.primary)
            Text(stringResource(R.string.energy_window_last, energyWindowLabel(minutes)),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ReportSummaryGrid(listOf(
            { ReportSummaryMetric(stringResource(R.string.editorial_mean_power), trafficValue(usage.averageWatts, "W")) },
            { ReportSummaryMetric(stringResource(R.string.report_minimum), trafficValue(usage.minimumWatts, "W")) },
            { ReportSummaryMetric(stringResource(R.string.metric_peak), trafficValue(usage.peakWatts, "W") +
                usage.peakAt?.let { " · " + trafficTime(it) }.orEmpty()) },
            { ReportSummaryMetric(stringResource(R.string.energy_window_coverage), energyCoverage(usage.coveragePercent)) }
        ), minimumWidthDp = 240f)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(OrbitSymbols.Schedule, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.energy_window_measured, trafficShortDuration(usage.measuredMs),
                energyWindowLabel(minutes)), style = MaterialTheme.typography.labelLarge)
        }
        if (usage.partial) Text(stringResource(R.string.energy_window_partial),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun EnergyWindowDialog(minutes: Int, onDismiss: () -> Unit, onApply: (Int) -> Unit) {
    var hours by rememberSaveable { mutableStateOf(minutes % 60 == 0) }
    var text by rememberSaveable { mutableStateOf((if (minutes % 60 == 0) minutes / 60 else minutes).toString()) }
    val selected = EnergyWindow.customMinutes(text, hours)
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.energy_window_custom_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(text, onValueChange = { value -> text = value.filter { it in '0'..'9' }.take(4) },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.energy_window_custom_label)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = text.isNotEmpty() && selected == null,
                    supportingText = { Text(stringResource(R.string.energy_window_custom_limit)) })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(false to R.string.settings_minutes, true to R.string.energy_window_hours).forEach { (unit, label) ->
                        OrbitFilterChip(hours == unit, onClick = hapticClick { hours = unit },
                            modifier = Modifier.heightIn(min = 48.dp), label = { Text(stringResource(label)) })
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = selected != null,
            onClick = hapticClick(DashFeedback.CONFIRM) { selected?.let(onApply) }) {
            Text(stringResource(R.string.energy_window_apply)) } },
        dismissButton = { TextButton(onClick = hapticClick(action = onDismiss)) {
            Text(stringResource(android.R.string.cancel)) } })
}

@Composable
private fun energyWindowLabel(minutes: Int): String = when {
    minutes < 60 -> stringResource(R.string.metric_detail_minutes, minutes)
    minutes % 60 == 0 -> stringResource(R.string.auto_hours, minutes / 60)
    else -> stringResource(R.string.ui_duration_hours_minutes, minutes / 60, minutes % 60)
}
