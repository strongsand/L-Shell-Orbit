package io.github.strongsand.lshell

import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.strongsand.lshell.beacon.BeaconDevice
import io.github.strongsand.lshell.beacon.BeaconErrorCode
import io.github.strongsand.lshell.beacon.BeaconManagementState
import io.github.strongsand.lshell.beacon.BeaconRuntimeStatus
import io.github.strongsand.lshell.beacon.BeaconSettings
import io.github.strongsand.lshell.beacon.BeaconState
import io.github.strongsand.lshell.beacon.BeaconUiEvent
import io.github.strongsand.lshell.beacon.BeaconUiEventKind
import io.github.strongsand.lshell.beaconhost.BackgroundConditions
import io.github.strongsand.lshell.beaconhost.BeaconUiState
import io.github.strongsand.lshell.beaconhost.HostSample
import io.github.strongsand.lshell.beaconhost.HostStats
import io.github.strongsand.lshell.beaconhost.HostTimeState

@Preview(name = "Light", locale = "pt", widthDp = 393, heightDp = 852)
@Preview(name = "Dark", locale = "pt", widthDp = 393, heightDp = 852, uiMode = UI_MODE_NIGHT_YES)
private annotation class BeaconThemes

/** Synthetic presentation only: no repository, engine, DB or network. */
@Composable
private fun Frame(amoled: Boolean = false, content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val theme = if (amoled) OrbitTheme.AMOLED else if (dark) OrbitTheme.DARK else OrbitTheme.LIGHT
    CompositionLocalProvider(LocalExperience provides ExperienceSettings(theme = theme),
        LocalOrbitDark provides dark, LocalOrbitMotion provides false) {
        LShellTheme(darkTheme = dark) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) { content() }
            }
        }
    }
}

private val device = BeaconDevice("preview", "Beacon da sala", "192.168.1.20", 80, firmwareVersion = "0.2.0", implementation = "ESP32")
private fun status() = System.currentTimeMillis().let { now ->
    BeaconRuntimeStatus(device, lastSampleAtMillis = now - 5_000, lastCollectionAtMillis = now - 5_000,
        lastSyncAtMillis = now - 20_000, storageUsedBytes = 420_000, storageCapacityBytes = 1_400_000,
        estimatedRetentionHours = 30, wifiConnected = true, uptimeSeconds = 90_000, dishyAvailable = true,
        pendingRecords = 18, recording = true, oldestSequence = 1, newestSequence = 4_218, recordCount = 4_218,
        lastContactAtMillis = now, bootId = 7, wifiRssi = -51, acknowledgedSequence = 4_200, lastImportedRecords = 60)
}
private fun events() = System.currentTimeMillis().let { now -> listOf(
    BeaconUiEvent(now - 90_000, BeaconUiEventKind.ONLINE), BeaconUiEvent(now - 60_000, BeaconUiEventKind.NEW_COLLECTION),
    BeaconUiEvent(now - 30_000, BeaconUiEventKind.NEW_COLLECTION)) }

@Composable private fun Client(state: BeaconState, amoled: Boolean = false,
    antennas: AntennaState = AntennaState()) = Frame(amoled) {
    BeaconDashboard(state, antennas, events(), {}, {}, {}, {}, {}, {}, {}, {})
}

@BeaconThemes @Composable private fun Loading() = Frame { BeaconLoading() }
@BeaconThemes @Composable private fun NoBeaconChoice() = Frame { BeaconRoleChoice {} }
@BeaconThemes @Composable private fun NoBeaconOnboarding() = Frame { BeaconOnboarding({}, {}, {}) }
@BeaconThemes @Composable private fun Synced() = Client(BeaconState.Recording(status().copy(pendingRecords = 0)))
@BeaconThemes @Composable private fun Syncing() =
    Client(BeaconState.Syncing(status(), processedRecords = 120, totalRecords = 400, acknowledgedPages = 2))
@BeaconThemes @Composable private fun SyncFailed() = Client(BeaconState.Error(BeaconErrorCode.SYNC_FAILED, device = device))
@BeaconThemes @Composable private fun SearchingLan() = Client(BeaconState.DiscoveringLan(device))
@BeaconThemes @Composable private fun Offline() = Client(BeaconState.BeaconOffline(device))
@BeaconThemes @Composable private fun DishUnreachable() =
    Client(BeaconState.DishyUnavailable(status().copy(dishyAvailable = false, recording = false)))
