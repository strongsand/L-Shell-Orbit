package io.github.strongsand.lshell.beacon

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch

interface BeaconDiscovery {
    fun discover(): Flow<Result<BeaconDevice>>
}

/** NsdManager resolves one service at a time, so the others wait here instead of being dropped. */
internal class NsdResolveQueue<T : Any>(private val maxAttempts: Int = 3) {
    private val waiting = LinkedHashMap<String, T>()
    private val attempts = mutableMapOf<String, Int>()
    private var current: Pair<String, T>? = null

    /** Returns the service to resolve now, or null while another one is in progress. */
    @Synchronized fun offer(name: String, service: T): T? {
        attempts.remove(name) // A new announcement is a new chance.
        if (current?.first == name) return null
        waiting[name] = service
        return if (current == null) advance() else null
    }
    @Synchronized fun remove(name: String) { waiting.remove(name) }
    /** Ends the current one and returns the next. A failure goes to the back, a bounded number of times. */
    @Synchronized fun finished(success: Boolean): T? {
        current?.let { (name, service) ->
            val tries = attempts.merge(name, 1, Int::plus)!!
            if (success) attempts.remove(name) else if (tries < maxAttempts && name !in waiting) waiting[name] = service
        }
        return advance()
    }
    private fun advance(): T? {
        val next = waiting.entries.firstOrNull()?.toPair()
        next?.let { waiting.remove(it.first) }
        current = next
        return next?.second
    }
}

class AndroidNsdBeaconDiscovery(context: Context) : BeaconDiscovery {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(NsdManager::class.java)

    override fun discover(): Flow<Result<BeaconDevice>> = callbackFlow {
        val queue = NsdResolveQueue<NsdServiceInfo>()
        val multicastLock = runCatching {
            appContext.getSystemService(WifiManager::class.java)
                ?.createMulticastLock("lshell-beacon-discovery")
                ?.apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = queue.remove(serviceInfo.serviceName.orEmpty())
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                trySend(Result.failure(BeaconDiscoveryException(errorCode)))
                close()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType?.startsWith(SERVICE_TYPE.removeSuffix(".")) != true) return
                queue.offer(serviceInfo.serviceName.orEmpty(), serviceInfo)?.let(::resolve)
            }
            private fun next(success: Boolean) {
                val service = queue.finished(success) ?: return
                // Another resolver in this phone may be busy; do not spend the attempts at once.
                if (success) resolve(service) else launch { delay(RESOLVE_RETRY_MS); resolve(service) }
            }
            private fun resolve(service: NsdServiceInfo) {
                val result = object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = next(success = false)
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        // Always release the single-flight gate. Some Android NSD implementations
                        // deliver a resolved service without an address; keeping it locked here made
                        // every later service announcement invisible until the screen was reopened.
                        next(success = true)
                        val attributes = info.attributes.mapValues { (_, value) ->
                            value.toString(StandardCharsets.UTF_8)
                        }
                        val host = info.host?.hostAddress ?: return
                        val identity = io.github.strongsand.lshell.beaconprotocol.BeaconProtocol.discovery(attributes)
                        val id = identity.first?.takeIf { it.isNotBlank() }
                            ?: "${info.serviceName}@$host:${info.port}"
                        trySend(Result.success(BeaconDevice(
                            id = id,
                            name = info.serviceName.ifBlank { DEFAULT_HOSTNAME },
                            host = host,
                            port = info.port,
                            firmwareVersion = attributes["fw"] ?: attributes["firmware"] ?: attributes["version"],
                            status = attributes["status"],
                            protocolVersion = (attributes["proto"] ?: attributes["protocol"])?.toIntOrNull(),
                            implementation = if (identity.second) "android" else null
                        )))
                    }
                }
                try {
                    @Suppress("DEPRECATION")
                    manager.resolveService(service, result)
                } catch (_: RuntimeException) { next(success = false) }
            }
        }
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (error: RuntimeException) {
            // The failure is a value for the screen; closing with it would throw in every collector.
            trySend(Result.failure(error))
            close()
        }
        awaitClose {
            runCatching { manager.stopServiceDiscovery(listener) }
            runCatching { if (multicastLock?.isHeld == true) multicastLock.release() }
        }
    }

    private class BeaconDiscoveryException(code: Int) :
        IllegalStateException("NSD error $code")

    companion object {
        private const val RESOLVE_RETRY_MS = 300L
        const val SERVICE_TYPE = "_lshell-beacon._tcp."
        const val DEFAULT_HOSTNAME = "lshell-beacon.local"
    }
}
