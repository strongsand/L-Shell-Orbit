package io.github.strongsand.lshell

import android.animation.ValueAnimator
import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Stable
class DashHaptics(private val view: View, private val level: () -> HapticLevel) {
    private var lastFeedback = -100L

    fun perform(feedback: DashFeedback = DashFeedback.TAP) {
        val now = SystemClock.uptimeMillis()
        if (!view.isAttachedToWindow || !view.hasWindowFocus() || !view.isHapticFeedbackEnabled || now - lastFeedback < 70L) return
        lastFeedback = now
        val gesture = hapticGesture(feedback, level()) ?: return
        val effect = when (gesture) {
            HapticGesture.TICK -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CLOCK_TICK
            HapticGesture.SOFT_TICK -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK else HapticFeedbackConstants.CLOCK_TICK
            HapticGesture.CONTEXT -> HapticFeedbackConstants.CONTEXT_CLICK
            HapticGesture.CONFIRM -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CONTEXT_CLICK
            HapticGesture.REJECT -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.CONTEXT_CLICK
            HapticGesture.START -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.GESTURE_START else HapticFeedbackConstants.CONTEXT_CLICK
            HapticGesture.END -> if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.GESTURE_END else HapticFeedbackConstants.CONTEXT_CLICK
            HapticGesture.ON -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.CLOCK_TICK
            HapticGesture.OFF -> if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.TOGGLE_OFF else HapticFeedbackConstants.CLOCK_TICK
        }
        // No forced vibrator fallback: View respects system settings and hardware support.
        runCatching { view.performHapticFeedback(effect) }
    }
}

@Composable
fun rememberDashHaptics(): DashHaptics {
    val view = LocalView.current
    val level = rememberUpdatedState(LocalExperience.current.haptics)
    return remember(view) { DashHaptics(view) { level.value } }
}

@Composable
fun hapticClick(feedback: DashFeedback = DashFeedback.TAP, action: () -> Unit): () -> Unit {
    val haptics = rememberDashHaptics()
    return { haptics.perform(feedback); action() }
}

@Composable
fun hapticToggle(action: (Boolean) -> Unit): (Boolean) -> Unit {
    val haptics = rememberDashHaptics()
    return { enabled ->
        haptics.perform(if (enabled) DashFeedback.TOGGLE_ON else DashFeedback.TOGGLE_OFF)
        action(enabled)
    }
}

/** Transform only the drawing; hit targets and gesture semantics stay unchanged. */
@Composable
fun Modifier.pressMotion(source: MutableInteractionSource, compression: Float = 0.97f): Modifier {
    val motion = LocalOrbitMotion.current
    val scale = remember(source) { Animatable(1f) }
    // Presses are collected here instead of read as state: a touch never recomposes the card.
    LaunchedEffect(source, motion, compression) {
        if (!motion) {
            scale.snapTo(1f)
            return@LaunchedEffect
        }
        val held = mutableSetOf<PressInteraction.Press>()
        var pressedAt = 0L
        var release: Job? = null
        // A new animateTo takes over the running one with its position and velocity.
        source.interactions.collect { interaction ->
            when (interaction) {
                is PressInteraction.Press -> {
                    held += interaction
                    pressedAt = SystemClock.uptimeMillis()
                    release?.cancel()
                    launch { scale.animateTo(compression, OrbitMotion.spec(OrbitMotionRole.TOUCH, true)) }
                }
                is PressInteraction.Release -> held -= interaction.press
                is PressInteraction.Cancel -> held -= interaction.press
                else -> return@collect
            }
            if (held.isEmpty()) release = launch {
                // Inside a scrolling list a quick tap is pressed and released in the same frame.
                if (interaction is PressInteraction.Release)
                    delay(MINIMUM_PRESS_MS - (SystemClock.uptimeMillis() - pressedAt))
                scale.animateTo(1f, OrbitMotion.spec(OrbitMotionRole.TOUCH, true))
            }
        }
    }
    return graphicsLayer { scaleX = scale.value; scaleY = scale.value }
}

private const val MINIMUM_PRESS_MS = 70L

/** A small shared entrance motion that also respects Android's reduced-motion setting. */
@Composable
fun Modifier.expressiveReveal(
    key: Any? = Unit,
    @Suppress("UNUSED_PARAMETER") delayMillis: Int = 0,
    distance: Dp = 12.dp
): Modifier {
    val animationsEnabled = LocalOrbitMotion.current
    val progress = remember(key) { Animatable(if (animationsEnabled) 0f else 1f) }
    val distancePx = with(LocalDensity.current) { distance.toPx() }

    LaunchedEffect(key, animationsEnabled) {
        if (!animationsEnabled) {
            progress.snapTo(1f)
        } else {
            progress.animateTo(targetValue = 1f, animationSpec = OrbitMotion.spec(OrbitMotionRole.SPATIAL, true))
        }
    }

    return this.graphicsLayer {
        val shown = if (animationsEnabled) progress.value else 1f
        alpha = .60f + .40f * shown.coerceIn(0f, 1f)
        translationY = (1f - shown) * distancePx
        val scale = .992f + .008f * shown
        scaleX = scale
        scaleY = scale
    }
}
