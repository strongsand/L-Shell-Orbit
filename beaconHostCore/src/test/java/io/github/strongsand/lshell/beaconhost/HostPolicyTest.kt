package io.github.strongsand.lshell.beaconhost

import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import org.junit.Assert.*
import org.junit.Test

class HostPolicyTest {
    private val status = DishObservation("CONNECTED", 100L, 2)
    private val history = DishyGrpcClient.HistoryReading(4,
        downloadMbps = listOf(8f, 0f, Float.NaN, 3f), uploadMbps = emptyList(),
        latencyMs = listOf(0f, 10f, 20f, 30f), dropPercent = listOf(0f, 100f, 0f, 0f),
        powerWatts = listOf(0f, 30f, 40f, 50f), signal = emptyList())

    @Test fun independentArraysPreserveMissingAndActualZero() {
        val samples = HostPolicy.project(history, status, 10_000, 0)
        assertEquals(4, samples.size)
        assertNull(samples[2].download)
        assertEquals(0f, samples[1].download)
        assertEquals(0f, samples[0].latency)
        assertEquals(0f, samples[0].power)
        assertTrue(samples.all { it.upload == null && it.signal == null })
        assertNull(samples.first().connectivity)
        assertEquals("CONNECTED", samples.last().connectivity)
    }
    @Test fun persistedCounterDoesNotReplayAndUnchangedValuesRemainSeparateSamples() {
        assertTrue(HostPolicy.project(history, status, 10_000, 4).isEmpty())
        val samples = HostPolicy.project(history.copy(downloadMbps = List(4) { 0f }), status, 10_000, 1)
        assertEquals(listOf(1L, 2L, 3L), samples.map { it.counter })
        assertEquals(listOf(7_000L, 8_000L, 9_000L), samples.map { it.timestamp })
        assertEquals(3, samples.size)
    }
    @Test fun counterOrUptimeResetStartsNewLocalGenerationWithoutProtocolAnchors() {
        val old = DishCursor(100, 200, 2)
        assertFalse(HostPolicy.newGeneration(old, 101, DishObservation("CONNECTED", 201, 2)))
        assertTrue(HostPolicy.newGeneration(old, 5, status))
        assertTrue(HostPolicy.newGeneration(old, 101, status.copy(uptime = 1)))
        assertTrue(HostPolicy.newGeneration(old, 101, status.copy(uptime = 201, bootCount = 3)))
        assertFalse(HostPolicy.newGeneration(DishCursor(null, null, null), 4, status))
    }
    @Test fun firstStartIsBoundedAndRetentionIsThirtyDays() {
        assertEquals(listOf(3L), HostPolicy.project(history, status, 10_000, null).map { it.counter })
        assertEquals(1_000L, HostPolicy.cutoff(30L * 86_400_000 + 1_000))
        assertEquals(2_000L, HostPolicy.cutoff(2L * 86_400_000 + 2_000, 2))
        assertTrue(HostPolicy.project(history.copy(current = 0), status, 10_000, null).isEmpty())
    }
}
