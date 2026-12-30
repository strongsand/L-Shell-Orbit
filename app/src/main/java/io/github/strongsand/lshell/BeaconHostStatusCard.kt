package io.github.strongsand.lshell

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.strongsand.lshell.beaconhost.BeaconUiState
import io.github.strongsand.lshell.beaconhost.HostPolicy
import io.github.strongsand.lshell.beaconhost.HostSample
import java.text.NumberFormat
import java.util.Locale
import kotlinx.coroutines.delay

internal enum class BeaconHostVisualState {
    COLLECTING,
    UNAVAILABLE,
    PAUSED_STORAGE,
    STARTING,
    STOPPED,
}

internal fun resolveHostVisualState(state: BeaconUiState): BeaconHostVisualState = when {
    state.storageError || (state.serviceActive && state.stats.storageWarning) -> BeaconHostVisualState.PAUSED_STORAGE
    // Android refused the start: nothing is pending, so do not leave an endless "starting" state.
    !state.serviceActive && state.stats.startIssue != 0 -> BeaconHostVisualState.STOPPED
    state.serviceActive && state.reachable == true -> BeaconHostVisualState.COLLECTING
    state.serviceActive && state.reachable == false -> BeaconHostVisualState.UNAVAILABLE
    state.serviceActive || state.stats.enabled -> BeaconHostVisualState.STARTING
    else -> BeaconHostVisualState.STOPPED
}

internal fun hostVisualStateTone(visual: BeaconHostVisualState): HealthTone = when (visual) {
    BeaconHostVisualState.COLLECTING -> HealthTone.GOOD
    BeaconHostVisualState.UNAVAILABLE -> HealthTone.CAUTION
    BeaconHostVisualState.PAUSED_STORAGE -> HealthTone.DANGER
    BeaconHostVisualState.STARTING, BeaconHostVisualState.STOPPED -> HealthTone.UNKNOWN
}

@Composable
internal fun hostVisualStateLabel(visual: BeaconHostVisualState): String = stringResource(
    when (visual) {
        BeaconHostVisualState.COLLECTING -> R.string.beacon_host_state_collecting
        BeaconHostVisualState.UNAVAILABLE -> R.string.beacon_host_state_unavailable
        BeaconHostVisualState.PAUSED_STORAGE -> R.string.beacon_host_state_paused_storage
        BeaconHostVisualState.STARTING -> R.string.beacon_host_state_starting
        BeaconHostVisualState.STOPPED -> R.string.beacon_host_state_stopped
    }
)

/** One consistent pair of clocks, so an age never mixes instants. */
internal data class HostClock(val elapsed: Long, val wall: Long) {
    companion object {
        fun now() = HostClock(SystemClock.elapsedRealtime(), System.currentTimeMillis())
    }
}

/**
 * Presentation clock. It restarts in the same composition that receives a new sample; otherwise the
 * sample would be newer than "now" for one frame and look missing. Paused while the screen is stopped.
 */
@Composable
internal fun rememberHostClock(state: BeaconUiState): State<HostClock> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val clock = remember(state.serviceActive, state.sample, state.stats.lastCollection) {
        mutableStateOf(HostClock.now())
    }
    val ticking = state.serviceActive || state.stats.lastCollection != null
    LaunchedEffect(clock, ticking, lifecycle) {
        if (!ticking) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                clock.value = HostClock.now()
                delay(1_000L)
            }
        }
    }
    return clock
}

internal fun freshHostSample(state: BeaconUiState, now: HostClock): HostSample? = state.sample?.takeIf {
    state.serviceActive && state.reachable == true && HostPolicy.fresh(it, now.elapsed, now.wall)
}

/** Counters are unread, not zero, until the host database has been opened. */
internal fun hostStatsLoaded(state: BeaconUiState): Boolean = state.stats.beaconId.isNotEmpty()

/** Keeps label and value together for TalkBack and speaks a missing reading instead of a dash. */
@Composable
internal fun Modifier.hostReadingSemantics(label: String, missing: Boolean): Modifier {
    val unknown = stringResource(R.string.beacon_unknown)
    return if (missing) clearAndSetSemantics { contentDescription = "$label: $unknown" }
    else semantics(mergeDescendants = true) {}
}

