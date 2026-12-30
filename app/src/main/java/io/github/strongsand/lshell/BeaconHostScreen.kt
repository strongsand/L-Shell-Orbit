package io.github.strongsand.lshell

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.os.ConfigurationCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.strongsand.lshell.beaconhost.BeaconHostEngine
import io.github.strongsand.lshell.beaconhost.BeaconUiState
import io.github.strongsand.lshell.beaconhost.HostTimeState
import java.text.NumberFormat
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Dialog visibility survives configuration changes, including the notification permission request. */
@Stable
internal class BeaconHostSheets(
    activation: MutableState<Boolean>,
    pairing: MutableState<Boolean>,
    clock: MutableState<Boolean>,
    discard: MutableState<Boolean>,
    notificationHelp: MutableState<Boolean>,
    enableAfterPermission: MutableState<Boolean>,
) {
    var activation by activation
    var pairing by pairing
    var clock by clock
    var discard by discard
    var notificationHelp by notificationHelp
    var enableAfterPermission by enableAfterPermission
}

/** Host actions shared by the main, details and settings pages. It owns no collection logic. */
@Stable
internal class BeaconHostController(
    private val engine: BeaconHostEngine,
    private val context: Context,
    val activity: ComponentActivity?,
    private val scope: CoroutineScope,
    private val haptics: DashHaptics,
    val sheets: BeaconHostSheets,
) {
    var conditions by mutableStateOf(engine.backgroundConditions())
        private set
    var isCharging by mutableStateOf(engine.isCharging())
    var monitorEnabled by mutableStateOf(MonitorPreferences.enabled(context))
        private set
    var busy by mutableStateOf(false)
        private set
    var discarding by mutableStateOf(false)
        private set
    var lastDiscardedCount by mutableStateOf<Long?>(null)
        private set
    var launchNotificationPermission: () -> Unit = {}

    fun refreshEnvironment() {
        conditions = engine.backgroundConditions()
        isCharging = engine.isCharging()
        monitorEnabled = MonitorPreferences.enabled(context)
    }

    fun ensureRunning() { scope.launch { engine.ensureRunningIfInitialized() } }
    fun refreshStats() { scope.launch { engine.refreshIfInitialized() } }

    private fun applyEnable(target: Boolean) {
        if (busy) return
        // Writing "off" would create beacon-host.db for a mode that was never enabled.
        if (!target && !engine.hasLocalDatabase()) return
        if (target && !engine.notificationsAllowed()) {
            sheets.notificationHelp = true
            return
        }
        busy = true
        scope.launch {
            try {
                if (target) engine.createNotificationChannel()
                engine.setEnabled(target)
                refreshEnvironment()
                if (target) {
                    // The engine reports failures through its state; never confirm a refused start.
                    val stats = engine.state.value.stats
                    haptics.perform(
                        if (stats.enabled && stats.startIssue == 0) DashFeedback.CONFIRM else DashFeedback.ERROR
                    )
                    sheets.activation = false
                }
            } finally {
                busy = false
            }
        }
    }

    fun onNotificationPermission(granted: Boolean) {
        engine.createNotificationChannel()
        refreshEnvironment()
        val shouldEnable = sheets.enableAfterPermission
        sheets.enableAfterPermission = false
        if (granted && engine.notificationsAllowed()) {
            if (shouldEnable) applyEnable(true)
        } else if (shouldEnable || activity == null ||
            !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.POST_NOTIFICATIONS)
        ) {
            // Android no longer shows the prompt, so the button must still lead somewhere.
            sheets.notificationHelp = true
        }
    }

    fun requestNotifications(enableAfterGrant: Boolean = false) {
        engine.createNotificationChannel()
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            sheets.enableAfterPermission = enableAfterGrant
            launchNotificationPermission()
        } else if (!engine.notificationsAllowed()) {
            sheets.notificationHelp = true
        } else if (enableAfterGrant) {
            applyEnable(true)
        }
    }

    fun toggle(checked: Boolean) {
        if (checked) requestNotifications(enableAfterGrant = true) else applyEnable(false)
    }

    /** The first activation goes through the checklist. */
    fun toggleFromCard(checked: Boolean) {
        if (checked && (!engine.hasLocalDatabase() || !engine.notificationsAllowed())) openPreparation()
        else toggle(checked)
    }

    fun openPreparation() {
        refreshEnvironment()
        sheets.activation = true
    }

    fun openPairing() { sheets.pairing = true }

    fun acknowledgeRenewedPairing() = engine.acknowledgeTokenInvalidation()

    fun repairRenewedPairing() {
        acknowledgeRenewedPairing()
        openPairing()
    }

    fun disableMonitor() {
        MonitorPreferences.setEnabled(context, false)
        DishyMonitorService.stop(context)
        monitorEnabled = false
    }

    fun openAppSettings() =
        open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
    fun openSystem(action: String) = open(Intent(action))
    private fun open(intent: Intent) {
        runCatching { context.startActivity(intent) }
    }

    fun discardUnrecoverable() {
        discarding = true
        scope.launch {
            try {
                lastDiscardedCount = engine.discardUnrecoverable()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Engine marks storageError visibly.
            } finally {
                discarding = false
                sheets.discard = false
            }
        }
    }

    // A stopped host is not advertised, so its QR could not be used by the other phone.
    fun canPair(state: BeaconUiState): Boolean =
        (state.stats.enabled || state.serviceActive) && state.stats.beaconId.isNotEmpty() && activity != null
}

