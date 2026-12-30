package io.github.strongsand.lshell.ar

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArLocationPolicyTest {
    private fun fix(gps: Boolean, accuracy: Float?, second: Long) = ArFix(gps, accuracy, second * 1_000_000_000L)
    private fun accepts(current: ArFix?, candidate: ArFix, nowSecond: Long) =
        ArLocationPolicy.accepts(current, candidate, nowSecond * 1_000_000_000L)

    @Test fun `network replaces an expired GPS fix even when less accurate`() {
        val gps = fix(true, 4f, 100)
        assertFalse(accepts(gps, fix(false, 40f, 110), 110))
        assertFalse(accepts(gps, fix(false, 40f, 130), 130))
        assertTrue(accepts(gps, fix(false, 40f, 131), 131))
    }

    @Test fun `GPS and the first fix always enter, and an older network fix never does`() {
        assertTrue(accepts(null, fix(false, null, 1), 100))
        assertTrue(accepts(fix(false, 10f, 100), fix(true, 30f, 101), 101))
        assertFalse(accepts(fix(true, 50f, 100), fix(false, 10f, 40), 200))
    }

    @Test fun `unknown accuracy does not win over a known one`() {
        assertFalse(accepts(fix(true, 20f, 100), fix(false, null, 101), 101))
        assertTrue(accepts(fix(false, 20f, 100), fix(false, 20f, 101), 101))
    }
}
