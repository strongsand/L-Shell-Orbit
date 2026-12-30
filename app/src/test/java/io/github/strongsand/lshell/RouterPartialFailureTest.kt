package io.github.strongsand.lshell

import io.github.strongsand.lshell.core.network.grpc.RouterGrpcClient
import io.github.strongsand.lshell.core.network.grpc.RouterInfo
import io.github.strongsand.lshell.proto.*
import io.grpc.InsecureServerCredentials
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.okhttp.OkHttpServerBuilder
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Real gRPC over loopback: one failed request must not turn into an empty network. */
class RouterPartialFailureTest {
    private fun client(name: String) = WifiClient.newBuilder().setName(name).setMacAddress(name).setActive(true).build()
    private fun status(vararg clients: String) = Response.newBuilder().setWifiGetStatus(
        WifiGetStatusResponse.newBuilder().addAllClients(clients.map(::client))).build()
    private fun clients(vararg clients: String) = Response.newBuilder().setWifiGetClients(
        WifiGetClientsResponse.newBuilder().addAllClients(clients.map(::client))).build()
    private val diagnostics = Response.newBuilder().setWifiGetDiagnostics(WifiGetDiagnosticsResponse.newBuilder()
        .addNetworks(WifiGetDiagnosticsResponse.Network.newBuilder().setDomain("lan"))).build()

    private fun fetch(timeoutMs: Long = 4_000L, details: Boolean = true, answer: suspend (Request) -> Response): RouterInfo {
        val server = OkHttpServerBuilder.forPort(0, InsecureServerCredentials.create())
            .addService(object : DeviceGrpcKt.DeviceCoroutineImplBase() {
                override suspend fun handle(request: Request) = answer(request)
            }).build().start()
        return try { runBlocking { RouterGrpcClient("127.0.0.1", server.port, timeoutMs) { 1L }.fetch(details).getOrThrow() } }
        finally { server.shutdownNow() }
    }
    private fun unavailable(): Nothing = throw StatusException(Status.UNAVAILABLE)

    @Test fun failedClientAndDiagnosticRequestsAreReportedAsUnavailable() {
        val info = fetch { if (it.hasGetStatus()) status() else unavailable() }
        assertTrue(info.clients.isEmpty())
        assertFalse(info.clientsAvailable)
        assertFalse(info.networksAvailable)
    }

    @Test fun anAnsweredEmptyListIsStillARealAnswer() {
        val info = fetch { when { it.hasGetStatus() -> status(); it.hasWifiGetClients() -> clients(); else -> diagnostics } }
        assertTrue(info.clientsAvailable && info.networksAvailable)
        assertEquals("lan", info.networks.single().domain)
    }

    @Test fun anUnexpectedAnswerIsNotAnEmptyList() {
        val info = fetch { if (it.hasGetStatus()) status("a") else Response.getDefaultInstance() }
        assertEquals(1, info.clients.size)
        assertFalse(info.clientsAvailable || info.networksAvailable)
    }

    @Test fun everyRequestHasItsOwnDeadline() {
        // Together they exceed the limit of a single request.
        val info = fetch(timeoutMs = 2_000L) {
            delay(900)
            when { it.hasGetStatus() -> status(); it.hasWifiGetClients() -> clients("a"); else -> diagnostics }
        }
        assertEquals(1, info.clients.size)
        assertTrue(info.clientsAvailable && info.networksAvailable)
    }

    @Test fun aPartialAnswerKeepsKnownDevicesAndNetworksWithoutMarkingThemDisconnected() {
        val complete = fetch { when { it.hasGetStatus() -> status(); it.hasWifiGetClients() -> clients("a", "b"); else -> diagnostics } }
        val partial = fetch { if (it.hasGetStatus()) status("a") else unavailable() }
        val shown = retainRouterSnapshot(complete, partial)
        assertEquals(listOf("a", "b"), shown.clients.map { it.name })
        assertTrue(shown.clients.all { it.active })
        assertEquals(complete.networks, shown.networks)
        assertFalse(shown.clientsAvailable)
        // Once the full list arrives, an absent device is really absent.
        val later = retainRouterSnapshot(shown, complete.copy(clients = complete.clients.take(1)))
        assertEquals(listOf(true, false), later.clients.map { it.active })
    }
}