/** [hostVisible] keeps the collector restart tied to the host role, as before. */
@Composable
internal fun rememberBeaconHostController(engine: BeaconHostEngine, hostVisible: Boolean): BeaconHostController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = rememberDashHaptics()
    val activation = rememberSaveable { mutableStateOf(false) }
    val pairing = rememberSaveable { mutableStateOf(false) }
    val clock = rememberSaveable { mutableStateOf(false) }
    val discard = rememberSaveable { mutableStateOf(false) }
    val notificationHelp = rememberSaveable { mutableStateOf(false) }
    val enableAfterPermission = rememberSaveable { mutableStateOf(false) }
    val sheets = remember { BeaconHostSheets(activation, pairing, clock, discard, notificationHelp, enableAfterPermission) }
    val controller = remember(engine, context) {
        BeaconHostController(engine, context, context.findComponentActivity(), scope, haptics, sheets)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        controller.onNotificationPermission(granted)
    }
    SideEffect {
        controller.launchNotificationPermission = { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }
    // A new observer also receives the current ON_RESUME, so entry and return share one start request.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, controller, hostVisible) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                controller.refreshEnvironment()
                if (hostVisible) controller.ensureRunning()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    if (hostVisible) {
        // The battery warning and the checklist both follow the charger.
        DisposableEffect(context, controller) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context, intent: Intent) {
                    controller.isCharging = intent.action == Intent.ACTION_POWER_CONNECTED
                }
            }
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(Intent.ACTION_POWER_CONNECTED).apply { addAction(Intent.ACTION_POWER_DISCONNECTED) },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            onDispose { context.unregisterReceiver(receiver) }
        }
    }
    return controller
}

/** Screen B with its actions connected. */
@Composable
internal fun BeaconHostScreen(
    controller: BeaconHostController,
    state: BeaconUiState,
    onCollectorMode: () -> Unit,
    onDetails: () -> Unit,
) {
    val warnings = beaconHostWarnings(state, controller.conditions, controller.isCharging)
    BeaconHostContent(
        state = state,
        warnings = warnings.map { hostWarningUi(it, controller, state) },
        busy = controller.busy,
        setupIncomplete = !controller.conditions.notifications || !hostStatsLoaded(state),
        canPair = controller.canPair(state),
        onToggle = controller::toggleFromCard,
        onPrepare = controller::openPreparation,
        onPair = controller::openPairing,
        onCollectorMode = onCollectorMode,
        onDetails = onDetails,
    )
}

