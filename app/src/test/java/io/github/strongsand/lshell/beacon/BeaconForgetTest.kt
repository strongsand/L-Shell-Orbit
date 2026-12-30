package io.github.strongsand.lshell.beacon

import android.content.SharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class BeaconForgetTest {
    private val old = BeaconDevice("old", "Old", "192.0.2.1", 80, protocolVersion = 1)
    private val new = BeaconDevice("new", "New", "192.0.2.2", 80, protocolVersion = 1)
    private val stored = MemoryPreferences()
    private val preferences = BeaconPreferences(stored)
    private val sink = object : BeaconHistorySink {
        val newest = mutableMapOf<String, Long>()
        override fun latestBeaconSequence(beaconId: String) = newest[beaconId] ?: -1L
        override fun importBeaconSamples(samples: List<BeaconSample>): Int {
            samples.forEach { newest[it.beaconId] = maxOf(newest[it.beaconId] ?: 0L, it.sequence) }
            return samples.size
        }
        override fun close() {}
    }
    private fun transport(first: Long, onAck: suspend () -> Unit = {}, requested: MutableList<Long> = mutableListOf()) =
        object : BeaconSyncTransport {
            override suspend fun historyInfo(device: BeaconDevice) =
                Result.success(BeaconHistoryInfo(1, 1, first, first, 1, 1_000))
            override suspend fun recordsAfter(device: BeaconDevice, sequence: Long, limit: Int): Result<BeaconSyncPage> {
                requested += sequence
                return Result.success(if (sequence < first) BeaconSyncPage(listOf(BeaconSample(device.id, first, 1_234L)), first, false)
                    else BeaconSyncPage(emptyList(), sequence, false))
            }
            override suspend fun acknowledge(device: BeaconDevice, sequence: Long): Result<Unit> { onAck(); return Result.success(Unit) }
        }

    @Test fun forgettingDuringAnAckNeverContaminatesTheNextBeacon() = runBlocking {
        preferences.saveConfiguredBeacon(old)
        val acking = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val sync = async { BeaconSyncManager(sink, preferences, transport(500L, { acking.complete(Unit); release.await() }), log = {})
            .synchronize(old) }
        withTimeout(5_000) { acking.await() }
        preferences.clearPairing() // What the screen does at once.
        val forget = async { BeaconSyncGate.forgetCursor(preferences, old.id) }
        val pair = async { BeaconSyncGate.configure(preferences, new) }
        yield()
        assertFalse(forget.isCompleted)
        assertFalse("The new Beacon waits for the running import", pair.isCompleted)
        assertNull(preferences.configuredBeacon())
        release.complete(Unit)
        withTimeout(5_000) { sync.await(); forget.await(); pair.await() }
        assertEquals("new", preferences.configuredBeacon()?.id)
        assertEquals(0L, preferences.lastSyncedSequence(new.id))
        assertNull(preferences.lastSyncAtMillis())

        // The next Beacon numbers its records from the start; none may be skipped.
        val requested = mutableListOf<Long>()
        assertTrue(BeaconSyncManager(sink, preferences, transport(3L, requested = requested), log = {}).synchronize(new).isSuccess)
        assertEquals(listOf(0L), requested)
        assertEquals(3L, preferences.lastSyncedSequence(new.id))
    }

    @Test fun aCursorOnlyCountsForTheBeaconThatConfirmedIt() {
        preferences.saveConfiguredBeacon(old)
        preferences.setLastSyncedSequence(old.id, 40L)
        assertEquals(40L, preferences.lastSyncedSequence(old.id))
        assertEquals(0L, preferences.lastSyncedSequence(new.id))
        preferences.saveConfiguredBeacon(new)
        assertEquals(0L, preferences.lastSyncedSequence(new.id))
        preferences.setLastSyncedSequence(old.id, 41L) // A late ACK.
        assertEquals(0L, preferences.lastSyncedSequence(new.id))
    }

    @Test fun aCursorSavedByAnEarlierVersionStaysWithItsBeacon() {
        stored.edit().putString("configured_id", old.id).putLong("last_sequence", 77L).apply()
        assertEquals(77L, preferences.lastSyncedSequence(old.id))
        preferences.saveConfiguredBeacon(old.copy(host = "192.0.2.9"))
        assertEquals(77L, preferences.lastSyncedSequence(old.id))
        preferences.saveConfiguredBeacon(new)
        assertEquals(0L, preferences.lastSyncedSequence(new.id))
    }

    @Test fun pairingTheSameBeaconAgainKeepsItsCursor() = runBlocking {
        preferences.saveConfiguredBeacon(old)
        preferences.setLastSyncedSequence(old.id, 40L)
        BeaconSyncGate.configure(preferences, old)
        BeaconSyncGate.forgetCursor(preferences, old.id) // Late cleanup of an earlier forget.
        assertEquals(40L, preferences.lastSyncedSequence(old.id))
    }

    @Test fun discardAlsoBelongsToOneBeacon() {
        preferences.saveConfiguredBeacon(old)
        preferences.setLastSyncedSequence(old.id, 40L)
        assertThrows(IllegalArgumentException::class.java) { preferences.confirmDiscardThrough(old.id, 40L) }
        preferences.confirmDiscardThrough(old.id, 90L)
        assertEquals(90L, preferences.lastSyncedSequence(old.id))
    }

    private class MemoryPreferences : SharedPreferences {
        private val values = java.util.concurrent.ConcurrentHashMap<String, Any>()
        override fun getAll(): MutableMap<String, *> = values
        override fun getString(key: String, defValue: String?) = values[key] as String? ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?) = values[key] as MutableSet<String>? ?: defValues
        override fun getInt(key: String, defValue: Int) = values[key] as Int? ?: defValue
        override fun getLong(key: String, defValue: Long) = values[key] as Long? ?: defValue
        override fun getFloat(key: String, defValue: Float) = values[key] as Float? ?: defValue
        override fun getBoolean(key: String, defValue: Boolean) = values[key] as Boolean? ?: defValue
        override fun contains(key: String) = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit() = object : SharedPreferences.Editor {
            private val changes = mutableListOf<() -> Unit>()
            private fun put(key: String, value: Any?) = apply { changes += { if (value == null) values.remove(key) else values[key] = value } }
            override fun putString(key: String, value: String?) = put(key, value)
            override fun putStringSet(key: String, v: MutableSet<String>?) = put(key, v?.toMutableSet())
            override fun putInt(key: String, value: Int) = put(key, value)
            override fun putLong(key: String, value: Long) = put(key, value)
            override fun putFloat(key: String, value: Float) = put(key, value)
            override fun putBoolean(key: String, value: Boolean) = put(key, value)
            override fun remove(key: String) = put(key, null)
            override fun clear() = apply { changes += { values.clear() } }
            override fun commit(): Boolean { changes.forEach { it() }; return true }
            override fun apply() { commit() }
        }
    }
}
