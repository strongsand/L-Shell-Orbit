package io.github.strongsand.lshell.ar

import io.github.strongsand.lshell.ObstructionRevealPolicy
import io.github.strongsand.lshell.SkyCellClass
import io.github.strongsand.lshell.core.network.grpc.DishyGrpcClient.ObstructionMapReading
import kotlin.math.*

enum class DishySkyRegion { CLEAR, PARTIAL, OBSTRUCTED, UNMAPPED, OUTSIDE }
data class DishyOverlayCell(val azimuth: Float, val elevation: Float, val region: DishySkyRegion)

/** Approximate zenith-distance projection. No inferred frame, theta or attitude. */
class DishyMapProjection private constructor(private val map: ObstructionMapReading, val theta: Float) {
    private val cx = (map.columns - 1) / 2f
    private val cy = (map.rows - 1) / 2f
    private val radius = min(cx, cy)
    val degreesPerCell: Float get() = theta / radius

    fun region(azimuth: Float, elevation: Float): DishySkyRegion {
        if (!azimuth.isFinite() || !elevation.isFinite() || elevation !in 0f..90f) return DishySkyRegion.OUTSIDE
        val radial = (90f - elevation) / theta
        if (radial > 1f) return DishySkyRegion.OUTSIDE
        val angle = Math.toRadians(azimuth.toDouble())
        val col = (cx + sin(angle) * radial * radius).roundToInt()
        val row = (cy - cos(angle) * radial * radius).roundToInt()
        if (row !in 0 until map.rows || col !in 0 until map.columns) return DishySkyRegion.OUTSIDE
        return classify(map.usableFractions[row * map.columns + col])
    }

    /** One point per cell of the Antenna card. Clamp the clipped rim to the reported extent. */
    fun cells(): List<DishyOverlayCell> = ObstructionRevealPolicy.cells(
        map.columns, map.rows, map.usableFractions, terminalFrame = false, azimuthDegrees = 0f
    ).map { point ->
        val degrees = Math.toDegrees(atan2(point.east.toDouble(), point.north.toDouble()))
        val azimuth = ((degrees + 360.0) % 360.0).toFloat()
        DishyOverlayCell(azimuth, 90f - point.radius.coerceAtMost(1f) * theta, point.kind.skyRegion())
    }

    companion object {
        fun from(map: ObstructionMapReading): DishyMapProjection? {
            // UT maps need a trustworthy full attitude transform, absent from our schema.
            // Unknown and missing angular extents cannot be safely placed in geographic AR.
            val theta = map.maxThetaDegrees?.takeIf { it.isFinite() && it > 0f && it <= 90f } ?: return null
            if (map.referenceFrame != ObstructionMapReading.ReferenceFrame.EARTH || map.rows < 3 || map.columns < 3 ||
                map.rows.toLong() * map.columns != map.usableFractions.size.toLong()) return null
            return DishyMapProjection(map, theta)
        }
        fun classify(usable: Float): DishySkyRegion = ObstructionRevealPolicy.classify(usable).skyRegion()
    }
}

private fun SkyCellClass.skyRegion(): DishySkyRegion = when (this) {
    SkyCellClass.UNREAD -> DishySkyRegion.UNMAPPED
    SkyCellClass.CLEAR -> DishySkyRegion.CLEAR
    SkyCellClass.PARTIAL -> DishySkyRegion.PARTIAL
    SkyCellClass.BLOCKED -> DishySkyRegion.OBSTRUCTED
}
