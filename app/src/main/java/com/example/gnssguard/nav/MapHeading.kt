package com.example.gnssguard.nav

/**
 * The direction of travel chosen on the "I'm here" map, and how the map is turned on the screen. Pure Kotlin.
 *
 * Normally the direction of travel points up. After a tap on the compass north points up and the map stays that way,
 * while the arrow shows the direction of travel. Turning the map to north never changes the chosen direction.
 */
class MapHeading {

    /** Direction of travel, degrees clockwise from north, 0..360. */
    var travel = 0.0
        private set

    var northUp = false
        private set

    /** 0 = direction of travel up, 1 = north up; in between while the map is turning. */
    var northness = 0.0
        set(value) { field = value.coerceIn(0.0, 1.0) }

    /** Bearing that points up the screen, 0..360. Goes the short way round between the two positions. */
    val up: Double get() = normalize(signed(travel) * (1 - northness))

    /** Where the arrow points on the screen, degrees clockwise from up. */
    val arrow: Double get() = normalize(travel - up)

    fun set(degrees: Double) {
        travel = normalize(degrees)
    }

    /** The car turned [degrees] clockwise. */
    fun carTurned(degrees: Double) = set(travel + degrees)

    /**
     * The user turned what is on the screen by [degrees] clockwise: the map under the fixed arrow, or, with north up,
     * the arrow over the fixed map.
     */
    fun turnOnScreen(degrees: Double) = set(if (northUp) travel + degrees else travel - degrees)

    /** Returns the [northness] the map should now turn to. */
    fun toggleNorth(): Double {
        northUp = !northUp
        return if (northUp) 1.0 else 0.0
    }

    private fun normalize(degrees: Double) = (degrees % 360.0 + 360.0) % 360.0
    private fun signed(degrees: Double) = if (degrees > 180.0) degrees - 360.0 else degrees
}
