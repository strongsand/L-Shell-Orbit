package io.github.strongsand.lshell.ar

import android.graphics.Paint
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Packed angular coordinates. Panning reuses the arrays and submits only the visible azimuth bands. */
internal class ArObstructionPoints(private val degreesPerCell: Float, cells: List<DishyOverlayCell>) {
    private val batches = cells.groupBy { it.region }.map { (region, group) -> PointBatch(region, group) }
        .sortedBy { it.region != DishySkyRegion.UNMAPPED }

    fun draw(
        scope: DrawScope,
        azimuth: Float,
        elevation: Float,
        roll: Float,
        colors: Map<DishySkyRegion, Color>,
        paint: Paint
    ) = with(scope) {
        val pixelsPerDegree = size.width / 60f
        val dotWidth = (degreesPerCell * pixelsPerDegree * .65f).coerceIn(1.8.dp.toPx(), 5.dp.toPx()) /
            pixelsPerDegree
        val angle = Math.toRadians(roll.toDouble())
        val halfWidth = (abs(cos(angle)).toFloat() * size.width + abs(sin(angle)).toFloat() * size.height) / 2f
        val halfSpan = (halfWidth / pixelsPerDegree + dotWidth).coerceAtMost(180f)

        clipRect {
            rotate(-roll) {
                drawIntoCanvas { composeCanvas ->
                    val canvas = composeCanvas.nativeCanvas
                    val transform = canvas.save()
                    canvas.translate(center.x, center.y)
                    canvas.scale(pixelsPerDegree, pixelsPerDegree)
                    for (wrap in -360..360 step 360) {
                        val camera = azimuth + wrap
                        val left = camera - halfSpan
                        val right = camera + halfSpan
                        if (right <= 0f || left >= 360f) continue
                        val window = canvas.save()
                        canvas.translate(-camera, elevation)
                        for (batch in batches) {
                            val first = batch.firstAtOrAfter(left)
                            val count = batch.firstAtOrAfter(right) - first
                            if (count == 0) continue
                            val color = colors.getValue(batch.region)
                            val unread = batch.region == DishySkyRegion.UNMAPPED
                            paint.strokeCap = if (batch.region == DishySkyRegion.OBSTRUCTED) Paint.Cap.SQUARE else Paint.Cap.ROUND
                            if (!unread) {
                                val outline = if (color.luminance() > .3f) Color.Black else Color.White
                                paint.color = outline.copy(alpha = .76f).toArgb()
                                paint.strokeWidth = dotWidth * 1.45f
                                canvas.drawPoints(batch.coordinates, first, count, paint)
                            }
                            paint.color = color.copy(alpha = if (unread) .30f else .96f).toArgb()
                            paint.strokeWidth = if (unread) dotWidth * .72f else dotWidth
                            canvas.drawPoints(batch.coordinates, first, count, paint)
                        }
                        canvas.restoreToCount(window)
                    }
                    canvas.restoreToCount(transform)
                }
            }
        }
    }

    private class PointBatch(val region: DishySkyRegion, cells: List<DishyOverlayCell>) {
        val coordinates = FloatArray(cells.size * 2).also { points ->
            cells.sortedBy { it.azimuth }.forEachIndexed { index, cell ->
                points[index * 2] = cell.azimuth
                points[index * 2 + 1] = -cell.elevation
            }
        }

        fun firstAtOrAfter(azimuth: Float): Int {
            var low = 0
            var high = coordinates.size / 2
            while (low < high) {
                val mid = (low + high) / 2
                if (coordinates[mid * 2] < azimuth) low = mid + 1 else high = mid
            }
            return low * 2
        }
    }
}
