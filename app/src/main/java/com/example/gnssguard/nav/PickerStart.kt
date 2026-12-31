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
         * GPS only helps before the first "I'm here" ([confirmed] false), and only when the detector trusts it. Then comes
         * the place counted from where the car was left, which is not confirmed yet.
         */
        fun choose(
            estimate: DeadReckoningEngine.Estimate,
            gps: Gps?,
            saved: PickerStart?,
            default: PickerStart,
            confirmed: Boolean = true
        ): PickerStart {
            val own = estimate.takeIf { it.anchored }
                ?.let { PickerStart(it.latitude, it.longitude, it.headingDegrees, Source.APP_ESTIMATE) }
            if (own != null && confirmed) return own
            if (gps != null && gps.trusted && gps.ageSeconds in 0.0..MAX_GPS_AGE_S) {
                val bearing = gps.bearingDegrees?.takeIf { gps.speedMps >= MIN_BEARING_SPEED_MPS }
                return PickerStart(gps.latitude, gps.longitude, bearing ?: own?.headingDegrees ?: saved?.headingDegrees ?: 0.0, Source.GPS)
            }
            return own ?: saved ?: default
        }
    }
}
