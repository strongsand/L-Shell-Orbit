package io.github.strongsand.lshell.beacon

import org.junit.Assert.*
import org.junit.Test

class NsdResolveQueueTest {
    private val queue = NsdResolveQueue<String>()

    @Test fun secondBeaconFoundWhileTheFirstResolvesIsNotLost() {
        assertEquals("A", queue.offer("a", "A"))
        assertNull(queue.offer("b", "B"))
        assertEquals("B", queue.finished(true))
        assertNull(queue.finished(true))
        assertEquals("C", queue.offer("c", "C"))
    }

    @Test fun aFailingBeaconGoesToTheBackAndNeverBlocksTheOther() {
        queue.offer("a", "A"); queue.offer("b", "B")
        assertEquals("B", queue.finished(false))
        assertEquals("A", queue.finished(true))
        assertEquals("A", queue.finished(false))
        assertNull("Attempts are bounded", queue.finished(false))
        assertEquals("A", queue.offer("a", "A")) // Announced again.
    }

    @Test fun repeatedAnnouncementsResolveOnceAndALostServiceLeaves() {
        queue.offer("a", "A")
        assertNull(queue.offer("a", "A"))
        queue.offer("b", "B1"); queue.offer("b", "B2"); queue.offer("c", "C")
        queue.remove("c")
        assertEquals("B2", queue.finished(true))
        assertNull(queue.finished(true))
    }
}
