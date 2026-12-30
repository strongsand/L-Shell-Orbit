package io.github.strongsand.lshell

import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState

import android.Manifest
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.stateDescription
import io.github.strongsand.lshell.beacon.BeaconUiEvent
import io.github.strongsand.lshell.beacon.BeaconUiEventKind
import java.text.NumberFormat
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.snap
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.strongsand.lshell.beacon.BeaconDevice
import io.github.strongsand.lshell.beacon.BeaconErrorCode
import io.github.strongsand.lshell.beacon.BeaconRepository
import io.github.strongsand.lshell.beacon.BeaconState
import io.github.strongsand.lshell.beacon.runtimeStatusOrNull
import io.github.strongsand.lshell.beaconhost.BeaconHostEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private enum class BeaconPage { MAIN, SETUP, SETTINGS, DETAILS, POWER }

@Composable
fun BeaconScreen(
    state: BeaconState,
    repository: BeaconRepository,
    modifier: Modifier = Modifier,
    openHostOnRequest: Boolean = false,
    hostRequestId: Int = 0,
    onBack: () -> Unit,
    onOpenHistory: () -> Unit
) {
    val haptics = rememberDashHaptics()
    val view = LocalView.current
    var confirmations by remember { mutableIntStateOf(0) }
    fun pairAndroid(device: BeaconDevice, payload: String) {
        repository.pairAndroid(device, payload) { confirmations++ }
    }
    LaunchedEffect(confirmations) {
        if (confirmations > 0) {
            // The camera or method picker can still be giving focus back to Orbit.
            withTimeoutOrNull(600L) {
                while (!view.hasWindowFocus()) delay(16L)
            }
            haptics.perform(DashFeedback.CONFIRM)
        }
    }
    val targetSaver = remember { androidx.compose.runtime.saveable.Saver<BeaconDevice?, List<Any>>(
        save = { device -> device?.let { listOf(it.id, it.name, it.host, it.port) } },
        restore = { BeaconDevice(it[0] as String, it[1] as String, it[2] as String, it[3] as Int, implementation = "android") }) }
    var qrTarget by rememberSaveable(stateSaver = targetSaver) { mutableStateOf<BeaconDevice?>(null) }
    val qrScanner = rememberLauncherForActivityResult(com.journeyapps.barcodescanner.ScanContract()) { result ->
        val target = qrTarget
        qrTarget = null
        if (target != null) {
            val payload = result.contents
            if (payload != null) pairAndroid(target, payload) else repository.dismissFound()
        }
    }
    var pageName by rememberSaveable { mutableStateOf(BeaconPage.MAIN.name) }
    val page = BeaconPage.valueOf(pageName)
    // Details and the setup guide open from the main page or from settings; both ways lead back.
    var openedFromSettings by rememberSaveable { mutableStateOf(false) }
    fun open(target: BeaconPage) {
        openedFromSettings = page == BeaconPage.SETTINGS
        pageName = target.name
    }
    var selectedRoleName by rememberSaveable { mutableStateOf(if (openHostOnRequest) BeaconRole.HOST.name else null) }
    val selectedRole = selectedRoleName?.let(BeaconRole::valueOf)
    fun showRole(role: BeaconRole) {
        selectedRoleName = role.name
        pageName = BeaconPage.MAIN.name
    }
    var handledHostRequestId by rememberSaveable { mutableStateOf<Int?>(if (openHostOnRequest) hostRequestId else null) }
    var collectorModeVisible by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(openHostOnRequest, hostRequestId) {
        if (openHostOnRequest && hostRequestId != handledHostRequestId) {
            handledHostRequestId = hostRequestId
            showRole(BeaconRole.HOST)
        }
    }
    LaunchedEffect(page, repository) {
        if (page == BeaconPage.SETTINGS) repository.refreshOperatingMode()
    }
    val context = LocalContext.current
    val hostEngine = remember(context) { BeaconHostEngine.get(context) }
    // Collector heartbeats are read only by the host page; this screen follows just the on/off change.
    val hostState = hostEngine.state.collectAsStateWithLifecycle()
    val hostActive by remember(hostState) {
        derivedStateOf { hostState.value.stats.enabled || hostState.value.serviceActive }
    }
    var hostChecked by remember { mutableStateOf(hostState.value.stats.beaconId.isNotEmpty()) }
    LaunchedEffect(hostEngine) {
        try {
            withContext(Dispatchers.IO) {
                hostEngine.reconcileGate()
                hostEngine.refreshIfInitialized()
            }
        } finally {
            hostChecked = true
        }
    }
    val hasBeacon = remember(state, repository) { !repository.requiresBluetoothSetup() }
    val clientBusy = !hasBeacon && state != BeaconState.NotConfigured
    val landing = beaconLanding(selectedRole, hasBeacon, hostActive, hostChecked, clientBusy)
    val bothRoles = hasBeacon && hostActive
    LaunchedEffect(landing) {
        // Keep the open role on screen: turning Beacon Mode off must not replace the page under the finger.
        if (selectedRoleName == null) when (landing) {
            BeaconLanding.CLIENT -> selectedRoleName = BeaconRole.CLIENT.name
            BeaconLanding.HOST -> selectedRoleName = BeaconRole.HOST.name
            else -> Unit
        }
    }
    // A role opened only to look at it returns to the one in use, or to the initial choice.
    val restingLanding = beaconLanding(null, hasBeacon, hostActive, hostChecked)
    val leavesRole = page == BeaconPage.MAIN && selectedRole != null && !bothRoles && hostChecked && restingLanding != landing
    val goBack: () -> Unit = {
        when {
            page == BeaconPage.POWER -> pageName = BeaconPage.SETTINGS.name
            page == BeaconPage.SETTINGS -> pageName = BeaconPage.MAIN.name
            page != BeaconPage.MAIN ->
                pageName = if (openedFromSettings) BeaconPage.SETTINGS.name else BeaconPage.MAIN.name
            leavesRole -> {
                if (clientBusy) {
                    repository.cancelInteractiveSession()
                    repository.clearError()
                }
                selectedRoleName = null
            }
            else -> onBack()
        }
    }
    // The toolbar and Android Back return to the same parent page.
    BackHandler(page != BeaconPage.MAIN || leavesRole, goBack)
    val hostVisible = landing == BeaconLanding.HOST
    val host = rememberBeaconHostController(hostEngine, hostVisible)
    var pairingTarget by remember { mutableStateOf<BeaconDevice?>(null) }
    val foundAndroid = (state as? BeaconState.Found)?.device?.takeIf { it.implementation == "android" }
    LaunchedEffect(foundAndroid, page, landing) {
        if (page == BeaconPage.MAIN && landing == BeaconLanding.CLIENT && foundAndroid != null && qrTarget == null) pairingTarget = foundAndroid
    }
    fun openQr(device: BeaconDevice) {
        qrTarget = device
        qrScanner.launch(com.journeyapps.barcodescanner.ScanOptions()
            .setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE)
            .setPrompt("")
            .setBeepEnabled(false).setBarcodeImageEnabled(false)
            .setCaptureActivity(BeaconQrCaptureActivity::class.java))
    }
    val recentEvents by repository.recentEvents.collectAsState()
    val maintenance by repository.management.collectAsState()
    val selfBeaconDetected by repository.selfBeaconDetected.collectAsState()
    var permissionSheetVisible by rememberSaveable { mutableStateOf(false) }
    var permissionDenied by rememberSaveable { mutableStateOf(false) }
    var clockHelpVisible by rememberSaveable { mutableStateOf(false) }
    var warningHelp by rememberSaveable { mutableStateOf<Int?>(null) }
    val antennas by AntennaProfiles.state.collectAsStateWithLifecycle()
    var linkingBeaconId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        if (!AntennaProfiles.state.value.loaded) try { AntennaProfiles.reload(context) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* Without the list there is no warning; the next change reads it again. */ }
    }
    val bluetoothPermissions = remember {
        if (Build.VERSION.SDK_INT >= 31) arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT
        ) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (bluetoothPermissions.all { result[it] == true ||
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) {
            Log.i("L-ShellBeacon", "BEACON_PERMISSIONS_OK")
            permissionDenied = false
            permissionSheetVisible = false
            repository.startDiscovery()
        } else {
            Log.i("L-ShellBeacon", "BEACON_PERMISSIONS_DENIED")
            permissionDenied = true
            permissionSheetVisible = true
            repository.reportBluetoothPermissionDenied()
        }
    }
    val startConfiguration = {
        if (!repository.requiresBluetoothSetup()) repository.startDiscovery()
        else if (bluetoothPermissions.all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }) repository.startDiscovery()
        else {
            permissionSheetVisible = true
        }
    }
    LaunchedEffect(maintenance.resetAccepted) {
        if (maintenance.resetAccepted) pageName = BeaconPage.MAIN.name
    }
    DisposableEffect(repository) {
        onDispose { repository.cancelInteractiveSession() }
    }
    LaunchedEffect(state::class) {
        when (state) {
            is BeaconState.Found -> if (state.device.implementation != "android") haptics.perform(DashFeedback.SPECIAL)
            is BeaconState.BleFound -> haptics.perform(DashFeedback.SPECIAL)
            is BeaconState.SetupComplete -> haptics.perform(DashFeedback.CONFIRM)
            else -> Unit
        }
    }
    if (page == BeaconPage.POWER) {
        BeaconPowerDiagnosticScreen(repository, modifier, onBack = { pageName = BeaconPage.SETTINGS.name })
        return
    }
    val motion = LocalOrbitMotion.current
    // Each page starts at its own top instead of inheriting the previous scroll offset.
    val scroll = rememberSaveable(pageName, selectedRoleName, saver = ScrollState.Saver) { ScrollState(0) }
    Column(modifier.fillMaxSize().verticalScroll(scroll).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        BeaconTopBar(
            title = stringResource(when (page) {
                BeaconPage.SETTINGS -> R.string.beacon_settings
                BeaconPage.DETAILS -> R.string.beacon_details_title
                BeaconPage.SETUP -> R.string.beacon_setup
                else -> R.string.beacon_title
            }),
            main = page == BeaconPage.MAIN,
            onBack = goBack,
            onSettings = { open(BeaconPage.SETTINGS) },
        )
        if (page == BeaconPage.MAIN && bothRoles) {
            BeaconRoleSelector(
                hostSelected = hostVisible,
                hostActive = hostActive,
                onSelectHost = { showRole(if (it) BeaconRole.HOST else BeaconRole.CLIENT) },
            )
        }
        val clientContent: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (hostActive && !hasBeacon) BeaconSelfHostActiveBanner(onOpenHost = { showRole(BeaconRole.HOST) })
                AnimatedVisibility(
                    visible = selfBeaconDetected != null,
                    enter = OrbitMotion.disclosureEnter(motion),
                    exit = OrbitMotion.disclosureExit(motion)
                ) {
                    // Keep the last device while the card closes, otherwise it empties before the exit motion.
                    val closing = remember { mutableStateOf(selfBeaconDetected) }
                    SideEffect { selfBeaconDetected?.let { closing.value = it } }
                    (selfBeaconDetected ?: closing.value)?.let { selfDevice ->
                        BeaconSelfDetectedCard(device = selfDevice, onDismiss = repository::dismissSelfBeaconNotice)
                    }
                }
                if (maintenance.resetAccepted) Text(stringResource(R.string.beacon_reset_accepted))
                BeaconMainContent(
                    state = state,
                    antennas = antennas,
                    hasBeacon = hasBeacon,
                    events = recentEvents,
                    onSearch = startConfiguration,
                    onPairAndroid = repository::startAndroidDiscovery,
                    onCancelSearch = repository::stopDiscovery,
                    onConnect = repository::pair,
                    onBeginProvisioning = repository::beginBleProvisioning,
                    onSubmitWifi = repository::submitWifi,
                    onDismissFound = repository::dismissFound,
                    onSetup = { open(BeaconPage.SETUP) },
                    onDetails = { open(BeaconPage.DETAILS) },
                    onSync = repository::syncNow,
                    onHistory = onOpenHistory,
                    onClearError = repository::clearError,
                    onFixClock = { clockHelpVisible = true },
                    onHelp = { warningHelp = it },
                    onLinkAntenna = { linkingBeaconId = it },
                )
            }
        }
        val mainContent: @Composable (BeaconLanding) -> Unit = { shown ->
            when (shown) {
                BeaconLanding.LOADING -> BeaconLoading()
                BeaconLanding.CHOICE -> BeaconRoleChoice(onSelect = ::showRole)
                BeaconLanding.CLIENT -> clientContent()
                BeaconLanding.HOST -> BeaconHostScreen(host, hostState.value,
                    onCollectorMode = { collectorModeVisible = true },
                    onDetails = { open(BeaconPage.DETAILS) })
            }
        }
        val pageContent: @Composable (BeaconPage, BeaconLanding) -> Unit = { selected, shown ->
            when (selected) {
                BeaconPage.MAIN -> mainContent(shown)
                BeaconPage.SETUP -> BeaconSetupContent()
                BeaconPage.POWER -> Unit // separate diagnostic page keeps its simulated-data banner fixed
                BeaconPage.DETAILS -> if (shown == BeaconLanding.HOST) {
                    val current = hostState.value
                    BeaconTechnicalDetails(beaconHostTechGroups(current, rememberBeaconNow(current.stats)), events = null) {
                        if (hostStatsLoaded(current)) HostClockActions(host, current, onMore = { host.sheets.clock = true })
                    }
                } else BeaconTechnicalDetails(beaconClientTechGroups(state, rememberBeaconNow(state)), recentEvents,
                    deviceExtra = if ((state as? BeaconState.Error)?.code == BeaconErrorCode.HISTORY_TIME_UNAVAILABLE) {
                        {
                            OutlinedButton(hapticClick { clockHelpVisible = true }, Modifier.heightIn(min = 48.dp)) {
                                Text(stringResource(R.string.beacon_action_fix_time))
                            }
                        }
                    } else null)
                BeaconPage.SETTINGS -> {
                    val showHost = shown == BeaconLanding.HOST || hostActive
                    val stats = hostState.value.stats
                    BeaconSettingsPage(
                        showClient = hasBeacon || shown != BeaconLanding.HOST,
                        hasBeacon = hasBeacon,
                        initial = repository.settings(),
                        onSave = repository::saveSettings,
                        status = state.runtimeStatusOrNull(),
                        management = maintenance,
                        onSelectMode = repository::requestOperatingMode,
                        onRefreshMode = repository::refreshOperatingMode,
                        host = if (showHost) BeaconHostSettingsUi(stats.enabled, host.conditions,
                            redundantMonitor = host.monitorEnabled && hostActive,
                            onAppSettings = host::openAppSettings, onDisableMonitor = host::disableMonitor) else null,
                        devices = BeaconDeviceActions(
                            onPairBeacon = if (hasBeacon && state !is BeaconState.Syncing && state !is BeaconState.Pairing) {
                                { showRole(BeaconRole.CLIENT); repository.startAndroidDiscovery() }
                            } else null,
                            onPairPhone = if (showHost && host.canPair(hostState.value)) host::openPairing else null,
                            onUseAsHost = if (shown == BeaconLanding.CLIENT && !bothRoles) {
                                { showRole(BeaconRole.HOST) }
                            } else null,
                            onUseAsClient = if (shown == BeaconLanding.HOST && !bothRoles) {
                                { showRole(BeaconRole.CLIENT) }
                            } else null,
                            onPrepareHost = if (showHost) host::openPreparation else null,
                            onSetupGuide = if (hasBeacon || shown != BeaconLanding.HOST) {
                                { open(BeaconPage.SETUP) }
                            } else null,
                            // With the mode off, the main page has no details link but stored readings may remain.
                            onHostDetails = if (shown == BeaconLanding.HOST && !hostActive && hostStatsLoaded(hostState.value)) {
                                { open(BeaconPage.DETAILS) }
                            } else null,
                        ),
                        onPower = { open(BeaconPage.POWER) },
                        onForget = {
                            repository.forget()
                            selectedRoleName = null
                            pageName = BeaconPage.MAIN.name
                        },
                        maintenance = { showFailure, onRequested ->
                            BeaconResetControls(repository, state, showFailure, onRequested)
                        },
                    )
                }
            }
        }
        val pageRisePx = with(LocalDensity.current) { 12.dp.roundToPx() }
        val roleShiftPx = with(LocalDensity.current) { 28.dp.roundToPx() } *
            if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
        AnimatedContent(page to landing, transitionSpec = {
            val roles = setOf(initialState.second, targetState.second)
            // The two roles sit side by side, like their tabs. Settings and details open above the main page.
            if (initialState.first == targetState.first && roles == setOf(BeaconLanding.CLIENT, BeaconLanding.HOST))
                OrbitMotion.panel(0, motion, if (targetState.second == BeaconLanding.HOST) roleShiftPx else -roleShiftPx)
            else OrbitMotion.panel(if (targetState.first == BeaconPage.MAIN) -pageRisePx else pageRisePx, motion)
        }, label = "beacon page") { (selected, shown) -> pageContent(selected, shown) }
    }
    BeaconHostDialogs(host, hostState, collectorModeVisible) { collectorModeVisible = false }
    if (clockHelpVisible) BeaconClockHelpSheet(repository, state) { clockHelpVisible = false }
    linkingBeaconId?.let { LinkBeaconDialog(it, antennas) { linkingBeaconId = null } }
    warningHelp?.let { message ->
        AlertDialog(
            onDismissRequest = { warningHelp = null },
            title = { Text(stringResource(R.string.beacon_action_how_to_fix)) },
            text = { Text(stringResource(message)) },
            confirmButton = {
                TextButton(onClick = hapticClick { warningHelp = null }) {
                    Text(stringResource(R.string.beacon_host_token_ack_action))
                }
            },
        )
    }
    pairingTarget?.let { target ->
        BeaconPairingOptions(target,
            onPayload = { pairingTarget = null; pairAndroid(target, it) },
            onQr = { pairingTarget = null; openQr(target) },
            onClose = { pairingTarget = null; repository.dismissFound() })
    }
    if (permissionSheetVisible) {
        BeaconPermissionSheet(
            denied = permissionDenied,
            onContinue = {
                Log.i("L-ShellBeacon", "BEACON_PERMISSION_FLOW_START")
                permissionLauncher.launch(bluetoothPermissions)
            },
            onDismiss = {
                permissionSheetVisible = false
                if (state is BeaconState.Error) repository.clearError()
            }
        )
    }
}

