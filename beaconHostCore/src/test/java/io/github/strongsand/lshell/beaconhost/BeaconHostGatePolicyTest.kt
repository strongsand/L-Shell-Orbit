package io.github.strongsand.lshell.beaconhost

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BeaconHostGatePolicyTest {

    @Test
    fun noDbSelfDisablesWithoutEverTouchingStore() {
        val bootAction = BeaconHostGatePolicy.decideBootAction(
            action = Intent.ACTION_BOOT_COMPLETED,
            dbExists = false,
            isEnabled = { error("Store must not be accessed when DB does not exist") },
        )
        assertEquals(BeaconHostGatePolicy.BootAction.SELF_DISABLE_NO_DB, bootAction)

        val replaceAction = BeaconHostGatePolicy.decideBootAction(
            action = Intent.ACTION_MY_PACKAGE_REPLACED,
            dbExists = false,
            isEnabled = { error("Store must not be accessed when DB does not exist") },
        )
        assertEquals(BeaconHostGatePolicy.BootAction.SELF_DISABLE_NO_DB, replaceAction)
    }

    @Test
    fun unknownActionIsIgnoredWithoutTouchingStore() {
        val action = BeaconHostGatePolicy.decideBootAction(
            action = "android.intent.action.TIME_SET",
            dbExists = true,
            isEnabled = { error("Store must not be accessed for unrelated actions") },
        )
        assertEquals(BeaconHostGatePolicy.BootAction.IGNORE_ACTION, action)
        assertEquals(
            BeaconHostGatePolicy.BootAction.IGNORE_ACTION,
            BeaconHostGatePolicy.decideBootAction(null, dbExists = true) { true },
        )
    }

    @Test
    fun bootCompletedWithExistingDbFollowsEnabledFlag() {
        assertEquals(
            BeaconHostGatePolicy.BootAction.RECORD_BOOT_AND_START,
            BeaconHostGatePolicy.decideBootAction(Intent.ACTION_BOOT_COMPLETED, dbExists = true) { true },
        )
        assertEquals(
            BeaconHostGatePolicy.BootAction.RECORD_BOOT_ONLY,
            BeaconHostGatePolicy.decideBootAction(Intent.ACTION_BOOT_COMPLETED, dbExists = true) { false },
        )
    }

    @Test
    fun packageReplacedDoesNotRecordBootAndStartsOnlyIfEnabled() {
        assertEquals(
            BeaconHostGatePolicy.BootAction.START_ONLY,
            BeaconHostGatePolicy.decideBootAction(Intent.ACTION_MY_PACKAGE_REPLACED, dbExists = true) { true },
        )
        assertEquals(
            BeaconHostGatePolicy.BootAction.NO_OP,
            BeaconHostGatePolicy.decideBootAction(Intent.ACTION_MY_PACKAGE_REPLACED, dbExists = true) { false },
        )
    }

    @Test
    fun desiredBootReceiverStateRespectsEmbeddedZeroOverheadAndStandaloneDefault() {
        // Embedded Orbit (defaultBootEnabled = false): disabled when DB absent (never touches store).
        assertEquals(
            BeaconHostGatePolicy.ComponentDesiredState.DISABLE,
            BeaconHostGatePolicy.desiredBootReceiverState(
                dbExists = false,
                isEnabled = { error("Store must not be accessed when DB does not exist") },
                defaultBootEnabled = false,
            ),
        )
        assertEquals(
            BeaconHostGatePolicy.ComponentDesiredState.DISABLE,
            BeaconHostGatePolicy.desiredBootReceiverState(
                dbExists = true,
                isEnabled = { false },
                defaultBootEnabled = false,
            ),
        )
        assertEquals(
            BeaconHostGatePolicy.ComponentDesiredState.ENABLE,
            BeaconHostGatePolicy.desiredBootReceiverState(
                dbExists = true,
                isEnabled = { true },
                defaultBootEnabled = false,
            ),
        )

        // Standalone :beaconHost (defaultBootEnabled = true): always enabled without touching store.
        assertEquals(
            BeaconHostGatePolicy.ComponentDesiredState.ENABLE,
            BeaconHostGatePolicy.desiredBootReceiverState(
                dbExists = false,
                isEnabled = { error("Standalone default does not need store lookup") },
                defaultBootEnabled = true,
            ),
        )
    }

    @Test
    fun disabledDuringRebootNeverReusesPreviousBootAnchor_BootCount() {
        val wall1 = 1_760_000_000_000L
        val oldBoot = HostBootState(
            generation = "gen-boot-1",
            bootCount = 10,
            lastWall = wall1,
            lastElapsed = 50_000L,
            identity = BootIdentity.count(10),
        )
        val oldAnchor = HostTimeAnchor("gen-boot-1", wall1, 50_000L)

        // Device reboots while Beacon was disabled (BOOT_COUNT advances to 11).
        val afterReboot = HostClockObservation(
            wall = wall1 + 600_000L,
            elapsed = 20_000L,
            bootCount = 11,
            identity = BootIdentity.count(11),
        )
        val newGen = HostTimePolicy.generation(oldBoot, afterReboot) { "gen-boot-2" }
        assertNotEquals(oldBoot.generation, newGen)
        assertNull(HostTimePolicy.resolve(oldAnchor, newGen, afterReboot.elapsed))
        assertNull(HostTimePolicy.firstAnchor(newGen!!, oldBoot, afterReboot))
    }

    @Test
    fun disabledDuringRebootNeverReusesPreviousBootAnchor_FallbackUnverified() {
        // Fallback path (no BOOT_COUNT, no kernel boot UUID): BootReceiver was disabled during reboot,
        // so the new process never witnessed BOOT_COMPLETED.
        val provider = BootIdentityProvider(
            api = 23,
            readCount = { null },
            readKernelId = { null },
            persistFallback = { elapsed, _ -> PersistedBootGeneration(generation = 3L, lastElapsed = elapsed) },
        )
        val identityAfterDisabledReboot = provider.identity(elapsed = 120_000L)
        assertFalse(identityAfterDisabledReboot.verified)
        assertEquals(BootIdentityConfidence.UNVERIFIED, identityAfterDisabledReboot.confidence)

        val wall1 = 1_760_000_000_000L
        val oldBoot = HostBootState(
            generation = "gen-fallback-3",
            bootCount = null,
            lastWall = wall1,
            lastElapsed = 50_000L,
            identity = BootIdentity(
                value = "event:3",
                source = BootIdentitySource.PERSISTED_BOOT_GENERATION,
                confidence = BootIdentityConfidence.PROCESS_BOUND,
            ),
        )
        val oldAnchor = HostTimeAnchor("gen-fallback-3", wall1, 50_000L)
        val capture = HostClockObservation(
            wall = wall1 + 70_000L,
            elapsed = 120_000L,
            bootCount = null,
            identity = identityAfterDisabledReboot,
        )

        val gen = HostTimePolicy.generation(oldBoot, capture) { "should-not-happen" }
        assertNull(gen)
        assertNull(HostTimePolicy.resolve(oldAnchor, gen, capture.elapsed))
        assertNull(HostTimePolicy.firstAnchor("gen-fallback-3", oldBoot, capture))
        assertTrue(HostTimePolicy.resolve(oldAnchor, oldBoot.generation, 55_000L) != null)
    }
}