/** The mode switch and the live state in one card. Preserves missing != 0: unread values are left out. */
@Composable
internal fun BeaconHostStatusCard(
    state: BeaconUiState,
    clock: State<HostClock>,
    warnings: List<BeaconWarningKind>,
    busy: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    val hostActive = state.stats.enabled || state.serviceActive
    val visual = resolveHostVisualState(state)
    val colors = healthColors(beaconStatusTone(hostVisualStateTone(visual), warnings))
    val switchLabel = stringResource(R.string.beacon_host_switch_label)
    val locale = beaconLocale()
    val integers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    Surface(Modifier.fillMaxWidth().orbitContainer(amoledCardColor(colors.container), DashDesign.hero).orbitContentSize(),
        shape = DashDesign.hero, color = Color.Transparent, contentColor = amoledCardContent(colors.foreground)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                LivePulse(active = visual == BeaconHostVisualState.COLLECTING, color = colors.foreground) {
                    OrbitStateChange(visual to warnings.isNotEmpty(), alignment = Alignment.Center) { (shown, attention) ->
                        HostStateGlyph(shown, colors.foreground, attention = attention)
                    }
                }
                Column(
                    Modifier.weight(1f).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(stringResource(R.string.beacon_host_title), style = MaterialTheme.typography.titleMedium)
                    OrbitStateText(
                        if (hostActive) hostVisualStateLabel(visual) else stringResource(R.string.beacon_host_switch_disabled),
                        MaterialTheme.typography.headlineSmall,
                    )
                }
                Switch(
                    checked = state.stats.enabled,
                    onCheckedChange = hapticToggle(onToggle),
                    enabled = !busy,
                    modifier = Modifier.semantics { contentDescription = switchLabel },
                )
            }
            if (hostActive) {
                HostLastReading(state, clock)
                if (hostStatsLoaded(state)) Text(
                    stringResource(R.string.beacon_host_waiting_to_send, integers.format(state.stats.pending)),
                    style = MaterialTheme.typography.bodyMedium,
                )
            } else Text(stringResource(R.string.beacon_host_subtitle), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** Isolated clock reader: the one-second tick recomposes only this text. */
@Composable
private fun HostLastReading(state: BeaconUiState, clock: State<HostClock>) {
    val age = formatHostSampleAge(state.sample, state.stats.lastCollection, clock.value) ?: return
    Text(stringResource(R.string.beacon_host_last_reading, age), style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun HostStateGlyph(
    visual: BeaconHostVisualState,
    tint: Color,
    attention: Boolean = false,
) {
    Box(modifier = Modifier.size(36.dp), contentAlignment = Alignment.Center) {
        if (!attention && visual == BeaconHostVisualState.STARTING && LocalOrbitMotion.current) {
            CircularProgressIndicator(
                modifier = Modifier.size(26.dp),
                strokeWidth = 2.5.dp,
                color = tint,
            )
        } else {
            val icon = if (attention) OrbitSymbols.Warning else when (visual) {
                BeaconHostVisualState.COLLECTING -> OrbitSymbols.SettingsInputAntenna
                BeaconHostVisualState.UNAVAILABLE -> OrbitSymbols.CloudOff
                BeaconHostVisualState.PAUSED_STORAGE -> OrbitSymbols.Warning
                BeaconHostVisualState.STOPPED, BeaconHostVisualState.STARTING -> OrbitSymbols.Memory
            }
            Surface(
                modifier = Modifier.size(36.dp),
                shape = DashDesign.cookie,
                color = tint.copy(alpha = 0.16f),
                contentColor = tint,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

/** Download and upload lead; the other readings share one compact line. Absent values are left out, never zeroed. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HostLiveReadingsCard(state: BeaconUiState, clock: State<HostClock>) {
    // Only a change in freshness recomposes the card, not every clock tick.
    val sample by remember(state, clock) { derivedStateOf { freshHostSample(state, clock.value) } }
    val locale = beaconLocale()
    @Composable
    fun reading(label: Int, value: Float?, unit: String): Pair<String, String>? =
        value?.takeIf { it.isFinite() }?.let { stringResource(label) to formatHostMetric(it, unit, locale, "") }
    val main = listOfNotNull(
        reading(R.string.beacon_host_metric_download, sample?.download, "Mbps"),
        reading(R.string.beacon_host_metric_upload, sample?.upload, "Mbps"),
    )
    val compact = listOfNotNull(
        reading(R.string.beacon_host_metric_latency, sample?.latency, "ms"),
        reading(R.string.beacon_host_metric_loss, sample?.loss, "%"),
        reading(R.string.beacon_host_metric_power, sample?.power, "W"),
    )
    BeaconSection(stringResource(R.string.beacon_host_live_readings_title)) {
        if (main.isEmpty() && compact.isEmpty()) Text(stringResource(R.string.beacon_host_waiting_dish),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (main.isNotEmpty()) HostAdaptiveGrid(cells = main.map { (label, value) ->
            {
                Column(Modifier.semantics(mergeDescendants = true) {}) {
                    Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(value, style = MaterialTheme.typography.headlineSmall)
                }
            }
        })
        if (compact.isNotEmpty()) FlowRow(
            horizontalArrangement = Arrangement.spacedBy(18.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            compact.forEach { (label, value) ->
                Row(Modifier.semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(value, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/**
 * Two aligned columns, or one when the width or font scale leaves no room for the text.
 * An odd last cell uses the whole row.
 */
@Composable
internal fun HostAdaptiveGrid(
    cells: List<@Composable () -> Unit>,
    modifier: Modifier = Modifier,
    rowSpacing: Dp = 10.dp,
) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val columns = if (maxWidth / LocalDensity.current.fontScale >= 264.dp) 2 else 1
        Column(verticalArrangement = Arrangement.spacedBy(rowSpacing)) {
            cells.chunked(columns).forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    row.forEach { cell -> Box(Modifier.weight(1f)) { cell() } }
                }
            }
        }
    }
}

/** Explains why the host stopped or paused, in the same words on the card and the dark screen. */
@Composable
internal fun HostIssueNotice(state: BeaconUiState, iconTint: Color) {
    val issues = buildList {
        if (state.storageError) add(R.string.beacon_host_storage_error)
        else if (state.stats.storageWarning) add(R.string.beacon_host_storage_warning)
        if (state.stats.startIssue != 0) add(R.string.beacon_host_start_error)
    }
    issues.forEach { message ->
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(
                imageVector = OrbitSymbols.Warning,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = iconTint,
            )
            Text(
                text = stringResource(message),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** Null when there is no sample or a clock change makes the age unprovable. */
internal fun hostSampleAgeMs(sample: HostSample?, lastCollectionWall: Long?, now: HostClock): Long? {
    val capturedElapsed = sample?.capturedElapsed
    return when {
        capturedElapsed != null -> now.elapsed - capturedElapsed
        lastCollectionWall != null && lastCollectionWall > 0L -> now.wall - lastCollectionWall
        else -> null
    }?.takeIf { it >= 0L }
}

@Composable
internal fun formatHostSampleAge(sample: HostSample?, lastCollectionWall: Long?, now: HostClock): String? {
    val ageMs = hostSampleAgeMs(sample, lastCollectionWall, now) ?: return null
    val seconds = ageMs / 1_000L
    return when {
        seconds < 1L -> stringResource(R.string.beacon_now)
        seconds < 60L -> stringResource(R.string.beacon_host_sample_age_seconds, seconds.toInt())
        seconds < 3_600L -> stringResource(R.string.beacon_host_sample_age_minutes, (seconds / 60L).toInt())
        else -> stringResource(R.string.beacon_host_sample_age_hours, (seconds / 3_600L).toInt())
    }
}

internal fun formatHostMetric(
    value: Float?,
    unit: String,
    locale: Locale,
    missing: String,
): String {
    val finite = value?.takeIf { it.isFinite() } ?: return missing
    val formatted = NumberFormat.getNumberInstance(locale).apply {
        maximumFractionDigits = 2
    }.format(finite)
    return "$formatted $unit"
}
