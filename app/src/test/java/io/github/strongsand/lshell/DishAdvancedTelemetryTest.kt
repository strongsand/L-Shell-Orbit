package io.github.strongsand.lshell

import com.google.protobuf.CodedOutputStream
import io.github.strongsand.lshell.beacon.AndroidBeaconLanClient
import io.github.strongsand.lshell.beacon.BeaconDevice
import io.github.strongsand.lshell.beaconprotocol.DishTelemetryStatus
import io.github.strongsand.lshell.core.model.DishSupply
import io.github.strongsand.lshell.core.model.DishySnapshot
import io.github.strongsand.lshell.core.network.grpc.DishyTelemetryMapper
import io.github.strongsand.lshell.core.network.grpc.terminalHistoryValue
import io.github.strongsand.lshell.proto.DeviceState
import io.github.strongsand.lshell.proto.DishBatteryStats
import io.github.strongsand.lshell.proto.DishGetHistoryResponse
import io.github.strongsand.lshell.proto.DishGetStatusResponse
import io.github.strongsand.lshell.proto.DishUsbcStats
import io.github.strongsand.lshell.proto.PowerSourceStats
import io.github.strongsand.lshell.proto.EventLog
import io.github.strongsand.lshell.proto.UXEvent
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/** Synthetic wire fixtures. Field numbers here are independent of the local builders. */
class DishAdvancedTelemetryTest {
    private fun status(quality: Float? = null): DishySnapshot {
        val bytes = ByteArrayOutputStream()
        CodedOutputStream.newInstance(bytes).run {
            writeMessage(2, DeviceState.newBuilder().setUptimeS(30L).build())
            quality?.let { writeFloat(1057, it) }
            writeUInt32(1950, 7) // Unknown extension.
            flush()
        }
        return DishyTelemetryMapper.map(DishGetStatusResponse.parseFrom(bytes.toByteArray()))
    }

    @Test fun preservesExplicitSignalEndpointsAndOmission() {
        assertNull(status().signalQuality)
        assertEquals(0f, status(0f).signalQuality!!.snrDb, 0f)
        assertEquals(5f, status(0.5f).signalQuality!!.snrDb, 0f)
        assertEquals(50f, status(0.5f).signalQuality!!.percent, 0f)
        assertEquals(10f, status(1f).signalQuality!!.snrDb, 0f)
        listOf(-0.1f, 1.1f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)
            .forEach { assertNull(status(it).signalQuality) }
        assertNull(DishySnapshot.offlineFallback(status(0.5f), "synthetic outage").signalQuality)
        assertNull(status().powerSource)
    }

    private fun power(battery: DishBatteryStats, usb: DishUsbcStats? = null): DishySnapshot {
        val stats = PowerSourceStats.newBuilder().setBatteryStats(battery)
            .addPowerSourcesValue(1).addPowerSourcesValue(2).addPowerSourcesValue(3).addPowerSourcesValue(91)
        usb?.let { stats.setUsbcStats(it) }
        val proto = DishGetStatusResponse.newBuilder().setDeviceState(DeviceState.getDefaultInstance())
            .setPowerSourceStats(stats).build()
        return DishyTelemetryMapper.map(DishGetStatusResponse.parseFrom(proto.toByteArray()))
    }

    @Test fun keepsKnownSourcesAndSignedPowerAndDoesNotExpandUnknownEnum() {
        val reading = power(
            DishBatteryStats.newBuilder().setBatteryAttached(true).setStateOfCharge(42)
                .setIsCharging(false).setPowerW(-12f).setTimeToEmptyMinutes(35).build(),
            DishUsbcStats.newBuilder().setSourceDetected(true).setMaxPowerW(60f).build()
        ).powerSource!!
        assertEquals(setOf(DishSupply.USB_C, DishSupply.BATTERY), reading.supplies)
        assertTrue(reading.hasUnknownSupply)
        assertEquals(false, reading.battery!!.charging)
        assertEquals(42, reading.battery!!.stateOfChargePercent)
        assertEquals(-12f, reading.battery!!.powerWatts!!, 0f)
        assertEquals(35L, reading.battery!!.minutesToEmpty)
        assertNull(reading.battery!!.minutesToCharge)
        assertNull(reading.battery!!.temperatureC)
        assertEquals(true, reading.usbC!!.sourceDetected)
        assertNull(reading.usbC!!.sinkDetected)
    }

    @Test fun missingAndDetachedBatteryDoNotCreateReadings() {
        val placeholders = DishGetStatusResponse.newBuilder()
            .setDeviceState(DeviceState.getDefaultInstance())
            .setPowerSourceStats(PowerSourceStats.newBuilder()
                .setBatteryStats(DishBatteryStats.getDefaultInstance())
                .setUsbcStats(DishUsbcStats.getDefaultInstance()))
            .build()
        assertNull(DishyTelemetryMapper.map(placeholders).powerSource)
        val detached = power(DishBatteryStats.newBuilder().setBatteryAttached(false).setStateOfCharge(44).build())
            .powerSource!!.battery!!
        assertEquals(false, detached.attached)
        assertNull(detached.stateOfChargePercent)
        val charging = power(DishBatteryStats.newBuilder().setIsCharging(true).setStateOfCharge(0)
            .setTemperatureC(0f).setTimeToChargeMinutes(0).build()).powerSource!!.battery!!
        assertEquals(true, charging.charging)
        assertEquals(0, charging.stateOfChargePercent)
        assertEquals(0L, charging.minutesToCharge)
        assertEquals(0f, charging.temperatureC!!, 0f)
    }

