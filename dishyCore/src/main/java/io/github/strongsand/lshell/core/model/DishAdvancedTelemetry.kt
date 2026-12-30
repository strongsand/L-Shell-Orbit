package io.github.strongsand.lshell.core.model

/** The terminal clips its normalized observation at both ends of the range. */
@JvmInline
value class DishSignalQuality private constructor(val raw: Float) {
    val snrDb: Float get() = raw * 10f
    val percent: Float get() = raw * 100f

    companion object {
        fun fromWire(value: Float?): DishSignalQuality? =
            value?.takeIf { it in 0f..1f }?.let(::DishSignalQuality)
    }
}

enum class DishSupply { USB_C, BATTERY }

enum class DishBatteryAlert(val wireCode: Int) {
    BATTERY_NEAR_TEMP_SHUTDOWN(54),
    BATTERY_TEMP_CHARGING_DISABLED(55),
    BATTERY_TEMP_CHARGING_CAPPED(56);

    companion object {
        fun fromWire(code: Int): DishBatteryAlert? = entries.firstOrNull { it.wireCode == code }
    }
}

data class DishBatteryEvent(val alert: DishBatteryAlert, val startEpochMillis: Long)

data class DishBattery(
    val attached: Boolean?,
    val charging: Boolean?,
    val stateOfChargeRaw: Long?,
    val powerWatts: Float?,
    val temperatureC: Float?,
    val minutesToCharge: Long?,
    val minutesToEmpty: Long?
) {
    /** Reported percentage per reverse-engineering evidence. Other encodings remain unknown. */
    val stateOfChargePercent: Int?
        get() = stateOfChargeRaw?.takeIf { it in 0L..100L }?.toInt()
}

data class DishUsbC(
    val powerWatts: Float?,
    val maxPowerWatts: Float?,
    val sourceDetected: Boolean?,
    val sinkDetected: Boolean?
)

data class DishPowerSource(
    val supplies: Set<DishSupply>,
    val hasUnknownSupply: Boolean,
    val battery: DishBattery?,
    val usbC: DishUsbC?,
    val rfIdlePowerOffActive: Boolean?,
    val externalPowerAutoOff: Boolean?,
    val externalPowerTimeoutSeconds: Long?,
    val noBurstAutoOff: Boolean?,
    val noBurstTimeoutSeconds: Long?
) {
    /** Auto-off settings, an unknown source or a detached battery do not prove this hardware exists. */
    val reportsBatteryOrUsbC: Boolean
        get() = supplies.isNotEmpty() || usbC != null || rfIdlePowerOffActive == true ||
            (battery != null && battery.attached != false)
}

/** Scheduled power saving, as configured. The time reference of the start is not documented. */
data class DishPowerSave(val enabled: Boolean?, val startMinutes: Long?, val durationMinutes: Long?)

/** Power-off codes of RebootReason in the archived descriptors. Other codes are not power-offs. */
enum class DishPowerOff(val wireCode: Int) {
    MINI2_AUTO_OFF(18),
    BATTERY_AUTO_OFF(19),
    BATTERY_LOSS_OF_EXT_POWER_AUTO_OFF(20),
    BATTERY_NO_BURST_AUTO_OFF(21),
    BUTTON_POWER_OFF(22),
    MCU_BUTTON_POWER_OFF(23);

    companion object {
        fun fromWire(code: Int?): DishPowerOff? = entries.firstOrNull { it.wireCode == code }
    }
}

/**
 * Family of a terminal, read only from its own hardware_version. The Rev4 list is the one already
 * verified for the illustration. The archived descriptors list no dish revisions, so "mini" and
 * "mini2" rely on the name itself and any other text stays UNKNOWN and is shown as reported.
 */
enum class DishModel {
    REV4, MINI, MINI_2, UNKNOWN;

    companion object {
        private val rev4 = setOf("rev4_prod1", "rev4_prod2", "rev4_prod3",
            "rev4_catapult_prod1", "rev4_panda_prod1", "rev4_panda_prod2")

        fun fromHardware(version: String): DishModel {
            val name = version.trim().lowercase(java.util.Locale.ROOT)
            return when {
                name in rev4 -> REV4
                name.substringBefore('_') == "mini2" -> MINI_2
                name.substringBefore('_') in setOf("mini", "mini1") -> MINI
                else -> UNKNOWN
            }
        }
    }
}
