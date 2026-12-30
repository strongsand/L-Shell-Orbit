package io.github.strongsand.lshell.beaconhost

import android.os.BatteryManager
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import io.github.strongsand.lshell.beaconprotocol.BeaconPairing
import org.junit.Assert.*
import org.junit.Test

class HostCompatibilityTest {
    @Test fun legacyChargingStatePreservesChargingAndFullButDoesNotGuessMissing() {
        assertTrue(HostPlatform.chargingStatus(BatteryManager.BATTERY_STATUS_CHARGING))
        assertTrue(HostPlatform.chargingStatus(BatteryManager.BATTERY_STATUS_FULL))
        for (status in listOf(null, -1, BatteryManager.BATTERY_STATUS_UNKNOWN,
            BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING)) {
            assertFalse(HostPlatform.chargingStatus(status))
        }
    }

    @Test fun chargeLimitedToEightyPercentIsStillExternalPower() {
        for (source in listOf(BatteryManager.BATTERY_PLUGGED_AC, BatteryManager.BATTERY_PLUGGED_USB,
            BatteryManager.BATTERY_PLUGGED_WIRELESS)) assertTrue(HostPlatform.externalPower(source))
        assertFalse(HostPlatform.externalPower(0))
        assertFalse(HostPlatform.externalPower(null))
    }

    @Test fun collectionRetriesWithGrowingBoundedWaits() {
        var failures = 0
        val waits = List(9) { failures = HostRetryPolicy.failures(failures, 1_000L); HostRetryPolicy.delayMs(failures) }
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L, 80_000L, 160_000L, 300_000L, 300_000L, 300_000L), waits)
        repeat(50) { failures = HostRetryPolicy.failures(failures, 1_000L) }
        assertEquals(HostRetryPolicy.MAX_DELAY_MS, HostRetryPolicy.delayMs(failures))
        // Hours of normal collection are not part of the same problem.
        assertEquals(5_000L, HostRetryPolicy.delayMs(HostRetryPolicy.failures(failures, 3_600_000L)))
    }

    @Test fun existingQrEncoderRoundTripsBothBeaconIdentitiesWithoutChangingCredentials() {
        val token = "01".repeat(32) // Synthetic fixture, never a real management token.
        for (id in listOf("ab".repeat(16), "12345678-1234-1234-1234-123456789abc")) {
            val text = BeaconPairing(id, token).encode()
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 256, 256)
            val pixels = IntArray(matrix.width * matrix.height) { i ->
                if (matrix[i % matrix.width, i / matrix.width]) 0xff000000.toInt() else 0xffffffff.toInt()
            }
            val decoded = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(
                RGBLuminanceSource(matrix.width, matrix.height, pixels)))).text
            assertEquals(text, decoded)
            val pairing = BeaconPairing.parse(decoded)
            pairing.matches(id)
            assertEquals(token, pairing.token)
        }
    }
}
