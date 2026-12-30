package io.github.strongsand.lshell

import io.github.strongsand.lshell.beacon.BeaconDevice
import io.github.strongsand.lshell.beacon.BeaconErrorCode
import io.github.strongsand.lshell.beacon.BeaconRuntimeStatus
import io.github.strongsand.lshell.beacon.BeaconState
import io.github.strongsand.lshell.beacon.BeaconUiEvent
import io.github.strongsand.lshell.beacon.BeaconUiEventKind
import io.github.strongsand.lshell.beaconhost.BackgroundConditions
import io.github.strongsand.lshell.beaconhost.BeaconUiState
import io.github.strongsand.lshell.beaconhost.HostStats
import io.github.strongsand.lshell.beaconhost.HostTimeState
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BeaconPresentationTest {
    private val now = 1_800_000_000_000L
    private val ptBr = Locale.forLanguageTag("pt-BR")
    private val device = BeaconDevice("id", "Beacon", "192.168.1.20", 80)
    private val status = BeaconRuntimeStatus(device, recording = true, dishyAvailable = true)

    // Navigation

    @Test fun roleInUseOpensDirectlyAndOnlyAnEmptySetupAsks() {
        fun landing(hasBeacon: Boolean, hostActive: Boolean, checked: Boolean = true) =
            beaconLanding(null, hasBeacon, hostActive, checked)
        assertEquals(BeaconLanding.CHOICE, landing(hasBeacon = false, hostActive = false))
        assertEquals(BeaconLanding.LOADING, landing(hasBeacon = false, hostActive = false, checked = false))
        assertEquals(BeaconLanding.CLIENT, landing(hasBeacon = true, hostActive = false))
        assertEquals(BeaconLanding.HOST, landing(hasBeacon = false, hostActive = true))
        assertEquals(BeaconLanding.CLIENT, landing(hasBeacon = true, hostActive = true))
    }

    @Test fun chosenRoleWinsAndARunningPairingIsNotHiddenByTheChoice() {
        assertEquals(BeaconLanding.HOST, beaconLanding(BeaconRole.HOST, true, false, true))
        assertEquals(BeaconLanding.CLIENT, beaconLanding(BeaconRole.CLIENT, false, true, true))
        assertEquals(BeaconLanding.CLIENT, beaconLanding(null, false, false, true, clientBusy = true))
    }

    // Relative time

    @Test fun ageReadsNowThenMinutesHoursAndDays() {
        fun age(ms: Long) = beaconAge(now - ms, now)
        assertEquals(BeaconAge(BeaconAgeUnit.NOW), age(0L))
        assertEquals(BeaconAge(BeaconAgeUnit.NOW), age(59_999L))
        assertEquals(BeaconAge(BeaconAgeUnit.MINUTES, 1), age(60_000L))
        assertEquals(BeaconAge(BeaconAgeUnit.MINUTES, 5), age(5 * 60_000L))
        assertEquals(BeaconAge(BeaconAgeUnit.HOURS, 2), age(2 * 3_600_000L + 59 * 60_000L))
        assertEquals(BeaconAge(BeaconAgeUnit.DAYS, 1), age(24 * 3_600_000L))
    }

    @Test fun absentOrFutureTimeIsNeverReportedAsNow() {
        assertNull(beaconAge(null, now))
        assertNull(beaconAge(0L, now))
        assertNull(beaconAge(now + 61_000L, now))
        assertEquals(BeaconAge(BeaconAgeUnit.NOW), beaconAge(now + 5_000L, now)) // ordinary skew
    }

    // Storage

    @Test fun storageUsesMegabytesAndGigabytesInTheUserLocale() {
        assertEquals("20,5 GB", formatBeaconBytes(20_500_000_000L, ptBr))
        assertEquals("20.5 GB", formatBeaconBytes(20_500_000_000L, Locale.US))
        assertEquals("21 GB", formatBeaconBytes(20_487_672L * 1_024L, ptBr))
        assertEquals("1,4 MB", formatBeaconBytes(1_400_000L, ptBr))
        assertEquals("1 GB", formatBeaconBytes(999_990_000L, ptBr))
    }

    @Test fun absentStorageIsNotZeroAndSmallUseIsNotRoundedToZero() {
        assertNull(formatBeaconBytes(null, ptBr))
        assertNull(formatBeaconBytes(-1L, ptBr))
        assertEquals("0 MB", formatBeaconBytes(0L, ptBr))
        assertEquals("< 0,1 MB", formatBeaconBytes(1L, ptBr))
    }

    // Events

    @Test fun onlyEqualNeighboursAreGroupedWithTheLatestTime() {
        fun event(at: Long, kind: BeaconUiEventKind, count: Long? = null) = BeaconUiEvent(at, kind, count)
        val groups = groupBeaconEvents(listOf(
            event(1, BeaconUiEventKind.NEW_COLLECTION), event(2, BeaconUiEventKind.NEW_COLLECTION),
            event(3, BeaconUiEventKind.ACK, 1), event(4, BeaconUiEventKind.ACK, 2),
            event(5, BeaconUiEventKind.NEW_COLLECTION)))
        assertEquals(listOf(2, 1, 1, 1), groups.map { it.times })
        assertEquals(listOf(2L, 3L, 4L, 5L), groups.map { it.event.timestamp })
        assertTrue(groupBeaconEvents(emptyList()).isEmpty())
    }

    // Warnings

    @Test fun healthyBeaconHasNoWarningAndEachFailureHasOne() {
        assertTrue(beaconClientWarnings(BeaconState.Recording(status)).isEmpty())
        assertTrue(beaconClientWarnings(BeaconState.DiscoveringLan(device)).isEmpty())
        // Unknown dish access is not a failure.
        assertTrue(beaconClientWarnings(BeaconState.Connected(status.copy(dishyAvailable = null))).isEmpty())
        assertEquals(listOf(BeaconWarningKind.OFFLINE), beaconClientWarnings(BeaconState.BeaconOffline(device)))
        assertEquals(listOf(BeaconWarningKind.CLOCK),
            beaconClientWarnings(BeaconState.Error(BeaconErrorCode.HISTORY_TIME_UNAVAILABLE)))
        assertEquals(listOf(BeaconWarningKind.STORAGE_LOW), beaconClientWarnings(BeaconState.StorageWarning(status)))
    }

    @Test fun mostSevereClientWarningComesFirst() {
        val broken = status.copy(storageHealthy = false, dishyAvailable = false)
        assertEquals(listOf(BeaconWarningKind.STORAGE_ERROR, BeaconWarningKind.DISH_UNREACHABLE),
            beaconClientWarnings(BeaconState.StorageWarning(broken)))
        assertEquals(beaconClientWarnings(BeaconState.StorageWarning(broken)),
            beaconClientWarnings(BeaconState.Syncing(broken))) // syncing does not hide a failure
    }

    private val hostOn = BeaconUiState(stats = HostStats(beaconId = "id", enabled = true, timeState = HostTimeState.VERIFIED),
        serviceActive = true, reachable = true)
    private val good = BackgroundConditions(notifications = true, optimized = false)

    @Test fun hostWarningsAreOrderedBySeverity() {
        assertTrue(beaconHostWarnings(hostOn, good, charging = false).isEmpty())
        val failing = hostOn.copy(reachable = false, stats = hostOn.stats.copy(invalidTimes = 3L))
        assertEquals(listOf(BeaconWarningKind.DISH_UNREACHABLE, BeaconWarningKind.CLOCK,
            BeaconWarningKind.NOTIFICATIONS, BeaconWarningKind.BATTERY),
            beaconHostWarnings(failing, BackgroundConditions(notifications = false, optimized = true), charging = false))
    }

    @Test fun chargerSilencesOptimizationButNotAnExplicitRestriction() {
        val optimized = good.copy(optimized = true)
        assertEquals(listOf(BeaconWarningKind.BATTERY), beaconHostWarnings(hostOn, optimized, charging = false))
        assertTrue(beaconHostWarnings(hostOn, optimized, charging = true).isEmpty())
        assertEquals(listOf(BeaconWarningKind.BATTERY),
            beaconHostWarnings(hostOn, good.copy(restricted = true), charging = true))
    }

    @Test fun modeOffKeepsOnlyFailuresThatMustNotBeSilent() {
        val off = BeaconUiState(stats = HostStats(beaconId = "id", invalidTimes = 5L, timeState = HostTimeState.CLOCK_CHANGED))
        val blocked = BackgroundConditions(notifications = false, restricted = true)
        assertTrue(beaconHostWarnings(off, blocked, charging = false).isEmpty())
        assertEquals(listOf(BeaconWarningKind.STORAGE_ERROR, BeaconWarningKind.PAIRING_RENEWED),
            beaconHostWarnings(off.copy(storageError = true, tokenInvalidated = true), blocked, charging = false))
    }

    @Test fun readingsAwaitingConfirmationAreNotAClockFailure() {
        val waiting = hostOn.copy(stats = hostOn.stats.copy(timeState = HostTimeState.WAITING, invalidTimes = 9L))
        assertFalse(hostClockNeedsAttention(waiting))
        assertTrue(hostClockNeedsAttention(waiting.copy(stats = waiting.stats.copy(timeState = HostTimeState.VERIFIED))))
    }

    @Test fun statusIsNeverGreenWithAnActiveWarning() {
        assertEquals(HealthTone.GOOD, beaconStatusTone(HealthTone.GOOD, emptyList()))
        BeaconWarningKind.entries.forEach {
            assertTrue(it.name, beaconStatusTone(HealthTone.GOOD, listOf(it)) in setOf(HealthTone.CAUTION, HealthTone.DANGER))
        }
        assertEquals(HealthTone.DANGER, beaconStatusTone(HealthTone.DANGER, listOf(BeaconWarningKind.BATTERY)))
    }

    // Diagnostic

    @Test fun diagnosticLeavesOutPrivateRowsAndRedactsAnythingThatLooksLikeACredential() {
        val token = "0123456789abcdef0123456789abcdef"
        val text = beaconDiagnosticText("Beacon", listOf(
            BeaconTechGroup("Connection", listOf(
                BeaconTechRow("Address", "192.168.1.20:80", private = true, copyable = true),
                BeaconTechRow("Signal", "-51 dBm"),
                BeaconTechRow("Detail", "management_token=$token nonce: abc123"),
                BeaconTechRow("Loose", "failed $token"),
                BeaconTechRow("Header", "Authorization: Bearer xyz"),
            )),
            BeaconTechGroup("Only private", listOf(BeaconTechRow("Name", "Home", private = true))),
        ), "Not reported")
        for (secret in listOf(token, "192.168.1.20", "abc123", "xyz", "Only private", "Home")) assertFalse(secret, secret in text)
        assertTrue("- Signal: -51 dBm" in text)
    }

    @Test fun diagnosticKeepsUnknownDistinctFromZero() {
        val text = beaconDiagnosticText("Beacon", listOf(BeaconTechGroup("Data", listOf(
            BeaconTechRow("Pending", "0"), BeaconTechRow("Stored", null)))), "Not reported")
        assertEquals("Beacon\n\nData\n- Pending: 0\n- Stored: Not reported", text)
    }

    // Beacon without a dish

    private val dish = AntennaProfile("ut-synthetic-A", firstSeenMs = 1, lastSeenMs = 2)
    private val unlinked = AntennaState(listOf(dish), LegacyHistory(1, listOf(device.id)), loaded = true)

    @Test fun beaconWithoutDishAsksForALinkOnlyWhileItIsNeeded() {
        val connected = BeaconState.Connected(status)
        assertEquals(listOf(BeaconWarningKind.NO_ANTENNA), beaconClientWarnings(connected, unlinked))
        listOf(
            AntennaState(),
            unlinked.copy(beaconLinks = mapOf(device.id to dish.dishId)),
            unlinked.copy(legacy = null),
            unlinked.copy(legacy = LegacyHistory(1, emptyList())),
            unlinked.copy(legacy = LegacyHistory(1, listOf("another"))),
            unlinked.copy(profiles = emptyList()),
        ).forEach { assertTrue("$it", beaconClientWarnings(connected, it).isEmpty()) }
        // The link of another Beacon answers nothing about this one.
        assertTrue(beaconNeedsAntenna(device.id, unlinked.copy(beaconLinks = mapOf("another" to dish.dishId))))
        assertFalse(beaconNeedsAntenna(null, unlinked))
    }

    @Test fun missingDishNeverHidesAMoreSevereWarning() {
        val unreachable = BeaconState.DishyUnavailable(status.copy(dishyAvailable = false))
        assertEquals(listOf(BeaconWarningKind.DISH_UNREACHABLE, BeaconWarningKind.NO_ANTENNA),
            beaconClientWarnings(unreachable, unlinked))
    }
}
