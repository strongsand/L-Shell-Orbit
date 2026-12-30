package io.github.strongsand.lshell

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.LruCache
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * White masks, tinted by the widget with a day and a night color. One bitmap therefore serves both
 * themes, and it is redrawn only when the reading or the size changes.
 */
internal object WidgetBitmaps {
    private val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    private fun mask(context: Context, key: String, widthDp: Float, heightDp: Float, layers: Int,
        draw: Canvas.(width: Float, height: Float, paint: Paint) -> Unit): Bitmap {
        val metrics = context.resources.displayMetrics
        val fullWidth = (widthDp * metrics.density).roundToInt().coerceAtLeast(1)
        val fullHeight = (heightDp * metrics.density).roundToInt().coerceAtLeast(1)
        val scale = widgetBitmapScale(fullWidth, fullHeight, layers, metrics.widthPixels, metrics.heightPixels)
        val width = (fullWidth * scale).toInt().coerceAtLeast(1)
        val height = (fullHeight * scale).toInt().coerceAtLeast(1)
        val id = "$key:$width:$height"
        cache.get(id)?.let { return it }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        Canvas(bitmap).draw(width.toFloat(), height.toFloat(), paint)
        cache.put(id, bitmap)
        return bitmap
    }

    /** Cells of one class, with the geometry and orientation of the Antenna screen. */
    fun sky(context: Context, value: WidgetSkyMap, cells: List<RevealSkyPoint>, kind: SkyCellClass, sideDp: Float): Bitmap =
        mask(context, "sky:${value.at}:${value.azimuth}:$kind", sideDp, sideDp, 3) { width, _, paint ->
            val radius = width / 2f
            val grid = min((value.map.columns - 1) / 2f, (value.map.rows - 1) / 2f).coerceAtLeast(1f)
            clipPath(Path().apply { addCircle(radius, radius, radius, Path.Direction.CW) })
            // Blocked cells are slightly larger, so a thin obstruction does not depend on color alone.
            val point = (radius / grid * if (kind == SkyCellClass.BLOCKED) .72f else .58f).coerceAtLeast(.75f)
            cells.forEach { if (it.kind == kind) drawCircle(radius + it.east * radius, radius - it.north * radius, point, paint) }
        }

    fun ring(context: Context, fraction: Float, sideDp: Float): Bitmap =
        mask(context, "ring:$fraction", sideDp, sideDp, 2) { width, _, paint ->
            val stroke = width * 9f / 116f
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = stroke
            val inset = stroke / 2f + width * 1.5f / 116f
            drawArc(RectF(inset, inset, width - inset, width - inset), -90f, 360f * fraction.coerceIn(0f, 1f), false, paint)
        }

    enum class DropLayer { BASE, ONLINE, DOWN }

    /** BASE is the whole 24 h in the "no data" color; the other layers cover only what was observed. */
    fun drops(context: Context, summary: WidgetDropSummary, layer: DropLayer, widthDp: Float, heightDp: Float): Bitmap =
        mask(context, "drops:$layer:${summary.hashCode()}", widthDp, heightDp, 3) { width, height, paint ->
            val barTop = height * 9f / 34f
            val barBottom = height * 25f / 34f
            val bar = RectF(0f, barTop, width, barBottom)
            fun x(time: Long) = (time - summary.start).toFloat() / (summary.end - summary.start) * width
            val markers = summary.drops.map { drop ->
                val minimum = height * (if (drop == summary.longest) 12f else 6f) / 34f
                val center = (x(drop.start) + x(drop.end)) / 2f
                val half = maxOf(x(drop.end) - x(drop.start), minimum) / 2f
                val left = (center - half).coerceIn(0f, (width - half * 2f).coerceAtLeast(0f))
                RectF(left, if (drop == summary.longest) 0f else height * 2f / 34f, left + half * 2f,
                    if (drop == summary.longest) height else height * 32f / 34f)
            }
            if (layer == DropLayer.DOWN) {
                markers.forEach { drawRoundRect(it, height * 3f / 34f, height * 3f / 34f, paint) }
                return@mask
            }
            clipPath(Path().apply { addRoundRect(bar, bar.height() / 2f, bar.height() / 2f, Path.Direction.CW) })
            if (layer == DropLayer.BASE) drawRect(bar, paint)
            else summary.spans.filter { !it.down }.forEach { drawRect(x(it.start), barTop, x(it.end), barBottom, paint) }
            paint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR)
            val gap = height * 1.5f / 34f
            markers.forEach { drawRect(it.left - gap, 0f, it.right + gap, height, paint) }
        }

    /** Null slots break the line and its soft fill. See [powerTraceRange] for the vertical scale. */
    fun trace(context: Context, values: List<Float?>, widthDp: Float, heightDp: Float): Bitmap =
        mask(context, "trace:${values.hashCode()}", widthDp, heightDp, 1) { width, height, paint ->
            val stroke = height * 2.2f / heightDp
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(0f, 0f, 0f, height, 0x40FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
            }
            paint.strokeWidth = stroke
            paint.strokeJoin = Paint.Join.ROUND
            paint.strokeCap = Paint.Cap.ROUND
            powerTraceRuns(values, width, height, stroke).forEach { run ->
                if (run.size == 1) {
                    paint.style = Paint.Style.FILL
                    drawCircle(run[0].x, run[0].y, stroke, paint)
                    return@forEach
                }
                val line = Path().apply {
                    moveTo(run[0].x, run[0].y)
                    run.drop(1).forEach { lineTo(it.x, it.y) }
                }
                drawPath(Path(line).apply { lineTo(run.last().x, height); lineTo(run[0].x, height); close() }, fill)
                paint.style = Paint.Style.STROKE
                drawPath(line, paint)
            }
        }
}
