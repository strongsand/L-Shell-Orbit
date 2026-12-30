package io.github.strongsand.lshell

import com.google.protobuf.CodedOutputStream
import io.github.strongsand.lshell.beacon.AndroidBeaconLanClient
import io.github.strongsand.lshell.beacon.BeaconDevice
import io.github.strongsand.lshell.beaconprotocol.BeaconProtocol
import io.github.strongsand.lshell.beaconprotocol.DishPowerStatus
import io.github.strongsand.lshell.core.model.*
import io.github.strongsand.lshell.core.network.grpc.DishyTelemetryMapper
import io.github.strongsand.lshell.proto.DishGetStatusResponse
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * Synthetic answers written tag by tag with the numbers of the 2026.10.29.mr90217.1 descriptor, so a
 * wrong number in device.proto fails here. They are not a capture of a physical Mini 2.
 */
class Mini2SupportTest {
    private val now = 1_790_000_000_000L

    private fun message(write: CodedOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also {
        CodedOutputStream.newInstance(it).run { write(); flush() }
    }.toByteArray()

    private fun answer(hardware: String, uptime: Long = 600L, extra: CodedOutputStream.() -> Unit = {}): DishGetStatusResponse =
        DishGetStatusResponse.parseFrom(message {
            writeByteArray(1, message { writeString(2, hardware) })
            writeByteArray(2, message { writeUInt64(1, uptime) })
            extra()
        })

    private fun DishGetStatusResponse.snapshot() = DishyTelemetryMapper.map(this).copy(timestamp = now)

    private fun mini2(percent: Int? = 64, rebootReason: Int = 18) = answer("mini2_prod1") {
        writeEnum(1032, rebootReason)
        writeByteArray(1059, message {
            writeEnum(1, 1); writeEnum(1, 2)
            writeByteArray(2, message {
                percent?.let { writeUInt32(1, it) }
                writeBool(2, true); writeBool(4, true); writeFloat(5, 21.5f)
                writeUInt32(6, 48); writeFloat(8, 41.25f)
            })
            writeByteArray(3, message { writeFloat(1, 38f); writeFloat(2, 65f); writeBool(3, true) })
        })
        writeBool(1060, true)
        writeByteArray(2000, message { writeBool(10, true); writeBool(11, true); writeUInt32(12, 300); writeUInt32(13, 900) })
    }

    /** A Rev4 sends the nested messages empty, as observed on rev4_panda_prod1. */
    private fun rev4(extra: CodedOutputStream.() -> Unit = {}) = answer("rev4_panda_prod1") {
        writeByteArray(1059, message { writeByteArray(2, ByteArray(0)); writeByteArray(3, ByteArray(0)) })
        extra()
    }

    @Test fun everyMini2FieldIsReadFromItsDescriptorNumber() {
        val power = mini2().snapshot().livePowerSource()!!
        assertEquals(setOf(DishSupply.USB_C, DishSupply.BATTERY), power.supplies)
        assertEquals(DishBattery(true, true, 64L, 21.5f, 41.25f, 48L, null), power.battery)
        assertEquals(DishUsbC(38f, 65f, true, null), power.usbC)
        assertEquals(true, power.rfIdlePowerOffActive)
        assertEquals(true, power.externalPowerAutoOff)
        assertEquals(300L, power.externalPowerTimeoutSeconds)
        assertEquals(true, power.noBurstAutoOff)
        assertEquals(900L, power.noBurstTimeoutSeconds)
    }

    @Test fun rev4ShowsAndStoresNothingAboutBattery() {
        val snapshot = rev4 { writeEnum(1032, 3) }.snapshot()
        assertNull(snapshot.powerSource)
        assertNull(snapshot.livePowerSource())
        assertNull(dishPowerOffEvent(snapshot))
        val cache = WidgetCache().withSnapshot(snapshot)
        assertNull(cache.reading!!.batteryPercent)
        assertNull(cache.reading.batteryCharging)
        assertNull(cache.batteryReading(now))
        val report = DailyReportGenerator.generate(listOf(HistoryEntry(now, "reading", "Conectado", signalQuality = 1f,
            batteryPercent = snapshot.powerSource?.battery?.stateOfChargePercent?.toFloat())), now, now + 48_000L)
        assertTrue(report.dishTelemetry!!.batteryCharge.isEmpty())
        assertTrue(report.dishTelemetry.batteryTemperature.isEmpty())
        assertTrue(report.dishTelemetry.batteryCharging.isEmpty())
    }

    @Test fun settingsOrAnUnknownSourceAloneDoNotCreateABattery() {
        val settings = rev4 { writeByteArray(2000, message { writeBool(10, true); writeUInt32(12, 300) }) }.snapshot()
        assertNotNull(settings.powerSource)
        assertNull(settings.livePowerSource())
        val unknown = answer("rev4_prod2") { writeByteArray(1059, message { writeEnum(1, 0) }) }.snapshot()
        assertNull(unknown.livePowerSource())
        val detached = answer("mini2_prod1") {
            writeByteArray(1059, message { writeByteArray(2, message { writeBool(4, false); writeUInt32(1, 50) }) })
        }.snapshot()
        assertNull(detached.livePowerSource())
        assertNull(WidgetCache().withSnapshot(detached).reading!!.batteryPercent)
    }

    @Test fun explicitZeroChargeIsAReadingAndAnAbsentOneIsMissing() {
        assertEquals(0, mini2(0).snapshot().livePowerSource()!!.battery!!.stateOfChargePercent)
        assertEquals(0, WidgetCache().withSnapshot(mini2(0).snapshot()).reading!!.batteryPercent)
        val missing = mini2(null).snapshot()
        assertNull(missing.livePowerSource()!!.battery!!.stateOfChargePercent)
        assertNull(WidgetCache().withSnapshot(missing).reading!!.batteryPercent)
        assertNull(mini2(101).snapshot().livePowerSource()!!.battery!!.stateOfChargePercent)
    }

    @Test fun offlineDishDoesNotKeepItsBattery() {
        val offline = DishySnapshot.offlineFallback(mini2().snapshot(), "synthetic")
        assertNull(offline.livePowerSource())
        assertNull(offline.powerSave)
    }

    @Test fun widgetsReplaceTheChargeAtEveryAnswerAndRefuseAnotherMoment() {
        val cache = WidgetCache().withSnapshot(mini2().snapshot())
        assertEquals(64, cache.batteryReading(now)!!.batteryPercent)
        assertEquals(true, cache.reading!!.batteryCharging)
        assertNull(cache.batteryReading(now + WIDGET_STALE_MS + 1L))
        assertNull(cache.withSnapshot(rev4().snapshot()).batteryReading(now))
    }

    @Test fun optionalWidgetTextOnlyJoinsALineWithRoom() {
        assertTrue(widgetExtraFits(300f, 1f, "Conectada" to 18, "Bateria 64% · 12:30" to 13))
        assertFalse(widgetExtraFits(160f, 1f, "Conectada" to 18, "Bateria 64% · 12:30" to 13))
        assertFalse(widgetExtraFits(300f, 1.6f, "Conectada" to 18, "Bateria 64% · 12:30" to 13))
    }

    @Test fun modelsComeOnlyFromTheReportedRevision() {
        mapOf("rev4_panda_prod1" to DishModel.REV4, "REV4_PROD3 " to DishModel.REV4,
            "mini1_prod1" to DishModel.MINI, "mini_prod1" to DishModel.MINI, "mini2_prod1" to DishModel.MINI_2, "MINI2" to DishModel.MINI_2,
            "mini20_prod1" to DishModel.UNKNOWN, "mini3_prod1" to DishModel.UNKNOWN, "rev4_hp_prod1" to DishModel.UNKNOWN,
            "performance" to DishModel.UNKNOWN, "" to DishModel.UNKNOWN).forEach { (hardware, model) ->
            assertEquals(hardware, model, DishModel.fromHardware(hardware))
            assertEquals(hardware, model == DishModel.REV4, HomePresentation.dishPreview(hardware) != null)
        }
        // A battery alone does not rename the terminal.
        assertEquals(DishModel.UNKNOWN, DishModel.fromHardware(answer("future_prod1").snapshot().deviceInfo.hardwareVersion))
    }

    @Test fun powerOffIsDatedAtTheCurrentStartAndNeedsUptime() {
        val event = dishPowerOffEvent(mini2().snapshot())!!
        assertEquals(now - 600_000L, event.timestamp)
        assertEquals(DishPowerOff.MINI2_AUTO_OFF, HistoryEventCodec.parse(event.label).powerOff)
        assertEquals(OccurrenceCategory.HARDWARE, HistoryEventCodec.category(event.label))
        assertNull(dishPowerOffEvent(answer("mini2_prod1", uptime = 0L) { writeEnum(1032, 18) }.snapshot()))
        assertNull(dishPowerOffEvent(DishySnapshot.offlineFallback(mini2().snapshot(), "synthetic")))
        (18..23).forEach { assertEquals(it, DishPowerOff.fromWire(it)!!.wireCode) }
        listOf(null, 0, 1, 9, 17, 24, 100).forEach { assertNull(DishPowerOff.fromWire(it)) }
        assertEquals(CanonicalHistoryEventType.UNKNOWN, HistoryEventCodec.parse("Desligamento informado: FUTURO").type)
    }

    @Test fun reportsKeepPowerOffThermalAlertAndBatteryReadings() {
        val off = dishPowerOffEvent(mini2().snapshot())!!
        val rows = listOf(off, HistoryEntry(now, "event", "Alerta: BATTERY_TEMP_CHARGING_DISABLED"),
            HistoryEntry(now + 1_000L, "reading", "Conectado", batteryPercent = 64f, batteryTemperatureC = 41.25f, batteryCharging = true))
        val report = reportFromJson(DailyReportGenerator.generate(rows, now - 3_600_000L, now + 3_600_000L).toJson())
        assertEquals(listOf(off.label), report.hardwareEvents.map { it.title })
        assertEquals(listOf("BATTERY_TEMP_CHARGING_DISABLED"), report.alerts.map { it.title })
        assertTrue(report.timeline.any { it.title == off.label && it.timestamp == off.timestamp })
        val telemetry = report.dishTelemetry!!
        assertEquals(64f, telemetry.batteryCharge.mapNotNull { it.value }.single(), 0f)
        assertEquals(41.25f, telemetry.batteryTemperature.mapNotNull { it.value }.single(), 0f)
        assertEquals(1, OccurrenceHistory.compose(report.timeline.filter { it.title == off.label }, listOf(off), emptyList()).size)
        assertTrue(HistoryEventCodec.isBatteryThermal(rows[1].label))
        assertFalse(HistoryEventCodec.isBatteryThermal(off.label))
    }

    @Test fun scheduledPowerSavingIsReadWithoutImplyingABattery() {
        val snapshot = rev4 { writeByteArray(2000, message { writeUInt32(4, 0); writeUInt32(5, 360); writeBool(6, true) }) }.snapshot()
        assertEquals(DishPowerSave(true, 0L, 360L), snapshot.powerSave)
        assertNull(snapshot.livePowerSource())
        assertNull(rev4().snapshot().powerSave)
    }

    private val beacon = BeaconDevice("fixture", "Fixture", "127.0.0.1", 80, capabilities = BeaconProtocol.capabilities)
    private fun status(power: JSONObject?) = JSONObject().put("beacon_id", beacon.id).put(DishPowerStatus.OBJECT, power)

    @Test fun beaconRelaysTheBatteryAndKeepsMissingValuesMissing() {
        val client = AndroidBeaconLanClient()
        val power = JSONObject().put("age_ms", 900).put("sources", org.json.JSONArray(listOf("USB_C", "FUTURE")))
            .put("battery_attached", true).put("battery_percent", 0).put("usbc_power_w", 38.0)
        val read = client.dishPower(beacon, status(power), 5_000L)!!
        assertEquals(0, read.source.battery!!.stateOfChargePercent)
        assertNull(read.source.battery!!.charging)
        assertNull(read.source.battery!!.temperatureC)
        assertEquals(setOf(DishSupply.USB_C), read.source.supplies)
        assertEquals(38f, read.source.usbC!!.powerWatts!!, 0f)
        assertNull(read.source.usbC!!.maxPowerWatts)
        assertEquals(900L, read.ageMillis)
    }

    @Test fun olderBeaconsAndInvalidPowerObjectsAreJustAbsent() {
        val client = AndroidBeaconLanClient()
        val valid = JSONObject().put("age_ms", 0).put("battery_percent", 50)
        assertNotNull(client.dishPower(beacon, status(valid), 0L))
        // ESP32 firmware and earlier Hosts: no capability, no object.
        assertNull(client.dishPower(beacon.copy(capabilities = setOf("status", "history_v1")), status(valid), 0L))
        assertNull(client.dishPower(beacon, status(null), 0L))
        assertNull(client.dishPower(beacon.copy(id = "other"), status(valid), 0L))
        listOf(JSONObject().put("battery_percent", 50), JSONObject().put("age_ms", -1).put("battery_percent", 50),
            JSONObject().put("age_ms", 15_001).put("battery_percent", 50), JSONObject().put("age_ms", 0),
            JSONObject().put("age_ms", 0).put("battery_percent", 101), JSONObject().put("age_ms", 0).put("battery_percent", "50"),
            JSONObject().put("age_ms", 0).put("battery_attached", false).put("battery_percent", 50)
        ).forEach { assertNull(it.toString(), client.dishPower(beacon, status(it), 0L)) }
    }
}
