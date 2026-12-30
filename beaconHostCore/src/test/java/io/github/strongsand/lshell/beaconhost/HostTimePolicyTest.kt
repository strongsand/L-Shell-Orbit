package io.github.strongsand.lshell.beaconhost

import org.junit.Assert.*
import org.junit.Test
import java.util.TimeZone

class HostTimePolicyTest {
    private val utc = 1_800_000_000_000L
    private fun observation(wall: Long = utc, elapsed: Long = 10_000, boot: Int? = 7) = HostClockObservation(wall, elapsed, boot)
    private fun state(generation: String = "boot-A", wall: Long? = utc - 2_000, elapsed: Long? = 8_000, boot: Int? = 7) =
        HostBootState(generation, boot, wall, elapsed)

    @Test fun validBootConfirmsOnlyAfterTwoConsistentObservations() {
        val first = observation(utc - 2000, 8000)
        val id = HostTimePolicy.generation(null, first) { "boot-A" }
        assertEquals("boot-A", id)
        assertNull(HostTimePolicy.firstAnchor(id!!, null, first))
        val anchor = HostTimePolicy.firstAnchor(id, state(), observation())!!
        assertEquals(utc, HostTimePolicy.resolve(anchor, id, 10000))
    }
    @Test fun invalidWallThenReliableClockRecoversSeveralEarlierSamples() {
        val invalid = state(wall = 1000, elapsed = 8000)
        assertNull(HostTimePolicy.firstAnchor("boot-A", invalid, observation()))
        val anchor = HostTimePolicy.firstAnchor("boot-A", state(wall = utc, elapsed = 10000), observation(utc + 2000,12000))!!
        assertEquals(listOf(utc-9000,utc-8000,utc-7000), listOf(1000L,2000L,3000L).map { HostTimePolicy.resolve(anchor,"boot-A",it) })
    }
    @Test fun ringSamplesKeepTheirAgeInsteadOfSharingOneTimestamp() {
        val anchor = HostTimeAnchor("boot-A", utc, 10000)
        assertEquals(listOf(utc-3000,utc-2000,utc-1000), (3L downTo 1L).map {
            HostTimePolicy.resolve(anchor,"boot-A",HostTimePolicy.sampleElapsed(10000,it*1000))
        })
    }
    @Test fun rebootBeforeAnchorCannotBorrowNextBootTime() {
        val old = state(wall=1000,elapsed=8000)
        assertEquals("boot-B", HostTimePolicy.generation(old, observation(elapsed=5000,boot=8)) { "boot-B" })
        assertNull(HostTimePolicy.resolve(HostTimeAnchor("boot-B",utc,5000),"boot-A",1000))
        assertNull(HostTimePolicy.resolve(null,"boot-A",1000))
    }
    @Test fun processDeathKeepsBootIdentityAndExistingAnchor() {
        val persisted = state()
        assertEquals("boot-A",HostTimePolicy.generation(persisted,observation(elapsed=50000)) { error("Must not rotate") })
        val persistedAnchor = HostTimeAnchor("boot-A",utc,10000)
        assertEquals(utc+40000,HostTimePolicy.resolve(persistedAnchor,"boot-A",50000))
    }
    @Test fun realRebootRotatesEvenWhenNewUptimeExceedsLastSeenUptime() {
        assertEquals("boot-B",HostTimePolicy.generation(state(),observation(elapsed=50000,boot=8)) { "boot-B" })
        assertEquals("boot-B",HostTimePolicy.generation(state(),observation(elapsed=1000)) { "boot-B" })
    }
    @Test fun missingBootIdentityAndMissingElapsedNeverBecomeProof() {
        assertNull(HostTimePolicy.generation(state(),observation(boot=null)))
        assertNull(HostTimePolicy.generation(state(),observation(elapsed=-1)))
        assertNull(HostTimePolicy.resolve(HostTimeAnchor("boot-A",utc,10000),null,1000))
        assertNull(HostTimePolicy.resolve(HostTimeAnchor("boot-A",utc,10000),"boot-A",null))
    }
    @Test fun fourHourManualJumpDoesNotProduceFourHourHistoricalJump() {
        val anchor = HostTimeAnchor("boot-A",utc,10000)
        val capture = observation(utc+4*3600000,12000)
        assertTrue(HostTimePolicy.changed(anchor,capture))
        assertEquals(utc+2000,HostTimePolicy.resolve(anchor,"boot-A",12000))
        assertNull(HostTimePolicy.firstAnchor("boot-A",state(),capture))
        assertEquals(utc,anchor.wall)
    }
    @Test fun correctionBeforeFirstAnchorRequiresAnotherStableObservation() {
        assertNull(HostTimePolicy.firstAnchor("boot-A",state(),observation(utc+3600000,10000)))
        assertNotNull(HostTimePolicy.firstAnchor("boot-A",state(wall=utc+3600000,elapsed=10000),observation(utc+3602000,12000)))
    }
    @Test fun timezoneOnlyChangesPresentation() {
        val original = TimeZone.getDefault()
        try {
            val anchor = HostTimeAnchor("boot-A",utc,10000)
            TimeZone.setDefault(TimeZone.getTimeZone("America/Sao_Paulo"))
            val first = HostTimePolicy.resolve(anchor,"boot-A",5000)
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            assertEquals(first,HostTimePolicy.resolve(anchor,"boot-A",5000))
        } finally { TimeZone.setDefault(original) }
    }
    @Test fun invalidEpochOverflowAndPreBootSamplesStayUnrecoverable() {
        assertNull(HostTimePolicy.resolve(HostTimeAnchor("boot-A",Long.MAX_VALUE,0),"boot-A",1000))
        assertNull(HostTimePolicy.resolve(HostTimeAnchor("boot-A",utc,Long.MIN_VALUE),"boot-A",1000))
        assertNull(HostTimePolicy.resolve(HostTimeAnchor("boot-A",utc,0),"boot-A",Long.MAX_VALUE))
        assertNull(HostTimePolicy.sampleElapsed(500,1000))
        assertNull(HostTimePolicy.legacyAge(Long.MAX_VALUE,Long.MIN_VALUE))
        assertNull(HostTimePolicy.resolve(HostTimeAnchor("boot-A",0,0),"boot-A",1))
    }
    @Test fun legacyRecoveryUsesExistingRingAgeWithoutInventingMetadata() {
        val age = HostTimePolicy.legacyAge(5000,2000)!!
        val effective = HostTimePolicy.sampleElapsed(10000,age)
        val anchor = HostTimeAnchor("old-process-session",utc,20000)
        assertEquals(utc-13000,HostTimePolicy.resolve(anchor,"old-process-session",effective))
        assertNull(HostTimePolicy.resolve(anchor,"other-process-session",effective))
    }
    @Test fun liveFreshnessUsesMonotonicTimeAndKeepsZeroAndMissingDuringClockCorrection() {
        val sample = HostSample(utc,utc,download=0f,upload=null,capturedElapsed=10000)
        assertTrue(HostPolicy.fresh(sample,12000,utc+4*3600000))
        assertFalse(HostPolicy.fresh(sample,30000,utc))
        assertEquals(0f,sample.download); assertNull(sample.upload)
    }
    @Test fun preBootAndUnverifiedUnstableSamplesAreNotPersistedToPoisonHistory() {
        val verifiedCapture = observation(wall = utc, elapsed = 30_000, boot = 7)
        val verifiedWaiting = HostCaptureTime("boot-A", anchor = null)
        val verifiedAnchored = HostCaptureTime("boot-A", HostTimeAnchor("boot-A", utc, 30_000))
        // Pre-boot ring sample (age > capture.elapsed) must never be persisted.
        assertFalse(HostTimePolicy.canPersist(verifiedCapture, verifiedWaiting, 45_000))
        assertFalse(HostTimePolicy.canPersist(verifiedCapture, verifiedAnchored, 45_000))
        // In-boot sample is persisted even before firstAnchor so repairCurrentBoot can confirm it.
        assertTrue(HostTimePolicy.canPersist(verifiedCapture, verifiedWaiting, 5_000))
        assertTrue(HostTimePolicy.canPersist(verifiedCapture, verifiedAnchored, 5_000))

        val unverifiedIdentity = BootIdentity("fallback:1", BootIdentitySource.PERSISTED_BOOT_GENERATION, BootIdentityConfidence.UNVERIFIED)
        val unverifiedCapture = HostClockObservation(utc, 50_000, null, unverifiedIdentity)
        val unstableDirect = HostCaptureTime(null, null, HostDirectTime(processStarted = 40_000, stable = false))
        val stableDirect = HostCaptureTime(null, null, HostDirectTime(processStarted = 40_000, stable = true))
        // Unverified process must not persist unstable or pre-process samples that can never be repaired.
        assertFalse(HostTimePolicy.canPersist(unverifiedCapture, unstableDirect, 1_000))
        assertFalse(HostTimePolicy.canPersist(unverifiedCapture, stableDirect, 15_000))
        assertTrue(HostTimePolicy.canPersist(unverifiedCapture, stableDirect, 5_000))
    }
}