@Composable
private fun BeaconMainContent(
    state: BeaconState,
    antennas: AntennaState,
    hasBeacon: Boolean,
    events: List<BeaconUiEvent>,
    onSearch: () -> Unit,
    onPairAndroid: () -> Unit,
    onCancelSearch: () -> Unit,
    onConnect: (BeaconDevice) -> Unit,
    onBeginProvisioning: (BeaconDevice) -> Unit,
    onSubmitWifi: (String, String) -> Unit,
    onDismissFound: () -> Unit,
    onSetup: () -> Unit,
    onDetails: () -> Unit,
    onSync: () -> Unit,
    onHistory: () -> Unit,
    onClearError: () -> Unit,
    onFixClock: () -> Unit,
    onHelp: (Int) -> Unit,
    onLinkAntenna: (String) -> Unit,
) {
    val stateContent: @Composable (BeaconState) -> Unit = { current ->
        if (current.isDashboard(hasBeacon)) BeaconDashboard(current, antennas, events, onSearch, onSync, onHistory, onDetails,
            onClearError, onFixClock, onHelp, onLinkAntenna)
        else when (current) {
            BeaconState.NotConfigured -> BeaconOnboarding(onSearch, onPairAndroid, onSetup)
            BeaconState.Discovering -> BeaconDiscovering(onCancelSearch, R.string.beacon_searching)
            BeaconState.ScanningBle -> BeaconDiscovering(onCancelSearch, R.string.beacon_ble_searching)
            is BeaconState.Found -> if (current.device.implementation != "android") {
                BeaconFound(current.device, onConnect, onDismissFound)
            }
            is BeaconState.BleFound -> BeaconFound(
                current.device, onBeginProvisioning, onDismissFound, bluetooth = true
            )
            is BeaconState.Pairing -> BeaconPairing(current.device)
            is BeaconState.WifiCredentialsRequired -> BeaconWifiCredentials(current.device, onSubmitWifi)
            is BeaconState.WifiConnecting -> BeaconProgress(
                R.string.beacon_wifi_connecting, R.string.beacon_wifi_connecting_body
            )
            is BeaconState.SetupComplete -> BeaconSetupComplete(current.device, onSearch)
            is BeaconState.Error -> BeaconErrorContent(current.code, current.technicalDetail, onClearError, onSetup, onSearch)
            else -> Unit // shown by the dashboard
        }
    }
    val motion = LocalOrbitMotion.current
    val stateRisePx = with(LocalDensity.current) { 6.dp.roundToPx() }
    AnimatedContent(state, modifier = Modifier.fillMaxWidth(),
        // One dashboard for every paired state: sync progress changes in place instead of replacing the page.
        contentKey = { if (it.isDashboard(hasBeacon)) BeaconState.Connected::class else it::class },
        transitionSpec = { OrbitMotion.panel(stateRisePx, motion) }, label = "beacon state") { stateContent(it) }
}

