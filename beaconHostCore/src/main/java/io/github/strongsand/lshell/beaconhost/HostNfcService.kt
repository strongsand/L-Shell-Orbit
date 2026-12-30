package io.github.strongsand.lshell.beaconhost

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.os.SystemClock
import io.github.strongsand.lshell.beaconprotocol.BeaconNfcOffer

/** Both the foreground screen and Android's HCE callbacks use the main thread. */
internal object HostNfcSession {
    var active: Session? = null

    class Session(
        val offer: BeaconNfcOffer,
        val foreground: () -> Boolean,
        val onTransferred: () -> Unit,
    )
}

class HostNfcService : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray, extras: Bundle?): ByteArray {
        val session = HostNfcSession.active
        if (session == null || !session.foreground()) return byteArrayOf(0x69, 0x85.toByte())
        val sent = session.offer.transferred
        val response = session.offer.respond(commandApdu, SystemClock.elapsedRealtime())
        if (!sent && session.offer.transferred) session.onTransferred()
        return response
    }

    override fun onDeactivated(reason: Int) {
        HostNfcSession.active?.offer?.disconnect()
    }
}
