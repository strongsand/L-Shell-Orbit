package io.github.strongsand.lshell

import io.github.strongsand.lshell.core.model.DishState
import io.github.strongsand.lshell.core.model.DishySnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class MonitorChecksTest {
    private fun online(time: Long) = DishySnapshot(timestamp = time, state = DishState.CONNECTED, isOnline = true)
    private fun elapsed() = System.nanoTime() / 1_000_000L
    private val placeholder = DishySnapshot(timestamp = 5, state = DishState.UNKNOWN)

    @Test fun aLossSeenBetweenChecksIsStillDeliveredAlthoughRepeatedOfflineSnapshotsAreEqual() = runBlocking {
        withTimeout(10_000) {
            val flow = MutableStateFlow(online(1))
            val checks = Channel<DishySnapshot>(Channel.UNLIMITED)
            val job = launch(Dispatchers.Default) {
                flow.collectMonitorChecks({ 400L }, ::elapsed) { checks.trySend(it) }
            }
            assertTrue(checks.receive().isOnline)
            // The screen polls faster than the monitor; every failure produces the same cached value.
            val offline = DishySnapshot.offlineFallback(online(2), "timeout")
            flow.value = online(2)
            repeat(5) { flow.value = offline.copy(); delay(5) }
            assertEquals(offline, checks.receive())
            job.cancelAndJoin()
        }
    }

    @Test fun fastSnapshotsAreLimitedToOneCheckPerIntervalAndTheNewestWins() = runBlocking {
        withTimeout(10_000) {
            val flow = MutableStateFlow(online(1))
            val checks = Channel<Pair<Long, Long>>(Channel.UNLIMITED)
            val job = launch(Dispatchers.Default) {
                flow.collectMonitorChecks({ 300L }, ::elapsed) { checks.trySend(elapsed() to it.timestamp) }
            }
            val first = checks.receive()
            for (time in 2L..10L) { flow.value = online(time); delay(5) }
            val second = checks.receive()
            assertEquals(1L, first.second)
            assertEquals(10L, second.second)
            assertTrue(second.first - first.first >= 300L)
            job.cancelAndJoin()
        }
    }

    @Test fun snapshotsWithOldWallTimesAreCheckedBecauseOnlyElapsedTimeCounts() = runBlocking {
        withTimeout(10_000) {
            var now = 1_000L
            val flow = MutableStateFlow(online(9_000_000_000))
            val checks = Channel<Long>(Channel.UNLIMITED)
            val job = launch { flow.collectMonitorChecks({ 60_000L }, { now }) { checks.trySend(it.timestamp) } }
            assertEquals(9_000_000_000L, checks.receive())
            now += 60_000L
            flow.value = online(1_000) // The phone clock was moved back by weeks.
            assertEquals(1_000L, checks.receive())
            job.cancelAndJoin()
        }
    }

    @Test fun thePlaceholderBeforeTheFirstReadingIsNotAnOfflineAnswer() = runBlocking {
        withTimeout(10_000) {
            val flow = MutableStateFlow(placeholder)
            val checks = Channel<DishySnapshot>(Channel.UNLIMITED)
            val job = launch { flow.collectMonitorChecks({ 60_000L }, ::elapsed) { checks.trySend(it) } }
            yield()
            flow.value = online(7)
            assertEquals(7L, checks.receive().timestamp)
            job.cancelAndJoin()
        }
    }

    @Test fun aStoppedMonitorAnswersTheTestAndNeverStartsByItself() {
        fun decide(action: String?, enabled: Boolean, running: Boolean) = MonitorCommandPolicy.decide(action, enabled, running)
        assertEquals(MonitorCommand.TEST_AND_STOP, decide(DishyMonitorService.ACTION_TEST, false, false))
        assertEquals(MonitorCommand.STOP, decide(DishyMonitorService.ACTION_START, false, false))
        assertEquals(MonitorCommand.STOP, decide(DishyMonitorService.ACTION_RESUME, false, false))
        assertEquals(MonitorCommand.STOP, decide(DishyMonitorService.ACTION_STOP, true, true))
        assertEquals(MonitorCommand.KEEP_RUNNING, decide(DishyMonitorService.ACTION_TEST, true, true))
        assertEquals(MonitorCommand.KEEP_RUNNING, decide(DishyMonitorService.ACTION_RESUME, true, true))
        assertEquals(MonitorCommand.RUN, decide(DishyMonitorService.ACTION_START, true, true)) // New interval.
        for (action in listOf(null, DishyMonitorService.ACTION_RESUME, DishyMonitorService.ACTION_TEST))
            assertEquals(MonitorCommand.RUN, decide(action, true, false))
    }

    @Test fun onlyBootAndUpdateResumeTheMonitorAndTheReceiverIsRegisteredForBoth() {
        assertTrue(MonitorCommandPolicy.resumesAfter("android.intent.action.BOOT_COMPLETED"))
        assertTrue(MonitorCommandPolicy.resumesAfter("android.intent.action.MY_PACKAGE_REPLACED"))
        assertFalse(MonitorCommandPolicy.resumesAfter("android.intent.action.TIME_SET"))
        assertFalse(MonitorCommandPolicy.resumesAfter(null))
        val manifest = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.exists() }.readText()
        val receiver = manifest.substringAfter("MonitorResumeReceiver").substringBefore("</receiver>")
        assertTrue("BOOT_COMPLETED" in receiver && "MY_PACKAGE_REPLACED" in receiver)
    }
}
