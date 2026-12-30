package io.github.strongsand.lshell

import io.github.strongsand.lshell.core.model.*
import org.junit.Assert.*
import org.junit.Test

class InstallationHealthTest {
    private val live = DishySnapshot(timestamp = 1_000, state = DishState.CONNECTED, isOnline = true)

    @Test fun offlineWithoutCacheNeverConfirmsDefaultValues() {
        val offline = DishySnapshot.offlineFallback(null, "timeout")
        assertEquals(InstallationReading.NONE, installationReading(offline))
        assertEquals(HealthTone.UNKNOWN, installationTone(offline))
        for (okay in listOf(true, false, null)) assertNull(installationCheck(InstallationReading.NONE, okay))
    }

    @Test fun waitingForTheFirstReadingIsNeutral() {
        assertEquals(HealthTone.UNKNOWN, installationTone(DishySnapshot()))
    }

    @Test fun savedReadingKeepsItsTimeAndWarningsButNeverLooksHealthyNow() {
        val saved = DishySnapshot.offlineFallback(live, "timeout")
        assertEquals(InstallationReading.CACHED, installationReading(saved))
        assertEquals(1_000L, saved.timestamp)
        assertEquals(HealthTone.UNKNOWN, installationTone(saved))
        assertNull(installationCheck(InstallationReading.CACHED, true))
        assertEquals(false, installationCheck(InstallationReading.CACHED, false))
    }

    @Test fun measuredZeroObstructionIsAGoodLiveReading() {
        assertEquals(HealthTone.GOOD, installationTone(live))
        assertEquals(true, installationCheck(InstallationReading.LIVE, true))
    }

    @Test fun liveProblemsKeepTheirSeverity() {
        assertEquals(HealthTone.DANGER, installationTone(live.copy(alerts = DishAlerts(mastNotNearVertical = true))))
        assertEquals(HealthTone.CAUTION, installationTone(live.copy(obstruction = DishObstruction(fractionObstructed = .02f))))
        assertEquals(HealthTone.CAUTION, installationTone(live.copy(deviceInfo = DishDeviceInfo(ethSpeedMbps = 100))))
    }

    @Test fun alertsAreListedOnceAndNoneIsLost() {
        val alerts = DishAlerts(motorsStuck = true, mastNotNearVertical = true, isHeating = true)
        val headline = alerts.getActiveAlertsList().first()
        val extra = installationExtraAlerts(alerts, headline)
        assertFalse(headline in extra)
        assertEquals(DishAlerts(isHeating = true).getActiveAlertsList(), extra)
        assertEquals(2, installationExtraAlerts(alerts, null).size)
    }
}
