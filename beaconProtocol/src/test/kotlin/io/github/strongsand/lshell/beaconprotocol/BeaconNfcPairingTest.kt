package io.github.strongsand.lshell.beaconprotocol

import org.junit.Assert.*
import org.junit.Test

class BeaconNfcPairingTest {
    private val id = "12345678-1234-1234-1234-123456789abc"
    private val pairing = BeaconPairing(id, "ab".repeat(32))
    private val start = 5_000L

    @Test fun onlyOneReadAfterSelectingTheBeaconApplication() {
        val offer = BeaconNfcOffer(pairing, start)
        assertArrayEquals(BeaconNfcPairing.unavailable, offer.respond(BeaconNfcPairing.readCommand, start))
        assertTrue(BeaconNfcPairing.selected(offer.respond(BeaconNfcPairing.selectCommand, start)))
        val response = offer.respond(BeaconNfcPairing.readCommand, start + 1)
        assertEquals(pairing.encode(), BeaconNfcPairing.payload(response, id))
        assertTrue(offer.transferred)
        assertArrayEquals(BeaconNfcPairing.unavailable, offer.respond(BeaconNfcPairing.selectCommand, start + 2))
        assertArrayEquals(BeaconNfcPairing.unavailable, offer.respond(BeaconNfcPairing.readCommand, start + 3))
    }

    @Test fun expirationDismissalAndDisconnectionBlockThePendingRead() {
        val expired = BeaconNfcOffer(pairing, start)
        assertTrue(BeaconNfcPairing.selected(expired.respond(BeaconNfcPairing.selectCommand, start)))
        assertArrayEquals(BeaconNfcPairing.unavailable,
            expired.respond(BeaconNfcPairing.readCommand, start + BeaconNfcPairing.offerDurationMs))
        assertFalse(expired.transferred)
        val active = BeaconNfcOffer(pairing, start)
        active.respond(BeaconNfcPairing.selectCommand, start)
        active.disconnect()
        assertArrayEquals(BeaconNfcPairing.unavailable, active.respond(BeaconNfcPairing.readCommand, start + 1))
        active.close()
        assertArrayEquals(BeaconNfcPairing.unavailable, active.respond(BeaconNfcPairing.selectCommand, start + 2))
    }

    @Test fun readerRejectsUnexpectedDeviceMalformedPayloadAndInvalidStatus() {
        val offer = BeaconNfcOffer(pairing, start)
        offer.respond(BeaconNfcPairing.selectCommand, start)
        val response = offer.respond(BeaconNfcPairing.readCommand, start)
        assertThrows(IllegalArgumentException::class.java) { BeaconNfcPairing.payload(response, "f".repeat(32)) }
        assertThrows(IllegalArgumentException::class.java) {
            BeaconNfcPairing.payload("unrecognized".encodeToByteArray() + BeaconNfcPairing.ok, id)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BeaconNfcPairing.payload(pairing.encode().encodeToByteArray() + BeaconNfcPairing.unavailable, id)
        }
    }
}
