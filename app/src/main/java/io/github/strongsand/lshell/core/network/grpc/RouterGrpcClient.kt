package io.github.strongsand.lshell.core.network.grpc

import io.github.strongsand.lshell.proto.DeviceGrpcKt
import io.github.strongsand.lshell.proto.DishGetStatusRequest
import io.github.strongsand.lshell.proto.GetDiagnosticsRequest
import io.github.strongsand.lshell.proto.Request
import io.github.strongsand.lshell.proto.RebootRequest
import io.github.strongsand.lshell.proto.WifiClient
import io.github.strongsand.lshell.proto.WifiGetClientsRequest
import io.grpc.okhttp.OkHttpChannelBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

data class RouterClientInfo(
    val name: String,
    val role: RouterClientRole,
    val interfaceKind: RouterClientInterface,
    val ipv4: String,
    val ipv6: List<String>,
    val mac: String,
    val signalDbm: Float?,
    val snrDb: Float?,
    val connectedSeconds: Long,
    val receivedBytes: Long,
    val sentBytes: Long,
    val active: Boolean,
    val receivedBytesAvailable: Boolean = true,
    val sentBytesAvailable: Boolean = true,
    /** Wire value, without inferring which access point serves this client. */
    val reportedRole: Int = 0,
    val reportedInterface: Int = 0
)

data class RouterNetworkInfo(
    val domain: String,
    val ipv4: String,
    val ipv6: List<String>,
    val ethernetClients: Int,
    val wifi24Clients: Int,
    val wifi5Clients: Int
)

data class RouterInfo(
    val id: String,
    val hardware: String,
    val software: String,
    val manufacturedSoftware: String,
    val uptimeSeconds: Long,
    val bootCount: Int,
    val bootReason: RouterBootCause,
    val bootCounts: List<Pair<RouterBootCause, Int>>,
    val wanIpv4: String,
    val wanIpv6: List<String>,
    val pingMs: Float?,
    val dishPingMs: Float?,
    val popPingMs: Float?,
    val alerts: List<RouterAlert>,
    val networks: List<RouterNetworkInfo>,
    val clients: List<RouterClientInfo>,
    val poeInput: RouterPoeReading? = null,
    /** False when the client list was not requested or its request failed; [clients] may be partial. */
    val clientsAvailable: Boolean = true,
    /** False when diagnostics were not requested or failed; an empty list is not "no networks". */
    val networksAvailable: Boolean = true
) { val hasPendingUpdate: Boolean get() = RouterAlert.INSTALL_PENDING in alerts }

