package io.github.strongsand.lshell.beaconhost

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.nfc.NfcAdapter
import android.nfc.cardemulation.CardEmulation
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import io.github.strongsand.lshell.beaconprotocol.BeaconNfcOffer
import io.github.strongsand.lshell.beaconprotocol.BeaconNfcPairing
import io.github.strongsand.lshell.beaconprotocol.BeaconPairing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * UI-agnostic QR & NFC HCE pairing controller reusable by standalone `:beaconHost` and `:app`.
 * Enables [HostNfcService] only while a foreground pairing offer is active and disables it on exit.
 */
class HostPairingController(
    private val activity: Activity,
    private val lifecycle: Lifecycle,
) {
    private val appContext: Context = activity.applicationContext ?: activity

    private val adapter: NfcAdapter? by lazy {
        if (activity.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION)) {
            runCatching { NfcAdapter.getDefaultAdapter(activity) }.getOrNull()
        } else {
            null
        }
    }

    val nfcSupported: Boolean get() = adapter != null

    val isNfcEnabled: Boolean get() = adapter?.isEnabled == true

    suspend fun generateQrBitmap(beaconId: String, sizePx: Int = DEFAULT_QR_SIZE_PX): Bitmap? =
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = HostCredentials(appContext).pairing(beaconId)
                val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, sizePx, sizePx)
                val pixels = IntArray(sizePx * sizePx) { i ->
                    if (matrix[i % sizePx, i / sizePx]) Color.BLACK else Color.WHITE
                }
                Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888)
            }.getOrNull()
        }

    fun openNfcSettings(): Boolean =
        runCatching { activity.startActivity(Intent(Settings.ACTION_NFC_SETTINGS)) }.isSuccess

    fun setWindowSecure(secure: Boolean) {
        val window = activity.window ?: return
        if (secure) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    suspend fun runNfcOffer(
        beaconId: String,
        availableOnLan: Boolean,
        onSharingChanged: (Boolean) -> Unit,
        onTransferred: () -> Unit = {},
        onPreparingChanged: (Boolean) -> Unit = {},
    ) {
        val nfc = adapter ?: return
        if (!availableOnLan) return
        var started = false
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Reopening the pairing surface or tapping the NFC tile starts one foreground offer.
            if (started || !nfc.isEnabled) return@repeatOnLifecycle
            started = true
            val card = runCatching { CardEmulation.getInstance(nfc) }.getOrNull() ?: return@repeatOnLifecycle
            onPreparingChanged(true)
            val pairing = withContext(Dispatchers.IO) {
                runCatching { BeaconPairing(beaconId, HostCredentials(appContext).token()) }.getOrNull()
            }
            if (pairing == null) {
                onPreparingChanged(false)
                return@repeatOnLifecycle
            }
            val service = ComponentName(appContext, HostNfcService::class.java)
            setNfcServiceEnabled(appContext, true)
            waitForHceRegistration(card, service)
            if (!runCatching { card.setPreferredService(activity, service) }.getOrDefault(false)) {
                setNfcServiceEnabled(appContext, false)
                onPreparingChanged(false)
                return@repeatOnLifecycle
            }
            val transferredSignal = CompletableDeferred<Unit>()
            val offer = BeaconNfcOffer(pairing, SystemClock.elapsedRealtime())
            val session = HostNfcSession.Session(
                offer = offer,
                foreground = { lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) },
                onTransferred = {
                    onSharingChanged(false)
                    onTransferred()
                    transferredSignal.complete(Unit)
                },
            )
            HostNfcSession.active = session
            onPreparingChanged(false)
            onSharingChanged(true)
            try {
                withTimeoutOrNull(BeaconNfcPairing.offerDurationMs) {
                    transferredSignal.await()
                }
                if (transferredSignal.isCompleted) {
                    // Allow HostApduService to finish transmitting the final APDU response.
                    delay(POST_TRANSFER_GRACE_MS)
                }
            } finally {
                offer.close()
                onPreparingChanged(false)
                if (HostNfcSession.active === session) {
                    HostNfcSession.active = null
                    runCatching { card.unsetPreferredService(activity) }
                    setNfcServiceEnabled(appContext, false)
                    onSharingChanged(false)
                }
            }
        }
    }

    private suspend fun waitForHceRegistration(card: CardEmulation, service: ComponentName) {
        val deadline = SystemClock.elapsedRealtime() + HCE_REGISTRATION_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val aids = runCatching {
                card.getAidsForService(service, CardEmulation.CATEGORY_OTHER)
            }.getOrNull()
            if (!aids.isNullOrEmpty()) return
            delay(HCE_POLL_INTERVAL_MS)
        }
    }

    companion object {
        const val DEFAULT_QR_SIZE_PX = 768
        private const val POST_TRANSFER_GRACE_MS = 1_000L
        private const val HCE_REGISTRATION_WAIT_MS = 1_500L
        private const val HCE_POLL_INTERVAL_MS = 100L

        internal fun setNfcServiceEnabled(context: Context, enabled: Boolean) {
            val state = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            runCatching {
                context.packageManager.setComponentEnabledSetting(
                    ComponentName(context, HostNfcService::class.java),
                    state,
                    PackageManager.DONT_KILL_APP,
                )
            }
        }
    }
}
