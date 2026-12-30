package io.github.strongsand.lshell.beaconprotocol

/** Short ISO-DEP exchange used only to deliver the existing Android Beacon pairing payload. */
object BeaconNfcPairing {
    // Keep this proprietary AID in sync with the Android Host's HCE XML.
    private val aid = byteArrayOf(0xf0.toByte(), 0x4c, 0x53, 0x48, 0x42, 0x43, 0x4e, 0x01)
    const val offerDurationMs = 60_000L
    internal val ok get() = byteArrayOf(0x90.toByte(), 0)
    internal val unavailable get() = byteArrayOf(0x69, 0x85.toByte())
    internal val unsupported get() = byteArrayOf(0x6d, 0)
    val selectCommand get() = byteArrayOf(0, 0xa4.toByte(), 4, 0, aid.size.toByte()) + aid + byteArrayOf(0)
    val readCommand get() = byteArrayOf(0x80.toByte(), 0x10, 0, 0, 0)

    fun selected(response: ByteArray) = response.contentEquals(ok)

    fun payload(response: ByteArray, expectedId: String): String {
        require(response.size in 3..258 &&
            response[response.size - 2] == 0x90.toByte() && response.last() == 0.toByte())
        val text = response.decodeToString(endIndex = response.size - 2, throwOnInvalidSequence = true)
        BeaconPairing.parse(text).matches(expectedId)
        return text
    }
}

/** One export, valid only during an explicitly opened foreground offer. */
class BeaconNfcOffer(pairing: BeaconPairing, private val startedAt: Long) {
    private var pending: ByteArray? = pairing.encode().encodeToByteArray()
    private var selected = false
    var transferred: Boolean = false
        private set

    fun respond(command: ByteArray, elapsedMs: Long): ByteArray {
        if (elapsedMs - startedAt !in 0L until BeaconNfcPairing.offerDurationMs) close()
        val payload = pending ?: return BeaconNfcPairing.unavailable
        if (command.contentEquals(BeaconNfcPairing.selectCommand)) {
            selected = true
            return BeaconNfcPairing.ok
        }
        if (!command.contentEquals(BeaconNfcPairing.readCommand)) return BeaconNfcPairing.unsupported
        if (!selected) return BeaconNfcPairing.unavailable
        val response = payload + BeaconNfcPairing.ok
        transferred = true
        close()
        return response
    }

    fun disconnect() { selected = false }

    fun close() {
        disconnect()
        pending?.fill(0)
        pending = null
    }
}
