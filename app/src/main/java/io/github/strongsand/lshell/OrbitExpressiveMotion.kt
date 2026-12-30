package io.github.strongsand.lshell

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
internal fun rememberPressSource(): MutableInteractionSource = remember { MutableInteractionSource() }

/** One arrow for every disclosure. The rotation is read in the layer, so turning it recomposes nothing. */
@Composable
internal fun OrbitChevron(open: Boolean, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current) {
    val rotation = animateFloatAsState(if (open) 180f else 0f,
        OrbitMotion.spec(OrbitMotionRole.SETTLE, LocalOrbitMotion.current), label = "disclosure arrow")
    Icon(OrbitSymbols.ExpandMore, null, modifier.graphicsLayer { rotationZ = rotation.value }, tint)
}

/**
 * Collapsible body. [spacing] belongs to the body, so it opens and closes with it: place this in a
 * column without its own spacing, otherwise the gap appears at once.
 */
@Composable
internal fun OrbitDisclosureBody(open: Boolean, spacing: Dp = 0.dp, content: @Composable ColumnScope.() -> Unit) {
    val motion = LocalOrbitMotion.current
    AnimatedVisibility(open, enter = OrbitMotion.disclosureEnter(motion), exit = OrbitMotion.disclosureExit(motion)) {
        Column(Modifier.padding(top = spacing), verticalArrangement = Arrangement.spacedBy(spacing), content = content)
    }
}

/** Fades a lazy row in and out. Placement stays direct, so rows never trail behind a card that is still opening. */
@Composable
internal fun LazyItemScope.orbitItemFade(leaves: Boolean = true): Modifier =
    if (!LocalOrbitMotion.current) Modifier
    else Modifier.animateItem(fadeInSpec = OrbitMotion.arrive(210), placementSpec = null,
        fadeOutSpec = if (leaves) OrbitMotion.depart(140) else null)

/** For a card whose set of rows changes with its state, never for a changing reading. */
@Composable
internal fun Modifier.orbitContentSize(): Modifier =
    if (LocalOrbitMotion.current) animateContentSize(OrbitMotion.size(OrbitMotionRole.STATE, true)) else this

/** Card background that changes color while drawing, without recomposing the card. Pair it with a transparent Surface. */
@Composable
internal fun Modifier.orbitContainer(color: Color, shape: Shape): Modifier {
    val animated = animateColorAsState(color,
        OrbitMotion.spec(OrbitMotionRole.STATE, LocalOrbitMotion.current), label = "state container")
    return clip(shape).drawBehind { drawRect(animated.value) }
}

/** Replaces one state label by another. Not for readings: a number must change at once. */
@Composable
internal fun OrbitStateText(label: String, style: TextStyle, modifier: Modifier = Modifier, color: Color = Color.Unspecified) {
    OrbitStateChange(label, modifier.clearAndSetSemantics { text = AnnotatedString(label) }) {
        Text(it, style = style, color = color)
    }
}

@Composable
internal fun <T> OrbitStateChange(state: T, modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.TopStart, content: @Composable (T) -> Unit) {
    val motion = LocalOrbitMotion.current
    val rise = with(LocalDensity.current) { 6.dp.roundToPx() }
    AnimatedContent(state, modifier, transitionSpec = { OrbitMotion.stateChange(rise, motion) },
        contentAlignment = alignment, label = "state change") { content(it) }
}

internal fun livePulseEnabled(active: Boolean, motion: Boolean, started: Boolean) = active && motion && started

/**
 * Quiet ring for a traffic recording or an active collection, and nothing else. It is a separate layer
 * that only changes scale and opacity: no recomposition, layout or new drawing per frame.
 */
@Composable
internal fun LivePulse(active: Boolean, color: Color, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    Box(modifier, contentAlignment = Alignment.Center) {
        if (livePulseEnabled(active, LocalOrbitMotion.current, lifecycle.isAtLeast(Lifecycle.State.STARTED))) {
            val phase = rememberInfiniteTransition(label = "live pulse").animateFloat(0f, 1f,
                infiniteRepeatable(tween(2_400, easing = LinearOutSlowInEasing), RepeatMode.Restart), label = "live ring")
            Box(Modifier.matchParentSize().graphicsLayer {
                val scale = .9f + .7f * phase.value
                scaleX = scale; scaleY = scale
                alpha = .28f * (1f - phase.value)
            }.background(color, CircleShape))
        }
        content()
    }
}