private val unlinked = AntennaState(listOf(AntennaProfile("ut-preview", "Casa", firstSeenMs = 1, lastSeenMs = 2)),
    LegacyHistory(1, listOf(device.id)), loaded = true)
@BeaconThemes @Composable private fun WithoutAntenna() = Client(BeaconState.Recording(status()), antennas = unlinked)
@Preview(name = "AMOLED", locale = "pt", widthDp = 393, uiMode = UI_MODE_NIGHT_YES)
@Composable private fun WithoutAntennaAmoled() = Client(BeaconState.Recording(status()), amoled = true, antennas = unlinked)
@BeaconThemes @Composable private fun BluetoothDenied() = Frame {
    BeaconErrorContent(BeaconErrorCode.BLUETOOTH_PERMISSION_REQUIRED, null, {}, {}, {})
}
@Preview(name = "AMOLED", locale = "pt", widthDp = 393, uiMode = UI_MODE_NIGHT_YES)
@Composable private fun SyncedAmoled() = Client(BeaconState.Recording(status()), amoled = true)
@Preview(name = "Large font, narrow", locale = "es", widthDp = 320, fontScale = 1.8f)
@Composable private fun DishUnreachableLarge() =
    Client(BeaconState.DishyUnavailable(status().copy(dishyAvailable = false, recording = false)))

private fun hostOn(paired: Boolean = true) = BeaconUiState(
    stats = HostStats("preview", enabled = true, records = 12_480, lastCollection = System.currentTimeMillis() - 5_000,
        storageBytes = 3_400_000, pending = 18, paired = paired, timeState = HostTimeState.VERIFIED),
    serviceActive = true, reachable = true, lanAddress = "192.168.1.31:8080",
    sample = HostSample(System.currentTimeMillis() - 5_000, System.currentTimeMillis() - 5_000,
        download = 182.4f, upload = 21.7f, latency = 28f, loss = 0f))

@Composable private fun Host(state: BeaconUiState, conditions: BackgroundConditions = BackgroundConditions(optimized = false)) = Frame {
    BeaconHostContent(state, beaconHostWarnings(state, conditions, charging = false).map {
        BeaconWarningUi(it, "Aviso de exemplo.", BeaconUiAction("Resolver") {})
    }, busy = false, setupIncomplete = !conditions.notifications || !hostStatsLoaded(state), canPair = true,
        onToggle = {}, onPrepare = {}, onPair = {}, onCollectorMode = {}, onDetails = {})
}

@BeaconThemes @Composable private fun HostRecording() = Host(hostOn())
@BeaconThemes @Composable private fun HostNotPaired() = Host(hostOn(paired = false))
@BeaconThemes @Composable private fun HostOff() = Host(BeaconUiState())
@BeaconThemes @Composable private fun HostDishUnreachable() = Host(hostOn().copy(reachable = false, sample = null))
@BeaconThemes @Composable private fun HostNotificationsDenied() =
    Host(hostOn(), BackgroundConditions(notifications = false, optimized = true))

@BeaconThemes @Composable private fun ClientDetails() = Frame {
    BeaconTechnicalDetails(beaconClientTechGroups(BeaconState.Recording(status()), System.currentTimeMillis()), events())
}
@BeaconThemes @Composable private fun HostDetails() = Frame {
    BeaconTechnicalDetails(beaconHostTechGroups(hostOn(), System.currentTimeMillis()), events = null)
}
@BeaconThemes @Composable private fun Settings() = Frame {
    BeaconSettingsPage(showClient = true, hasBeacon = true, initial = BeaconSettings(), onSave = {}, status = status(),
        management = BeaconManagementState(), onSelectMode = {}, onRefreshMode = {},
        host = BeaconHostSettingsUi(true, BackgroundConditions(), false, {}, {}),
        devices = BeaconDeviceActions({}, {}, {}, null, {}, {}), onPower = {}, onForget = {})
}
