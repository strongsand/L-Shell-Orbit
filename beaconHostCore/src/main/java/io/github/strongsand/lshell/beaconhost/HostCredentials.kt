package io.github.strongsand.lshell.beaconhost

import android.content.Context
import io.github.strongsand.lshell.beaconprotocol.BeaconPairing

/** App-private, excluded from Android backup/transfer. Never exposed by LAN endpoints. */
internal class HostCredentials(context: Context) {
    private val engine = BeaconHostEngine.get(context)

    fun token(): String = engine.loadToken()

    fun pairing(id: String): String = BeaconPairing(id, token()).encode()
}
