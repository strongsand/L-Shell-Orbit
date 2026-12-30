package io.github.strongsand.lshell.beaconhost

import io.github.strongsand.lshell.beaconprotocol.*
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class HostApiTest {
    private val id = "12345678-1234-1234-1234-123456789abc"
    private val token = "00".repeat(32)
    private var ack = 0L
    private var paired = false
    private val storage = object : HostApiStorage {
        override fun identity() = id
        override fun historyInfo() = JSONObject().put("oldest_sequence", 1).put("newest_sequence", 2)
            .put("record_count", 2).put("acknowledged_sequence", ack)
        override fun history(after: Long, limit: Int): JSONObject {
            require(after >= 0 && limit in 1..500)
            return JSONObject().put("records", JSONArray()).put("next_sequence", after).put("has_more", false)
        }
        override fun paired() { paired = true }
        override fun acknowledge(sequence: Long) { require(sequence in 1..2); ack = maxOf(ack, sequence) }
    }
    private val api = HostApi(storage, token, "test", { JSONObject().put("power_watts", JSONObject.NULL).put("download_mbps", 0) }, { 10L })
    private fun request(path: String, method: String = "GET", body: String = "", auth: String = "") =
        api.handle(LanRequest(method, path, auth, body))
    private fun nonce(): String {
        val client = "b".repeat(32)
        val response = request("/v1/management/challenge?action=ack&beacon_id=$id&client_nonce=$client", auth =
            "Beacon-HMAC " + BeaconProtocol.sign(token, BeaconProtocol.challengeRequest("ack", id, client)))
        assertEquals(200, response.status)
        val json = JSONObject(response.json)
        BeaconProtocol.verify(token, BeaconProtocol.challengeResponse("ack", client, id, json.getString("nonce"),
            0, false, 0, 2, 2), json.getString("response_mac"))
        return json.getString("nonce")
    }
    @Test fun publicEndpointsAdvertiseCompatibleSchemaWithoutSecret() {
        for (path in listOf("/v1/info", "/v1/status", "/v1/history/info", "/v1/history?after=0&limit=500")) {
            val response = request(path)
            assertEquals(200, response.status); assertFalse(response.json.contains(token))
        }
        val info = JSONObject(request("/v1/info").json)
        assertEquals("android", info.getString("implementation")); assertEquals(id, info.getString("beacon_id"))
        assertTrue(info.getJSONArray("capabilities").toString().contains("absolute_timestamp_v1"))
        val status = JSONObject(request("/v1/status").json)
        assertTrue(status.isNull("power_watts")); assertEquals(0, status.getInt("download_mbps"))
    }
    @Test fun paginationRejectsNegativeCursorAndOversizedLimit() {
        assertEquals(400, request("/v1/history?after=-1&limit=500").status)
        assertEquals(400, request("/v1/history?after=0&limit=501").status)
        assertEquals(400, request("/v1/history?after=0&limit=0").status)
    }
    @Test fun authenticatedAckPersistsAndReturnsAuthenticatedAcceptance() {
        val nonce = nonce()
        assertTrue(paired)
        val signature = BeaconProtocol.sign(token, BeaconProtocol.historyAck(id, nonce, 2))
        val response = request("/v1/history/ack", "POST", "beacon_id=$id&nonce=$nonce&sequence=2", "Beacon-HMAC $signature")
        assertEquals(200, response.status); assertEquals(2L, ack)
        BeaconProtocol.verify(token, BeaconProtocol.accepted("ack", id, nonce, 2), JSONObject(response.json).getString("response_mac"))
        assertEquals(400, request("/v1/history/ack", "POST", "beacon_id=$id&nonce=$nonce&sequence=2", "Beacon-HMAC $signature").status)
    }
    @Test fun unauthenticatedAndFutureAckCannotChangeStorage() {
        assertEquals(400, request("/v1/history/ack", "POST", "sequence=2").status)
        val nonce = nonce()
        val signature = BeaconProtocol.sign(token, BeaconProtocol.historyAck(id, nonce, 5000))
        assertEquals(400, request("/v1/history/ack", "POST", "beacon_id=$id&nonce=$nonce&sequence=5000", "Beacon-HMAC $signature").status)
        assertEquals(0L, ack)
    }
    @Test fun androidDoesNotImplementPhysicalBeaconDestructiveOrAnchorEndpoints() {
        for (path in listOf("/v1/factory-reset", "/v1/history/discard", "/v1/time/anchor"))
            assertEquals(404, request(path, "POST").status)
    }
    @Test fun unrecoverableHistoryStillReturns409WithoutInventedRecords() {
        val invalid = object : HostApiStorage by storage {
            override fun history(after: Long, limit: Int): JSONObject = throw InvalidHostTime()
        }
        val response = HostApi(invalid,token,"test",{ JSONObject() },{10L})
            .handle(LanRequest("GET","/v1/history?after=0&limit=500","",""))
        assertEquals(409,response.status)
        val json = JSONObject(response.json)
        assertEquals("historical_time_unrecoverable",json.getString("code"))
        assertFalse(json.has("records")); assertEquals(0L,ack)
    }
    @Test fun challengeReflectsPendingMetadataAndFailedAckConsumesNonceRequiringFreshChallenge() {
        var currentAck = 4L
        var failPersistence = true
        val pendingStorage = object : HostApiStorage by storage {
            override fun historyInfo() = JSONObject()
                .put("oldest_sequence", 5L)
                .put("newest_sequence", 7L)
                .put("record_count", 3L)
                .put("acknowledged_sequence", currentAck)
                .put("pending_records", 7L - currentAck)
            override fun acknowledge(sequence: Long) {
                require(sequence in 5L..7L)
                if (failPersistence) throw android.database.sqlite.SQLiteException("Simulated ACK persistence failure")
                currentAck = sequence
            }
        }
        val host = HostApi(pendingStorage, token, "test", { JSONObject() }, { 10L })
        val clientOne = "a".repeat(32)
        val challengeOne = host.handle(LanRequest(
            "GET",
            "/v1/management/challenge?action=ack&beacon_id=$id&client_nonce=$clientOne",
            "Beacon-HMAC " + BeaconProtocol.sign(token, BeaconProtocol.challengeRequest("ack", id, clientOne)),
            ""
        ))
        assertEquals(200, challengeOne.status)
        val challengeJson = JSONObject(challengeOne.json)
        val firstNonce = challengeJson.getString("nonce")
        assertEquals(id, challengeJson.getString("beacon_id"))
        assertEquals(0L, challengeJson.getLong("boot_id"))
        assertFalse(challengeJson.getBoolean("time_anchor_available"))
        assertEquals(4L, challengeJson.getLong("from_ack"))
        assertEquals(7L, challengeJson.getLong("through_sequence"))
        assertEquals(3L, challengeJson.getLong("record_count"))
        val expectedChallengeMac = BeaconProtocol.sign(
            token,
            BeaconProtocol.challengeResponse("ack", clientOne, id, firstNonce, 0L, false, 4L, 7L, 3L)
        )
        assertEquals(expectedChallengeMac, challengeJson.getString("response_mac"))
        BeaconProtocol.verify(
            token,
            BeaconProtocol.challengeResponse("ack", clientOne, id, firstNonce, 0L, false, 4L, 7L, 3L),
            challengeJson.getString("response_mac")
        )

        val firstAckSig = BeaconProtocol.sign(token, BeaconProtocol.historyAck(id, firstNonce, 7L))
        val failedAck = host.handle(LanRequest(
            "POST",
            "/v1/history/ack",
            "Beacon-HMAC $firstAckSig",
            "beacon_id=$id&nonce=$firstNonce&sequence=7"
        ))
        assertEquals(503, failedAck.status)
        assertEquals("STORAGE_ERROR", JSONObject(failedAck.json).getString("code"))
        assertEquals(4L, currentAck)

        failPersistence = false
        val replayedAck = host.handle(LanRequest(
            "POST",
            "/v1/history/ack",
            "Beacon-HMAC $firstAckSig",
            "beacon_id=$id&nonce=$firstNonce&sequence=7"
        ))
        assertEquals(400, replayedAck.status)
        assertEquals("INVALID_REQUEST", JSONObject(replayedAck.json).getString("code"))
        assertEquals(4L, currentAck)

        val clientTwo = "c".repeat(32)
        val challengeTwo = host.handle(LanRequest(
            "GET",
            "/v1/management/challenge?action=ack&beacon_id=$id&client_nonce=$clientTwo",
            "Beacon-HMAC " + BeaconProtocol.sign(token, BeaconProtocol.challengeRequest("ack", id, clientTwo)),
            ""
        ))
        assertEquals(200, challengeTwo.status)
        val secondNonce = JSONObject(challengeTwo.json).getString("nonce")
        assertNotEquals(firstNonce, secondNonce)

        val secondAckSig = BeaconProtocol.sign(token, BeaconProtocol.historyAck(id, secondNonce, 7L))
        val succeededAck = host.handle(LanRequest(
            "POST",
            "/v1/history/ack",
            "Beacon-HMAC $secondAckSig",
            "beacon_id=$id&nonce=$secondNonce&sequence=7"
        ))
        assertEquals(200, succeededAck.status)
        assertEquals(7L, currentAck)
        BeaconProtocol.verify(
            token,
            BeaconProtocol.accepted("ack", id, secondNonce, 7L),
            JSONObject(succeededAck.json).getString("response_mac")
        )
    }
}