class RouterGrpcClient(
    private val host: String = "192.168.1.1",
    private val port: Int = 9000,
    private val timeoutMs: Long = 4_000L,
    private val elapsed: () -> Long = android.os.SystemClock::elapsedRealtime
) {
    /** One endpoint and one sampling interval for comparing raw client counters. */
    internal suspend fun fetchClientCounters(): Result<List<RouterClientInfo>> = withContext(Dispatchers.IO) {
        val channel = OkHttpChannelBuilder.forAddress(host, port).usePlaintext().build()
        try {
            val response = DeviceGrpcKt.DeviceCoroutineStub(channel).withDeadlineAfter(4, TimeUnit.SECONDS)
                .handle(Request.newBuilder().setWifiGetClients(WifiGetClientsRequest.getDefaultInstance()).build())
            check(response.hasWifiGetClients())
            Result.success(response.wifiGetClients.clientsList.map(WifiClient::toRouterClientInfo))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
        finally { channel.shutdownNow() }
    }

    suspend fun reboot(): Result<Unit> = withContext(Dispatchers.IO) {
        val channel = OkHttpChannelBuilder.forAddress(host, port).usePlaintext().build()
        try {
            DeviceGrpcKt.DeviceCoroutineStub(channel).withDeadlineAfter(4, TimeUnit.SECONDS)
                .handle(Request.newBuilder().setReboot(RebootRequest.getDefaultInstance()).build())
            Result.success(Unit)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
        finally { channel.shutdownNow() }
    }

    suspend fun fetch(includeDetails: Boolean = true): Result<RouterInfo> = withContext(Dispatchers.IO) {
        val channel = OkHttpChannelBuilder.forAddress(host, port).usePlaintext().build()
        try {
            // A deadline starts when the stub is created, so each request needs its own.
            suspend fun request(request: Request) = DeviceGrpcKt.DeviceCoroutineStub(channel)
                .withDeadlineAfter(timeoutMs, TimeUnit.MILLISECONDS).handle(request)
            val response = request(
                Request.newBuilder().setGetStatus(DishGetStatusRequest.getDefaultInstance()).build()
            )
            if (!response.hasWifiGetStatus()) {
                return@withContext Result.failure(IllegalStateException("O roteador não retornou dados de estado."))
            }
            val status = response.wifiGetStatus
            // Timestamp the status receipt, not the later clients/diagnostics requests.
            val poeInput = status.poeInputReading(elapsed())
            // `wifi_get_status.clients` can be only a transient subset on some router builds.
            // Always ask the dedicated client endpoint too and merge both snapshots.
            val detailedClients = if (includeDetails) runCatching {
                val answer = request(Request.newBuilder().setWifiGetClients(WifiGetClientsRequest.getDefaultInstance()).build())
                check(answer.hasWifiGetClients())
                answer.wifiGetClients.clientsList
            }.getOrElse { if (it is CancellationException) throw it; null } else null
            val clients = if (includeDetails) status.clientsList + detailedClients.orEmpty() else emptyList()
            val networks = if (includeDetails) runCatching {
                val answer = request(Request.newBuilder().setGetDiagnostics(GetDiagnosticsRequest.getDefaultInstance()).build())
                check(answer.hasWifiGetDiagnostics())
                answer.wifiGetDiagnostics.networksList.map { network ->
                        RouterNetworkInfo(
                            domain = network.domain,
                            ipv4 = network.ipv4,
                            ipv6 = network.ipv6List,
                            ethernetClients = network.clientsEthernet,
                            wifi24Clients = network.clients2Ghz,
                            wifi5Clients = network.clients5Ghz
                        )
                    }
            }.getOrElse { if (it is CancellationException) throw it; null } else null
            val info = status.deviceInfo
            val alerts = status.alerts
            Result.success(RouterInfo(
                id = info.id,
                hardware = info.hardwareVersion,
                software = info.softwareVersion,
                manufacturedSoftware = info.manufacturedVersion,
                uptimeSeconds = status.deviceState.uptimeS,
                bootCount = info.bootcount,
                bootReason = RouterBootCause(info.boot.lastReason),
                bootCounts = info.boot.countByReasonList.map { RouterBootCause(it.key) to it.value },
                wanIpv4 = status.ipv4WanAddress,
                wanIpv6 = status.ipv6WanAddressesList,
                pingMs = status.pingLatencyMs.takeIf { it.isFinite() && it > 0f },
                dishPingMs = status.dishPingLatencyMs.takeIf { it.isFinite() && it > 0f },
                popPingMs = status.popPingLatencyMs.takeIf { it.isFinite() && it > 0f },
                alerts = alerts.toRouterAlerts(),
                networks = networks.orEmpty(),
                poeInput = poeInput,
                clientsAvailable = detailedClients != null,
                networksAvailable = networks != null,
                clients = clients.map(WifiClient::toRouterClientInfo)
                    .groupBy { it.mac.ifBlank { it.ipv4.ifBlank { it.name } } }
                    .map { (_, versions) ->
                        val best = versions.maxWithOrNull(compareBy<RouterClientInfo> { if (it.active) 1 else 0 }
                            .thenBy { it.receivedBytes + it.sentBytes })!!
                        best.copy(
                            receivedBytes = versions.maxOf { it.receivedBytes },
                            sentBytes = versions.maxOf { it.sentBytes },
                            active = versions.any { it.active },
                            receivedBytesAvailable = versions.any { it.receivedBytesAvailable },
                            sentBytesAvailable = versions.any { it.sentBytesAvailable }
                        )
                    }
                    .sortedWith(compareByDescending<RouterClientInfo> { it.active }.thenBy { it.name })
            ))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(Exception("Não foi possível consultar o roteador em $host:$port: ${e.message}", e))
        } finally {
            channel.shutdownNow()
        }
    }
}

internal fun WifiClient.toRouterClientInfo() = RouterClientInfo(
    name = givenName.ifBlank { name },
    role = RouterClientRole.fromWire(role),
    interfaceKind = RouterClientInterface.fromWire(iface),
    ipv4 = ipAddress,
    ipv6 = ipv6AddressesList,
    mac = macAddress,
    signalDbm = signalStrength.takeIf { it.isFinite() && it != 0f },
    snrDb = snr.takeIf { it.isFinite() && it != 0f },
    connectedSeconds = associatedTimeS.toLong().coerceAtLeast(0L),
    receivedBytes = rxStats.bytes.coerceAtLeast(0L),
    sentBytes = txStats.bytes.coerceAtLeast(0L),
    active = active,
    receivedBytesAvailable = hasRxStats() && rxStats.bytes >= 0,
    sentBytesAvailable = hasTxStats() && txStats.bytes >= 0,
    reportedRole = role,
    reportedInterface = iface
)
