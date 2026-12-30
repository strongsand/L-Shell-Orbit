package io.github.strongsand.lshell

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.strongsand.lshell.beacon.BeaconDevice
import io.github.strongsand.lshell.beaconprotocol.BeaconNfcPairing
import io.github.strongsand.lshell.sharedui.PairingSymbols
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

@Composable
internal fun BeaconPairingOptions(device: BeaconDevice, onPayload: (String) -> Unit, onQr: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val activity = remember(context) { context.beaconActivity() }
    val adapter = remember(activity) {
        activity?.takeIf { it.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC) }
            ?.let { runCatching { NfcAdapter.getDefaultAdapter(it) }.getOrNull() }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val acceptPayload by rememberUpdatedState(onPayload)
    var listen by remember(device.id) { mutableStateOf(false) }
    LaunchedEffect(activity, adapter, lifecycle, listen, device.id) {
        if (!listen || activity == null || adapter == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (!adapter.isEnabled) {
                listen = false
                return@repeatOnLifecycle
            }
            val open = AtomicBoolean(true)
            val reading = AtomicBoolean(false)
            try {
                adapter.enableReaderMode(activity, { tag ->
                    if (open.get() && reading.compareAndSet(false, true)) {
                        val payload = readNfcPairing(tag, device.id)
                        activity.runOnUiThread {
                            if (payload != null && open.getAndSet(false) && listen) {
                                listen = false
                                acceptPayload(payload)
                            }
                            reading.set(false)
                        }
                    }
                }, NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or
                    NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS, null)
                delay(BeaconNfcPairing.offerDurationMs)
                listen = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                listen = false
            } finally {
                open.set(false)
                runCatching { adapter.disableReaderMode(activity) }
            }
        }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(horizontal = 24.dp).widthIn(max = 260.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PairingOption(PairingSymbols.Qr, stringResource(R.string.beacon_android_scan_action),
                    Modifier.weight(1f), onClick = onQr)
                PairingOption(PairingSymbols.Nfc, stringResource(R.string.beacon_nfc_action),
                    Modifier.weight(1f), enabled = adapter != null, listening = listen, onClick = {
                        if (adapter?.isEnabled == true) listen = !listen
                        else if (activity != null) {
                            runCatching { activity.startActivity(Intent(Settings.ACTION_NFC_SETTINGS)) }
                        }
                    })
            }
        }
    }
}

@Composable
private fun PairingOption(icon: ImageVector, label: String, modifier: Modifier,
    enabled: Boolean = true, listening: Boolean? = null, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick = onClick, enabled = enabled,
        modifier = modifier.aspectRatio(1f).semantics { listening?.let { selected = it } },
        shape = MaterialTheme.shapes.medium,
        color = if (listening == true) colors.primary else colors.surfaceContainer,
        contentColor = when {
            !enabled -> colors.onSurface.copy(alpha = .38f)
            listening == true -> colors.onPrimary
            else -> colors.onSurface
        }) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(icon, label, Modifier.size(36.dp))
        }
    }
}

private fun readNfcPairing(tag: Tag, expectedId: String): String? = runCatching {
    IsoDep.get(tag)?.use { exchange ->
        exchange.connect()
        exchange.timeout = 2_000
        check(BeaconNfcPairing.selected(exchange.transceive(BeaconNfcPairing.selectCommand)))
        BeaconNfcPairing.payload(exchange.transceive(BeaconNfcPairing.readCommand), expectedId)
    }
}.getOrNull()

private tailrec fun Context.beaconActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.beaconActivity()
    else -> null
}
