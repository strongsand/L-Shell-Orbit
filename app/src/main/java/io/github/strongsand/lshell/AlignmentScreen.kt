package io.github.strongsand.lshell

import androidx.compose.ui.res.stringResource

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

private enum class Axis { ROTATION, TILT, NEAR, DONE, SKIPPED }
private const val ROTATION_ALIGNED_ENTER = 5f
private const val ROTATION_ALIGNED_EXIT = 7f
private const val TILT_ALIGNED_ENTER = 3f
private const val TILT_ALIGNED_EXIT = 4.5f
private const val ROTATION_NEAR = 12f
private const val TILT_NEAR = 7.5f
private fun azDelta(target: Float, current: Float) = ((target - current + 540f) % 360f) - 180f
private fun deg(value: Float) = String.format(Locale.getDefault(), "%.1f°", value)

@Composable
fun AlignmentScreen(modifier: Modifier = Modifier, onBack: () -> Unit) {
    val client = remember { DishyGrpcClient() }
    var reading by remember { mutableStateOf<DishyGrpcClient.AlignmentReading?>(null) }
    var readAt by remember { mutableStateOf(0L) }
    var failed by remember { mutableStateOf(false) }
    DisposableEffect(client) { onDispose { client.close() } }
    LaunchedEffect(client) {
        while (true) {
            client.fetchAlignment().fold(
                onSuccess = { reading = it; readAt = System.currentTimeMillis(); failed = false },
                onFailure = { failed = true }
            )
            delay(2_000)
        }
    }
    val data = reading
    // Without a live reading the last position is only a record: no guidance and no "aligned".
    val paused = failed && data != null
    val rotationError = data?.let { azDelta(it.desiredAzimuth, it.azimuth) } ?: 0f
    val tiltError = data?.let { it.desiredElevation - it.elevation } ?: 0f
    var tiltSkipped by remember { mutableStateOf(false) }
    var aligned by remember { mutableStateOf(false) }
    LaunchedEffect(data, rotationError, tiltError, paused) {
        if (data == null || paused) {
            aligned = false
            return@LaunchedEffect
        }
        val enters = abs(rotationError) <= ROTATION_ALIGNED_ENTER &&
            abs(tiltError) <= TILT_ALIGNED_ENTER
        val exits = abs(rotationError) > ROTATION_ALIGNED_EXIT ||
            abs(tiltError) > TILT_ALIGNED_EXIT
        when {
            !aligned && enters -> {
                // A stable reading avoids completing the step on a single noisy sample.
                delay(700)
                aligned = true
            }
            aligned && exits -> {
                // Wider exit limits prevent flicker around the accepted zone.
                delay(900)
                aligned = false
            }
        }
    }
    val nearTarget = data != null && abs(rotationError) <= ROTATION_NEAR &&
        abs(tiltError) <= TILT_NEAR
    // Visual guidance only; the terminal determines actual calibration.
    val axis = when {
        data == null || paused -> null
        aligned -> Axis.DONE
        tiltSkipped && abs(rotationError) <= ROTATION_ALIGNED_EXIT -> Axis.SKIPPED
        nearTarget -> Axis.NEAR
        abs(rotationError) / ROTATION_ALIGNED_ENTER >= abs(tiltError) / TILT_ALIGNED_ENTER &&
            abs(rotationError) > ROTATION_ALIGNED_ENTER -> Axis.ROTATION
        else -> Axis.TILT
    }
    var visibleAxis by remember { mutableStateOf<Axis?>(null) }
    LaunchedEffect(axis) {
        if (visibleAxis != null && axis != null && axis != visibleAxis) delay(650)
        visibleAxis = axis
    }
    val haptics = rememberDashHaptics()
    var previousVisibleAxis by remember { mutableStateOf<Axis?>(null) }
    LaunchedEffect(visibleAxis) {
        if (visibleAxis == Axis.DONE && previousVisibleAxis != null && previousVisibleAxis != Axis.DONE) {
            haptics.perform(DashFeedback.CONFIRM)
        }
        previousVisibleAxis = visibleAxis
    }
    var showDetails by remember { mutableStateOf(false) }
    val animateStages = LocalOrbitMotion.current
    val stageRisePx = with(LocalDensity.current) { 10.dp.roundToPx() }
    Column(
        modifier.fillMaxSize()
            .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = hapticClick(action = onBack)) {
                Icon(OrbitSymbols.ArrowBack, stringResource(R.string.antenna_back))
            }
            Text(stringResource(R.string.ui_align_dish), Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.headlineMedium)
        }
        Spacer(Modifier.height(8.dp))
        if (!paused) Text(stringResource(R.string.ui_move_slowly_and_follow_the_pointer), style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(22.dp))
        if (failed) {
            Card(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, shape = DashDesign.section) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (data == null) Text(stringResource(R.string.alignment_no_reading))
                    else {
                        Text(stringResource(R.string.alignment_paused, automationTimeLabel(readAt, System.currentTimeMillis())),
                            style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.alignment_paused_help), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        if (data == null) {
            if (!failed) Text(stringResource(R.string.ui_waiting_for_the_dish))
        } else if (paused) AlignmentReadings(data)
        else {
            AnimatedContent(visibleAxis, transitionSpec = { OrbitMotion.panel(stageRisePx, animateStages) },
                label = "alignment step") { step ->
                Column(horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(when (step) {
                        Axis.ROTATION -> stringResource(R.string.ui_rotation)
                        Axis.TILT -> stringResource(R.string.ui_tilt)
                        Axis.NEAR -> stringResource(R.string.ui_near_the_target)
                        Axis.DONE -> stringResource(R.string.ui_aligned)
                        Axis.SKIPPED -> stringResource(R.string.ui_tilt_skipped)
                        null -> stringResource(R.string.ui_reading_dish)
                    }, style = MaterialTheme.typography.titleLarge)
                    when (step) {
                        Axis.ROTATION -> CompassDiagram(data.azimuth, data.desiredAzimuth)
                        Axis.TILT -> TiltDiagram(data.elevation, data.desiredElevation)
                        Axis.NEAR -> {
                            NearTargetIndicator()
                            Text(stringResource(R.string.ui_rotation_and_tilt_are_close_to_the_target_values),
                                textAlign = TextAlign.Center)
                        }
                        Axis.DONE -> {
                            CompletedAlignmentIndicator()
                            Text(stringResource(R.string.ui_the_dish_is_within_the_alignment_range),
                                textAlign = TextAlign.Center)
                        }
                        Axis.SKIPPED -> {
                            Text(stringResource(R.string.ui_tilt_was_skipped_the_dish_may_need_adjustment_to_improve_the_sign),
                                textAlign = TextAlign.Center)
                            TextButton(onClick = hapticClick { tiltSkipped = false }) { Text(stringResource(R.string.ui_resume_tilt_adjustment)) }
                        }
                        null -> Unit
                    }
                    Text(when (step) {
                        Axis.ROTATION -> if (rotationError > 0) stringResource(R.string.ui_turn_slowly_clockwise) else stringResource(R.string.ui_turn_slowly_counterclockwise)
                        Axis.TILT -> if (tiltError > 0) stringResource(R.string.ui_raise_the_dish_slightly) else stringResource(R.string.ui_lower_the_dish_slightly)
                        Axis.NEAR -> stringResource(R.string.ui_make_small_movements_to_reach_the_ideal_range)
                        Axis.DONE -> stringResource(R.string.ui_check_signal_quality_before_finishing)
                        Axis.SKIPPED -> stringResource(R.string.ui_check_signal_quality_before_finishing)
                        null -> ""
                    }, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                    if (step == Axis.ROTATION || step == Axis.TILT) {
                        val remaining = abs(if (step == Axis.ROTATION) rotationError else tiltError)
                        Text(stringResource(R.string.ui_alignment_remaining, deg(remaining)), style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Spacer(Modifier.height(18.dp))
            TextButton(onClick = hapticClick(if (showDetails) DashFeedback.TOGGLE_OFF else DashFeedback.TOGGLE_ON) { showDetails = !showDetails }) {
                Text(if (showDetails) stringResource(R.string.ui_hide_readings) else stringResource(R.string.ui_view_readings))
                OrbitChevron(showDetails)
            }
            if (visibleAxis == Axis.TILT) {
                Spacer(Modifier.height(12.dp))
                val skipInteraction = remember { MutableInteractionSource() }
                TextButton(onClick = hapticClick { tiltSkipped = true }, interactionSource = skipInteraction,
                    modifier = Modifier.pressMotion(skipInteraction, 0.95f)) { Text(androidx.compose.ui.res.stringResource(R.string.editorial_skip_tilt)) }
            }
            OrbitDisclosureBody(showDetails, 8.dp) { AlignmentReadings(data) }
        }
    }
}

@Composable
private fun AlignmentReadings(data: DishyGrpcClient.AlignmentReading) {
    Card(Modifier.fillMaxWidth(), shape = DashDesign.section) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.ui_alignment_rotation_values, deg(data.azimuth), deg(data.desiredAzimuth)))
            Text(stringResource(R.string.ui_alignment_tilt_values, deg(data.elevation), deg(data.desiredElevation)))
            Text(stringResource(R.string.ui_accepted_range_5_rotation_and_3_tilt_with_tolerance_for_fluctuati),
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun NearTargetIndicator() {
    val enabled = LocalOrbitMotion.current
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val lift by animateFloatAsState(if (shown && enabled) 1f else 0f,
        OrbitMotion.spec(OrbitMotionRole.SETTLE, enabled), label = "alignment near target")
    val liftPx = with(LocalDensity.current) { 4.dp.toPx() }
    Surface(modifier = Modifier.size(108.dp).graphicsLayer { translationY = -lift * liftPx },
        shape = DashDesign.cookie,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(OrbitSymbols.NearMe, contentDescription = stringResource(R.string.ui_near_the_target_2), modifier = Modifier.size(48.dp))
        }
    }
}

@Composable
private fun CompletedAlignmentIndicator() {
    var appeared by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { appeared = true }
    val motion = LocalOrbitMotion.current
    val scale by animateFloatAsState(if (appeared || !motion) 1f else .92f,
        OrbitMotion.spec(OrbitMotionRole.SPATIAL, motion), label = "alignment complete")
    Surface(modifier = Modifier.size(108.dp).graphicsLayer { scaleX = scale; scaleY = scale },
        shape = DashDesign.cookie, color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(OrbitSymbols.CheckCircle, contentDescription = stringResource(R.string.ui_alignment_completed),
                modifier = Modifier.size(54.dp))
        }
    }
}

@Composable
private fun CompassDiagram(current: Float, target: Float) {
    val background = amoledCardColor(MaterialTheme.colorScheme.primaryContainer)
    val targetColor = MaterialTheme.colorScheme.onPrimaryContainer
    val dishBorder = MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
    val phase = movingWavePhase()
    val settled by animateFloatAsState(
        if (abs(azDelta(target, current)) <= ROTATION_ALIGNED_ENTER) 1f else 0f,
        spring(stiffness = Spring.StiffnessLow), label = "Forma alinhada"
    )
    var continuousTurn by remember { mutableFloatStateOf(current) }
    LaunchedEffect(current) { continuousTurn += azDelta(current, continuousTurn) }
    val turn by animateFloatAsState(continuousTurn, spring(stiffness = Spring.StiffnessLow), label = "Antena girando")
    Box(Modifier.size(288.dp)) {
        Canvas(Modifier.fillMaxSize()) {
            val baseRadius = min(size.width, size.height) * 0.40f
            val cookie = Path()
            for (i in 0..180) {
                val angle = i * 2.0 * PI / 180.0
                val lobes = (1f - settled) * cos(9 * angle).toFloat() + settled * cos(4 * angle).toFloat()
                val radius = baseRadius * (1f + 0.085f * lobes)
                val point = center + Offset((cos(angle) * radius).toFloat(), (sin(angle) * radius).toFloat())
                if (i == 0) cookie.moveTo(point.x, point.y) else cookie.lineTo(point.x, point.y)
            }
            cookie.close()
            drawPath(cookie, background)
            drawCircle(Color.White.copy(alpha = 0.17f), radius = baseRadius * 0.72f)

            val wave = Path()
            val targetAngle = target - 90f
            for (i in 0..48) {
                val t = i / 48f
                val angle = Math.toRadians((targetAngle + (t - 0.5f) * 34f).toDouble())
                val radius = baseRadius * 0.82f + 5.dp.toPx() * sin(phase + t * 5f * PI).toFloat()
                val point = center + Offset((cos(angle) * radius).toFloat(), (sin(angle) * radius).toFloat())
                if (i == 0) wave.moveTo(point.x, point.y) else wave.lineTo(point.x, point.y)
            }
            drawPath(wave, targetColor, style = Stroke(width = 5.dp.toPx(),
                cap = StrokeCap.Round, join = StrokeJoin.Round))

            rotate(turn, pivot = center) {
                val dishWidth = 64.dp.toPx()
                val dishHeight = 104.dp.toPx()
                val topLeft = center - Offset(dishWidth / 2f, dishHeight / 2f)
                drawRoundRect(Color(0xFFF9F8FD), topLeft = topLeft,
                    size = Size(dishWidth, dishHeight),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(11.dp.toPx()))
                drawRoundRect(dishBorder, topLeft = topLeft,
                    size = Size(dishWidth, dishHeight),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(11.dp.toPx()),
                    style = Stroke(width = 2.dp.toPx()))
                drawLine(targetColor.copy(alpha = 0.65f),
                    center - Offset(16.dp.toPx(), dishHeight * 0.36f),
                    center + Offset(16.dp.toPx(), -dishHeight * 0.36f),
                    strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round)
            }
        }
        Text(androidx.compose.ui.res.stringResource(R.string.editorial_compass_0), Modifier.align(Alignment.TopCenter), style = MaterialTheme.typography.labelLarge)
        Text(androidx.compose.ui.res.stringResource(R.string.editorial_compass_1), Modifier.align(Alignment.TopEnd).padding(top = 35.dp, end = 24.dp), style = MaterialTheme.typography.labelMedium)
        Text(androidx.compose.ui.res.stringResource(R.string.editorial_compass_2), Modifier.align(Alignment.CenterEnd), style = MaterialTheme.typography.labelLarge)
        Text(androidx.compose.ui.res.stringResource(R.string.editorial_compass_3), Modifier.align(Alignment.BottomEnd).padding(bottom = 35.dp, end = 24.dp), style = MaterialTheme.typography.labelMedium)
        Text(androidx.compose.ui.res.stringResource(R.string.editorial_compass_4), Modifier.align(Alignment.BottomCenter), style = MaterialTheme.typography.labelLarge)
        Text(androidx.compose.ui.res.stringResource(R.string.editorial_compass_5), Modifier.align(Alignment.BottomStart).padding(bottom = 35.dp, start = 24.dp), style = MaterialTheme.typography.labelMedium)
        Text(androidx.compose.ui.res.stringResource(R.string.editorial_compass_6), Modifier.align(Alignment.CenterStart), style = MaterialTheme.typography.labelLarge)
        Text(androidx.compose.ui.res.stringResource(R.string.editorial_compass_7), Modifier.align(Alignment.TopStart).padding(top = 35.dp, start = 24.dp), style = MaterialTheme.typography.labelMedium)
    }
    Text(stringResource(R.string.ui_rectangle_dish_moving_line_target),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center)
}

@Composable
private fun TiltDiagram(current: Float, target: Float) {
    val background = amoledCardColor(MaterialTheme.colorScheme.primaryContainer)
    val targetColor = MaterialTheme.colorScheme.onPrimaryContainer
    val phase = movingWavePhase()
    val tilt by animateFloatAsState(current, spring(stiffness = Spring.StiffnessLow), label = "Antena inclinando")
    val settled by animateFloatAsState(
        if (abs(target - current) <= TILT_ALIGNED_ENTER) 1f else 0f,
        spring(stiffness = Spring.StiffnessLow), label = "Fan para pill"
    )
    Canvas(Modifier.size(width = 288.dp, height = 268.dp)) {
        val left = size.width * 0.12f
        val top = size.height * 0.11f
        val side = min(size.width * 0.78f, size.height * 0.78f)
        val corner = side * 0.19f
        // The fan follows the Material shape: two straight sides, a soft
        // quarter-circle edge and rounded joins. The hinge stays inside it.
        val fan = Path().apply {
            moveTo(left, top + corner)
            quadraticTo(left, top, left + corner, top)
            cubicTo(left + side * 0.56f, top, left + side, top + side * 0.42f,
                left + side, top + side - corner)
            quadraticTo(left + side, top + side, left + side - corner, top + side)
            lineTo(left + corner, top + side)
            quadraticTo(left, top + side, left, top + side - corner)
            close()
        }
        drawPath(fan, background.copy(alpha = 1f - settled))
        drawRoundRect(background.copy(alpha = settled),
            topLeft = Offset(left + side * 0.14f, top + side * 0.34f),
            size = Size(side * 0.72f, side * 0.30f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(side * 0.15f))

        // The pointer and the target arc share the same hinge and radius.
        val origin = Offset(left + side * 0.18f, top + side * 0.82f)
        val radius = side * 0.64f

        val wave = Path()
        for (i in 0..48) {
            val t = i / 48f
            val angle = Math.toRadians((-target + (t - 0.5f) * 24f).toDouble())
            val waveRadius = radius + 3.dp.toPx() * sin(phase + t * 5f * PI).toFloat()
            val point = origin + Offset((cos(angle) * waveRadius).toFloat(),
                (sin(angle) * waveRadius).toFloat())
            if (i == 0) wave.moveTo(point.x, point.y) else wave.lineTo(point.x, point.y)
        }
        drawPath(wave, targetColor.copy(alpha = 1f - settled), style = Stroke(width = 5.dp.toPx(),
            cap = StrokeCap.Round, join = StrokeJoin.Round))

        val angle = Math.toRadians((-tilt).toDouble())
        val start = origin + Offset((cos(angle) * 9.dp.toPx()).toFloat(),
            (sin(angle) * 9.dp.toPx()).toFloat())
        val tip = origin + Offset((cos(angle) * radius).toFloat(),
            (sin(angle) * radius).toFloat())
        drawLine(targetColor.copy(alpha = 0.20f * (1f - settled)), start, tip,
            strokeWidth = 21.dp.toPx(), cap = StrokeCap.Round)
        drawLine(Color(0xFFF9F8FD).copy(alpha = 1f - settled), start, tip,
            strokeWidth = 16.dp.toPx(), cap = StrokeCap.Round)
        drawCircle(targetColor.copy(alpha = 0.75f * (1f - settled)), 4.dp.toPx(), origin)

        // Show an explicit completed symbol while the fan settles into its pill.
        val checkCenter = Offset(left + side * 0.50f, top + side * 0.49f)
        val check = Path().apply {
            moveTo(checkCenter.x - side * 0.09f, checkCenter.y)
            lineTo(checkCenter.x - side * 0.02f, checkCenter.y + side * 0.07f)
            lineTo(checkCenter.x + side * 0.11f, checkCenter.y - side * 0.08f)
        }
        drawPath(check, targetColor.copy(alpha = settled),
            style = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
    Text(stringResource(R.string.ui_white_bar_dish_moving_line_target),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center)
}

@Composable
private fun movingWavePhase(): Float {
    if (!LocalOrbitMotion.current) return 0f
    val motion = rememberInfiniteTransition(label = "Alvo em movimento")
    val phase by motion.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(1800, easing = LinearEasing)),
        label = "Onda do alvo"
    )
    return phase
}
