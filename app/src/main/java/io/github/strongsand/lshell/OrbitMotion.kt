package io.github.strongsand.lshell

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.hypot

/** Presentation only: never use these specs to interpolate telemetry numbers. */
internal enum class OrbitMotionRole { TOUCH, STATE, SPATIAL, SETTLE, DISCLOSURE }

internal data class OrbitSpring(val damping: Float, val stiffness: Float)

internal data class OrbitPageDirection(val x: Int = 0, val y: Int = 0)

internal object OrbitMotion {
    const val maximumChartTravelMs = 420L
    private val arrival = CubicBezierEasing(.20f, .74f, .24f, 1f)
    private val departure = CubicBezierEasing(.40f, 0f, .72f, .56f)

    /** Distance a page or panel still covers while its scale settles. */
    private const val PAGE_SCALE = .97f
    private const val PANEL_SCALE = .985f

    /**
     * Things that move may pass their target by a hair (under 5% of the travel). Colors, opacity and
     * sizes may not: an overshooting color flickers and an overshooting height pushes its neighbours.
     */
    fun parameters(role: OrbitMotionRole) = when (role) {
        OrbitMotionRole.TOUCH -> OrbitSpring(.70f, 1300f)
        OrbitMotionRole.STATE -> OrbitSpring(1f, 700f)
        OrbitMotionRole.SPATIAL -> OrbitSpring(.80f, 380f)
        OrbitMotionRole.SETTLE -> OrbitSpring(.75f, 750f)
        OrbitMotionRole.DISCLOSURE -> OrbitSpring(.92f, 460f)
    }

    fun <T> spec(role: OrbitMotionRole, enabled: Boolean): FiniteAnimationSpec<T> =
        if (enabled) parameters(role).let { spring(dampingRatio = it.damping, stiffness = it.stiffness) }
        else snap()

    // Pixel thresholds end the spring on the last visible pixel instead of running idle frames after it.
    fun size(role: OrbitMotionRole, enabled: Boolean): FiniteAnimationSpec<IntSize> =
        thresholded(role, enabled, IntSize.VisibilityThreshold)
    fun offset(role: OrbitMotionRole, enabled: Boolean): FiniteAnimationSpec<IntOffset> =
        thresholded(role, enabled, IntOffset.VisibilityThreshold)
    fun bounds(role: OrbitMotionRole, enabled: Boolean): FiniteAnimationSpec<Rect> =
        thresholded(role, enabled, Rect.VisibilityThreshold)
    private fun <T> thresholded(role: OrbitMotionRole, enabled: Boolean, threshold: T): FiniteAnimationSpec<T> =
        if (enabled) parameters(role).let { spring(it.damping, it.stiffness, threshold) } else snap()

    fun <T> arrive(durationMs: Int) = tween<T>(durationMs, easing = arrival)
    fun <T> depart(durationMs: Int) = tween<T>(durationMs, easing = departure)

    fun pageDirection(from: String?, to: String?, pop: Boolean, rtl: Boolean): OrbitPageDirection {
        if (from == to) return OrbitPageDirection()
        val roots = BottomNavigationPresentation.primaryTabs
        val fromIndex = roots.indexOfFirst { it.name == from }
        val toIndex = roots.indexOfFirst { it.name == to }
        if (fromIndex >= 0 && toIndex >= 0) {
            val step = if (toIndex > fromIndex) 1 else -1
            return OrbitPageDirection(x = if (rtl) -step else step)
        }
        return OrbitPageDirection(y = if (pop) -1 else 1)
    }

    fun pageEnter(direction: OrbitPageDirection, lateralPx: Int, verticalPx: Int, enabled: Boolean): EnterTransition {
        if (!enabled) return EnterTransition.None
        val spatial = offset(OrbitMotionRole.SPATIAL, true)
        if (direction.x != 0) return fadeIn(arrive(225)) + slideInHorizontally(spatial) { lateralPx * direction.x }
        val moved = fadeIn(arrive(225)) + slideInVertically(spatial) { verticalPx * direction.y }
        // A detail grows into place; the page below it only slides back.
        return if (direction.y > 0) moved + scaleIn(spec(OrbitMotionRole.SPATIAL, true), PAGE_SCALE) else moved
    }

    fun pageExit(direction: OrbitPageDirection, lateralPx: Int, verticalPx: Int, enabled: Boolean): ExitTransition {
        if (!enabled) return ExitTransition.None
        if (direction.x != 0) return fadeOut(depart(185)) + slideOutHorizontally(depart(185)) { -lateralPx * direction.x / 2 }
        val moved = fadeOut(depart(185)) + slideOutVertically(depart(185)) { -verticalPx * direction.y / 2 }
        return if (direction.y < 0) moved + scaleOut(depart(185), PAGE_SCALE) else moved
    }

    /** Use only for a destination or panel changing identity. [shiftPx] is for panels that sit side by side. */
    fun panel(risePx: Int, enabled: Boolean, shiftPx: Int = 0): ContentTransform {
        val spatial = offset(OrbitMotionRole.SPATIAL, true)
        val enter = when {
            !enabled -> EnterTransition.None
            shiftPx != 0 -> fadeIn(arrive(220)) + slideInHorizontally(spatial) { shiftPx }
            risePx != 0 -> fadeIn(arrive(220)) + slideInVertically(spatial) { risePx } +
                scaleIn(spec(OrbitMotionRole.SPATIAL, true), PANEL_SCALE)
            else -> fadeIn(arrive(220))
        }
        val exit = if (enabled) fadeOut(depart(145)) else ExitTransition.None
        return ContentTransform(enter, exit,
            sizeTransform = SizeTransform { _, _ -> size(OrbitMotionRole.STATE, enabled) })
    }

    /** A short state label or icon replacing another. Its size changes at once, so nothing around it chases it. */
    fun stateChange(risePx: Int, enabled: Boolean): ContentTransform = ContentTransform(
        if (enabled) fadeIn(arrive(210)) + slideInVertically(offset(OrbitMotionRole.SPATIAL, true)) { risePx }
            else EnterTransition.None,
        if (enabled) fadeOut(depart(110)) else ExitTransition.None, sizeTransform = null)

    fun disclosureEnter(enabled: Boolean): EnterTransition = if (enabled)
        fadeIn(arrive(205)) + expandVertically(expandFrom = Alignment.Top, animationSpec = size(OrbitMotionRole.DISCLOSURE, true))
        else EnterTransition.None

    fun disclosureExit(enabled: Boolean): ExitTransition = if (enabled)
        fadeOut(depart(130)) + shrinkVertically(shrinkTowards = Alignment.Top, animationSpec = size(OrbitMotionRole.STATE, true))
        else ExitTransition.None

    /** Real visual distance in dp, not the number of samples or their time spacing. */
    fun travelDistance(dx: Float, dy: Float, widthDp: Float, heightDp: Float): Float =
        hypot(dx * widthDp, dy * heightDp)

    fun chartSpring(distanceDp: Float): SpringSpec<Float> = spring(
        dampingRatio = .90f,
        stiffness = when {
            distanceDp < 24f -> 1600f
            distanceDp < 120f -> 1000f
            else -> 700f
        }, visibilityThreshold = .0001f
    )
}
