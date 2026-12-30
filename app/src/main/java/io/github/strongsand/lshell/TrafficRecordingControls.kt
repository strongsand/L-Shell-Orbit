package io.github.strongsand.lshell

import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal data class TrafficLiveReading(val download: Float?, val upload: Float?, val power: Float?) {
    val available get() = download != null || upload != null || power != null
}

/** What is happening now and the recording around it. Acquisition stays in the session pipeline. */
@Composable
internal fun TrafficLiveCard(reading: TrafficLiveReading, active: TrafficSession?, activity: TrafficSessionActivity,
    now: Long, busy: Boolean, canRecord: Boolean, savedCount: Int, recordingsShown: Boolean,
    canOpenActive: Boolean, onRecord: () -> Unit, onRecordings: () -> Unit,
    onOpenActive: () -> Unit, onFinish: () -> Unit, onRetry: () -> Unit) {
    val palette = MaterialTheme.colorScheme
    val recovering = active != null && activity is TrafficSessionActivity.ErrorRecoverable &&
        activity.session?.id == active.id
    val container = amoledCardColor(if (active != null) palette.primaryContainer else palette.surfaceContainerLow)
    val content = if (active != null) amoledCardContent(palette.onPrimaryContainer) else palette.onSurface
    Surface(Modifier.fillMaxWidth().orbitContainer(container, DashDesign.section).orbitContentSize(),
        shape = DashDesign.section, color = Color.Transparent, contentColor = content) {
        Column(Modifier.padding(DashDesign.inset), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (active != null) LivePulse(active = !recovering && activity is TrafficSessionActivity.Active, color = palette.error) {
                        Icon(OrbitSymbols.FiberManualRecord, null, Modifier.size(18.dp), tint = palette.error)
                    }
                    // Announces the change of state only. The running time beside it stays silent.
                    OrbitStateText(stringResource(when {
                        recovering -> R.string.traffic_recording_interrupted
                        active != null && activity is TrafficSessionActivity.Starting -> R.string.traffic_recording_preparing
                        active != null && activity is TrafficSessionActivity.Stopping -> R.string.traffic_recording_finishing
                        active != null -> R.string.traffic_session_active
                        reading.available -> R.string.traffic_live
                        else -> R.string.traffic_live_unavailable
                    }), MaterialTheme.typography.titleMedium,
                        Modifier.weight(1f).semantics { heading(); liveRegion = LiveRegionMode.Polite })
                    if (active != null) Text(trafficShortDuration(now - active.startedAt),
                        style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
                }
                if (active != null) {
                    Text(active.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(stringResource(if (recovering) R.string.session_recover else R.string.session_background),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val narrow = maxWidth / LocalDensity.current.fontScale < 280.dp
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (narrow) {
                        TrafficCurrent(stringResource(R.string.traffic_download), reading.download)
                        TrafficCurrent(stringResource(R.string.traffic_upload), reading.upload)
                    } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TrafficCurrent(stringResource(R.string.traffic_download), reading.download, Modifier.weight(1f))
                        TrafficCurrent(stringResource(R.string.traffic_upload), reading.upload, Modifier.weight(1f))
                    }
                    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.editorial_dish_power), Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium)
                        Text(trafficValue(reading.power?.toDouble(), "W"), style = MaterialTheme.typography.titleSmall)
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (recovering) OrbitActionButton(onClick = onRetry, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.session_retry))
                }
                OrbitActionButton(onClick = if (active == null) onRecord else onFinish,
                    enabled = !busy && (active != null || canRecord), modifier = Modifier.fillMaxWidth(),
                    style = if (recovering) OrbitActionStyle.SECONDARY else OrbitActionStyle.PRIMARY) {
                    Icon(if (active == null) OrbitSymbols.FiberManualRecord else OrbitSymbols.Stop, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(if (active == null) R.string.traffic_start else R.string.traffic_finish))
                }
                if (canOpenActive) TextButton(onClick = onOpenActive, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = content)) {
                    Text(stringResource(R.string.traffic_recording_open))
                }
                TextButton(onClick = onRecordings, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = content)) {
                    Icon(if (recordingsShown) OrbitSymbols.ArrowBack else OrbitSymbols.List, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (recordingsShown) stringResource(R.string.traffic_close_recordings)
                        else stringResource(R.string.traffic_saved_recordings, savedCount))
                }
            }
        }
    }
}

@Composable
private fun TrafficCurrent(title: String, value: Float?, modifier: Modifier = Modifier) {
    val reading = value?.takeIf { it.isFinite() && it >= 0 }
    val readingStyle = MaterialTheme.typography.headlineLarge.copy(fontFeatureSettings = "tnum")
    val readingHeight = with(LocalDensity.current) { readingStyle.lineHeight.toDp() }
    Column(modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        // One font-scaled slot for both measured values and the unavailable dash.
        // Different glyph/font metrics must not change the height of the surrounding card.
        Box(Modifier.fillMaxWidth().height(readingHeight), contentAlignment = Alignment.CenterStart) {
            Text(reading?.let { trafficNumber(it.toDouble()) } ?: "\u2014",
                style = readingStyle, minLines = 1, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text("Mbps", style = MaterialTheme.typography.labelMedium)
    }
}