@Composable
private fun hostWarningUi(
    kind: BeaconWarningKind,
    controller: BeaconHostController,
    state: BeaconUiState,
): BeaconWarningUi {
    val understood = BeaconUiAction(stringResource(R.string.beacon_host_token_ack_action), controller::acknowledgeRenewedPairing)
    val storage = BeaconUiAction(stringResource(R.string.beacon_action_storage)) {
        controller.openSystem(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
    }
    return when (kind) {
        BeaconWarningKind.STORAGE_ERROR -> BeaconWarningUi(kind, stringResource(R.string.beacon_host_storage_error), storage)
        BeaconWarningKind.STORAGE_LOW -> BeaconWarningUi(kind, stringResource(R.string.beacon_host_storage_warning), storage)
        BeaconWarningKind.START_REFUSED -> BeaconWarningUi(kind, stringResource(R.string.beacon_host_start_error),
            BeaconUiAction(stringResource(R.string.beacon_try_again)) { controller.toggle(true) },
            BeaconUiAction(stringResource(R.string.beacon_action_battery), controller::openAppSettings))
        BeaconWarningKind.PAIRING_RENEWED -> BeaconWarningUi(kind, stringResource(R.string.beacon_host_token_invalidated_body),
            if (controller.canPair(state)) BeaconUiAction(stringResource(R.string.beacon_host_token_repair_action),
                controller::repairRenewedPairing) else understood,
            understood.takeIf { controller.canPair(state) })
        BeaconWarningKind.DISH_UNREACHABLE -> BeaconWarningUi(kind, stringResource(R.string.beacon_warn_dish_host),
            BeaconUiAction(stringResource(R.string.beacon_action_how_to_fix), controller::openPreparation))
        BeaconWarningKind.CLOCK -> BeaconWarningUi(kind, stringResource(R.string.beacon_warn_clock),
            BeaconUiAction(stringResource(R.string.beacon_action_fix_time)) { controller.sheets.clock = true })
        BeaconWarningKind.NOTIFICATIONS -> BeaconWarningUi(kind, stringResource(R.string.beacon_warn_notifications),
            BeaconUiAction(stringResource(R.string.beacon_host_step_notifications_allow)) { controller.requestNotifications() })
        BeaconWarningKind.NETWORK -> BeaconWarningUi(kind, stringResource(R.string.beacon_host_lan_error),
            BeaconUiAction(stringResource(R.string.beacon_action_wifi)) { controller.openSystem(Settings.ACTION_WIFI_SETTINGS) })
        BeaconWarningKind.BATTERY -> BeaconWarningUi(kind, stringResource(R.string.beacon_warn_battery),
            BeaconUiAction(stringResource(R.string.beacon_action_battery), controller::openAppSettings))
        // Only the connected role reports these.
        BeaconWarningKind.OFFLINE, BeaconWarningKind.CONNECTION_ERROR, BeaconWarningKind.SYNC_FAILED,
        BeaconWarningKind.NO_ANTENNA ->
            BeaconWarningUi(kind, stringResource(R.string.beacon_warn_offline))
    }
}

/** Stateless screen B, also used by previews. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BeaconHostContent(
    state: BeaconUiState,
    warnings: List<BeaconWarningUi>,
    busy: Boolean,
    setupIncomplete: Boolean,
    canPair: Boolean,
    onToggle: (Boolean) -> Unit,
    onPrepare: () -> Unit,
    onPair: () -> Unit,
    onCollectorMode: () -> Unit,
    onDetails: () -> Unit,
) {
    val hostActive = state.stats.enabled || state.serviceActive
    val clock = rememberHostClock(state)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        BeaconHostStatusCard(state, clock, warnings.map { it.kind }, busy, onToggle)
        BeaconWarnings(warnings, filled = false)
        if (hostActive) {
            HostLiveReadingsCard(state, clock)
            if (setupIncomplete) HostActionButton(OrbitSymbols.ListAlt, R.string.beacon_host_checklist_action, onClick = onPrepare)
            HostActionButton(OrbitSymbols.Devices, R.string.beacon_host_pair_action,
                filled = !state.stats.paired, enabled = canPair, onClick = onPair)
            HostActionButton(OrbitSymbols.DarkMode, R.string.beacon_host_collector_view_action, onClick = onCollectorMode)
            BeaconDetailsLink(onDetails)
        } else HostActionButton(OrbitSymbols.ListAlt, R.string.beacon_host_checklist_action,
            filled = setupIncomplete, onClick = onPrepare)
    }
}

@Composable
private fun HostActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: Int,
    filled: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.size(8.dp))
        Text(stringResource(label))
    }
    if (filled) OrbitActionButton(hapticClick(DashFeedback.SPECIAL, onClick), enabled = enabled,
        style = OrbitActionStyle.PRIMARY, modifier = Modifier.fillMaxWidth(), content = content)
    else {
        val interaction = rememberPressSource()
        OutlinedButton(hapticClick(action = onClick), Modifier.fillMaxWidth().pressMotion(interaction, .98f).heightIn(min = 48.dp),
            enabled = enabled, interactionSource = interaction, content = content)
    }
}

/** The readings-time actions kept in technical details and in the clock sheet. */
@Composable
internal fun HostClockActions(controller: BeaconHostController, state: BeaconUiState, onMore: (() -> Unit)?) {
    val locale = beaconLocale()
    val integers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val invalid = state.stats.invalidTimes
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (invalid > 0L && state.stats.timeState != HostTimeState.WAITING) {
            Text(stringResource(R.string.beacon_host_unrecoverable_banner, integers.format(invalid)),
                style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(
                onClick = hapticClick { controller.sheets.discard = true },
                enabled = !controller.discarding,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Icon(OrbitSymbols.DeleteOutline, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.beacon_host_discard_action, integers.format(invalid)),
                    color = MaterialTheme.colorScheme.error)
            }
        }
        controller.lastDiscardedCount?.takeIf { it > 0L }?.let {
            Text(stringResource(R.string.beacon_host_discard_done, integers.format(it)),
                style = MaterialTheme.typography.bodyMedium)
        }
        onMore?.let {
            TextButton(hapticClick(action = it), Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.beacon_host_clock_more))
            }
        }
    }
}

