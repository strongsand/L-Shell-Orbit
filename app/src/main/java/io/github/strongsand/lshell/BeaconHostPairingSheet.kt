package io.github.strongsand.lshell

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import io.github.strongsand.lshell.beaconhost.BeaconHostEngine
import io.github.strongsand.lshell.beaconprotocol.BeaconNfcPairing
import io.github.strongsand.lshell.sharedui.PairingSymbols
import kotlin.math.ceil
import kotlinx.coroutines.delay

/**
 * Material Expressive pairing sheet reusing [HostPairingController] from `:beaconHostCore`.
 * Shows QR + NFC HCE together, 60 s countdown ring, "Preparando NFC…", FLAG_SECURE, and
 * Orbit haptic confirmation when pairing transfers.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BeaconHostPairingSheet(
    activity: ComponentActivity,
    beaconId: String,
    availableOnLan: Boolean,
    onTransferred: () -> Unit,
    onDismiss: () -> Unit,
) {
    val controller = remember(activity) { BeaconHostEngine.get(activity).pairingController(activity) }
    val haptics = rememberDashHaptics()
    val motion = LocalOrbitMotion.current

    var qrBitmap by remember(beaconId) { mutableStateOf<Bitmap?>(null) }
    var qrFailed by remember(beaconId) { mutableStateOf(false) }
    var nfcAttempt by remember { mutableIntStateOf(0) }
    var preparingNfc by remember { mutableStateOf(false) }
    var sharingNfc by remember { mutableStateOf(false) }
    var transferred by remember { mutableStateOf(false) }
    var offerExpired by remember { mutableStateOf(false) }
    var remainingSeconds by remember { mutableIntStateOf((BeaconNfcPairing.offerDurationMs / 1_000L).toInt()) }
    var progress by remember { mutableFloatStateOf(1f) }

    // Apply FLAG_SECURE both to the ModalBottomSheet window and the host Activity window while open.
    DisposableEffect(controller) {
        controller.setWindowSecure(true)
        onDispose { controller.setWindowSecure(false) }
    }

    LaunchedEffect(controller, beaconId) {
        val generated = controller.generateQrBitmap(beaconId)
        qrBitmap = generated
        qrFailed = generated == null
    }

    LaunchedEffect(controller, beaconId, availableOnLan, nfcAttempt) {
        if (!controller.nfcSupported || !availableOnLan) {
            preparingNfc = false
            sharingNfc = false
            return@LaunchedEffect
        }
        transferred = false
        offerExpired = false
        // A cancelled offer cleans up after its replacement starts; ignore its late callbacks.
        val attempt = nfcAttempt
        controller.runNfcOffer(
            beaconId = beaconId,
            availableOnLan = availableOnLan,
            onSharingChanged = { active ->
                if (attempt == nfcAttempt) {
                    sharingNfc = active
                    offerExpired = !active && !transferred
                }
            },
            onTransferred = {
                transferred = true
                offerExpired = false
                haptics.perform(DashFeedback.CONFIRM)
                onTransferred()
            },
            onPreparingChanged = { preparing ->
                if (attempt == nfcAttempt) {
                    preparingNfc = preparing
                    // If Android refuses the service no offer follows; sharing clears this at once otherwise.
                    if (!preparing && !transferred) offerExpired = true
                }
            },
        )
    }

    LaunchedEffect(sharingNfc, nfcAttempt) {
        if (!sharingNfc) {
            progress = if (transferred) 1f else 0f
            return@LaunchedEffect
        }
        val totalMs = BeaconNfcPairing.offerDurationMs.coerceAtLeast(1_000L)
        val started = SystemClock.elapsedRealtime()
        val tickMs = if (motion) 100L else 500L
        while (sharingNfc) {
            val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L)
            val leftMs = (totalMs - elapsed).coerceAtLeast(0L)
            progress = (leftMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
            remainingSeconds = ceil(leftMs / 1_000.0).toInt().coerceAtLeast(0)
            if (leftMs == 0L) break
            delay(tickMs)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = BeaconHostSheetShape,
        scrimColor = MaterialTheme.colorScheme.scrim.copy(alpha = 0.52f),
        properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(R.string.beacon_host_pairing_title),
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { heading() },
            )
            Text(
                text = stringResource(R.string.beacon_host_pairing_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )

            // High-contrast white QR container (standard rounded corners)
            Surface(
                modifier = Modifier
                    .widthIn(max = 248.dp)
                    .fillMaxWidth()
                    .aspectRatio(1f),
                shape = RoundedCornerShape(24.dp),
                color = Color.White,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    val bitmap = qrBitmap
                    if (qrFailed) {
                        Text(
                            text = stringResource(R.string.beacon_host_pairing_qr_error),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.Black,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    } else if (bitmap == null) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(32.dp),
                            color = Color.Black,
                            strokeWidth = 2.5.dp,
                        )
                    } else {
                        Image(
                            bitmap = remember(bitmap) { bitmap.asImageBitmap() },
                            contentDescription = stringResource(R.string.beacon_host_pairing_qr_cd),
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }

            // NFC tile + 60 s progress ring + status
            val nfcSupported = controller.nfcSupported
            val nfcEnabled = controller.isNfcEnabled
            val nfcTileEnabled = nfcSupported && availableOnLan
            val nfcStatusText = when {
                !nfcSupported -> stringResource(R.string.beacon_host_pairing_nfc_unsupported)
                !availableOnLan -> stringResource(R.string.beacon_host_pairing_nfc_waiting_lan)
                transferred -> stringResource(R.string.beacon_host_pairing_nfc_transferred)
                preparingNfc -> stringResource(R.string.beacon_host_pairing_nfc_preparing)
                sharingNfc -> stringResource(R.string.beacon_host_pairing_nfc_active, remainingSeconds)
                !nfcEnabled -> stringResource(R.string.beacon_host_pairing_nfc_off)
                offerExpired -> stringResource(R.string.beacon_host_pairing_nfc_expired)
                else -> stringResource(R.string.beacon_host_pairing_nfc_preparing)
            }
            val tileContainer by animateColorAsState(
                targetValue = when {
                    transferred -> amoledCardColor(healthColors(HealthTone.GOOD).container)
                    sharingNfc -> amoledCardColor(MaterialTheme.colorScheme.primaryContainer)
                    else -> amoledCardColor(MaterialTheme.colorScheme.surfaceContainerLow)
                },
                animationSpec = OrbitMotion.spec(OrbitMotionRole.STATE, motion),
                label = "nfc tile container",
            )
            val tileContent by animateColorAsState(
                targetValue = when {
                    transferred -> amoledCardContent(healthColors(HealthTone.GOOD).foreground)
                    sharingNfc -> amoledCardContent(MaterialTheme.colorScheme.onPrimaryContainer)
                    else -> amoledCardContent(MaterialTheme.colorScheme.onSurface)
                },
                animationSpec = OrbitMotion.spec(OrbitMotionRole.STATE, motion),
                label = "nfc tile content",
            )
            val nfcActionCd = stringResource(R.string.beacon_host_pairing_nfc_action_cd)

            Surface(
                onClick = hapticClick {
                    if (!nfcSupported || !availableOnLan || preparingNfc || sharingNfc) return@hapticClick
                    if (controller.isNfcEnabled) {
                        nfcAttempt++
                    } else {
                        controller.openNfcSettings()
                    }
                },
                enabled = nfcTileEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        selected = sharingNfc
                        contentDescription = "$nfcActionCd: $nfcStatusText"
                        // Announce state changes, not every second of the countdown.
                        if (!sharingNfc) liveRegion = LiveRegionMode.Polite
                    },
                shape = DashDesign.section,
                color = tileContainer,
                contentColor = tileContent,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Box(modifier = Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                        when {
                            preparingNfc -> CircularProgressIndicator(
                                modifier = Modifier.size(52.dp),
                                strokeWidth = 3.dp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            sharingNfc -> CircularProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.size(52.dp),
                                strokeWidth = 3.5.dp,
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = tileContent.copy(alpha = 0.16f),
                            )
                        }
                        Icon(
                            imageVector = if (transferred) OrbitSymbols.CheckCircle else PairingSymbols.Nfc,
                            contentDescription = null,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "NFC",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = nfcStatusText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = tileContent.copy(alpha = 0.85f),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = OrbitSymbols.Security,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.beacon_host_pairing_secure_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
