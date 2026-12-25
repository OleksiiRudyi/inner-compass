package com.example.gnssguard

import kotlin.math.cos

/** Rough check "is this position in that country", with a wide margin for borders. Pure Kotlin. */
object CountryAreas {
    private class Box(val south: Double, val west: Double, val north: Double, val east: Double)

    private val countries: Map<String, List<Box>> by lazy {
        COUNTRY_BOXES.trim().lines().associate { line ->
            val (code, boxes) = line.split(' ')
            code to boxes.split(';').map { box ->
                val (s, w, n, e) = box.split(',').map(String::toDouble)
                Box(s, w, n, e)
            }
        }
    }

    /** Null if the country is not known. [country] is a two-letter ISO code. */
    fun contains(country: String?, latitude: Double, longitude: Double): Boolean? {
        val boxes = countries[country?.lowercase()] ?: return null
        val lonMargin = MARGIN_DEG / cos(Math.toRadians(latitude)).coerceAtLeast(0.05)
        return boxes.any { b ->
            latitude in b.south - MARGIN_DEG..b.north + MARGIN_DEG &&
                listOf(longitude, longitude - 360, longitude + 360).any { it in b.west - lonMargin..b.east + lonMargin }
        }
    }

    /** About 220 km: near a border the phone can use a neighbour's network. */
    private const val MARGIN_DEG = 2.0
}

/**
 * Compares a GNSS position with what a spoofer does not control: the country of the mobile network and
 * the last trusted place. Neither depends on the time in the satellite signal.
 *
 * @property inCountry false if the position is outside the network's country (or the SIM's, if there is no network
 *   and no trusted place); null if neither is known.
 * @property reachable false if the phone cannot have got there from the trusted place, or if it is a long way off and
 *   no network confirms it; null without a trusted place.
 */
data class PlaceCheck(val inCountry: Boolean?, val reachable: Boolean?) {

    /** Only a position that something else confirms may become the new trusted place. */
    val canBeTrusted: Boolean get() = inCountry != false && reachable != false && (inCountry == true || reachable == true)

    companion object {
        /** Farther than this from the trusted place, elapsed time alone is not enough: the network must confirm it. */
        const val UNCONFIRMED_DISTANCE_M = 1_000_000.0

        fun of(
            latitude: Double, longitude: Double, nowMillis: Long,
            trusted: TrustedPlace?, networkCountry: String?, simCountry: String?
        ): PlaceCheck {
            val byNetwork = CountryAreas.contains(networkCountry, latitude, longitude)
            val inCountry = byNetwork ?: if (trusted == null) CountryAreas.contains(simCountry, latitude, longitude) else null
            val reachable = trusted?.let {
                it.canReach(latitude, longitude, nowMillis) &&
                    (byNetwork == true || it.distanceMeters(latitude, longitude) <= UNCONFIRMED_DISTANCE_M)
            }
            return PlaceCheck(inCountry, reachable)
        }
    }
}
