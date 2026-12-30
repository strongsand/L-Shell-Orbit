package io.github.strongsand.lshell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun TrafficDeviceOptIn(checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = hapticToggle(onChange))
        .padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = null)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.traffic_burst_identify), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(R.string.traffic_burst_identify_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun TrafficDownloadBursts(session: TrafficSession, view: TrafficView, live: Boolean) {
    val observations by TrafficDeviceObservations.evidence.collectAsState()
    val matching = observations?.takeIf { session.identifyDevices && it.sessionId == session.id }
    var limit by rememberSaveable(session.id) { mutableIntStateOf(5) }
    val episodes = view.bursts.takeLast(limit).asReversed()
    val devices by produceState(emptyMap<Long, List<String>>(), session.id, view, matching, limit) {
        val windows = matching?.windows.orEmpty()
        value = if (windows.isEmpty() || episodes.isEmpty()) emptyMap()
            else withContext(Dispatchers.Default) {
                val analysis = view.analysis
                val down = TrafficSessionAnalyzer.segments(analysis.points, TrafficMetric.DOWNLOAD, analysis.start, analysis.end)
                val up = TrafficSessionAnalyzer.segments(analysis.points, TrafficMetric.UPLOAD, analysis.start, analysis.end)
                episodes.associate { it.start to TrafficBurstAttribution.candidates(it, down, up, windows) }
            }
    }
    Surface(Modifier.fillMaxWidth(), shape = DashDesign.section,
        color = amoledCardColor(MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(DashDesign.inset), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.traffic_burst_heading), Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleLarge)
            if (episodes.isEmpty()) Text(stringResource(R.string.traffic_burst_empty),
                style = MaterialTheme.typography.bodyMedium)
            for (episode in episodes) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(trafficDate(episode.start, session.timezone), style = MaterialTheme.typography.titleSmall)
                    if (episode.ongoing && session.active && live) Text(stringResource(R.string.traffic_burst_ongoing),
                        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                    Text(stringResource(R.string.traffic_burst_summary, trafficValue(episode.peakMbps, "Mbps"),
                        trafficShortDuration(episode.end - episode.start), trafficBytes(episode.estimatedBytes)),
                        style = MaterialTheme.typography.bodyMedium)
                    if (session.identifyDevices) {
                        val candidates = if (matching != null) devices[episode.start].orEmpty() else emptyList()
                        Text(if (candidates.isEmpty()) stringResource(R.string.traffic_burst_unknown_device)
                            else stringResource(if (candidates.size == 1) R.string.traffic_burst_one_device
                                else R.string.traffic_burst_two_devices, candidates.joinToString(" · ")),
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (view.bursts.size > limit) {
                TextButton(onClick = hapticClick { limit += 5 }) { Text(stringResource(R.string.traffic_burst_more)) }
            }
        }
    }
}
