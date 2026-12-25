package com.example.gnssguard

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Where the phone surely was: a position the detector trusted, or an "I'm here" tap. Pure Kotlin. */
data class TrustedPlace(val latitude: Double, val longitude: Double, val timeMillis: Long) {

    /** False if even an airliner could not have come from here to the given place by [nowMillis]. */
    fun canReach(latitude: Double, longitude: Double, nowMillis: Long): Boolean {
        val seconds = ((nowMillis - timeMillis) / 1000.0).coerceAtLeast(0.0)
        return distanceMeters(latitude, longitude) <= MARGIN_M + MAX_TRAVEL_SPEED_MPS * seconds
    }

    private fun distanceMeters(lat: Double, lon: Double): Double {
        val a = sin(Math.toRadians(lat - latitude) / 2).pow(2) +
            cos(Math.toRadians(latitude)) * cos(Math.toRadians(lat)) * sin(Math.toRadians(lon - longitude) / 2).pow(2)
        return 2 * 6_371_000.0 * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    private companion object {
        const val MAX_TRAVEL_SPEED_MPS = 280.0
        const val MARGIN_M = 5_000.0
    }
}
