package io.github.strongsand.lshell.core.data

import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.net.ServerSocket
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class OfflineBackoffTest {
    @Test fun `the wait grows while offline and returns to normal with an answer`() {
        assertEquals(listOf(2_000L, 2_000L, 2_000L, 4_000L, 8_000L, 15_000L, 15_000L, 15_000L),
            (0..7).map { OfflineBackoff.waitMs(2_000L, it) })
        assertEquals(15_000L, OfflineBackoff.waitMs(1_000L, Int.MAX_VALUE))
    }

    @Test fun `a slow monitor is never made faster nor slower`() {
        (0..20).forEach { assertEquals(60_000L, OfflineBackoff.waitMs(60_000L, it)) }
    }

    @Test fun `a returning network is asked at once instead of after the wait`() = runBlocking {
        val connections = AtomicInteger()
        // Accepts and hangs up: a dish that does not answer, without waiting for a deadline.
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            runCatching { while (true) { server.accept().close(); connections.incrementAndGet() } }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repository = DishyRepository(DishyGrpcClient("127.0.0.1", server.localPort, 1_000L), scope)
        try {
            repository.startMonitoring(60_000L)
            withTimeout(10_000L) { repository.telemetryFlow.first { !it.isOnline && it.errorMessage != "Aguardando primeira leitura..." } }
            delay(300L)
            val before = connections.get()
            assertTrue(before > 0)
            repository.retryNow()
            withTimeout(10_000L) { while (connections.get() == before) delay(20L) }
        } finally { repository.close(); scope.cancel(); server.close() }
    }

    @Test fun `parallel first requests share one channel and reconnecting opens another`() {
        val create = DishyGrpcClient::class.java.getDeclaredMethod("getOrCreateChannel").apply { isAccessible = true }
        repeat(20) {
            DishyGrpcClient("127.0.0.1", 9).use { client ->
                val channels = Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<Any, Boolean>()))
                val start = CountDownLatch(1)
                val threads = List(8) { thread { start.await(); channels += create.invoke(client) } }
                start.countDown()
                threads.forEach { it.join() }
                assertEquals(1, channels.size)
                client.reconnect()
                assertFalse(create.invoke(client) in channels)
            }
        }
    }
}