/** States that describe a configured Beacon, as opposed to a pairing or setup step. */
private fun BeaconState.isDashboard(hasBeacon: Boolean): Boolean =
    runtimeStatusOrNull() != null || this is BeaconState.BeaconOffline || this is BeaconState.DiscoveringLan ||
        (hasBeacon && this is BeaconState.Error)

@Composable
private fun BeaconTopBar(title: String, main: Boolean, onBack: () -> Unit, onSettings: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = hapticClick(action = onBack)) {
            Icon(OrbitSymbols.ArrowBack, stringResource(R.string.beacon_back))
        }
        Text(title, Modifier.weight(1f).semantics { heading() }
            .then(if (main) Modifier.orbitSharedBounds("beacon-title") else Modifier),
            style = MaterialTheme.typography.headlineSmall)
        if (main) IconButton(onClick = hapticClick(action = onSettings)) {
            Icon(OrbitSymbols.Settings, stringResource(R.string.beacon_settings))
        }
    }
}

@Composable
internal fun BeaconLoading() {
    Row(Modifier.fillMaxWidth().padding(24.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally)) {
        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        Text(stringResource(R.string.beacon_loading))
    }
}

@Composable
internal fun BeaconRoleChoice(onSelect: (BeaconRole) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionHeading(stringResource(R.string.beacon_choice_title))
        listOf(
            Triple(BeaconRole.CLIENT, R.string.beacon_role_connect, R.string.beacon_choice_connect_body),
            Triple(BeaconRole.HOST, R.string.beacon_choice_host_title, R.string.beacon_choice_host_body),
        ).forEach { (role, title, body) ->
            val interaction = rememberPressSource()
            Surface(onClick = hapticClick(DashFeedback.NAVIGATION) { onSelect(role) }, interactionSource = interaction,
                modifier = Modifier.fillMaxWidth().pressMotion(interaction, .98f).semantics { this.role = Role.Button }, shape = DashDesign.section,
                color = amoledCardColor(MaterialTheme.colorScheme.surfaceContainerLow),
                contentColor = amoledCardContent(MaterialTheme.colorScheme.onSurface)) {
                Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    ExpressiveIcon(if (role == BeaconRole.CLIENT) OrbitSymbols.Wifi else OrbitSymbols.SettingsInputAntenna,
                        MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(body), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(OrbitSymbols.KeyboardArrowRight, null, Modifier.size(20.dp))
                }
            }
        }
    }
}

