package io.github.strongsand.lshell

import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.Assert.*
import org.junit.Test

class OrbitMotionTest {
    @Test fun tabsFollowTheirVisualOrderAndMirrorInRtl() {
        assertEquals(OrbitPageDirection(x = 1), OrbitMotion.pageDirection("HOME", "NETWORK", pop = false, rtl = false))
        assertEquals(OrbitPageDirection(x = -1), OrbitMotion.pageDirection("NETWORK", "HOME", pop = true, rtl = false))
        assertEquals(OrbitPageDirection(x = -1), OrbitMotion.pageDirection("HOME", "NETWORK", pop = false, rtl = true))
    }

    @Test fun detailsAndDeepLinksUseTheVerticalForwardAndBackMotion() {
        assertEquals(OrbitPageDirection(y = 1), OrbitMotion.pageDirection("HOME", "SIGNAL", pop = false, rtl = false))
        assertEquals(OrbitPageDirection(y = -1), OrbitMotion.pageDirection("SIGNAL", "HOME", pop = true, rtl = true))
        assertEquals(OrbitPageDirection(y = 1), OrbitMotion.pageDirection(null, "TRAFFIC", pop = false, rtl = false))
        assertEquals(OrbitPageDirection(), OrbitMotion.pageDirection("SPEED", "SPEED", pop = false, rtl = false))
    }

    @Test fun reducedMotionHasNoPagePanelOrDisclosureEffects() {
        val direction = OrbitPageDirection(y = 1)
        assertEquals(EnterTransition.None, OrbitMotion.pageEnter(direction, 24, 16, enabled = false))
        assertEquals(ExitTransition.None, OrbitMotion.pageExit(direction, 24, 16, enabled = false))
        val panel = OrbitMotion.panel(12, enabled = false)
        assertEquals(EnterTransition.None, panel.targetContentEnter)
        assertEquals(ExitTransition.None, panel.initialContentExit)
        assertEquals(EnterTransition.None, OrbitMotion.disclosureEnter(false))
        assertEquals(ExitTransition.None, OrbitMotion.disclosureExit(false))
    }
    @Test fun distanceUsesVisualCoordinatesAndNearSelectionsSettleFaster() {
        assertEquals(500f, OrbitMotion.travelDistance(1f, 1f, 300f, 400f), .001f)
        val near = OrbitMotion.chartSpring(10f)
        val middle = OrbitMotion.chartSpring(80f)
        val far = OrbitMotion.chartSpring(300f)
        assertTrue(near.stiffness > middle.stiffness)
        assertTrue(middle.stiffness > far.stiffness)
        assertTrue(far.dampingRatio >= .85f)
        assertTrue(OrbitMotion.maximumChartTravelMs <= 500)
    }

    @Test fun springStartsAtCurrentPositionRetainsVelocityAndHasSmallOvershoot() {
        val animation = TargetBasedAnimation(OrbitMotion.chartSpring(300f), Float.VectorConverter,
            0f, 1f, initialVelocity = .8f)
        assertEquals(0f, animation.getValueFromNanos(0), .0001f)
        assertEquals(.8f, animation.getVelocityVectorFromNanos(0).value, .001f)
        for (ms in 0L..600L step 4) {
            assertTrue(animation.getValueFromNanos(ms * 1_000_000) <= 1.01f)
        }
        assertEquals(1f, animation.getValueFromNanos(animation.durationNanos), .0001f)
    }

    @Test fun noTravelForMissingSameSampleCrossGapOrDirectFingerInput() {
        val a = ChartMotionTarget(20, Offset(.1f, .4f), 10)
        val b = ChartMotionTarget(270, Offset(.9f, .6f), 10)
        assertTrue(chartCanTravel(a, b, false))
        assertFalse(chartCanTravel(a, b, true))
        assertFalse(chartCanTravel(a, b.copy(segment = 200), false))
        assertFalse(chartCanTravel(a, a.copy(position = Offset(.2f, .5f)), false))
        assertFalse(chartCanTravel(null, b, false))
        assertFalse(chartCanTravel(a, null, false))
    }

    @Test fun reducedMotionSnapsForEverySemanticRole() {
        for (role in OrbitMotionRole.entries) assertTrue(OrbitMotion.spec<Float>(role, false) is SnapSpec)
    }

    @Test fun interruptionsStartAtTheDisplayedPositionWithItsExistingVelocity() {
        val first = TargetBasedAnimation(OrbitMotion.chartSpring(300f), Float.VectorConverter, .1f, .9f)
        val at = 70_000_000L
        val position = first.getValueFromNanos(at)
        val velocity = first.getVelocityVectorFromNanos(at).value
        val redirected = TargetBasedAnimation(OrbitMotion.chartSpring(100f), Float.VectorConverter,
            position, .2f, initialVelocity = velocity)
        assertEquals(position, redirected.getValueFromNanos(0), .00001f)
        assertEquals(velocity, redirected.getVelocityVectorFromNanos(0).value, .00001f)
        assertEquals(.2f, redirected.getValueFromNanos(redirected.durationNanos), .00001f)
    }