    @Test fun decodesConsumptionAndInputWithIndependentRingLengths() {
        val bytes = ByteArrayOutputStream()
        CodedOutputStream.newInstance(bytes).run {
            writeUInt64(1, 10L)
            writeFloat(1010, 50f)
            writeFloat(1012, 0f)
            writeFloat(1012, 10f)
            writeFloat(1012, 20f)
            flush()
        }
        val history = DishGetHistoryResponse.parseFrom(bytes.toByteArray())
        assertEquals(50f, terminalHistoryValue(history.powerInList, 10L, 9L)!!, 0f)
        assertNull(terminalHistoryValue(history.powerInList, 10L, 8L))
        assertEquals(0f, terminalHistoryValue(history.powerConsumptionWList, 10L, 9L)!!, 0f)
        assertEquals(20f, terminalHistoryValue(history.powerConsumptionWList, 10L, 8L)!!, 0f)
        assertTrue(DishGetHistoryResponse.getDefaultInstance().powerConsumptionWList.isEmpty())
    }

    @Test fun reportsKeepMissingBucketsSeparateFromZeroAndDoNotSumInputPower() {
        val start = 1_000_000L
        val readings = listOf(
            HistoryEntry(start, "reading", "synthetic", signalQuality = 0f, batteryCharging = false),
            HistoryEntry(start + 5_000L, "terminal_history", "synthetic", powerWatts = 100f, consumptionWatts = 0f),
            HistoryEntry(start + 6_000L, "terminal_history", "synthetic", powerWatts = 200f, consumptionWatts = 36f),
            HistoryEntry(start + 6_100L, "terminal_history", "synthetic retry", consumptionWatts = 36f)
        )
        val report = DailyReportGenerator.generate(readings, start, start + 48_000L)
        val metrics = reportFromJson(report.toJson()).dishTelemetry!!
        assertEquals(0f, metrics.snr.first().value!!, 0f)
        assertNull(metrics.snr[1].value)
        assertEquals(0f, metrics.batteryCharging.first().value!!, 0f)
        assertEquals(2, metrics.consumptionSeconds)
        assertEquals(0.01, metrics.consumptionWh!!, 0.000001)
    }

    @Test fun acceptsDatedBatteryEventsAndRejectsUptimeAndUnknownCodes() {
        val now = 1_790_000_000_000L
        fun event(reason: Int, time: Long) = UXEvent.newBuilder()
            .setReason(reason).setStartTimestampNs(time * 1_000_000L).build()
        val recent = event(54, now - 1000L)
        val log = EventLog.newBuilder().addEvents(recent).addEvents(recent)
            .addEvents(event(55, 20_000L)).addEvents(event(56, now + 1000L))
            .addEvents(event(57, now - 1000L))
        val wire = DishGetHistoryResponse.newBuilder().setEventLog(log).build().toByteArray()
        val events = DishyTelemetryMapper.batteryEvents(DishGetHistoryResponse.parseFrom(wire), now)
        assertEquals(1, events.size)
        assertEquals(54, events.single().alert.wireCode)
        assertEquals(now - 1000L, events.single().startEpochMillis)
    }

    @Test fun beaconStatusIsOptionalAndRequiresFreshObservationsFromItsSession() {
        val device = BeaconDevice("fixture", "Fixture", "127.0.0.1", 80,
            capabilities = setOf(DishTelemetryStatus.CAPABILITY))
        val json = JSONObject().put("current_session", device.id).put("boot_id", 5)
            .put("beacon_uptime_ms", 400_000L).put("dish_signal_quality", 0.0)
            .put("dish_signal_capture_uptime_ms", 301_000L).put("dish_internal_consumption_w", 5.0)
            .put("dish_consumption_capture_uptime_ms", 20_000L)
        val client = AndroidBeaconLanClient()
        assertNull(client.dishTelemetry(device.copy(capabilities = emptySet()), json, 5_000L))
        assertNull(client.dishTelemetry(device.copy(id = "other"), json, 5_000L))
        val first = client.dishTelemetry(device, json, 5_000L)!!
        assertEquals(0f, first.signalQuality!!.raw, 0f)
        assertEquals(99_000L, first.signalAgeMillis)
        assertNull(first.consumptionWatts)
        // New boot cannot borrow the capture clock from an older boot.
        json.put("boot_id", 6).put("beacon_uptime_ms", 15_000L)
        assertNull(client.dishTelemetry(device, json, 7_000L))
    }
}
