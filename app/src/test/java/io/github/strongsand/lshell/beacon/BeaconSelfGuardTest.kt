package io.github.strongsand.lshell.beacon

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class BeaconSelfGuardTest {

    @Test
    fun blocksSameLocalBeaconIdEvenOnDifferentHost() {
        val guard = BeaconSelfGuard(
            localBeaconIdProvider = { "android-beacon-abc123" },
            localAddressesProvider = { setOf("192.168.1.10") },
        )
        val device = BeaconDevice(
            id = "ANDROID-BEACON-ABC123",
            name = "Pixel Collector",
            host = "192.168.1.99",
            port = 8443,
            implementation = "android",
        )
        val result = guard.check(device)
        assertTrue(result.isSelf)
        assertEquals(BeaconSelfMatchReason.SAME_BEACON_ID, result.reason)
    }

    @Test
    fun blocksSameLocalIpv4WithoutLocalIdCatchingStandaloneHost() {
        val guard = BeaconSelfGuard(
            localBeaconIdProvider = { null },
            localAddressesProvider = { setOf("192.168.1.42", "10.0.0.5") },
        )
        val standalone = BeaconDevice(
            id = "standalone-host-id",
            name = "Standalone Beacon",
            host = "192.168.1.42",
            port = 8443,
            implementation = "android",
        )
        val result = guard.check(standalone)
        assertTrue(result.isSelf)
        assertEquals(BeaconSelfMatchReason.LOCAL_INTERFACE_ADDRESS, result.reason)
    }

    @Test
    fun blocksSameLocalIpv6WithBracketsAndScope() {
        val guard = BeaconSelfGuard(
            localBeaconIdProvider = { null },
            localAddressesProvider = { setOf("fe80::1a2b:3c4d:5e6f:7890%wlan0") },
        )
        val device = BeaconDevice(
            id = "standalone-host-v6",
            name = "Standalone Beacon v6",
            host = "[fe80:0:0:0:1a2b:3c4d:5e6f:7890]",
            port = 8443,
            implementation = "android",
        )
        val result = guard.check(device)
        assertTrue(result.isSelf)
        assertEquals(BeaconSelfMatchReason.LOCAL_INTERFACE_ADDRESS, result.reason)
    }

    @Test
    fun blocksLoopbackHosts() {
        val guard = BeaconSelfGuard(
            localBeaconIdProvider = { null },
            localAddressesProvider = { emptySet() },
        )
        listOf("127.0.0.1", "127.0.1.1", "::1", "[::1]", "localhost", "0.0.0.0", "::", "[::]").forEach { host ->
            val result = guard.check("remote-id", host)
            assertTrue("Expected $host to be blocked", result.isSelf)
            assertEquals(BeaconSelfMatchReason.LOCAL_INTERFACE_ADDRESS, result.reason)
        }
    }

    @Test
    fun allowsValidRemoteHostWithDifferentIdAndIp() {
        val guard = BeaconSelfGuard(
            localBeaconIdProvider = { "local-host-id" },
            localAddressesProvider = { setOf("192.168.1.42", "fe80::1%wlan0") },
        )
        val remote = BeaconDevice(
            id = "other-phone-beacon",
            name = "Other Phone",
            host = "192.168.1.77",
            port = 8443,
            implementation = "android",
        )
        val result = guard.check(remote)
        assertFalse(result.isSelf)
        assertNull(result.reason)
        guard.requireRemote(remote) // must not throw
    }

    @Test
    fun syncManagerRefusesSelfBeforeCallingTransport() = runBlocking {
        val selfDevice = BeaconDevice("local-id", "Collector", "192.168.1.42", 8443, protocolVersion = 1)
        var transportTouched = false
        val guard = BeaconSelfGuard(
            localBeaconIdProvider = { "local-id" },
            localAddressesProvider = { setOf("192.168.1.42") },
        )
        val manager = BeaconSyncManager(
            historyStore = object : BeaconHistorySink {
                override fun latestBeaconSequence(beaconId: String) = 0L
                override fun importBeaconSamples(samples: List<BeaconSample>) = 0
                override fun close() {}
            },
            preferences = object : BeaconSyncCursor {
                override fun configuredBeacon() = selfDevice
                override fun pairedBeacon(): PairedBeacon? = null
                override fun lastSyncedSequence(beaconId: String) = 0L
                override fun setLastSyncedSequence(beaconId: String, sequence: Long) {}
            },
            transport = object : BeaconSyncTransport {
                override suspend fun historyInfo(device: BeaconDevice): Result<BeaconHistoryInfo> {
                    transportTouched = true
                    return Result.failure(IllegalStateException("should not be called"))
                }
                override suspend fun recordsAfter(device: BeaconDevice, sequence: Long, limit: Int): Result<BeaconSyncPage> {
                    transportTouched = true
                    return Result.failure(IllegalStateException("should not be called"))
                }
                override suspend fun acknowledge(device: BeaconDevice, sequence: Long): Result<Unit> {
                    transportTouched = true
                    return Result.failure(IllegalStateException("should not be called"))
                }
            },
            log = {},
            selfGuard = guard,
        )
        val outcome = manager.synchronize(selfDevice)
        assertTrue(outcome.isFailure)
        assertTrue(outcome.exceptionOrNull() is SelfBeaconPairingException)
        assertFalse(transportTouched)
    }

    @Test
    fun beaconHostStringsHaveExactKeyAndPlaceholderParityAcrossLocales() {
        val resRoot = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
        val pt = parseStringPlaceholders(File(resRoot, "values/beacon_host_strings.xml"))
        val en = parseStringPlaceholders(File(resRoot, "values-en/beacon_host_strings.xml"))
        val es = parseStringPlaceholders(File(resRoot, "values-es/beacon_host_strings.xml"))
        assertTrue("Expected non-empty beacon_host_strings.xml", pt.isNotEmpty())
        assertEquals("PT-BR vs EN key parity", pt.keys, en.keys)
        assertEquals("PT-BR vs ES key parity", pt.keys, es.keys)
        pt.forEach { (key, placeholders) ->
            assertEquals("EN placeholders for $key", placeholders, en[key])
            assertEquals("ES placeholders for $key", placeholders, es[key])
        }
    }

    private fun parseStringPlaceholders(file: File): Map<String, List<String>> {
        assertTrue("Missing resource file: ${file.path}", file.isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val regex = Regex("%\\d+\\$[sd]|%[sd]")
        val result = linkedMapOf<String, List<String>>()
        for (i in 0 until nodes.length) {
            val element = nodes.item(i) as Element
            val name = element.getAttribute("name")
            val text = element.textContent.orEmpty()
            result[name] = regex.findAll(text).map { it.value }.sorted().toList()
        }
        return result
    }
}