/** Every host dialog, reachable from any page. Reads the live state in its own scope. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BeaconHostDialogs(
    controller: BeaconHostController,
    hostState: State<BeaconUiState>,
    collectorModeVisible: Boolean,
    onCollectorExit: () -> Unit,
) {
    val state = hostState.value
    val sheets = controller.sheets
    val activity = controller.activity
    // Dialog windows stack in composition order: keep the full-screen view below the pairing sheet.
    if (collectorModeVisible) {
        BeaconHostCollectorView(state, controller.canPair(state), controller::openPairing, onCollectorExit)
    }
    if (sheets.activation) {
        BeaconHostActivationSheet(
            enabled = state.stats.enabled,
            busy = controller.busy,
            isCharging = controller.isCharging,
            notificationsAllowed = controller.conditions.notifications,
            onRequestNotifications = { controller.requestNotifications() },
            onToggleEnabled = controller::toggle,
            onDismiss = { sheets.activation = false },
        )
    }
    if (sheets.pairing && activity != null && state.stats.beaconId.isNotEmpty()) {
        BeaconHostPairingSheet(
            activity = activity,
            beaconId = state.stats.beaconId,
            availableOnLan = state.lanAddress != null,
            onTransferred = controller::refreshStats,
            onDismiss = { sheets.pairing = false },
        )
    }
    if (sheets.clock) HostClockInfoSheet(controller, state) { sheets.clock = false }
    if (sheets.discard && (controller.discarding || state.stats.invalidTimes > 0L)) {
        val locale = beaconLocale()
        val countText = remember(locale, state.stats.invalidTimes) {
            NumberFormat.getIntegerInstance(locale).format(state.stats.invalidTimes)
        }
        AlertDialog(
            onDismissRequest = { if (!controller.discarding) sheets.discard = false },
            title = { Text(stringResource(R.string.beacon_host_discard_title)) },
            text = {
                Text(
                    text = stringResource(R.string.beacon_host_discard_message, countText),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(enabled = !controller.discarding,
                    onClick = hapticClick(DashFeedback.CONFIRM, controller::discardUnrecoverable)) {
                    Text(stringResource(R.string.beacon_host_discard_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(enabled = !controller.discarding, onClick = hapticClick { sheets.discard = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
    if (sheets.notificationHelp) {
        AlertDialog(
            onDismissRequest = { sheets.notificationHelp = false },
            title = { Text(stringResource(R.string.beacon_host_bg_notifications)) },
            text = { Text(stringResource(R.string.beacon_host_notification_permission_help)) },
            confirmButton = {
                TextButton(onClick = hapticClick {
                    sheets.notificationHelp = false
                    controller.openAppSettings()
                }) { Text(stringResource(R.string.beacon_host_app_settings)) }
            },
            dismissButton = {
                TextButton(onClick = hapticClick { sheets.notificationHelp = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

internal fun hostClockPresentation(timeState: HostTimeState): Triple<Int, Int, HealthTone> = when (timeState) {
    HostTimeState.VERIFIED -> Triple(
        R.string.beacon_host_clock_verified,
        R.string.beacon_host_clock_verified_help,
        HealthTone.GOOD,
    )
    HostTimeState.WAITING -> Triple(
        R.string.beacon_host_clock_waiting,
        R.string.beacon_host_clock_waiting_help,
        HealthTone.UNKNOWN,
    )
    HostTimeState.CLOCK_CHANGED -> Triple(
        R.string.beacon_host_clock_changed,
        R.string.beacon_host_clock_changed_help,
        HealthTone.CAUTION,
    )
    HostTimeState.BOOT_UNAVAILABLE -> Triple(
        R.string.beacon_host_clock_boot_unavailable,
        R.string.beacon_host_clock_boot_unavailable_help,
        HealthTone.DANGER,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HostClockInfoSheet(controller: BeaconHostController, state: BeaconUiState, onDismiss: () -> Unit) {
    val (labelRes, helpRes, tone) = hostClockPresentation(state.stats.timeState)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = BeaconHostSheetShape,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(R.string.beacon_host_clock_sheet_title),
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.semantics { heading() },
            )
            HealthChip(label = stringResource(labelRes), tone = tone)
            Text(
                text = stringResource(helpRes),
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = stringResource(R.string.beacon_host_clock_why),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HostClockActions(controller, state, onMore = null)
            OutlinedButton(
                onClick = hapticClick { controller.openSystem(Settings.ACTION_DATE_SETTINGS) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text(stringResource(R.string.beacon_action_date)) }
        }
    }
}

/**
 * Clean AMOLED minimal collector view. Intentionally does NOT force FLAG_KEEP_SCREEN_ON
 * so battery life and OLED panels are protected while BeaconService runs in the background.
 */
