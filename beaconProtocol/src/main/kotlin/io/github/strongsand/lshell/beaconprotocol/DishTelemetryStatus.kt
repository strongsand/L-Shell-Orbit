package io.github.strongsand.lshell.beaconprotocol

/** Additive status capability. Its clock values belong to the status response's boot. */
object DishTelemetryStatus {
    const val CAPABILITY = "dish_telemetry_status_v1"
    const val MAX_AGE_MS = 360_000L

    fun ageMillis(uptimeMillis: Long?, captureUptimeMillis: Long?): Long? {
        if (uptimeMillis == null || captureUptimeMillis == null ||
            captureUptimeMillis !in 0..uptimeMillis) return null
        return (uptimeMillis - captureUptimeMillis).takeIf { it <= MAX_AGE_MS }
    }
}

/**
 * Additive status capability of the Android Beacon: battery and USB-C as the dish reported them.
 * The object is absent without such hardware and every missing value is an absent key, never zero.
 */
object DishPowerStatus {
    const val CAPABILITY = "dish_power_status_v1"
    const val OBJECT = "dish_power"
    const val AGE_MS = "age_ms"
    const val MAX_AGE_MS = 15_000L
}
