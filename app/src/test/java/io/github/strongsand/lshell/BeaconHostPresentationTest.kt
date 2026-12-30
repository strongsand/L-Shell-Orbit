package io.github.strongsand.lshell

import io.github.strongsand.lshell.beaconhost.BeaconUiState
import io.github.strongsand.lshell.beaconhost.HostSample
import io.github.strongsand.lshell.beaconhost.HostStats
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BeaconHostPresentationTest {
    private val sample = HostSample(timestamp = 1_000_000L, capturedAt = 1_000_000L, download = 0f, capturedElapsed = 50_000L)
    private val active = BeaconUiState(
        stats = HostStats(beaconId = "id", enabled = true), serviceActive = true, reachable = true, sample = sample)

    @Test fun refusedStartIsStoppedInsteadOfStartingForever() {
        val refused = BeaconUiState(stats = HostStats(beaconId = "id", enabled = true, startIssue = 1))
        assertEquals(BeaconHostVisualState.STOPPED, resolveHostVisualState(refused))
        assertEquals(BeaconHostVisualState.STARTING,
            resolveHostVisualState(refused.copy(stats = refused.stats.copy(startIssue = 0))))
        assertEquals(BeaconHostVisualState.COLLECTING, resolveHostVisualState(active))
    }

    @Test fun unopenedDatabaseHasNoCounters() {
        assertFalse(hostStatsLoaded(BeaconUiState()))
        assertTrue(hostStatsLoaded(active))
    }

    @Test fun sampleIsLiveOnlyWhileFreshReachableAndRunning() {
        assertNotNull(freshHostSample(active, HostClock(50_000L, 1_000_000L)))
        assertNull(freshHostSample(active, HostClock(65_001L, 1_015_001L)))
        assertNull(freshHostSample(active.copy(reachable = false), HostClock(50_000L, 1_000_000L)))
        assertNull(freshHostSample(active.copy(serviceActive = false), HostClock(50_000L, 1_000_000L)))
    }

    @Test fun ageIsMissingWhenItCannotBeProven() {
        assertEquals(4_000L, hostSampleAgeMs(sample, null, HostClock(54_000L, 0L)))
        assertEquals(7_000L, hostSampleAgeMs(null, 1_000_000L, HostClock(0L, 1_007_000L)))
        assertNull(hostSampleAgeMs(null, 1_000_000L, HostClock(0L, 999_999L)))
        assertNull(hostSampleAgeMs(null, null, HostClock(1L, 1L)))
    }

    @Test fun measuredZeroStaysDistinctFromMissing() {
        assertEquals("0 Mbps", formatHostMetric(0f, "Mbps", Locale.US, "—"))
        assertEquals("—", formatHostMetric(null, "Mbps", Locale.US, "—"))
        assertEquals("—", formatHostMetric(Float.NaN, "Mbps", Locale.US, "—"))
    }
}
