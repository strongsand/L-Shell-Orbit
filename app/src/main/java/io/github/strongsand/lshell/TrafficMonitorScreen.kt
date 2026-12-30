package io.github.strongsand.lshell

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.strongsand.lshell.beacon.BeaconPreferences
import io.github.strongsand.lshell.core.data.ConnectionEvent
import io.github.strongsand.lshell.core.data.LivePowerReading
import io.github.strongsand.lshell.core.data.TelemetrySample
import io.github.strongsand.lshell.core.model.DishySnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.util.Locale

internal data class TrafficView(val analysis: TrafficAnalysis, val series: Map<TrafficMetric, MetricHistorySeries>,
    val power: MetricHistorySeries = MetricHistorySeries(analysis.start, analysis.end, emptyList(), 0, emptyList()),
    val bursts: List<TrafficBurst> = emptyList())

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TrafficMonitorScreen(snapshot: DishySnapshot, samples: List<TelemetrySample>, events: List<ConnectionEvent>,
    initial: MetricDetailKind = MetricDetailKind.DOWNLOAD, modifier: Modifier = Modifier,
    requestedSessionId: String? = null, requestId: Int = 0, livePower: LivePowerReading? = null, onBack: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val store = remember { TrafficSessionStore(context) }
    val controller = remember { TrafficSessionController.get(context) }
    val activityState by controller.state.collectAsState()
    val sessionRevision by TrafficSessionStore.revision.collectAsState()
    val tasks = rememberCoroutineScope()
    val haptics = rememberDashHaptics()
    var minutes by rememberSaveable { mutableIntStateOf(15) }
    var series by rememberSaveable { mutableIntStateOf(when (initial) { MetricDetailKind.UPLOAD -> 1; MetricDetailKind.POWER -> 2; else -> 0 }) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val antennas by AntennaProfiles.state.collectAsState()
    val viewed = antennas.viewed
    var showSessions by rememberSaveable { mutableStateOf(false) }
    var allSessions by remember { mutableStateOf<List<TrafficSession>>(emptyList()) }
    // The recording in progress stays reachable whichever antenna is being viewed.
    val sessions = remember(allSessions, viewed) { allSessions.filter { it.active || viewed.includes(it.dishId) } }
    var revision by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    var metadataFailed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var view by remember { mutableStateOf<TrafficView?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var nameDialog by remember { mutableStateOf(false) }
    var permissionHelp by remember { mutableStateOf(false) }
    val permissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && trafficNotificationsAllowed(context)) nameDialog = true else permissionHelp = true
    }
    var name by rememberSaveable { mutableStateOf("") }
    var recordSeries by rememberSaveable { mutableIntStateOf(3) }
    var identifyDevices by rememberSaveable { mutableStateOf(false) }
    var showHelp by rememberSaveable { mutableStateOf(false) }
    var selectedEvent by remember { mutableStateOf<TrafficEvent?>(null) }
    var exportResult by remember { mutableStateOf<Int?>(null) }
    val technical = LocalExperience.current.technical
    val active = sessions.firstOrNull { it.active }
    val session = sessions.firstOrNull { it.id == selectedId }
    // A recording keeps its own antenna; the open window follows the selector.
    val scope = session?.let { AntennaScope.of(it.dishId) } ?: viewed
    val cadence = if (minutes > 15 || (session != null && now - session.startedAt > 900_000)) 30_000 else 5_000
    val refreshKey = remember(snapshot.timestamp, samples) { historyRefreshTime(snapshot.timestamp, samples) } / cadence
    DisposableEffect(lifecycle) {
        val prefs = BeaconPreferences(context)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "background_completed" || key == "last_sync_at") revision++
        }
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_START) revision++ }
        prefs.observeSync(listener); lifecycle.addObserver(observer)
        onDispose { prefs.stopObservingSync(listener); lifecycle.removeObserver(observer) }
    }
    // Visible clock only: no RPC, history query or statistical calculation from this timer.
    val currentTimes = listOf(snapshot.timestamp, livePower?.timestamp ?: 0L).takeIf {
        active == null && snapshot.isOnline && !snapshot.isFromCache
    }
    LaunchedEffect(lifecycle, active?.id, currentTimes) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            now = System.currentTimeMillis()
            if (active != null) {
                while (isActive) { now = System.currentTimeMillis(); delay(1_000) }
            } else if (currentTimes != null) {
                // One deadline per displayed reading, not a ticker, for the passive current panel.
                while (isActive) {
                    val oldestFresh = currentTimes.map { now - it }.filter { it in 0L..15_000L }.maxOrNull() ?: break
                    delay(15_001L - oldestFresh)
                    now = System.currentTimeMillis()
                }
            }
        }
    }
    var initialSelectionDone by rememberSaveable { mutableStateOf(false) }
    var handledRequest by rememberSaveable { mutableIntStateOf(-1) }
    LaunchedEffect(revision, sessionRevision, requestedSessionId, requestId) {
        try { allSessions = withContext(Dispatchers.IO) { store.read() }; metadataFailed = false }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { metadataFailed = true }
        val requested = allSessions.firstOrNull { it.id == requestedSessionId }
        if (requested != null && handledRequest != requestId) {
            AntennaProfiles.choose(context, AntennaScope.of(requested.dishId))
            selectedId = requestedSessionId; showSessions = false
            series = when (requested.mode) {
                TrafficSessionMode.DOWNLOAD -> 0; TrafficSessionMode.UPLOAD -> 1; TrafficSessionMode.ENERGY -> 2; TrafficSessionMode.BOTH -> 3
            }
            initialSelectionDone = true; handledRequest = requestId
        } else if (!initialSelectionDone) {
            allSessions.firstOrNull { it.active }?.let {
                selectedId = it.id
                series = when (it.mode) { TrafficSessionMode.DOWNLOAD -> 0; TrafficSessionMode.UPLOAD -> 1; TrafficSessionMode.ENERGY -> 2; TrafficSessionMode.BOTH -> 3 }
            }
            initialSelectionDone = true
        }
    }
    var viewScope by remember { mutableStateOf<Triple<Int, String?, AntennaScope>?>(null) }
    LaunchedEffect(minutes, selectedId, session?.endedAt, session?.startedAt, refreshKey, revision, scope) {
        loading = true
        val newScope = Triple(minutes, selectedId, scope)
        if (newScope != viewScope) { view = null; exportResult = null; viewScope = newScope }
        try {
            val end = session?.endedAt ?: maxOf(System.currentTimeMillis(), session?.startedAt ?: 0L)
            val start = session?.startedAt ?: (end - minutes * 60_000L)
            val rows = withContext(Dispatchers.IO) { HistoryStore(context).use { it.between(start - 5_000, end, scope) } }
            view = withContext(Dispatchers.Default) {
                val live = samples.filter { it.timestamp >= start - 5_000 && it.timestamp < end && scope.includes(it.dishId) }
                    .map { it.toHistoryEntry() }
                val livePowerEntry = livePower?.takeIf { scope.includes(snapshot.dishId) && snapshot.isOnline && !snapshot.isFromCache && it.timestamp in (start - 5_000) until end }?.let {
                    listOf(HistoryEntry(it.timestamp, "terminal_history", "", powerWatts = it.powerWatts,
                        historyKey = it.historyKey))
                }.orEmpty()
                val status = snapshot.takeIf { scope.includes(it.dishId) && it.isOnline && !it.isFromCache && it.timestamp in start until end }?.let {
                    listOf(HistoryEntry(it.timestamp,"reading","",it.throughput.downlinkMbps,it.throughput.uplinkMbps,
                        it.latency.popPingLatencyMs,it.latency.popPingDropRate * 100,it.obstruction.obstructionPercentage,
                        dishState = it.state.name, activeAlerts = it.alerts.getActiveAlertsList().joinToString("|")))
                }.orEmpty()
                val liveEvents = events.filter { it.timestamp in start until end && scope.includes(it.dishId) }.map { HistoryEntry(it.timestamp, "event", it.description) }
                val allRows = mergeTelemetryHistory(rows, live + livePowerEntry) + status + liveEvents
                val analyzed = TrafficSessionAnalyzer.analyze(allRows, start, end)
                val bursts = if (session?.mode?.includesDownload == true) {
                    TrafficBurstDetector.detect(
                        TrafficSessionAnalyzer.segments(analyzed.points, TrafficMetric.DOWNLOAD, start, end),
                        end, session.active
                    )
                } else emptyList()
                TrafficView(analyzed, TrafficMetric.entries.associateWith {
                    TrafficChartPresentation.series(analyzed, it)
                }, MetricHistorySeriesBuilder.build(allRows, HistoricalMetric.POWER, start, end), bursts)
            }
            failed = false
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
        finally { loading = false }
    }
    fun operation(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        tasks.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { busy = false }
        }
    }
    fun exportSession() {
        val recording = session ?: return
        val analysis = view?.analysis ?: return
        operation {
            try {
                ReportArchive.exportTraffic(context,recording,analysis)
                exportResult = R.string.traffic_export_ok; haptics.perform(DashFeedback.CONFIRM)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { exportResult = R.string.traffic_export_error }
        }
    }
    val pickFolder = rememberArchiveFolderPicker(onError = { exportResult = R.string.traffic_export_error }) { exportSession() }
    fun openSession(id: String, mode: TrafficSessionMode? = sessions.firstOrNull { it.id == id }?.mode) {
        allSessions.firstOrNull { it.id == id }?.let { AntennaProfiles.choose(context, AntennaScope.of(it.dishId)) }
        selectedId = id; showSessions = false
        series = when (mode) { TrafficSessionMode.DOWNLOAD -> 0; TrafficSessionMode.UPLOAD -> 1; TrafficSessionMode.ENERGY -> 2; else -> 3 }
    }
    androidx.activity.compose.BackHandler(showSessions || selectedId != null) {
        if (showSessions) showSessions = false else selectedId = null
    }

    val defaultChartOrder = remember { listOf(TrafficMetric.DOWNLOAD.name, TrafficMetric.UPLOAD.name, "POWER", TrafficMetric.LATENCY.name, TrafficMetric.LOSS.name) }
    val chartArrangement = rememberCardArrangement("traffic", defaultChartOrder, eligible = emptySet())
    val chartOrder = chartArrangement.order
    val listScroll = androidx.compose.foundation.lazy.rememberLazyListState()
    val editorScroll = rememberCardEditorScroll(listScroll)
    val primary = remember(series) {
        when (series) {
            1 -> listOf(TrafficMetric.UPLOAD)
            2 -> emptyList()
            3 -> listOf(TrafficMetric.DOWNLOAD,TrafficMetric.UPLOAD)
            else -> listOf(TrafficMetric.DOWNLOAD)
        }
    }
    val visibleCharts = remember(primary, series) {
        primary.map { it.name } + if (series == 2 || series == 3) listOf("POWER") else emptyList()
    }
    val orderedCharts = remember(chartOrder, visibleCharts) {
        chartOrder.filter { it in visibleCharts }
    }
    val shownView = view
    LazyColumn(modifier.fillMaxSize().cardEditorViewport(editorScroll), state = listScroll, contentPadding = PaddingValues(start = 16.dp,end = 16.dp,top = 8.dp,bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(key = "header") {
            Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                IconButton(onClick = hapticClick {
                    if (showSessions) showSessions = false else if (selectedId != null) selectedId = null else onBack()
                }) { Icon(OrbitSymbols.ArrowBack,stringResource(R.string.traffic_back)) }
                Text(stringResource(R.string.traffic_title),Modifier.weight(1f).orbitSharedBounds("destination:TRAFFIC").semantics { heading() },
                    style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = hapticClick { showHelp = true }) {
                    Icon(OrbitSymbols.Info, stringResource(R.string.traffic_how))
                }
            }
        }
        if (session == null) antennaSelector(antennas)
        if (failed || metadataFailed) item(key = "error") {
            Text(stringResource(R.string.traffic_error),color = MaterialTheme.colorScheme.error)
            TextButton(onClick = hapticClick { revision++ }) { Text(stringResource(R.string.traffic_retry)) }
        }
        // Kept while the recordings list is open, so the buttons below do not move under the finger.
        // A saved recording opens on its own; a recording in progress can always be stopped from here.
        if (session == null || active != null || showSessions) item(key = "live") {
            val current = snapshot.takeIf { it.isOnline && !it.isFromCache && now - it.timestamp in 0..15_000 }
            fun valid(value: Float?) = value?.takeIf { it.isFinite() && it >= 0 }
            TrafficLiveCard(TrafficLiveReading(valid(current?.throughput?.downlinkMbps), valid(current?.throughput?.uplinkMbps),
                if (snapshot.isOnline && !snapshot.isFromCache) recentAntennaPower(livePower, now) else null),
                active,activityState,now,busy,
                canRecord = !failed && !metadataFailed, savedCount = sessions.count { !it.active }, recordingsShown = showSessions,
                canOpenActive = active != null && (selectedId != active.id || showSessions),
                onRecord = hapticClick {
                    name = ""; recordSeries = series
                    if (trafficNotificationsAllowed(context)) nameDialog = true
                    else if (android.os.Build.VERSION.SDK_INT >= 33 && androidx.core.content.ContextCompat.checkSelfPermission(
                            context,android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                        permissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    else permissionHelp = true
                },
                onRecordings = hapticClick { showSessions = !showSessions },
                onOpenActive = hapticClick { active?.let { openSession(it.id) } },
                onFinish = {
                    active?.let { recording -> operation {
                        controller.finish(recording.id)
                        openSession(recording.id); revision++; haptics.perform(DashFeedback.CONFIRM)
                    } }
                },
                onRetry = hapticClick { operation { controller.restoreFromVisibleApp() } })
        }
        if (showSessions) {
            item(key = "recordings-title") { SectionHeading(stringResource(R.string.traffic_sessions)) }
            if (sessions.isEmpty()) item {
                Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (loading) Text(stringResource(R.string.traffic_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else {
                        Text(stringResource(R.string.traffic_no_sessions), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.ux_sessions_empty_detail), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            items(sessions,key = { it.id }) { saved ->
                val interaction = rememberPressSource()
                Surface(onClick = hapticClick { openSession(saved.id) },interactionSource = interaction,shape = DashDesign.section,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,modifier = Modifier.fillMaxWidth().pressMotion(interaction,.98f).heightIn(min = 64.dp)) {
                    Row(Modifier.padding(16.dp),verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(saved.name,style = MaterialTheme.typography.titleMedium)
                            Text(if (saved.active) stringResource(R.string.traffic_session_active)
                                else trafficDate(saved.startedAt,saved.timezone) + " · " + trafficShortDuration(saved.endedAt!! - saved.startedAt),
                                style = MaterialTheme.typography.bodyMedium,color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(OrbitSymbols.ChevronRight,null,tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        } else {
            if (session != null) item(key = "session") {
                Surface(Modifier.fillMaxWidth(),shape = DashDesign.section,color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.padding(16.dp),verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        // The live card above already names and times the recording in progress.
                        if (session.active) Text(stringResource(R.string.traffic_showing_recording),
                            style = MaterialTheme.typography.titleMedium)
                        else {
                            Text(stringResource(R.string.traffic_session_done),style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary)
                            Text(session.name,Modifier.semantics { heading() },style = MaterialTheme.typography.titleLarge)
                            Text(trafficDate(session.startedAt,session.timezone) + " · " +
                                trafficShortDuration((session.endedAt ?: now) - session.startedAt),style = MaterialTheme.typography.bodyMedium)
                            if (antennas.selectable) Text(antennaName(scope, antennas), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (session.interrupted) Text(stringResource(R.string.session_interrupted),
                                style = MaterialTheme.typography.bodySmall)
                        }
                        OrbitActionButton(style = OrbitActionStyle.COMMAND,modifier = Modifier.padding(top = 8.dp),
                            onClick = hapticClick { selectedId = null }) {
                            Text(stringResource(if (session.active) R.string.traffic_other_periods else R.string.traffic_live_window))
                        }
                        if (active == null) TextButton(onClick = hapticClick { showSessions = true },
                            modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(stringResource(R.string.traffic_saved_recordings,sessions.count { !it.active }))
                        }
                    }
                }
            }
            item(key = "controls") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TrafficSeriesSelector(series, R.string.traffic_series) { series = it }
                    if (session == null) {
                        Text(stringResource(R.string.traffic_window),Modifier.semantics { heading() },style = MaterialTheme.typography.labelLarge)
                        LazyRow(Modifier.selectableGroup(),horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(listOf(5,15,30,60,120,360,1440),key = { it }) { m ->
                                OrbitFilterChip(minutes == m,hapticClick { minutes = m },modifier = Modifier.heightIn(min = 48.dp),label = {
                                    Text(stringResource(if (m < 60) R.string.traffic_minutes else R.string.traffic_hours,if (m < 60) m else m / 60))
                                })
                            }
                        }
                    }
                    // Background refreshes keep the previous charts, so only the first load needs a sign.
                    if (loading && view == null) {
                        val loadingLabel = stringResource(R.string.traffic_loading)
                        LinearProgressIndicator(Modifier.fillMaxWidth().semantics { contentDescription = loadingLabel })
                    }
                }
            }
            shownView?.let { data ->
                val a = data.analysis
                orderedCharts.forEachIndexed { index, chartId ->
                    item(key = "chart:$chartId") {
                        val label = if (chartId == "POWER") stringResource(R.string.editorial_dish_power)
                            else trafficMetricName(TrafficMetric.valueOf(chartId))
                        val motion = LocalOrbitMotion.current
                        ReorderableChart(chartId, label, chartArrangement, visibleCharts, listScroll, editorScroll,
                            modifier = Modifier.animateItem(
                                fadeInSpec = if (motion) OrbitMotion.arrive(210) else null,
                                placementSpec = if (motion) OrbitMotion.spec(OrbitMotionRole.SPATIAL, true) else null,
                                fadeOutSpec = if (motion) OrbitMotion.depart(140) else null
                            )) {
                            if (chartId == "POWER") {
                                TrafficPowerChart(data, session?.timezone, onEvent = { selectedEvent = it })
                            } else {
                                TrafficChart(data, TrafficMetric.valueOf(chartId), session?.timezone, onEvent = { selectedEvent = it })
                            }
                        }
                    }
                }
                val coverage = if (series == 2) data.power.coveragePercent else a.coveragePercent
                item(key = "summary") {
                    SectionHeading(stringResource(R.string.traffic_summary),
                        stringResource(R.string.traffic_coverage,trafficNumber(coverage)))
                }
                primary.forEach { metric ->
                    item(key = "stats:$metric") {
                        TrafficStats(a.summary(metric),trafficMetricName(metric).takeIf { primary.size > 1 })
                    }
                }
                if (series == 2 || series == 3) item(key = "stats:POWER") {
                    TrafficPowerStats(data.power,stringResource(R.string.editorial_dish_power).takeIf { series == 3 })
                }
                if (session?.mode?.includesDownload == true) item(key = "download-bursts:${session.id}") {
                    TrafficDownloadBursts(session, data, live = snapshot.isOnline && !snapshot.isFromCache)
                }
                item(key = "events") { TrafficEventSection(a,session?.timezone) { selectedEvent = it } }
                item(key = "connection") {
                    ReportDisclosure(stringResource(R.string.traffic_connection), "traffic:connection", summary = {
                        Text(stringResource(R.string.traffic_connection_summary,trafficValue(a.latency.median,"ms"),
                            trafficValue(a.loss.mean,"%")),style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }) {
                        listOf(TrafficMetric.LATENCY,TrafficMetric.LOSS).forEach { metric ->
                            Text(trafficMetricName(metric),Modifier.semantics { heading() },style = MaterialTheme.typography.titleSmall)
                            TrafficChart(data,metric,session?.timezone,onEvent = { selectedEvent = it })
                        }
                    }
                }
                item(key = "advanced") {
                    val powerOrigin = TrafficSessionAnalyzer.origin(data.power.points.filter {
                        it.time >= data.power.start && it.measurement != null
                    }.map { it.measurement!!.origin })
                    val coveredMs = if (series == 2) data.power.coveredMs else a.coveredMs
                    val origin = when (series) {
                        2 -> powerOrigin
                        3 -> TrafficSessionAnalyzer.origin(listOf(a.origin, powerOrigin))
                        else -> a.origin
                    }
                    ReportDisclosure(stringResource(R.string.traffic_advanced), "traffic:advanced", summary = {
                        Text(stringResource(R.string.traffic_advanced_summary), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }) {
                        primary.forEach { metric ->
                            if (primary.size > 1) Text(trafficMetricName(metric), style = MaterialTheme.typography.titleSmall)
                            TrafficMoreStats(a.summary(metric))
                        }
                        if (series == 2 || series == 3) {
                            if (series == 3) Text(stringResource(R.string.editorial_dish_power), style = MaterialTheme.typography.titleSmall)
                            TrafficMorePowerStats(data.power)
                        }
                        Text(stringResource(R.string.traffic_gap_short,trafficShortDuration(a.durationMs - coveredMs)),
                            style = MaterialTheme.typography.bodyMedium)
                        TrafficSourceBadge(origin)
                        if (technical) TrafficTechnical(a,primary)
                    }
                }
                if (session != null) item(key = "export") {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        OrbitActionButton(style = OrbitActionStyle.SECONDARY, onClick = hapticClick {
                            if (ReportArchivePreferences(context).tree == null) pickFolder() else exportSession()
                        },enabled = !busy && !loading) { Text(stringResource(R.string.traffic_export)) }
                        exportResult?.let { Text(stringResource(it)) }
                        if (exportResult == R.string.traffic_export_error) TextButton(enabled = !busy, onClick = hapticClick(action = pickFolder)) {
                            Text(stringResource(R.string.settings_folder_reselect))
                        }
                        Text(stringResource(R.string.traffic_export_options), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (shownView == null && !loading) item { Text(stringResource(R.string.traffic_empty)) }
        }

    }
    if (showHelp) TrafficHelp { showHelp = false }
    if (nameDialog) AlertDialog(onDismissRequest = { if (!busy) nameDialog = false },
        title = { Text(stringResource(R.string.traffic_new_recording)) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TrafficSeriesSelector(recordSeries, R.string.traffic_record_what) { recordSeries = it }
                OutlinedTextField(name, { name = it.take(120) }, label = { Text(stringResource(R.string.traffic_name)) }, singleLine = true)
                if (recordSeries == 0 || recordSeries == 3) {
                    TrafficDeviceOptIn(identifyDevices) { identifyDevices = it }
                }
            }
        }, confirmButton = { TextButton(onClick = {
            operation {
                val started = controller.start(name, when (recordSeries) { 0 -> TrafficSessionMode.DOWNLOAD; 1 -> TrafficSessionMode.UPLOAD; 2 -> TrafficSessionMode.ENERGY; else -> TrafficSessionMode.BOTH },
                    snapshot.deviceInfo.hardwareVersion.takeIf { snapshot.isOnline && it.isNotBlank() },
                    BeaconPreferences(context).configuredBeacon() != null, identifyDevices,
                    snapshot.takeIf { it.isOnline && !it.isFromCache }?.dishId)
                AntennaProfiles.choose(context, AntennaScope.of(started.dishId))
                openSession(started.id, started.mode); revision++; nameDialog = false
                identifyDevices = false
                haptics.perform(DashFeedback.CONFIRM)
            }
        },enabled = !busy) { Text(stringResource(R.string.traffic_start)) } },
        dismissButton = { TextButton(onClick = { nameDialog = false },enabled = !busy) { Text(stringResource(R.string.traffic_cancel)) } })
    selectedEvent?.let { event -> TrafficEventDialog(event,session?.timezone) { selectedEvent = null } }
    if (permissionHelp) AlertDialog(onDismissRequest = { permissionHelp = false },
        title = { Text(stringResource(R.string.session_notification_title)) },
        text = { Text(stringResource(R.string.session_notification_help)) },
        confirmButton = { TextButton(onClick = {
            permissionHelp = false
            context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,context.packageName))
        }) { Text(stringResource(R.string.session_notification_settings)) } },
        dismissButton = { TextButton(onClick = { permissionHelp = false }) { Text(stringResource(R.string.traffic_cancel)) } })
}


@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrafficSeriesSelector(series: Int,@androidx.annotation.StringRes title: Int,onSelect: (Int) -> Unit) {
    val labels = listOf(R.string.traffic_download,R.string.traffic_upload,R.string.function_energy,R.string.traffic_both)
    val description = stringResource(title)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text(description,Modifier.semantics { heading() },style = MaterialTheme.typography.labelLarge)
    BoxWithConstraints(Modifier.fillMaxWidth().semantics { contentDescription = description }) {
        if (maxWidth / LocalDensity.current.fontScale >= 320.dp) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                labels.forEachIndexed { index,label ->
                    OrbitSegmentedButton(selected = series == index,onClick = hapticClick { onSelect(index) },
                        shape = SegmentedButtonDefaults.itemShape(index,labels.size)) {
                        Text(stringResource(label), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                }
            }
        } else FlowRow(Modifier.selectableGroup(),horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            labels.forEachIndexed { index,label ->
                OrbitFilterChip(series == index,hapticClick { onSelect(index) },modifier = Modifier.heightIn(min = 48.dp),
                    label = { Text(stringResource(label)) })
            }
        }
    }
    }
}

@Composable
private fun TrafficHelp(dismiss: () -> Unit) {
    val sections = listOf(
        R.string.traffic_help_estimates to R.string.traffic_estimate_note,
        R.string.traffic_help_coverage to R.string.traffic_help_coverage_body,
        R.string.traffic_help_sustained to R.string.traffic_help_sustained_body,
        R.string.traffic_help_events to R.string.traffic_state_note,
        R.string.traffic_help_sessions to R.string.traffic_session_retention)
    AlertDialog(onDismissRequest = dismiss,title = { Text(stringResource(R.string.traffic_how)) },text = {
        LazyColumn(Modifier.heightIn(max = 480.dp),verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text(stringResource(R.string.traffic_passive),style = MaterialTheme.typography.bodyMedium) }
            items(sections) { (title,body) ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(title),Modifier.semantics { heading() },style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(body),style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    },confirmButton = { TextButton(onClick = hapticClick(action = dismiss)) { Text(stringResource(R.string.traffic_back)) } })
}
internal fun trafficNumber(value: Double) = String.format(Locale.getDefault(),"%.1f",value)
@Composable
internal fun trafficValue(value: Double?, unit: String) = value?.takeIf { it.isFinite() }?.let { "${trafficNumber(it)} $unit" } ?: stringResource(R.string.editorial_no_reading)
internal fun trafficBytes(bytes: Double): String = when {
    bytes >= 1_000_000_000 -> trafficNumber(bytes / 1_000_000_000) + " GB"
    bytes >= 1_000_000 -> trafficNumber(bytes / 1_000_000) + " MB"
    bytes >= 1_000 -> trafficNumber(bytes / 1_000) + " kB"
    else -> trafficNumber(bytes) + " B" }
