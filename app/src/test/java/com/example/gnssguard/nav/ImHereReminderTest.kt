package com.example.gnssguard.nav

import org.junit.Assert.assertEquals
import org.junit.Test

class ImHereReminderTest {
    private val r = ImHereReminder()
    private var t = 0L

    /** Runs [seconds] at 10 Hz and returns the number of signals. */
    private fun run(seconds: Int, kph: Double, gpsGood: Boolean, confirmed: Boolean = false, car: Boolean = true) =
        (1..seconds * 10).count { t += 100_000_000L; r.update(t, confirmed, car, kph / 3.6, gpsGood) }

    @Test fun orangeWithoutASignalWhileStanding() {
        assertEquals(0, run(60, 0.0, gpsGood = false))
        assertEquals(ImHereReminder.State.ORANGE, r.state)
    }

    @Test fun oneSignalWhenDrivingWithBadGps() {
        run(20, 0.0, gpsGood = false)
        assertEquals(1, run(60, 30.0, gpsGood = false))
        assertEquals(ImHereReminder.State.TAP_NOW, r.state)
        run(20, 0.0, gpsGood = false)
        assertEquals(0, run(60, 30.0, gpsGood = false)) // not again after a traffic light
        run(1, 30.0, gpsGood = false, confirmed = true)
        assertEquals(ImHereReminder.State.NONE, r.state)
    }

    @Test fun silentWhileGpsIsGoodUntilItIsLost() {
        assertEquals(0, run(60, 50.0, gpsGood = true))
        assertEquals(ImHereReminder.State.ORANGE, r.state)
        assertEquals(0, run(3, 50.0, gpsGood = false)) // a short gap
        assertEquals(0, run(5, 50.0, gpsGood = true))
        assertEquals(1, run(10, 50.0, gpsGood = false))
    }

    @Test fun nothingWithoutTheCarOrAfterTheTap() {
        assertEquals(0, run(60, 50.0, gpsGood = false, car = false))
        assertEquals(ImHereReminder.State.NONE, r.state)
        assertEquals(0, run(60, 50.0, gpsGood = false, confirmed = true))
        assertEquals(ImHereReminder.State.NONE, r.state)
    }

    @Test fun parkingManoeuvreIsNotDriving() {
        assertEquals(0, run(60, 6.0, gpsGood = false))
        assertEquals(ImHereReminder.State.ORANGE, r.state)
    }
}
