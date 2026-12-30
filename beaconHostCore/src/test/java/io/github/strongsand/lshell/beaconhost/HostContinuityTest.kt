package io.github.strongsand.lshell.beaconhost

import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

class HostContinuityTest {
    private val status = DishObservation("CONNECTED", 100L, 2)
    private fun ring(current: Long, size: Int = 900, roundTrip: Long = 0) = List(size) { 8f }.let {
        DishyGrpcClient.HistoryReading(current, it, it, it, List(size) { 0f }, it, roundTripMs = roundTrip)
    }

    /** Elapsed times as BeaconStore saves them; counter c is ready at c seconds. */
    private fun collect(seed: Long, jitter: Int, skip: LongRange? = null, size: Int = 900): List<Pair<Long, Long>> {
        val random = Random(seed)
        val phase = random.nextInt(1_000)
        var origin: Long? = null
        var after: Long? = null
        return buildList {
            for (nominal in 1_000_000L + phase..1_600_000L step 5_000L) {
                val readAt = nominal + random.nextInt(2 * jitter + 1) - jitter
                if (skip != null && readAt / 1_000 in skip) continue
                val back = random.nextInt(jitter + 1).toLong()
                val elapsed = readAt + back
                val history = ring(readAt / 1_000 + 1, size, back * 2)
                origin = HostPolicy.elapsedOrigin(history, elapsed, origin)
                val age = elapsed - (origin!! + (history.current - 1) * 1_000)
                assertTrue("a sample is never newer than its receipt", age >= 1_000)
                HostPolicy.project(history, status, WALL + elapsed, after, age).forEach {
                    add(it.counter!! to HostTimePolicy.sampleElapsed(elapsed, HostTimePolicy.legacyAge(it.capturedAt, it.timestamp)!!)!!)
                }
                after = history.current
            }
        }
    }

    @Test fun jitterKeepsConsecutiveCountersOneSecondApart() {
        for (jitter in listOf(50, 250, 300)) repeat(100) { seed ->
            val rows = collect(seed.toLong(), jitter)
            assertEquals(rows.first().first + rows.size - 1, rows.last().first)
            val steps = rows.zipWithNext { a, b -> b.second - a.second }
            assertTrue("jitter $jitter seed $seed", steps.all { it <= 1_000L })
            // Counter phase plus delay spans under two seconds, so all corrections together do too.
            assertTrue(steps.sumOf { 1_000L - it } <= 2_000L)
            assertTrue("time line settles", steps.takeLast(400).count { it != 1_000L } <= 1)
        }
    }

    @Test fun samplesThatLeftTheRingStayMissing() {
        val rows = collect(5, 250, skip = 1_200L..1_300L, size = 30)
        val (before, after) = rows.zipWithNext().single { (a, b) -> b.first != a.first + 1 }
        assertTrue(after.first - before.first > 60)
        assertTrue(kotlin.math.abs((after.second - before.second) - (after.first - before.first) * 1_000) <= 1_000)
    }

    @Test fun withoutAPreviousReadingTheNewestSampleKeepsItsAge() {
        val history = ring(50)
        val origin = HostPolicy.elapsedOrigin(history, 900_000, null)
        assertEquals(899_000L, origin + 49_000)
    }

    private companion object { const val WALL = 1_790_000_000_000L }
}
