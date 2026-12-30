package io.github.strongsand.lshell.beacon

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BeaconOperatingModeTest {
    private val caps = setOf(BEACON_MODE_CAPABILITY, POWER_SIMULATION_CAPABILITY, "electrical_v1")
    private val key = "00".repeat(32) // Synthetic test credential.
    private val id = "a".repeat(32)
    private val nonce = "b".repeat(32)
    private fun status(): JSONObject = javaClass.getResourceAsStream("/beacon_power_http_contract.json")!!
        .bufferedReader().use { JSONObject(it.readText()).getJSONObject("status") }.put("operation", operation())
    private fun operation(active: String = "complete", sensor: String = "ready") = JSONObject()
        .put("schema_version", 1).put("active_mode", active).put("pending_mode", JSONObject.NULL)
        .put("available_modes", JSONArray(listOf("starlink", "energy_only", "complete")))
        .put("energy_source", "simulated").put("sensor", JSONObject().put("state", sensor))
        .put("error", "none")
    private fun reply(active: String = "complete", pending: String = "none", error: String = "none",
        request: String = "complete", boot: Long = 7): JSONObject {
        val proof = "MODE\noperation_mode\n$id\n$nonce\n$boot\n$request\n$active\n$pending\n$error"
        return JSONObject().put("ok", true).put("boot_id", boot).put("active_mode", active)
            .put("pending_mode", pending).put("error", error).put("response_mac", BeaconManagementAuth.sign(key, proof))
    }
    @Test fun legacyFirmwareAndLabDoNotRequireModeExtension() {
        assertNull(BeaconModeProtocol.parse(status(), emptySet()))
        val legacy = BeaconPowerParser.parse(status().removeOperation(), setOf(POWER_SIMULATION_CAPABILITY))
        assertEquals(BeaconPowerCondition.VALID, legacy.condition)
        assertEquals(48.0, legacy.reading!!.powerW!!, 0.0)
    }
    private fun JSONObject.removeOperation() = apply { remove("operation") }

    @Test fun supportedModesComeFromFirmwareAndMalformedExtensionEnablesNothing() {
        val parsed = BeaconModeProtocol.parse(status(), caps)!!
        assertEquals(BeaconOperatingMode.entries.toSet(), parsed.available)
        assertEquals(BeaconOperatingMode.COMPLETE, parsed.active)
        for (bad in listOf(operation().put("schema_version", 2), operation().put("active_mode", "future"),
            operation().put("available_modes", JSONArray(listOf("complete"))),
            operation().put("energy_source", "unavailable"), operation().put("pending_mode", "bad"))) {
            val wire = status().put("operation", bad)
            assertNull(BeaconModeProtocol.parse(wire, caps))
            assertNull(BeaconPowerParser.parse(wire, caps).reading)
        }
    }
    @Test fun disabledEnergyCannotLeakOldValuesOrChartPoints() {
        val enabled = BeaconPowerParser.parse(status(), caps)
        val before = BeaconPowerSession().accept(id, enabled, 0)
        assertEquals(1, before.points.size)
        val disabled = BeaconPowerParser.parse(status().put("operation", operation("starlink", "disabled")), caps)
        assertEquals(BeaconPowerCondition.DISABLED, disabled.condition)
        val after = before.accept(id, disabled, 1)
        assertNull(after.visible(1)); assertTrue(after.points.isEmpty())
        assertEquals(BeaconPowerOrigin.UNAVAILABLE, after.origin)
    }
    @Test fun normalBuildWithoutSensorIsUnavailableNeverZeroOrReal() {
        val wire = status().removeOperation().put("operation", operation("starlink", "unconfigured")
            .put("energy_source", "unavailable").put("available_modes", JSONArray(listOf("starlink"))))
        wire.remove("electrical")
        val state = BeaconModeProtocol.parse(wire, caps)!!
        assertEquals(setOf(BeaconOperatingMode.STARLINK), state.available)
        val power = BeaconPowerParser.parse(wire, caps)
        assertEquals(BeaconPowerCondition.UNCONFIGURED, power.condition)
        assertNull(power.reading)
    }
    @Test fun explicitSensorFailuresHideEvenPreviouslyUsableElectricalEnvelope() {
        for ((sensor, expected) in listOf("absent" to BeaconPowerCondition.SENSOR_ABSENT,
            "disconnected" to BeaconPowerCondition.SENSOR_DISCONNECTED, "invalid" to BeaconPowerCondition.INVALID,
            "stale" to BeaconPowerCondition.STALE)) {
            val power = BeaconPowerParser.parse(status().put("operation", operation(sensor = sensor)), caps)
            assertEquals(expected, power.condition); assertNull(power.reading)
        }
    }
    @Test fun realZeroAndSignedValuesRetainTheirWireMeaning() {
        for (current in listOf(-2.0, 0.0, 2.0)) {
            val wire = status().put("operation", operation().put("energy_source", "real"))
            wire.getJSONObject("electrical").put("source", "ina228").put("simulated", false)
                .put("current_a", current).put("power_w", current * 24).put("energy_wh", current)
            val value = BeaconPowerParser.parse(wire, caps).reading!!
            assertEquals(BeaconPowerOrigin.REAL, value.origin)
            assertEquals(current, value.currentA!!, 0.0)
            assertEquals(current, value.energyWh!!, 0.0)
        }
    }
    @Test fun modeMetadataCannotHideSimulationOrProvePhysicalData() {
        val wire = status().put("operation", operation().put("energy_source", "real"))
        assertEquals(BeaconPowerOrigin.SIMULATED, BeaconPowerParser.parse(wire, caps).reading!!.origin)
        wire.getJSONObject("electrical").remove("simulated")
        assertNull(BeaconPowerParser.parse(wire, caps).reading)
    }
    @Test fun missingCurrentStillMissingWithModeExtension() {
        val wire = status()
        wire.getJSONObject("electrical").put("current_a", JSONObject.NULL).put("power_w", JSONObject.NULL)
        val value = BeaconPowerParser.parse(wire, caps)
        assertEquals(BeaconPowerCondition.PARTIAL, value.condition)
        assertNull(value.reading!!.currentA); assertNull(value.reading!!.powerW)
    }
    @Test fun modeCommandProofBindsBootTargetIdentityAndNonce() {
        val message = BeaconModeProtocol.requestMessage(id, nonce, 7, "complete")
        assertEquals("POST\noperation_mode\n$id\n$nonce\n7\ncomplete", message)
        val mac = BeaconManagementAuth.sign(key, message)
        // Matches the actual firmware ModeProof compiled to WASM, hashed with Node crypto.
        assertEquals("23d8235f79a0495286d7986af581ef5a65226601fc086dd56a41afd34a4a9731", mac)
        for (changed in listOf(BeaconModeProtocol.requestMessage(id, nonce, 8, "complete"),
            BeaconModeProtocol.requestMessage(id, nonce, 7, "energy_only"),
            BeaconModeProtocol.requestMessage(id, "c".repeat(32), 7, "complete"),
            BeaconModeProtocol.requestMessage("c".repeat(32), nonce, 7, "complete"))) {
            assertThrows(IllegalArgumentException::class.java) { BeaconManagementAuth.verify(key, changed, mac) }
        }
    }
    @Test fun acceptedResponseCannotBeSubstitutedForEffectiveConfirmation() {
        val signed = reply(active = "starlink", pending = "complete")
        assertEquals("bd39103735366a66e12a824f0fbf67f16422dbe0b482289b219e0046a9876158", signed.getString("response_mac"))
        val parsed = BeaconModeProtocol.verifyReply(signed, id, nonce, 7, "complete", key)
        assertEquals(BeaconOperatingMode.STARLINK, parsed.active)
        for ((field, value) in listOf("active_mode" to "complete", "pending_mode" to "none", "error" to "storage_error")) {
            val tampered = JSONObject(signed.toString()).put(field, value)
            assertThrows(IllegalArgumentException::class.java) {
                BeaconModeProtocol.verifyReply(tampered, id, nonce, 7, "complete", key)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            BeaconModeProtocol.verifyReply(signed, id, "c".repeat(32), 7, "complete", key)
        }
        assertThrows(IllegalArgumentException::class.java) {
            BeaconModeProtocol.verifyReply(signed, id, nonce, 8, "complete", key)
        }
    }
    @Test fun transitionWaitsForSignedEffectiveModeAndQueriesWithoutRepeatedWrites() = runBlocking {
        val calls = mutableListOf<String>()
        val result = confirmBeaconMode(BeaconOperatingMode.COMPLETE, exchange = { request ->
            calls += request
            val json = if (calls.size == 1) reply("starlink", "complete", request = request) else reply(request = request)
            BeaconModeProtocol.verifyReply(json, id, nonce, 7, request, key)
        }, wait = {})
        assertEquals(listOf("complete", "query"), calls)
        assertEquals(BeaconOperatingMode.COMPLETE, result.active)
    }
    @Test fun rebootErrorConflictingModeAndTimeoutCannotProduceSuccess() = runBlocking {
        for (failure in listOf("reboot", "storage_error", "conflict", "timeout")) {
            var calls = 0
            val outcome = runCatching {
                confirmBeaconMode(BeaconOperatingMode.COMPLETE, exchange = {
                    calls++
                    BeaconModeProtocol.Reply(if (failure == "reboot" && calls > 1) 8 else 7,
                        BeaconOperatingMode.STARLINK,
                        if (failure == "conflict") BeaconOperatingMode.ENERGY_ONLY else BeaconOperatingMode.COMPLETE,
                        if (failure == "storage_error") "storage_error" else "none")
                }, wait = {})
            }
            assertTrue(failure, outcome.isFailure)
        }
    }
    @Test fun leavingDuringConfirmationPropagatesCancellation() = runBlocking {
        val outcome = runCatching {
            confirmBeaconMode(BeaconOperatingMode.COMPLETE, exchange = {
                BeaconModeProtocol.Reply(7, BeaconOperatingMode.STARLINK, BeaconOperatingMode.COMPLETE, "none")
            }, wait = { throw CancellationException("test exit") })
        }
        assertTrue(outcome.exceptionOrNull() is CancellationException)
    }
    @Test fun rebootAndModeChangesDoNotBridgePowerSessions() {
        val initial = BeaconPowerSession().accept(id, BeaconPowerParser.parse(status(), caps), 0)
        val reboot = status().put("boot_id", 8)
        reboot.getJSONObject("electrical").put("boot_id", 8)
        val recovered = initial.disconnected().accept(id, BeaconPowerParser.parse(reboot, caps), 100)
        assertEquals(1, recovered.points.size); assertTrue(recovered.points.single().breakBefore)
        assertEquals(BeaconPowerCondition.VALID, recovered.condition(100))
        assertEquals(BeaconPowerCondition.STALE, recovered.condition(20_000))
    }
}
