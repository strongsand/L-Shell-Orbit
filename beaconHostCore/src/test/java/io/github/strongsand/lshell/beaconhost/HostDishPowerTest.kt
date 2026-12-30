package io.github.strongsand.lshell.beaconhost

import io.github.strongsand.lshell.beaconprotocol.BeaconProtocol
import io.github.strongsand.lshell.beaconprotocol.DishPowerStatus
import io.github.strongsand.lshell.core.model.*
import org.junit.Assert.*
import org.junit.Test

class HostDishPowerTest {
    private fun source(battery: DishBattery? = null, usb: DishUsbC? = null, supplies: Set<DishSupply> = emptySet(), autoOff: Boolean? = null) =
        DishPowerSource(supplies, false, battery, usb, null, autoOff, null, null, null)

    @Test fun mini2IsRelayedWithoutInventingMissingValues() {
        val json = dishPowerJson(HostDishPower(source(DishBattery(true, null, 0L, -12.5f, null, null, 90L),
            DishUsbC(null, 65f, true, null), setOf(DishSupply.USB_C, DishSupply.BATTERY)), 1_000L), 1_400L)!!
        assertEquals(400L, json.getLong(DishPowerStatus.AGE_MS))
        assertEquals(2, json.getJSONArray("sources").length())
        assertTrue(json.getBoolean("battery_attached"))
        assertEquals(0, json.getInt("battery_percent"))
        assertEquals(-12.5, json.getDouble("battery_power_w"), 0.0)
        assertEquals(90L, json.getLong("battery_minutes_to_empty"))
        assertEquals(65.0, json.getDouble("usbc_max_power_w"), 0.0)
        for (missing in listOf("battery_charging", "battery_temperature_c", "battery_minutes_to_charge",
            "usbc_power_w", "usbc_sink_detected", "rf_idle_power_off_active")) assertFalse(missing, json.has(missing))
    }

    @Test fun dishWithoutBatteryAndExpiredReadingsAddNothing() {
        assertNull(dishPowerJson(HostDishPower(source(), 0L), 0L))
        assertNull(dishPowerJson(HostDishPower(source(autoOff = true), 0L), 0L))
        val battery = source(DishBattery(true, true, 50L, null, null, null, null))
        assertNotNull(dishPowerJson(HostDishPower(battery, 0L), DishPowerStatus.MAX_AGE_MS))
        assertNull(dishPowerJson(HostDishPower(battery, 0L), DishPowerStatus.MAX_AGE_MS + 1L))
        assertNull(dishPowerJson(HostDishPower(battery, 5L), 4L))
    }

    @Test fun capabilityIsAdditive() {
        assertTrue(BeaconProtocol.capabilities.containsAll(setOf("status", "history_v1", "management_v1",
            "authenticated_ack_v1", "android_beacon_v1", "absolute_timestamp_v1", DishPowerStatus.CAPABILITY)))
    }
}
