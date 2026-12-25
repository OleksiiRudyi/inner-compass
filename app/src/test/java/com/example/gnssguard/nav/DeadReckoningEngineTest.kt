package com.example.gnssguard.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos

class DeadReckoningEngineTest {
    private val s = 1_000_000_000L

    private fun metersNorth(e: DeadReckoningEngine.Estimate, lat0: Double) =
        Math.toRadians(e.latitude - lat0) * DeadReckoningEngine.EARTH_RADIUS_M
    private fun metersEast(e: DeadReckoningEngine.Estimate, lat0: Double, lon0: Double) =
        Math.toRadians(e.longitude - lon0) * DeadReckoningEngine.EARTH_RADIUS_M * cos(Math.toRadians(lat0))

    @Test fun straightEastAt10mps() {
        val eng = DeadReckoningEngine()
        eng.anchor(50.45, 30.52, 90.0, 0)
        for (i in 0..100) eng.onSpeed(MotionSource.MANUAL_SPEED, 10.0, i * s / 10)
        val e = eng.estimate(10 * s)
        assertEquals(100.0, metersEast(e, 50.45, 30.52), 0.5)
        assertEquals(0.0, metersNorth(e, 50.45), 0.5)
        assertEquals(100.0, e.metersSinceAnchor, 0.5)
    }

    @Test fun rightTurnOf90DegreesFromNorth() {
        val eng = DeadReckoningEngine()
        eng.anchor(50.45, 30.52, 0.0, 0)
        val rate = (PI / 2) / 5.0 // 90 deg in 5 s, clockwise
        for (i in 0..250) eng.onHeadingRate(MotionSource.PHONE_GYRO, rate, i * s / 50)
        assertEquals(90.0, eng.estimate(5 * s).headingDegrees, 0.5)
    }

    @Test fun canSpeedOverridesManualWhileFresh() {
        val eng = DeadReckoningEngine()
        eng.anchor(50.45, 30.52, 0.0, 0)
        eng.onSpeed(MotionSource.CAN_SPEED, 20.0, 0)
        eng.onSpeed(MotionSource.MANUAL_SPEED, 5.0, s / 10)
        assertEquals(20.0, eng.estimate(s / 10).speedMps, 1e-9)
        assertEquals(MotionSource.CAN_SPEED, eng.estimate(s / 10).speedSource)
        // CAN silent for > 1 s: manual takes over.
        eng.onSpeed(MotionSource.MANUAL_SPEED, 5.0, 2 * s)
        assertEquals(5.0, eng.estimate(2 * s).speedMps, 1e-9)
    }

    @Test fun staleSpeedDoesNotMoveTheCar() {
        val eng = DeadReckoningEngine()
        eng.anchor(50.45, 30.52, 0.0, 0)
        eng.onSpeed(MotionSource.MANUAL_SPEED, 10.0, 0)
        val e = eng.estimate(60 * s)
        assertTrue(e.metersSinceAnchor < 1.0)
    }

    @Test fun phoneGyroBeatsCanYaw() {
        val eng = DeadReckoningEngine()
        eng.anchor(50.45, 30.52, 0.0, 0)
        for (i in 0..50) {
            eng.onHeadingRate(MotionSource.PHONE_GYRO, 0.0, i * s / 50)
            eng.onHeadingRate(MotionSource.CAN_YAW, 1.0, i * s / 50 + 1)
        }
        assertEquals(0.0, eng.estimate(s).headingDegrees, 1e-6)
    }

    @Test fun stoppedSecondsCounts() {
        val eng = DeadReckoningEngine()
        eng.onSpeed(MotionSource.MANUAL_SPEED, 0.0, 0)
        eng.onSpeed(MotionSource.MANUAL_SPEED, 0.0, 3 * s)
        assertEquals(3.0, eng.stoppedSeconds(3 * s), 1e-9)
        eng.onSpeed(MotionSource.MANUAL_SPEED, 5.0, 4 * s)
        assertEquals(0.0, eng.stoppedSeconds(4 * s), 1e-9)
    }
}

class CanSignalsTest {
    @Test fun speed() {
        // 50.00 km/h = 5000 = 0x1388
        assertEquals(50.0 / 3.6, CanSignals.speedMps0x158(byteArrayOf(0x13, 0x88.toByte(), 0, 0, 0, 0, 0, 0)), 1e-9)
    }
    @Test fun yaw() {
        assertEquals(0.0, CanSignals.yawRateDegPerSec0x097(byteArrayOf(0x80.toByte(), 0)), 1e-9)
        assertEquals(100 * 0.00372, CanSignals.yawRateDegPerSec0x097(byteArrayOf(0x80.toByte(), 100)), 1e-9)
    }
}

class WebMercatorTest {
    @Test fun roundTrip() {
        assertEquals(50.45, WebMercator.lat(WebMercator.y(50.45)), 1e-9)
        assertEquals(30.52, WebMercator.lon(WebMercator.x(30.52)), 1e-9)
    }
    @Test fun rotateDragWhenEastIsUp() {
        // Map drawn with bearing 90 (east) up: a finger drag up the screen (0,-1) is a drag toward east... in map frame (+x)
        val (x, y) = WebMercator.rotate(0.0, -1.0, 90.0)
        assertEquals(1.0, x, 1e-9); assertEquals(0.0, y, 1e-9)
    }
}
