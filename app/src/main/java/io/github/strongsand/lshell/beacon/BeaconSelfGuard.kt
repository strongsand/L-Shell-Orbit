package io.github.strongsand.lshell.beacon

import android.content.Context
import io.github.strongsand.lshell.beaconhost.BeaconHostEngine
import java.net.InetAddress
import java.net.NetworkInterface

enum class BeaconSelfMatchReason {
    SAME_BEACON_ID,
    LOCAL_INTERFACE_ADDRESS,
}

data class BeaconSelfCheck(
    val isSelf: Boolean,
    val reason: BeaconSelfMatchReason? = null,
) {
    companion object {
        val ALLOWED = BeaconSelfCheck(isSelf = false, reason = null)
    }
}

class SelfBeaconPairingException(
    val reason: BeaconSelfMatchReason,
) : IllegalArgumentException("Self-pairing or self-sync with local Beacon host is blocked ($reason).")

/**
 * Pure guard preventing Orbit from pairing with or syncing from a Beacon collector running on this
 * same device (either the embedded host engine or the standalone `:beaconHost` APK).
 *
 * Uses [BeaconHostEngine.localBeaconIdOrNull] so checking never creates `beacon-host.db`.
 */
class BeaconSelfGuard(
    private val localBeaconIdProvider: () -> String?,
    private val localAddressesProvider: () -> Set<String> = { discoverLocalInterfaceAddresses() },
) {
    fun check(beaconId: String?, host: String?): BeaconSelfCheck {
        val normalizedId = beaconId?.trim()?.takeIf { it.isNotEmpty() }
        val localId = runCatching { localBeaconIdProvider()?.trim()?.takeIf { it.isNotEmpty() } }.getOrNull()
        if (normalizedId != null && localId != null && normalizedId.equals(localId, ignoreCase = true)) {
            return BeaconSelfCheck(isSelf = true, reason = BeaconSelfMatchReason.SAME_BEACON_ID)
        }
        val normalizedHost = normalizeHost(host)
        if (normalizedHost != null) {
            if (isLoopbackHost(normalizedHost)) {
                return BeaconSelfCheck(isSelf = true, reason = BeaconSelfMatchReason.LOCAL_INTERFACE_ADDRESS)
            }
            val localAddresses = runCatching { localAddressesProvider() }.getOrDefault(emptySet())
                .mapNotNull(::normalizeHost)
                .toSet()
            if (normalizedHost in localAddresses) {
                return BeaconSelfCheck(isSelf = true, reason = BeaconSelfMatchReason.LOCAL_INTERFACE_ADDRESS)
            }
        }
        return BeaconSelfCheck.ALLOWED
    }

    fun check(device: BeaconDevice): BeaconSelfCheck = check(device.id, device.host)

    fun isSelf(device: BeaconDevice): Boolean = check(device).isSelf

    fun requireRemote(beaconId: String?, host: String?) {
        val result = check(beaconId, host)
        if (result.isSelf) {
            throw SelfBeaconPairingException(result.reason ?: BeaconSelfMatchReason.SAME_BEACON_ID)
        }
    }

    fun requireRemote(device: BeaconDevice) = requireRemote(device.id, device.host)

    companion object {
        fun forContext(context: Context): BeaconSelfGuard {
            val app = context.applicationContext ?: context
            return BeaconSelfGuard(
                localBeaconIdProvider = { BeaconHostEngine.get(app).localBeaconIdOrNull() },
                localAddressesProvider = { discoverLocalInterfaceAddresses() },
            )
        }

        /**
         * Normalizes IPv4, IPv6 (with optional brackets and `%scope` suffix) and hostnames.
         * Avoids DNS resolution on hostnames by invoking [InetAddress.getByName] only for IP literals.
         */
        internal fun normalizeHost(raw: String?): String? {
            var value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (value.startsWith("[") && value.endsWith("]")) {
                value = value.substring(1, value.length - 1)
            }
            val zoneIdx = value.indexOf('%')
            if (zoneIdx > 0) value = value.substring(0, zoneIdx)
            if (value.isEmpty()) return null
            if (looksLikeNumericIp(value)) {
                runCatching { InetAddress.getByName(value).hostAddress }
                    .getOrNull()
                    ?.let { canonical ->
                        val stripped = canonical.indexOf('%').let { idx ->
                            if (idx > 0) canonical.substring(0, idx) else canonical
                        }
                        return stripped.lowercase()
                    }
            }
            return value.lowercase().trimEnd('.')
        }

        private fun looksLikeNumericIp(host: String): Boolean {
            if (':' in host) {
                return host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
            }
            val parts = host.split('.')
            return parts.size == 4 && parts.all { part ->
                part.length in 1..3 && part.all { it in '0'..'9' } && part.toInt() <= 255
            }
        }

        private fun isLoopbackHost(normalized: String): Boolean =
            normalized == "localhost" ||
                // Connecting to the wildcard address also reaches this device.
                normalized == "0.0.0.0" ||
                normalized == "::" ||
                normalized == "0:0:0:0:0:0:0:0" ||
                normalized == "::1" ||
                normalized == "0:0:0:0:0:0:0:1" ||
                normalized.startsWith("127.")

        internal fun discoverLocalInterfaceAddresses(): Set<String> = runCatching {
            val result = linkedSetOf<String>()
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching emptySet()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    normalizeHost(addr.hostAddress)?.let(result::add)
                }
            }
            result
        }.getOrDefault(emptySet())
    }
}
