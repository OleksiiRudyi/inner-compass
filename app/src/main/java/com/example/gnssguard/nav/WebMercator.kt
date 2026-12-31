package com.example.gnssguard.nav

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.tan

/** Web Mercator in normalised units: x, y in 0..1 (x east, y south), as used by OSM tiles. */
object WebMercator {
    const val TILE_SIZE = 256

    fun x(lon: Double): Double = (lon + 180.0) / 360.0

    fun y(lat: Double): Double {
        val r = Math.toRadians(lat.coerceIn(-85.05, 85.05))
        return (1.0 - ln(tan(r) + 1.0 / cos(r)) / PI) / 2.0
    }

    fun lon(x: Double): Double = x * 360.0 - 180.0

    fun lat(y: Double): Double = Math.toDegrees(atan(sinh(PI * (1.0 - 2.0 * y))))

    /** Metres between two places (small distances). */
    fun distance(latA: Double, lonA: Double, latB: Double, lonB: Double): Double {
        val r = DeadReckoningEngine.EARTH_RADIUS_M
        return kotlin.math.hypot(
            Math.toRadians(latB - latA) * r, Math.toRadians(lonB - lonA) * r * cos(Math.toRadians(latA))
        )
    }

    /** The point [meters] from the given one along [bearingDegrees] (small distances). */
    fun offset(lat: Double, lon: Double, meters: Double, bearingDegrees: Double): Pair<Double, Double> {
        val b = Math.toRadians(bearingDegrees)
        val r = DeadReckoningEngine.EARTH_RADIUS_M
        return (lat + Math.toDegrees(meters * cos(b) / r)) to
            (lon + Math.toDegrees(meters * sin(b) / (r * cos(Math.toRadians(lat)))))
    }

    /**
     * Rotates a screen vector (x right, y down) by [degrees] clockwise. Used to turn a finger drag
     * into a map drag when the map is drawn rotated so that bearing [degrees] points up.
     */
    fun rotate(dx: Double, dy: Double, degrees: Double): Pair<Double, Double> {
        val a = Math.toRadians(degrees)
        return (dx * cos(a) - dy * sin(a)) to (dx * sin(a) + dy * cos(a))
    }
}
