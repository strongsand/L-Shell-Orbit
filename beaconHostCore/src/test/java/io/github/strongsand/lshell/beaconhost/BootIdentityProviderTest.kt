package io.github.strongsand.lshell.beaconhost

import org.junit.Assert.*
import org.junit.Test

class BootIdentityProviderTest {
    private val kernelA = "44ee074d-115d-43ca-a29c-2f58de831b31"
    private val kernelB = "f41276c6-c795-482e-bf81-66c3e42635b2"
    private val utc = 1_800_000_000_000L
    private var persisted = PersistedBootGeneration(0, null)
    private fun provider(api: Int = 21, count: () -> Int? = { error("Count unavailable") },
        kernel: () -> String? = { null }) = BootIdentityProvider(api, count, kernel) { elapsed, boot ->
        BootIdentityProvider.fallback(persisted, elapsed, boot).also { persisted = it }
    }
    private fun capture(identity: BootIdentity, wall: Long = utc, elapsed: Long = 10000) =
        HostClockObservation(wall, elapsed, null, identity)
    private fun state(identity: BootIdentity, elapsed: Long = 8000) = HostBootState("A", null, utc-2000, elapsed, identity)

    @Test fun api24UsesOnlyCountAndPreservesGenerationAcrossProcesses() {
        val first = provider(24, { 7 }, { error("Must not read proc") }).identity(10000)
        val second = provider(24, { 7 }).identity(50000)
        assertEquals(BootIdentity.count(7), first); assertEquals(first, second)
        assertEquals("A", HostTimePolicy.generation(state(first), capture(second, elapsed=50000)))
        assertEquals(PersistedBootGeneration(0,null), persisted)
    }
    @Test fun api24MissingOrNegativeCountNeverFallsBackToKernel() {
        val missing = provider(24, { null }, { kernelA }).identity(10000)
        assertFalse(missing.verified)
        assertNull(HostDirectClock.timestamp(HostDirectTime(0,true),capture(missing),0))
        assertFalse(provider(24, { -1 }, { kernelA }).identity(10000).verified)
    }
    @Test fun api21KernelIdentityIsNormalizedHashedAndStrong() {
        val identity = provider(kernel={ "  ${kernelA.uppercase()}\n" }).identity(10000)
        assertEquals(BootIdentitySource.KERNEL_BOOT_ID, identity.source)
        assertEquals(BootIdentityConfidence.STRONG, identity.confidence)
        assertTrue(identity.value!!.matches(Regex("kernel:[0-9a-f]{64}")))
        assertFalse(identity.value!!.contains(kernelA))
        assertEquals(BootIdentityProvider.kernel(kernelA), identity)
    }
    @Test fun kernelIdentitySurvivesProcessDeathAndReusesAnchor() {
        val before = provider(kernel={ kernelA }).identity(10000)
        val after = provider(kernel={ kernelA }).identity(50000)
        val generation = HostTimePolicy.generation(state(before), capture(after,elapsed=50000))
        assertEquals("A", generation)
        assertEquals(utc+40000, HostTimePolicy.resolve(HostTimeAnchor("A",utc,10000),generation,50000))
    }
    @Test fun differentKernelIdRotatesEvenWhenNewUptimeIsLarger() {
        val old = provider(kernel={ kernelA }).identity(10000)
        val now = provider(kernel={ kernelB }).identity(50000)
        assertEquals("B", HostTimePolicy.generation(state(old),capture(now,elapsed=50000)) { "B" })
        assertNull(HostTimePolicy.resolve(HostTimeAnchor("A",utc,8000),"B",50000))
    }
    @Test fun deniedMissingMalformedOrOversizedProcFallsBackWithoutClaimingContinuity() {
        val denied = provider(kernel={ throw SecurityException("Denied") }).identity(10000)
        assertEquals(BootIdentityConfidence.UNVERIFIED,denied.confidence)
        for (raw in listOf(null,"", "broken", "00000000-0000-0000-0000-000000000000", kernelA.repeat(3))) {
            assertFalse(provider(kernel={raw}).identity(12000).verified)
        }
    }
    @Test fun bootBroadcastPersistsEpochBeforeReturningProcessBoundProof() {
        val instance = provider()
        instance.bootCompleted(5000)
        assertEquals(PersistedBootGeneration(1,5000),persisted)
        val identity = instance.identity(6000)
        assertEquals("event:1",identity.value)
        assertEquals(BootIdentityConfidence.PROCESS_BOUND,identity.confidence)
        assertEquals(BootIdentitySource.PERSISTED_BOOT_GENERATION,identity.source)
    }
    @Test fun persistedEpochWithoutCurrentProcessWitnessIsUnverified() {
        val before = provider()
        before.bootCompleted(1000)
        assertTrue(before.identity(2000).verified)
        val after = provider().identity(50000)
        assertEquals(1L,persisted.generation)
        assertEquals(BootIdentityConfidence.UNVERIFIED,after.confidence)
        assertNull(HostTimePolicy.generation(state(before.identity(51000)),capture(after,elapsed=52000)))
    }
    @Test fun elapsedRegressionRotatesFallbackButDoesNotProveCurrentBootIdentity() {
        val instance = provider()
        instance.bootCompleted(5000)
        assertTrue(instance.identity(10000).verified)
        val after = instance.identity(2000)
        assertEquals(2L,persisted.generation)
        assertFalse(after.verified)
    }
    @Test fun elapsedIncreaseAfterMissedBootDoesNotProveContinuity() {
        persisted = PersistedBootGeneration(7,1000)
        val identity = provider().identity(50000)
        assertEquals(7L,persisted.generation)
        assertFalse(identity.verified)
        assertNull(HostTimePolicy.generation(state(BootIdentity.count(7)),capture(identity,elapsed=50000)))
    }
    @Test fun noAnchorBeforeTwoStableReadingsAndNoAnchorAcrossSources() {
        val identity = provider(kernel={kernelA}).identity(10000)
        assertNull(HostTimePolicy.firstAnchor("A",state(identity),capture(identity,wall=1000)))
        assertNotNull(HostTimePolicy.firstAnchor("A",state(identity),capture(identity)))
        assertNull(HostTimePolicy.firstAnchor("A",state(identity),capture(BootIdentity.count(1))))
    }
    @Test fun unverifiedAcceptsOnlyStableCurrentObservationsInsideThisProcess() {
        val identity = provider().identity(10000)
        val clock = HostDirectClock(8000)
        val first = capture(identity, utc,10000)
        assertNull(HostDirectClock.timestamp(clock.observe(first),first,0))
        val current = capture(identity, utc+2000,12000)
        val proof = clock.observe(current)
        assertEquals(utc+2000,HostDirectClock.timestamp(proof,current,0))
        assertEquals(utc+1000,HostDirectClock.timestamp(proof,current,1000))
        assertNull(HostDirectClock.timestamp(proof,current,5000)) // Before process start.
        assertNull(HostDirectClock.timestamp(proof,current,-1))
        assertNull(HostTimePolicy.generation(state(identity),current))
        assertNull(HostTimePolicy.resolve(HostTimeAnchor("old",utc,8000),null,11000))
    }
    @Test fun directWallProofDoesNotSurviveProcessDeathOrClockJump() {
        val identity = provider().identity(10000)
        val clock = HostDirectClock(8000)
        clock.observe(capture(identity, utc,10000))
        val jump = capture(identity,utc+14400000,12000)
        assertNull(HostDirectClock.timestamp(clock.observe(jump),jump,0))
        val next = capture(identity,utc+14402000,14000)
        assertNotNull(HostDirectClock.timestamp(clock.observe(next),next,0))
        assertNull(HostDirectClock.timestamp(HostDirectClock(13000).observe(next),next,0))
    }
    @Test fun invalidElapsedAndGenerationOverflowFailClosed() {
        assertFalse(provider(kernel={kernelA}).identity(-1).verified)
        persisted = PersistedBootGeneration(Long.MAX_VALUE,10000)
        try { provider().bootCompleted(1000); fail("Must reject overflow") }
        catch (_: IllegalStateException) { }
    }
    @Test fun staleCaptureContextCannotLendAnAnchorToUnverifiedIdentity() {
        val stale = HostCaptureTime("old",HostTimeAnchor("old",utc,8000))
        assertNull(stale.timestamp(capture(BootIdentity.UNVERIFIED),1000))
        for (api in 21..23) assertEquals(BootIdentitySource.KERNEL_BOOT_ID,provider(api,kernel={kernelA}).identity(10000).source)
    }
}
