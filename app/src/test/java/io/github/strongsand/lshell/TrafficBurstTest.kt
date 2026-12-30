package io.github.strongsand.lshell

import io.github.strongsand.lshell.core.network.grpc.RouterClientInfo
import io.github.strongsand.lshell.core.network.grpc.RouterClientInterface
import io.github.strongsand.lshell.core.network.grpc.RouterClientRole
import org.junit.Assert.*
import org.junit.Test

class TrafficBurstTest {
    private fun trace(vararg rates: Double?): List<TrafficSegment> = rates.mapIndexedNotNull { index, rate ->
        rate?.let { TrafficSegment(index * 1_000L, (index + 1) * 1_000L, it) }
    }

    @Test fun aSpikeAndASingleSparseObservationAreInsufficient() {
        assertTrue(TrafficBurstDetector.detect(trace(0.0, 566.0, 0.0), 3_000, false).isEmpty())
        assertTrue(TrafficBurstDetector.detect(listOf(TrafficSegment(0, 10_000, 400.0)), 10_000, true).isEmpty())
    }

    @Test fun steadyHouseholdTrafficAndRepeatedVideoBufferBurstsAreInsufficient() {
        val normalUse = List(75) { 45.0 + it % 11 }
        val buffering = List(3) { listOf(160.0, 300.0, 200.0, 160.0, 150.0, 130.0, 120.0, 50.0) }.flatten()
        val data = trace(*(normalUse + buffering).toTypedArray())
        assertTrue(TrafficBurstDetector.detect(data, data.last().end, true).isEmpty())
    }

    @Test fun elevatedBackgroundRaisesTheTriggerButSustainedHeavyTrafficStillQualifies() {
        val data = trace(*(List(60) { 50.0 } + List(12) { 110.0 } + List(10) { 220.0 }).toTypedArray())
        val observed = TrafficBurstDetector.detect(data, data.last().end, true).single()
        assertEquals(72_000L, observed.start)
        assertEquals(82_000L, observed.end)
        assertTrue(observed.ongoing)
    }

    @Test fun sustainedTrafficKeepsOriginalPeakAndIncludesShortMeasuredLulls() {
        val data = trace(0.0, 145.0, 165.0, 150.0, 155.0, 160.0, 180.0, 140.0, 145.0,
            1.0, 50.0, 120.0, 50.0, 50.0, 50.0, 50.0)
        val observed = TrafficBurstDetector.detect(data, data.last().end, true).single()
        assertEquals(1_000L, observed.start)
        assertEquals(12_000L, observed.end)
        assertEquals(180.0, observed.peakMbps, 0.0)
        assertEquals(176_375_000.0, observed.estimatedBytes, 0.0)
        assertFalse(observed.ongoing)
    }

    @Test fun missingHistorySeparatesEpisodesAndTheLastFreshOneCanBeOngoing() {
        val fast = List(8) { 250.0 }
        val data = trace(*(fast + listOf(null) + fast).toTypedArray())
        val observed = TrafficBurstDetector.detect(data, 17_000, true)
        assertEquals(listOf(0L, 9_000L), observed.map { it.start })
        assertEquals(listOf(8_000L, 17_000L), observed.map { it.end })
        assertEquals(listOf(false, true), observed.map { it.ongoing })
        assertFalse(TrafficBurstDetector.detect(data, 22_000, true).last().ongoing)
        val interrupted = trace(*(fast.take(4) + listOf(null) + fast.take(4)).toTypedArray())
        assertTrue(TrafficBurstDetector.detect(interrupted, 9_000, true).isEmpty())
    }

    @Test fun aSmallControlledDownloadIsBelowTheConservativeThreshold() {
        val data = trace(3.72, 64.94, 45.19, 52.74, 11.23, 37.67, 23.25, 1.52, 15.40, 12.00, 1.64)
        assertTrue(TrafficBurstDetector.detect(data, 11_000, false).isEmpty())
    }

    private fun client(index: Int, bytes: Long, label: String = "Client $index") = RouterClientInfo(
        label, RouterClientRole.CLIENT, RouterClientInterface.ETHERNET, "", emptyList(),
        "02:00:00:00:00:0$index", null, null, 60L, bytes, 0, active = true
    )

    @Test fun routerIntervalsRejectRestartsMissingCountersAndClockJumps() {
        val base = TrafficRouterReading(10_000, 65_000, listOf(client(1, 1_000_000)))
        val current = TrafficRouterReading(14_000, 69_000, listOf(client(1, 8_000_000)))
        assertEquals(7_000_000.0, TrafficBurstAttribution.compare(base, current)!!.devices.single().bytes, 0.0)
        assertNull(TrafficBurstAttribution.compare(base, current.copy(clients = listOf(client(1, 900)))))
        assertNull(TrafficBurstAttribution.compare(base, current.copy(clients = listOf(client(2, 8_000_000)))))
        assertNull(TrafficBurstAttribution.compare(base, current.copy(wallTime = 18_500)))
        assertNull(TrafficBurstAttribution.compare(base, current.copy(
            clients = listOf(client(1, 8_000_000).copy(sentBytesAvailable = false)))))
    }

    @Test fun overlappingDownloadCanSuggestOneOrTwoDevicesAndRejectWeakEvidence() {
        val down = trace(40.0, 40.0, 40.0, 40.0)
        val up = trace(0.0, 0.0, 0.0, 0.0)
        val burst = TrafficBurst(0, 4_000, 40.0, 20e6, false)
        fun evidence(a: Double, b: Double) = listOf(TrafficCounterWindow(0, 4_000, listOf(
            TrafficClientDelta("one", "PC", a), TrafficClientDelta("two", "Phone", b))))
        assertEquals(listOf("PC"), TrafficBurstAttribution.candidates(burst, down, up, evidence(18e6, 2e6)))
        assertEquals(listOf("PC", "Phone"), TrafficBurstAttribution.candidates(burst, down, up, evidence(12e6, 8e6)))
        assertTrue(TrafficBurstAttribution.candidates(burst, down, up, emptyList()).isEmpty())
        assertTrue(TrafficBurstAttribution.candidates(burst, down, up, evidence(0.0, 0.0)).isEmpty())
        assertTrue(TrafficBurstAttribution.candidates(burst, down, up, evidence(50e6, 2e6)).isEmpty())
        assertTrue(TrafficBurstAttribution.candidates(burst, down, up, evidence(18e6, 2e6)
            .map { it.copy(start = 4_000, end = 8_000) }).isEmpty())
        assertTrue(TrafficBurstAttribution.candidates(burst, down, trace(20.0, 20.0, 20.0, 20.0),
            evidence(18e6, 2e6)).isEmpty())
    }

    @Test fun deviceSuggestionPreferenceIsOptionalAndOnlyForDownloadRecordings() {
        val prior = TrafficSessionMetadata.start("old", 10, "UTC")
        val enabled = TrafficSessionMetadata.start("download", 10, "UTC", identifyDevices = true)
        val energy = TrafficSessionMetadata.start("energy", 10, "UTC", mode = TrafficSessionMode.ENERGY,
            identifyDevices = true)
        for (session in listOf(prior, enabled, energy)) {
            assertEquals(session, TrafficSessionMetadata.decode(TrafficSessionMetadata.encode(listOf(session))).single())
        }
        assertFalse(prior.identifyDevices)
        assertTrue(enabled.identifyDevices)
        assertFalse(energy.identifyDevices)
    }
}