@Composable
internal fun BeaconOnboarding(onSearch: () -> Unit, onPairAndroid: () -> Unit, onSetup: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        BeaconHeroIcon(compact = true)
        Text(stringResource(R.string.beacon_description), style = MaterialTheme.typography.bodyLarge)
        Button(onClick = hapticClick(DashFeedback.SPECIAL, onPairAndroid),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(R.string.beacon_pair_android))
        }
        OutlinedButton(onClick = hapticClick(DashFeedback.SPECIAL, onSearch),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(R.string.beacon_setup_esp32))
        }
        TextButton(onClick = hapticClick(action = onSetup), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(R.string.beacon_setup))
        }
    }
}

@Composable
private fun BeaconDiscovering(onCancel: () -> Unit, title: Int) {
    Surface(shape = DashDesign.hero, color = amoledCardColor(MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.fillMaxWidth().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Box(Modifier.size(132.dp), contentAlignment = Alignment.Center) {
                Surface(Modifier.size(116.dp).expressiveReveal("beacon-discovery").graphicsLayer { alpha = .18f },
                    shape = DashDesign.cookie, color = MaterialTheme.colorScheme.primary) {}
                BeaconHeroIcon(compact = true)
            }
            Text(stringResource(title), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = hapticClick(action = onCancel)) { Text(stringResource(R.string.beacon_not_now)) }
        }
    }
}

@Composable
private fun BeaconFound(
    device: BeaconDevice,
    onConnect: (BeaconDevice) -> Unit,
    onDismiss: () -> Unit,
    bluetooth: Boolean = false
) {
    Surface(Modifier.fillMaxWidth().expressiveReveal(device.id, distance = 16.dp)
        .animateContentSize(if (LocalOrbitMotion.current) spring(dampingRatio = .76f, stiffness = 260f) else snap()),
        shape = DashDesign.hero, color = amoledCardColor(MaterialTheme.colorScheme.tertiaryContainer)) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            BeaconHeroIcon(compact = true)
            Text(stringResource(if (bluetooth) R.string.beacon_ble_found else R.string.beacon_found),
                style = MaterialTheme.typography.headlineSmall)
            Text(device.name, style = MaterialTheme.typography.titleLarge)
            BeaconInfoRow(stringResource(R.string.beacon_address),
                if (bluetooth) stringResource(R.string.beacon_nearby) else "${device.host}:${device.port}")
            device.firmwareVersion?.let { BeaconInfoRow(stringResource(R.string.beacon_firmware), it) }
            device.status?.let {
                BeaconInfoRow(stringResource(R.string.beacon_status),
                    if (it == "SETUP_BLE") stringResource(R.string.beacon_ready_to_configure) else it)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = hapticClick(DashFeedback.CONFIRM) { onConnect(device) }, modifier = Modifier.weight(1f).orbitSharedBounds("beacon-title")) {
                    Text(stringResource(if (bluetooth) R.string.beacon_configure else R.string.beacon_connect))
                }
                TextButton(onClick = hapticClick(action = onDismiss)) { Text(stringResource(R.string.beacon_not_now)) }
            }
        }
    }
}

