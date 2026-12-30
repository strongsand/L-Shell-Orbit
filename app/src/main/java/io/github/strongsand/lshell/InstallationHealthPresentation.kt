package io.github.strongsand.lshell

import io.github.strongsand.lshell.core.model.DishAlerts
import io.github.strongsand.lshell.core.model.DishState
import io.github.strongsand.lshell.core.model.DishySnapshot

/** Default model values are not readings: only LIVE may produce a positive result. */
internal enum class InstallationReading { LIVE, CACHED, NONE }

internal fun installationReading(snapshot: DishySnapshot): InstallationReading = when {
    snapshot.isOnline && !snapshot.isFromCache -> InstallationReading.LIVE
    snapshot.isFromCache -> InstallationReading.CACHED
    else -> InstallationReading.NONE
}

internal fun installationTone(snapshot: DishySnapshot): HealthTone {
    if (installationReading(snapshot) != InstallationReading.LIVE) return HealthTone.UNKNOWN
    val ethernet = snapshot.deviceInfo.ethSpeedMbps
    return when {
        snapshot.alerts.hasCriticalAlerts || snapshot.state == DishState.THERMAL_SHUTDOWN ||
            snapshot.state == DishState.NO_PINGS || snapshot.state == DishState.NO_DOWNLINK -> HealthTone.DANGER
        snapshot.alerts.getActiveAlertsList().isNotEmpty() || snapshot.obstruction.obstructionPercentage >= 1f ||
            snapshot.latency.isSnrAboveNoiseFloor == false || (ethernet != null && ethernet < 1000) -> HealthTone.CAUTION
        else -> HealthTone.GOOD
    }
}

/** Missing readings stay null and a saved reading never confirms that an item is fine now. */
internal fun installationCheck(reading: InstallationReading, okay: Boolean?): Boolean? = when (reading) {
    InstallationReading.LIVE -> okay
    InstallationReading.CACHED -> okay.takeIf { it == false }
    InstallationReading.NONE -> null
}

/** Alerts without a row of their own; [headline] is already written in the status card. */
internal fun installationExtraAlerts(alerts: DishAlerts, headline: String?): List<String> =
    alerts.copy(mastNotNearVertical = false, thermalThrottle = false, thermalShutdown = false,
        powerSupplyThermalThrottle = false).getActiveAlertsList() - setOfNotNull(headline)