    @Test fun periodGeometryReducedMotionAndTelemetryUpdatesDoNotRestartTravel() {
        val point = ChartMotionTarget(20, Offset(.1f, .4f), 10)
        val before = ChartMotionRequest(point, false, true, "period A", Size(300f, 200f))
        val next = before.copy(target = point.copy(time = 270, position = Offset(.9f, .6f)))
        assertTrue(chartShouldTravel(before, next))
        assertFalse(chartShouldTravel(before, next.copy(domain = "period B")))
        assertFalse(chartShouldTravel(before, next.copy(sizeDp = Size(200f, 300f))))
        assertFalse(chartShouldTravel(before, next.copy(enabled = false)))
        assertFalse(chartShouldTravel(before, before.copy(target = point.copy(position = Offset(.2f, .3f)))))
    }

    @Test fun invalidDrawingCoordinatesNeverStartTravelAndZeroIsAValidBoundary() {
        assertTrue(chartPositionValid(Offset.Zero))
        assertTrue(chartPositionValid(Offset(1f, 1f)))
        for (x in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -1f, 1.1f)) {
            assertFalse(chartPositionValid(Offset(x, .5f)))
            assertFalse(chartPositionValid(Offset(.5f, x)))
        }
    }

    @Test fun continuityIndexSeparatesExplicitMissingAndUnsupportedTime() {
        fun p(t: Long, value: Double?, support: Long = 1000) = MetricHistoryPoint(t,
            value?.let { TrafficValue(it, TrafficOrigin.LOCAL_PHONE, support) })
        val points = listOf(p(0, 0.0), p(1000, 1.0), p(2000, null), p(3000, 2.0), p(8000, 3.0))
        val index = ChartSampleIndex(MetricHistorySeries(0, 10000, points, 0, emptyList()))
        assertEquals(index.segmentAt(0), index.segmentAt(1000))
        assertNull(index.segmentAt(2000))
        assertNotEquals(index.segmentAt(1000), index.segmentAt(3000))
        assertNotEquals(index.segmentAt(3000), index.segmentAt(8000))
        assertEquals(0.0, index.inspect(0)!!.measurement!!.value, 0.0)
    }

    private fun peak(role: OrbitMotionRole): Float {
        val animation = TargetBasedAnimation(OrbitMotion.spec<Float>(role, true), Float.VectorConverter, 0f, 1f)
        return (0L..1_500L step 2).maxOf { animation.getValueFromNanos(it * 1_000_000) }
    }

    @Test fun onlyMovementMayPassItsTargetAndOnlySlightly() {
        for (role in OrbitMotionRole.entries) assertTrue("$role", peak(role) <= 1.05f)
        // Colors, opacity and heights use these two.
        assertTrue(peak(OrbitMotionRole.STATE) <= 1.0001f)
        assertTrue(peak(OrbitMotionRole.DISCLOSURE) <= 1.002f)
    }

    @Test fun everySpringSettlesInHalfASecond() {
        for (role in OrbitMotionRole.entries) {
            val animation = TargetBasedAnimation(OrbitMotion.spec<Float>(role, true), Float.VectorConverter, 0f, 1f)
            assertEquals("$role", 1f, animation.getValueFromNanos(500_000_000), .01f)
        }
    }

    @Test fun reducedMotionSnapsSizesPositionsAndStateChanges() {
        for (role in OrbitMotionRole.entries) {
            assertTrue(OrbitMotion.size(role, false) is SnapSpec)
            assertTrue(OrbitMotion.offset(role, false) is SnapSpec)
            assertTrue(OrbitMotion.bounds(role, false) is SnapSpec)
        }
        for (change in listOf(OrbitMotion.stateChange(6, false), OrbitMotion.panel(0, false, shiftPx = 28))) {
            assertEquals(EnterTransition.None, change.targetContentEnter)
            assertEquals(ExitTransition.None, change.initialContentExit)
        }
    }

    @Test fun livePulseNeedsActivityMotionAndAVisibleScreen() {
        assertTrue(livePulseEnabled(active = true, motion = true, started = true))
        assertFalse(livePulseEnabled(active = false, motion = true, started = true))
        assertFalse(livePulseEnabled(active = true, motion = false, started = true))
        assertFalse(livePulseEnabled(active = true, motion = true, started = false))
    }

    @Test fun chartFadesForAnotherPeriodButNotForARefresh() {
        assertTrue(chartPeriodChanged(0, 0, 1_000, 61_000)) // first appearance
        assertFalse(chartPeriodChanged(1_000, 61_000, 1_000, 61_000))
        assertFalse(chartPeriodChanged(1_000, 61_000, 6_000, 66_000)) // live window moved on
        assertFalse(chartPeriodChanged(1_000, 61_000, 1_000, 90_000)) // recording in progress grew
        assertTrue(chartPeriodChanged(1_000, 61_000, 1_000 - 840_000, 61_000)) // 1 min to 15 min
        assertTrue(chartPeriodChanged(1_000, 61_000, 500, 9_000)) // a saved recording
    }
}