@Composable
internal fun BeaconHostCollectorView(
    state: BeaconUiState,
    canPair: Boolean,
    onPair: () -> Unit,
    onExit: () -> Unit,
) {
    val locale = ConfigurationCompat.getLocales(LocalConfiguration.current)[0] ?: Locale.getDefault()
    val intFormat = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val visual = resolveHostVisualState(state)
    val noReading = stringResource(R.string.beacon_host_no_reading)
    val clock = rememberHostClock(state)
    val freshSample by remember(state, clock) { derivedStateOf { freshHostSample(state, clock.value) } }
    val loaded = hostStatsLoaded(state)
    val palette = collectorColorScheme()

    Dialog(
        onDismissRequest = onExit,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        // Black is unconditional here, so Orbit's light theme must not supply icons, chips or buttons.
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            window?.let {
                WindowCompat.getInsetsController(it, it.decorView).apply {
                    isAppearanceLightStatusBars = false
                    isAppearanceLightNavigationBars = false
                }
            }
        }
        CompositionLocalProvider(LocalOrbitDark provides true) {
            MaterialTheme(colorScheme = palette, typography = MaterialTheme.typography, shapes = MaterialTheme.shapes) {
                val mutedText = Color(0xFFA8A8A8)
                val primaryText = Color(0xFFEBEBEB)
                val cardSurface = Color(0xFF0A0A0A)
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                        .safeDrawingPadding()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    Text(
                        text = stringResource(R.string.beacon_host_collector_title),
                        style = MaterialTheme.typography.titleLarge,
                        color = primaryText,
                        modifier = Modifier.semantics { heading() },
                    )

                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = DashDesign.section,
                        color = cardSurface,
                        contentColor = primaryText,
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                HostStateGlyph(visual, healthColors(hostVisualStateTone(visual)).foreground)
                                Text(
                                    text = hostVisualStateLabel(visual),
                                    style = MaterialTheme.typography.headlineMedium,
                                    color = primaryText,
                                    modifier = Modifier
                                        .weight(1f)
                                        .semantics { liveRegion = LiveRegionMode.Polite },
                                )
                            }
                            HostAdaptiveGrid(
                                cells = listOf(
                                    { CollectorSampleAge(state, clock, noReading, mutedText, primaryText) },
                                    {
                                        CollectorMetric(
                                            stringResource(R.string.beacon_host_pending_ack_label),
                                            if (loaded) intFormat.format(state.stats.pending) else noReading,
                                            mutedText,
                                            primaryText,
                                        )
                                    },
                                    {
                                        CollectorMetric(
                                            stringResource(R.string.beacon_host_records_label),
                                            if (loaded) intFormat.format(state.stats.records) else noReading,
                                            mutedText,
                                            primaryText,
                                        )
                                    },
                                ),
                                rowSpacing = 14.dp,
                            )
                            HostIssueNotice(state, iconTint = healthColors(HealthTone.CAUTION).foreground)
                            HorizontalDivider(color = Color(0xFF1F1F1F))
                            HostAdaptiveGrid(
                                cells = listOf(
                                    {
                                        CollectorMetric(
                                            stringResource(R.string.beacon_host_metric_download),
                                            formatHostMetric(freshSample?.download, "Mbps", locale, noReading),
                                            mutedText,
                                            primaryText,
                                        )
                                    },
                                    {
                                        CollectorMetric(
                                            stringResource(R.string.beacon_host_metric_upload),
                                            formatHostMetric(freshSample?.upload, "Mbps", locale, noReading),
                                            mutedText,
                                            primaryText,
                                        )
                                    },
                                    {
                                        CollectorMetric(
                                            stringResource(R.string.beacon_host_metric_latency),
                                            formatHostMetric(freshSample?.latency, "ms", locale, noReading),
                                            mutedText,
                                            primaryText,
                                        )
                                    },
                                    {
                                        CollectorMetric(
                                            stringResource(R.string.beacon_host_metric_power),
                                            formatHostMetric(freshSample?.power, "W", locale, noReading),
                                            mutedText,
                                            primaryText,
                                        )
                                    },
                                ),
                                rowSpacing = 14.dp,
                            )
                            state.lanAddress?.let { lan ->
                                Text(
                                    text = "${stringResource(R.string.beacon_host_lan_label)}: $lan",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = mutedText,
                                )
                            }
                        }
                    }

                    Text(
                        text = stringResource(R.string.beacon_host_collector_screen_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = mutedText,
                    )

                    // The viewport height is the minimum height, so the actions rest at the bottom.
                    Spacer(Modifier.weight(1f))

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (canPair) {
                            FilledTonalButton(
                                onClick = hapticClick(DashFeedback.SPECIAL, onPair),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Icon(OrbitSymbols.Devices, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.size(8.dp))
                                Text(stringResource(R.string.beacon_host_pair_action))
                            }
                        }
                        OutlinedButton(
                            onClick = hapticClick(action = onExit),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(R.string.beacon_host_collector_exit), color = primaryText)
                        }
                    }
                }
            }
        }
    }
}

