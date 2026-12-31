package com.example.gnssguard.nav

import kotlin.math.abs

/**
 * Reminds the driver to confirm the position with the green "I'm here": until then Google Maps does not get it.
 *
 * With the car connected the bubble is orange from the start, before driving off. If the car then drives while the real
 * GPS is spoofed or lost, there is one short signal per start of the navigation. Pure Kotlin.
 */
class ImHereReminder {
    enum class State { NONE, ORANGE, TAP_NOW }

    var state = State.NONE
        private set

    private var fastSince: Long? = null
    private var gpsBadSince: Long? = null
    private var driven = false
    private var signalled = false

    /** Call regularly. Returns true once, when the signal should sound. */
    fun update(now: Long, confirmed: Boolean, carLive: Boolean, speedMps: Double, gpsGood: Boolean): Boolean {
        if (confirmed || !carLive) {
            state = State.NONE
            fastSince = null
            gpsBadSince = null
            return false
        }
        val fast = abs(speedMps) > DRIVING_MPS
        fastSince = if (fast) fastSince ?: now else null
        gpsBadSince = if (gpsGood) null else gpsBadSince ?: now
        if (fastSince.lasted(now, DRIVING_NANOS)) driven = true
        state = if (driven && gpsBadSince.lasted(now, GPS_BAD_NANOS)) State.TAP_NOW else State.ORANGE
        if (state != State.TAP_NOW || !fast || signalled) return false
        signalled = true
        return true
    }

    private fun Long?.lasted(now: Long, nanos: Long) = this != null && now - this >= nanos

    private companion object {
        const val DRIVING_MPS = 10 / 3.6
        const val DRIVING_NANOS = 3_000_000_000L
        /** The detector needs a few seconds after its start, and one missed fix is not a lost GPS. */
        const val GPS_BAD_NANOS = 5_000_000_000L
    }
}
