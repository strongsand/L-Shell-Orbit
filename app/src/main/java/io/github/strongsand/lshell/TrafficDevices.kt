package io.github.strongsand.lshell

import io.github.strongsand.lshell.core.network.grpc.RouterClientInfo
import io.github.strongsand.lshell.core.network.grpc.RouterInfo

internal fun trafficClientKey(client: RouterClientInfo) =
    client.mac.ifBlank { client.ipv4.ifBlank { client.name + "|" + client.reportedInterface } }

internal fun retainTrafficClients(previous: List<RouterClientInfo>, current: List<RouterClientInfo>,
    preserveByteHighWater: Boolean = false, absentIsInactive: Boolean = true): List<RouterClientInfo> {
    val keys = current.mapTo(mutableSetOf()) { trafficClientKey(it) }
    // The Router screen historically keeps high-water counters; traffic accounting accepts resets.
    val refreshed = if (preserveByteHighWater) {
        val previousByKey = previous.associateBy(::trafficClientKey)
        current.map { client ->
            val old = previousByKey[trafficClientKey(client)]
            client.copy(receivedBytes = maxOf(client.receivedBytes, old?.receivedBytes ?: 0L),
                sentBytes = maxOf(client.sentBytes, old?.sentBytes ?: 0L))
        }
    } else current
    return refreshed + previous.filter { trafficClientKey(it) !in keys }.map { if (absentIsInactive) it.copy(active = false) else it }
}

/** Apply the same Router display policy to polls and manual update checks. */
internal fun retainRouterSnapshot(previous: RouterInfo?, fresh: RouterInfo): RouterInfo = fresh.copy(
    // Without a complete list, a client that is absent has not been reported as disconnected.
    clients = retainTrafficClients(previous?.clients.orEmpty(), fresh.clients, preserveByteHighWater = true,
        absentIsInactive = fresh.clientsAvailable)
        .sortedWith(compareByDescending<RouterClientInfo> { it.active }.thenBy { it.name }),
    networks = if (fresh.networksAvailable) fresh.networks else previous?.networks.orEmpty())

internal fun trafficClientBytes(client: RouterClientInfo, metric: TrafficMetric): Long? = when (metric) {
    TrafficMetric.DOWNLOAD -> client.receivedBytes.takeIf { client.receivedBytesAvailable }
    TrafficMetric.UPLOAD -> client.sentBytes.takeIf { client.sentBytesAvailable }
    else -> null
}