/** Keeps the active dark palette; a light one is replaced by its dark Monet counterpart. */
@Composable
private fun collectorColorScheme(): ColorScheme {
    val current = MaterialTheme.colorScheme
    val dark = LocalOrbitDark.current
    val context = LocalContext.current
    return remember(current, dark, context) {
        when {
            dark -> current
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> dynamicDarkColorScheme(context)
            else -> darkColorScheme()
        }
    }
}

/** Reads the one-second clock so the rest of the collector view stays still. */
@Composable
private fun CollectorSampleAge(
    state: BeaconUiState,
    clock: State<HostClock>,
    noReading: String,
    labelColor: Color,
    valueColor: Color,
) {
    CollectorMetric(
        label = stringResource(R.string.beacon_host_last_sample_age),
        value = formatHostSampleAge(state.sample, state.stats.lastCollection, clock.value) ?: noReading,
        labelColor = labelColor,
        valueColor = valueColor,
    )
}

@Composable
private fun CollectorMetric(
    label: String,
    value: String,
    labelColor: Color,
    valueColor: Color,
) {
    Column(
        modifier = Modifier.hostReadingSemantics(
            label = label,
            missing = value == stringResource(R.string.beacon_host_no_reading),
        ),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = labelColor)
        Text(value, style = MaterialTheme.typography.titleMedium, color = valueColor)
    }
}

private tailrec fun Context.findComponentActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.findComponentActivity()
    else -> null
}