@Composable
private fun BeaconWifiCredentials(device: BeaconDevice, onSubmit: (String, String) -> Unit) {
    var ssid by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    Surface(shape = DashDesign.hero, color = amoledCardColor(MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(OrbitSymbols.Wifi, null, Modifier.size(40.dp))
            Text(stringResource(R.string.beacon_wifi_title), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.beacon_wifi_body, device.name), style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                value = ssid,
                onValueChange = { if (it.toByteArray(Charsets.UTF_8).size <= 32) ssid = it },
                label = { Text(stringResource(R.string.beacon_wifi_ssid)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = password,
                onValueChange = { if (it.toByteArray(Charsets.UTF_8).size <= 63) password = it },
                label = { Text(stringResource(R.string.beacon_wifi_password)) },
                singleLine = true,
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = hapticClick { showPassword = !showPassword }) {
                        Icon(if (showPassword) OrbitSymbols.VisibilityOff else OrbitSymbols.Visibility, null)
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                onClick = hapticClick(DashFeedback.CONFIRM) {
                    val submittedPassword = password
                    password = ""
                    showPassword = false
                    onSubmit(ssid, submittedPassword)
                },
                enabled = ssid.isNotEmpty(),
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.beacon_wifi_connect)) }
            Text(stringResource(R.string.beacon_wifi_local_note), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun BeaconProgress(title: Int, body: Int) {
    Surface(shape = DashDesign.hero, color = amoledCardColor(MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.fillMaxWidth().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            CircularProgressIndicator()
            Text(stringResource(title), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(body), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun BeaconSetupComplete(device: BeaconDevice, onVerify: () -> Unit) {
    Surface(shape = DashDesign.hero, color = amoledCardColor(MaterialTheme.colorScheme.tertiaryContainer)) {
        Column(Modifier.fillMaxWidth().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(OrbitSymbols.CheckCircle, null, Modifier.size(54.dp))
            Text(stringResource(R.string.beacon_setup_complete), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.beacon_setup_complete_body, device.name),
                style = MaterialTheme.typography.bodyLarge)
            FilledTonalButton(onClick = hapticClick(action = onVerify)) {
                Text(stringResource(R.string.beacon_verify_network))
            }
        }
    }
}

@Composable
private fun BeaconPairing(device: BeaconDevice) {
    Surface(shape = DashDesign.hero, color = amoledCardColor(MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.fillMaxWidth().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            CircularProgressIndicator()
            Text(stringResource(R.string.beacon_pairing), style = MaterialTheme.typography.headlineSmall)
            Text(device.name, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

/** Screen A. Every paired state uses it, so a failure keeps history and details within reach. */
@Composable
internal fun BeaconDashboard(
    state: BeaconState,
    antennas: AntennaState,
    events: List<BeaconUiEvent>,
    onRetry: () -> Unit,
    onSync: () -> Unit,
    onHistory: () -> Unit,
    onDetails: () -> Unit,
    onClearError: () -> Unit,
    onFixClock: () -> Unit,
    onHelp: (Int) -> Unit,
    onLinkAntenna: (String) -> Unit,
) {
    val status = state.runtimeStatusOrNull()
    val now = rememberBeaconNow(state)
    val warnings = beaconClientWarnings(state, antennas)
    val locale = beaconLocale()
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        BeaconClientStatusCard(state, warnings, now)
        // Without a live connection there is no sync button, so the fix becomes the main action.
        val syncFailed = state is BeaconState.Error && state.code == BeaconErrorCode.SYNC_FAILED
        BeaconWarnings(warnings.map { clientWarningUi(it, state, onRetry, onClearError, onFixClock, onHelp, onLinkAntenna) },
            filled = status == null && !syncFailed)
        val tiles = listOfNotNull(
            status?.dishyAvailable?.let { stringResource(R.string.function_dish) to
                stringResource(if (it) R.string.editorial_accessible else R.string.editorial_unreachable) },
            status?.pendingRecords?.let { stringResource(R.string.editorial_pending) to
                remember(locale) { NumberFormat.getIntegerInstance(locale) }.format(it) },
        )
        if (tiles.isNotEmpty()) HostAdaptiveGrid(cells = tiles.map { (label, value) ->
            { BeaconStatTile(label, value, Modifier.fillMaxWidth()) }
        })
        if (status != null || syncFailed)
            BeaconSyncButton(state, events, now, onClick = if (syncFailed) onRetry else onSync)
        OutlinedButton(onClick = hapticClick(action = onHistory), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Icon(OrbitSymbols.History, null); Spacer(Modifier.size(8.dp)); Text(stringResource(R.string.beacon_view_history))
        }
        BeaconDetailsLink(onDetails)
    }
}

@Composable
private fun BeaconClientStatusCard(state: BeaconState, warnings: List<BeaconWarningKind>, now: Long) {
    val status = state.runtimeStatusOrNull()
    val searching = state is BeaconState.DiscoveringLan
    val tone = beaconStatusTone(if (status == null) HealthTone.UNKNOWN else HealthTone.GOOD, warnings)
    val colors = healthColors(tone)
    val sentence = stringResource(when {
        searching -> R.string.beacon_status_searching
        BeaconWarningKind.OFFLINE in warnings -> R.string.beacon_status_offline
        warnings.isNotEmpty() -> R.string.beacon_status_attention
        status?.recording == true -> R.string.editorial_collecting
        else -> R.string.beacon_status_waiting
    })
    Surface(Modifier.fillMaxWidth().orbitSharedBounds("beacon-status").orbitContainer(amoledCardColor(colors.container), DashDesign.hero),
        shape = DashDesign.hero, color = androidx.compose.ui.graphics.Color.Transparent,
        contentColor = amoledCardContent(colors.foreground)) {
        Row(Modifier.padding(22.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            if (searching) CircularProgressIndicator(Modifier.size(28.dp), color = colors.foreground, strokeWidth = 2.dp)
            else OrbitStateChange(when {
                BeaconWarningKind.OFFLINE in warnings -> OrbitSymbols.CloudOff
                warnings.isNotEmpty() -> OrbitSymbols.Warning
                status?.recording == true -> OrbitSymbols.CheckCircle
                else -> OrbitSymbols.Schedule
            }) { Icon(it, null, Modifier.size(28.dp), tint = colors.foreground) }
            Column(Modifier.weight(1f).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(state.beaconDeviceOrNull()?.name ?: stringResource(R.string.beacon_title),
                    style = MaterialTheme.typography.titleLarge)
                OrbitStateText(sentence, MaterialTheme.typography.bodyLarge)
                if (status != null) Text(beaconAgeText(status.lastSyncAtMillis, now)
                    ?.let { stringResource(R.string.beacon_synced_ago, it) } ?: stringResource(R.string.beacon_not_synced),
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/** The only filled button of the screen. Success needs the completion event; a page ACK is not completion. */
@Composable
private fun BeaconSyncButton(state: BeaconState, events: List<BeaconUiEvent>, now: Long, onClick: () -> Unit) {
    val syncing = state as? BeaconState.Syncing
    val failed = state is BeaconState.Error
    val completedAt = events.lastOrNull {
        it.kind == BeaconUiEventKind.SYNC_COMPLETE || it.kind == BeaconUiEventKind.ERROR
    }?.takeIf { it.kind == BeaconUiEventKind.SYNC_COMPLETE }?.timestamp
    var successVisible by remember(completedAt) { mutableStateOf(completedAt != null && now - completedAt in 0L..3_000L) }
    LaunchedEffect(completedAt) {
        if (successVisible) {
            delay(2_500L)
            successVisible = false
        }
    }
    val success = successVisible && syncing == null && !failed
    val spoken = beaconSyncSpokenState(state, success)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val interaction = rememberPressSource()
        Button(onClick = hapticClick(DashFeedback.SYNC_STARTED, onClick), enabled = syncing == null, interactionSource = interaction,
            modifier = Modifier.fillMaxWidth().pressMotion(interaction, .98f).heightIn(min = 52.dp).semantics {
                liveRegion = LiveRegionMode.Polite
                spoken?.let { stateDescription = it }
            }) {
            when {
                syncing != null -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp,
                    color = LocalContentColor.current)
                failed -> Icon(OrbitSymbols.Warning, null)
                success -> Icon(OrbitSymbols.CheckCircle, null)
                else -> Icon(OrbitSymbols.Sync, null)
            }
            Spacer(Modifier.size(8.dp))
            Text(stringResource(when {
                syncing != null -> R.string.beacon_sync_running
                failed -> R.string.beacon_sync_retry
                success -> R.string.ui_sync_completed
                else -> R.string.beacon_sync_now
            }))
        }
        if (syncing != null && syncing.totalRecords > 0L) {
            LinearProgressIndicator(
                progress = { (syncing.processedRecords.toFloat() / syncing.totalRecords).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(stringResource(R.string.editorial_synced_progress, syncing.processedRecords, syncing.totalRecords),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun clientWarningUi(
    kind: BeaconWarningKind,
    state: BeaconState,
    onRetry: () -> Unit,
    onClearError: () -> Unit,
    onFixClock: () -> Unit,
    onHelp: (Int) -> Unit,
    onLinkAntenna: (String) -> Unit,
): BeaconWarningUi {
    val retry = BeaconUiAction(stringResource(R.string.beacon_try_again), onRetry)
    fun help(label: String, message: Int) = BeaconUiAction(label) { onHelp(message) }
    val howTo = stringResource(R.string.beacon_action_how_to_fix)
    return when (kind) {
        BeaconWarningKind.STORAGE_ERROR ->
            BeaconWarningUi(kind, stringResource(R.string.beacon_warn_storage), help(howTo, R.string.beacon_help_storage))
        // The sync button right below is the fix.
        BeaconWarningKind.STORAGE_LOW -> BeaconWarningUi(kind, stringResource(R.string.beacon_warn_storage_low))
        BeaconWarningKind.SYNC_FAILED -> BeaconWarningUi(kind, stringResource(R.string.beacon_error_sync))
        BeaconWarningKind.DISH_UNREACHABLE ->
            BeaconWarningUi(kind, stringResource(R.string.beacon_warn_dish), help(howTo, R.string.beacon_help_dish))
        BeaconWarningKind.CLOCK -> BeaconWarningUi(kind, stringResource(R.string.beacon_warn_clock),
            BeaconUiAction(stringResource(R.string.beacon_action_fix_time), onFixClock), retry)
        BeaconWarningKind.CONNECTION_ERROR -> {
            val code = (state as? BeaconState.Error)?.code
            BeaconWarningUi(kind, stringResource(code?.let(::beaconErrorMessage) ?: R.string.beacon_error_title),
                if (code == BeaconErrorCode.SELF_BEACON_BLOCKED)
                    BeaconUiAction(stringResource(R.string.beacon_host_token_ack_action), onClearError) else retry)
        }
        BeaconWarningKind.NO_ANTENNA -> BeaconWarningUi(kind, stringResource(R.string.beacon_warn_no_antenna),
            BeaconUiAction(stringResource(R.string.beacon_action_link_antenna)) {
                state.beaconDeviceOrNull()?.id?.let(onLinkAntenna)
            })
        else -> BeaconWarningUi(kind, stringResource(R.string.beacon_warn_offline), retry)
    }
}

private fun beaconErrorMessage(code: BeaconErrorCode): Int = when (code) {
    BeaconErrorCode.DISCOVERY_FAILED -> R.string.beacon_error_discovery
    BeaconErrorCode.BLUETOOTH_PERMISSION_REQUIRED -> R.string.beacon_error_bluetooth_permission
    BeaconErrorCode.BLUETOOTH_UNAVAILABLE -> R.string.beacon_error_bluetooth_unavailable
    BeaconErrorCode.PROTOCOL_INCOMPATIBLE -> R.string.beacon_error_protocol
    BeaconErrorCode.PAIRING_FAILED -> R.string.beacon_error_pairing
    BeaconErrorCode.BLUETOOTH_BOND_INCONSISTENT -> R.string.beacon_error_bond_inconsistent
    BeaconErrorCode.CREDENTIAL_FAILED -> R.string.beacon_error_credential
    BeaconErrorCode.SYNC_FAILED -> R.string.beacon_error_sync
    BeaconErrorCode.HISTORY_TIME_UNAVAILABLE -> R.string.beacon_error_history_time
    BeaconErrorCode.SELF_BEACON_BLOCKED -> R.string.beacon_error_self_blocked
}

/** Errors before any Beacon is configured. */
@Composable
internal fun BeaconErrorContent(code: BeaconErrorCode, technicalDetail: String?, onClear: () -> Unit,
    onSetup: () -> Unit, onRetry: () -> Unit) {
    val colors = healthColors(HealthTone.DANGER)
    Surface(shape = DashDesign.section, color = amoledCardColor(colors.container),
        contentColor = amoledCardContent(colors.foreground)) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(OrbitSymbols.Warning, null, Modifier.size(22.dp))
                Text(stringResource(R.string.beacon_error_title), style = MaterialTheme.typography.titleLarge)
            }
            Text(stringResource(beaconErrorMessage(code)))
            technicalDetail?.takeIf { it.isNotBlank() && code != BeaconErrorCode.PROTOCOL_INCOMPATIBLE }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
            val contentColors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current)
            if (code == BeaconErrorCode.BLUETOOTH_PERMISSION_REQUIRED)
                Button(onClick = hapticClick(action = onRetry), modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.beacon_host_step_notifications_allow))
                }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = hapticClick(action = onClear), colors = contentColors) { Text(stringResource(R.string.beacon_back)) }
                TextButton(onClick = hapticClick(action = onSetup), colors = contentColors) { Text(stringResource(R.string.beacon_setup)) }
            }
        }
    }
}

@Composable
private fun BeaconSetupContent() {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(R.string.beacon_setup_intro))
        BeaconDataCard(stringResource(R.string.beacon_setup)) { Text(stringResource(R.string.beacon_setup_steps)) }
        BeaconDataCard(stringResource(R.string.beacon_led_title)) { Text(stringResource(R.string.beacon_led_states)) }
        BeaconDataCard(stringResource(R.string.beacon_button_title)) { Text(stringResource(R.string.beacon_button_states)) }
        BeaconDataCard(stringResource(R.string.beacon_benefits_title)) {
            listOf(R.string.beacon_benefit_history, R.string.beacon_benefit_outages, R.string.beacon_benefit_phone,
                R.string.beacon_benefit_sync, R.string.beacon_benefit_local, R.string.beacon_benefit_cloud).forEach {
                Row(Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(OrbitSymbols.Check, null, Modifier.size(20.dp))
                    Text(stringResource(it))
                }
            }
        }
    }
}

@Composable
private fun BeaconHeroIcon(compact: Boolean = false) {
    Surface(shape = DashDesign.cookie, color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(if (compact) 72.dp else 108.dp)) {
        Box(contentAlignment = Alignment.Center) { Icon(OrbitSymbols.Memory, null, Modifier.size(if (compact) 34.dp else 50.dp)) }
    }
}

@Composable
private fun BeaconActivityIndicator(syncing: Boolean) {
    if (syncing) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
    else Surface(Modifier.size(24.dp), shape = DashDesign.cookie,
        color = MaterialTheme.colorScheme.primary) {}

}

@Composable
private fun BeaconStatTile(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(modifier.semantics(mergeDescendants = true) {}, shape = DashDesign.section, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun BeaconInfoRow(label: String, value: String) {
    InfoRow(label, value)

}

@Composable
private fun BeaconDataCard(title: String, content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = DashDesign.section,
        color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(DashDesign.inset)) {
            SectionHeading(title)
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
private fun relativeTime(timestamp: Long?): String =
    beaconAgeText(timestamp, rememberBeaconNow(timestamp)) ?: stringResource(R.string.beacon_never)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BeaconHomeCard(state: BeaconState, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    if (state !is BeaconState.Connected && state !is BeaconState.Recording &&
        state !is BeaconState.Syncing && state !is BeaconState.DishyUnavailable &&
        state !is BeaconState.StorageWarning && state !is BeaconState.BeaconOffline &&
        state !is BeaconState.DiscoveringLan && state !is BeaconState.Error) return
    val runtime = state.runtimeStatusOrNull()
    val tone = when (state) {
        is BeaconState.BeaconOffline, is BeaconState.Error -> HealthTone.DANGER
        is BeaconState.DiscoveringLan -> HealthTone.UNKNOWN
        is BeaconState.DishyUnavailable, is BeaconState.StorageWarning -> HealthTone.CAUTION
        else -> HealthTone.GOOD
    }
    val colors = homeStatusColors(tone)
    val label = stringResource(beaconHomeLabel(state))
    val interaction = rememberPressSource()
    Surface(onClick = hapticClick(action = onOpen), interactionSource = interaction,
        modifier = modifier.fillMaxWidth().orbitSharedBounds("beacon-status").expressiveReveal("beacon-home", 45)
            .pressMotion(interaction, .98f).orbitContainer(colors.container, DashDesign.section).semantics(mergeDescendants = true) {},
        shape = DashDesign.section, color = androidx.compose.ui.graphics.Color.Transparent, contentColor = colors.foreground) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (state is BeaconState.BeaconOffline || state is BeaconState.Error)
                Icon(OrbitSymbols.CloudOff, null, Modifier.size(24.dp))
            else BeaconActivityIndicator(state is BeaconState.Syncing)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.beacon_title), style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.orbitSharedBounds("beacon-title"))
                    runtime?.pendingRecords?.takeIf { it > 0L }?.let {
                        Surface(shape = DashDesign.pill, color = colors.foreground.copy(alpha = .12f)) {
                            Text(androidx.compose.ui.res.stringResource(R.string.editorial_pending_count, it), Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                OrbitStateText(label, MaterialTheme.typography.labelLarge,
                    color = colors.foreground.copy(alpha = .86f))
                runtime?.lastSampleAtMillis?.let {
                    Text(stringResource(R.string.rich_sample, relativeTime(it)),
                        style = MaterialTheme.typography.bodySmall, color = colors.foreground.copy(alpha = .76f))
                }

            }
            Icon(OrbitSymbols.KeyboardArrowRight, null, Modifier.size(18.dp))
        }
    }
}


/** ESP32 only: an Android Beacon is managed on its own device. */
@Composable
private fun BeaconResetControls(repository: BeaconRepository, state: BeaconState, showFailure: Boolean, onRequested: () -> Unit) {
    if (state.beaconDeviceOrNull()?.implementation == "android") return
    val management by repository.management.collectAsState()
    var confirmReset by rememberSaveable { mutableStateOf(false) }
    var resetText by rememberSaveable { mutableStateOf("") }
    val connected = state.runtimeStatusOrNull() != null || state is BeaconState.Error || state is BeaconState.BeaconOffline
    BeaconDataCard(stringResource(R.string.beacon_management_title)) {
        Text(stringResource(R.string.beacon_factory_reset_body), style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(10.dp))
        OutlinedButton(onClick = hapticClick { resetText = ""; confirmReset = true },
            enabled = connected && !management.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(R.string.beacon_factory_reset_title), color = MaterialTheme.colorScheme.error)
        }
        if (management.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (showFailure) Text(stringResource(R.string.beacon_management_failed), color = MaterialTheme.colorScheme.error)
    }
    if (confirmReset) AlertDialog(
        onDismissRequest = { if (!management.busy) confirmReset = false },
        title = { Text(stringResource(R.string.beacon_factory_reset_title)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.beacon_factory_reset_warning))
            OutlinedTextField(value = resetText, onValueChange = { resetText = it }, singleLine = true,
                label = { Text(stringResource(R.string.beacon_reset_type)) })
        } },
        confirmButton = { TextButton(enabled = resetText == "RESET" && !management.busy,
            onClick = hapticClick(DashFeedback.CONFIRM) { confirmReset = false; onRequested(); repository.requestFactoryReset() }) {
            Text(stringResource(R.string.beacon_factory_reset_action), color = MaterialTheme.colorScheme.error)
        } },
        dismissButton = { TextButton(onClick = hapticClick { confirmReset = false }) { Text(stringResource(R.string.beacon_not_now)) } }
    )
}

/** "Fix time" for the paired Beacon: guidance for Android, the confirmed discard for ESP32. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BeaconClockHelpSheet(repository: BeaconRepository, state: BeaconState, onDismiss: () -> Unit) {
    val management by repository.management.collectAsState()
    val preview by repository.discardPreview.collectAsState()
    val pending = state is BeaconState.Error && state.code == BeaconErrorCode.HISTORY_TIME_UNAVAILABLE
    val android = state.beaconDeviceOrNull()?.implementation == "android"
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = BeaconHostSheetShape,
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
            .padding(start = 20.dp, end = 20.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(stringResource(R.string.beacon_host_clock_sheet_title), Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineSmall)
            if (pending) Text(stringResource(if (android) R.string.beacon_android_clock_help else R.string.beacon_error_history_time))
            if (pending && !android) {
                Text(stringResource(R.string.beacon_discard_body), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = hapticClick { repository.previewUnrecoverableHistory() }, enabled = !management.busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.beacon_discard_title), color = MaterialTheme.colorScheme.error)
                }
            }
            if (management.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (management.failed) Text(stringResource(R.string.beacon_management_failed), color = MaterialTheme.colorScheme.error)
            management.discarded?.let { Text(stringResource(R.string.beacon_discard_done, it)) }
            TextButton(onClick = hapticClick(action = onDismiss), modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.beacon_host_token_ack_action))
            }
        }
    }
    preview?.let { selected -> AlertDialog(
        onDismissRequest = repository::dismissDiscardPreview,
        title = { Text(stringResource(R.string.beacon_discard_title)) },
        text = { Text(stringResource(R.string.beacon_discard_confirmation, selected.recordCount, selected.throughSequence)) },
        confirmButton = { TextButton(enabled = !management.busy, onClick = hapticClick(DashFeedback.CONFIRM) {
            repository.discardUnrecoverableHistory(selected)
        }) { Text(stringResource(R.string.beacon_discard_action), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = repository::dismissDiscardPreview) { Text(stringResource(R.string.beacon_not_now)) } }
    ) }
}

@Composable
private fun BeaconRoleSelector(
    hostSelected: Boolean,
    hostActive: Boolean,
    onSelectHost: (Boolean) -> Unit,
) {
    val motion = LocalOrbitMotion.current
    val groupLabel = stringResource(R.string.beacon_role_selector_cd)
    val connectLabel = stringResource(R.string.beacon_role_connect)
    val hostLabel = stringResource(R.string.beacon_role_host)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = groupLabel },
        shape = RoundedCornerShape(26.dp),
        color = amoledCardColor(MaterialTheme.colorScheme.surfaceContainerHigh),
        contentColor = amoledCardContent(MaterialTheme.colorScheme.onSurface),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(4.dp)) {
            val stacked = maxWidth / LocalDensity.current.fontScale < 300.dp
            if (stacked) {
                Column(
                    modifier = Modifier.fillMaxWidth().selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    BeaconRoleOption(
                        label = connectLabel,
                        selected = !hostSelected,
                        activeIndicator = false,
                        motion = motion,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { onSelectHost(false) },
                    )
                    BeaconRoleOption(
                        label = hostLabel,
                        selected = hostSelected,
                        activeIndicator = hostActive,
                        motion = motion,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { onSelectHost(true) },
                    )
                }
            } else {
                val travel = androidx.compose.animation.core.animateFloatAsState(if (hostSelected) 1f else 0f,
                    OrbitMotion.spec(OrbitMotionRole.SPATIAL, motion), label = "beacon role pill")
                val cell = (maxWidth - 4.dp) / 2
                val stepPx = with(LocalDensity.current) { (cell + 4.dp).toPx() } *
                    if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
                Box(Modifier.matchParentSize()) {
                    Surface(Modifier.width(cell).fillMaxHeight().graphicsLayer { translationX = stepPx * travel.value },
                        shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.primaryContainer) {}
                }
                Row(
                    modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BeaconRoleOption(
                        label = connectLabel,
                        selected = !hostSelected,
                        activeIndicator = false,
                        motion = motion,
                        ownsPill = false,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        onClick = { onSelectHost(false) },
                    )
                    BeaconRoleOption(
                        label = hostLabel,
                        selected = hostSelected,
                        activeIndicator = hostActive,
                        motion = motion,
                        ownsPill = false,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        onClick = { onSelectHost(true) },
                    )
                }
            }
        }
    }
}

@Composable
private fun BeaconRoleOption(
    label: String,
    selected: Boolean,
    activeIndicator: Boolean,
    motion: Boolean,
    modifier: Modifier = Modifier,
    ownsPill: Boolean = true,
    onClick: () -> Unit,
) {
    val palette = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val container by animateColorAsState(
        targetValue = if (selected && ownsPill) palette.primaryContainer else androidx.compose.ui.graphics.Color.Transparent,
        animationSpec = OrbitMotion.spec(OrbitMotionRole.STATE, motion),
        label = "beacon role container",
    )
    val content by animateColorAsState(
        targetValue = if (selected) palette.onPrimaryContainer else palette.onSurfaceVariant,
        animationSpec = OrbitMotion.spec(OrbitMotionRole.STATE, motion),
        label = "beacon role content",
    )
    Surface(
        modifier = modifier
            .heightIn(min = 48.dp)
            .pressMotion(interaction, 0.98f)
            .clip(RoundedCornerShape(22.dp))
            .selectable(
                selected = selected,
                interactionSource = interaction,
                indication = androidx.compose.material3.ripple(),
                role = Role.Tab,
                onClick = hapticClick(DashFeedback.NAVIGATION, onClick),
            ),
        shape = RoundedCornerShape(22.dp),
        color = container,
        contentColor = content,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        ) {
            if (activeIndicator) {
                val activeLabel = stringResource(R.string.beacon_host_switch_enabled)
                Surface(
                    modifier = Modifier.size(8.dp).semantics { contentDescription = activeLabel },
                    shape = DashDesign.pill,
                    color = healthColors(HealthTone.GOOD).foreground,
                ) {}
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun BeaconSelfHostActiveBanner(onOpenHost: () -> Unit) {
    val colors = healthColors(HealthTone.CAUTION)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = DashDesign.section,
        color = amoledCardColor(colors.container),
        contentColor = amoledCardContent(colors.foreground),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(OrbitSymbols.Info, contentDescription = null, modifier = Modifier.size(20.dp))
                Text(stringResource(R.string.beacon_self_host_active_title), style = MaterialTheme.typography.titleMedium)
            }
            Text(stringResource(R.string.beacon_self_host_active_body), style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(
                onClick = hapticClick(action = onOpenHost),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.beacon_self_host_open_action))
            }
        }
    }
}

@Composable
private fun BeaconSelfDetectedCard(device: BeaconDevice, onDismiss: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = DashDesign.section,
        color = amoledCardColor(MaterialTheme.colorScheme.surfaceContainerLow),
        contentColor = amoledCardContent(MaterialTheme.colorScheme.onSurface),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    OrbitSymbols.Memory,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.beacon_self_detected_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (device.host.isNotBlank()) {
                        Text(
                            text = "${device.name} · ${device.host}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                IconButton(onClick = hapticClick(action = onDismiss)) {
                    Icon(OrbitSymbols.Close, contentDescription = stringResource(R.string.beacon_not_now))
                }
            }
            Text(
                text = stringResource(R.string.beacon_self_detected_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
