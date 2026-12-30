package io.github.strongsand.lshell.beaconhost

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import io.github.strongsand.lshell.beaconprotocol.BeaconProtocol
import io.github.strongsand.lshell.beaconprotocol.LanHttpServer
import java.net.Inet4Address

/** Bound to the Wi-Fi/Ethernet address, never 0.0.0.0 or the mobile-data interface. */
internal class HostLanRuntime(private val engine: BeaconHostEngine) : AutoCloseable {
    private val context = engine.context
    private val connectivity = HostPlatform.service(context, ConnectivityManager::class.java)
    private val nsd = HostPlatform.service(context, NsdManager::class.java)
    // Needs the pairing token. While the Keystore cannot answer, collection goes on and this is retried.
    private val api by lazy { HostApi.create(engine) }
    private var server: LanHttpServer? = null
    private var address: String? = null
    private var listener: NsdManager.RegistrationListener? = null
    private var multicast: WifiManager.MulticastLock? = null
    @Volatile private var registrationFailed = false
    private var nextAttempt = 0L
    fun refresh() {
        val local = connectivity.allNetworks.firstNotNullOfOrNull { network ->
            val caps = connectivity.getNetworkCapabilities(network)
            if (caps == null || (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) null
            else connectivity.getLinkProperties(network)?.linkAddresses?.map { it.address }
                ?.filterIsInstance<Inet4Address>()?.firstOrNull { it.isSiteLocalAddress || it.isLinkLocalAddress }
        }
        if (local?.hostAddress == address && !registrationFailed) return
        if (local != null && android.os.SystemClock.elapsedRealtime() < nextAttempt) return
        close()
        if (local == null) return
        nextAttempt = android.os.SystemClock.elapsedRealtime() + 30_000L
        try {
            val http = LanHttpServer(local, api::handle)
            server = http; address = local.hostAddress; registrationFailed = false
            val id = engine.store.stats().beaconId
            val advertisement = BeaconProtocol.advertisement(id, http.port)
            val info = NsdServiceInfo().apply {
                serviceName = advertisement.name; serviceType = advertisement.type; port = advertisement.port
                advertisement.attributes.forEach { (key, value) -> setAttribute(key, value) }
            }
            multicast = androidx.core.content.ContextCompat.getSystemService(context, WifiManager::class.java)?.createMulticastLock("beacon-advertising")
                ?.apply { setReferenceCounted(false); acquire() }
            val registration = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    if (listener === this) engine.lan("${local.hostAddress}:${http.port}", false)
                }
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    if (listener === this) { registrationFailed = true; engine.lan(null, true) }
                }
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            }
            listener = registration
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration)
        } catch (_: Exception) { close(); registrationFailed = true; engine.lan(null, true) }
    }
    override fun close() {
        val previous = listener; listener = null
        previous?.let { runCatching { nsd.unregisterService(it) } }
        multicast?.let { runCatching { if (it.isHeld) it.release() } }; multicast = null
        server?.close(); server = null; address = null
        engine.lan(null, false)
    }
}
