package com.example.gnssguard.nav

/** Where the "I'm here" map opens. Pure Kotlin. */
data class PickerStart(val latitude: Double, val longitude: Double, val headingDegrees: Double, val source: Source) {

    enum class Source { APP_ESTIMATE, GPS, LAST_SAVED, DEFAULT }

    data class Gps(
        val latitude: Double,
        val longitude: Double,
        val bearingDegrees: Double?,
        val speedMps: Double,
        val ageSeconds: Double,
        /** The integrity detector is running and currently calls GNSS normal. */
        val trusted: Boolean
    )

    companion object {
        const val MAX_GPS_AGE_S = 10.0
        /** Below this speed the GNSS bearing is noise. */
        const val MIN_BEARING_SPEED_MPS = 3.0

        /**
         * The app's own estimate first: it is what the user is correcting, and it keeps working when GPS lies.
         * GPS only helps before the first "I'm here", and only when the detector trusts it.
         */
        fun choose(
            estimate: DeadReckoningEngine.Estimate,
            gps: Gps?,
            saved: PickerStart?,
            default: PickerStart
        ): PickerStart {
            if (estimate.anchored) {
                return PickerStart(estimate.latitude, estimate.longitude, estimate.headingDegrees, Source.APP_ESTIMATE)
            }
            if (gps != null && gps.trusted && gps.ageSeconds in 0.0..MAX_GPS_AGE_S) {
                val bearing = gps.bearingDegrees?.takeIf { gps.speedMps >= MIN_BEARING_SPEED_MPS }
                return PickerStart(gps.latitude, gps.longitude, bearing ?: saved?.headingDegrees ?: 0.0, Source.GPS)
            }
            return saved ?: default
        }
    }
}
