package com.example.gnssguard.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val MS = 1_000_000L
private const val S = 1_000_000_000L

class PickerStartTest {
    private val saved = PickerStart(50.40, 30.50, 45.0, PickerStart.Source.LAST_SAVED)
    private val default = PickerStart(50.45, 30.52, 0.0, PickerStart.Source.DEFAULT)
    private fun gps(trusted: Boolean = true, age: Double = 1.0, speed: Double = 10.0) =
        PickerStart.Gps(50.46, 30.53, 90.0, speed, age, trusted)
    private fun estimate(anchored: Boolean) = DeadReckoningEngine().also {
        if (anchored) it.anchor(50.47, 30.54, 120.0, S)
    }.estimate(S)

    @Test fun ownEstimateWinsEvenWhenGpsIsTrusted() {
        val p = PickerStart.choose(estimate(true), gps(), saved, default)
        assertEquals(PickerStart.Source.APP_ESTIMATE, p.source)
        assertEquals(50.47, p.latitude, 1e-9)
        assertEquals(120.0, p.headingDegrees, 1e-9)
    }

    @Test fun trustedGpsBeforeTheFirstTap() {
        val p = PickerStart.choose(estimate(false), gps(), saved, default)
        assertEquals(PickerStart.Source.GPS, p.source)
        assertEquals(90.0, p.headingDegrees, 1e-9)
        // Standing still the GPS bearing means nothing: keep the direction the car was left in.
        assertEquals(45.0, PickerStart.choose(estimate(false), gps(speed = 0.0), saved, default).headingDegrees, 1e-9)
    }

    @Test fun countedPlaceBeforeTheTapGivesWayToTrustedGpsOnly() {
        fun choose(g: PickerStart.Gps?) = PickerStart.choose(estimate(true), g, saved, default, confirmed = false)
        assertEquals(PickerStart.Source.GPS, choose(gps()).source)
        assertEquals(120.0, choose(gps(speed = 0.0)).headingDegrees, 1e-9)
        assertEquals(PickerStart.Source.APP_ESTIMATE, choose(gps(trusted = false)).source)
        assertEquals(PickerStart.Source.APP_ESTIMATE, choose(null).source)
    }

    @Test fun untrustedOrOldGpsIsIgnored() {
        assertEquals(PickerStart.Source.LAST_SAVED, PickerStart.choose(estimate(false), gps(trusted = false), saved, default).source)
        assertEquals(PickerStart.Source.LAST_SAVED, PickerStart.choose(estimate(false), gps(age = 60.0), saved, default).source)
        assertEquals(PickerStart.Source.DEFAULT, PickerStart.choose(estimate(false), null, null, default).source)
    }
}

class NavLogRowTest {
    @Test fun imHereRowHoldsTheTapAndTheEstimateBeforeIt() {
        val eng = DeadReckoningEngine()
        eng.anchor(50.45, 30.52, 10.0, S)
        val before = eng.estimate(S)
        eng.anchor(50.46, 30.53, 200.0, 2 * S)
        val row = NavLogRow("IM_HERE", 2 * S, 0L, eng.estimate(2 * S), before = before, headingSetByUser = true)
        val cells = NavLogRow.HEADER.split(',').zip(row.toCsv().split(',')).toMap()
        assertEquals("50.46", cells["latitude"])
        assertEquals("50.45", cells["beforeLatitude"])
        assertEquals("true", cells["headingSetByUser"])
        assertEquals("1970-01-01T00:00:00Z", cells["wallTime"])
    }

    @Test fun everyRowHasAllColumnsAndNoPositionBeforeTheFirstTap() {
        val row = NavLogRow("ESTIMATE", S, 0L, DeadReckoningEngine().estimate(S)).toCsv().split(',')
        assertEquals(NavLogRow.HEADER.split(',').size, row.size)
        assertEquals("", row[3])
    }
}

class MotionTest {
    @Test fun odometerRunsWithoutAnAnchorAndBackwards() {
        val eng = DeadReckoningEngine()
        for (i in 1..50) eng.onSpeed(MotionSource.CAN_SPEED, 10.0, i * S / 10)
        assertEquals(49.0, eng.motion(5 * S).odometerMeters, 0.5)
        for (i in 51..100) eng.onSpeed(MotionSource.CAN_SPEED, -2.0, i * S / 10)
        assertEquals(40.0, eng.motion(10 * S).odometerMeters, 1.5)
        assertFalse(eng.estimate(10 * S).anchored)
    }

    @Test fun offsetGoesAlongTheBearing() {
        val (lat, lon) = WebMercator.offset(50.45, 30.52, 100.0, 90.0)
        assertEquals(50.45, lat, 1e-9)
        val east = Math.toRadians(lon - 30.52) * DeadReckoningEngine.EARTH_RADIUS_M * Math.cos(Math.toRadians(50.45))
        assertEquals(100.0, east, 1e-6)
    }
}

class PhoneMovedTest {
    /** Phone 50 Hz (gravity + gyro), car 25 Hz yaw and 10 Hz speed. The car drives straight at 8 m/s. */
    private fun run(f: HeadingFusion, eng: DeadReckoningEngine, t0: Long, seconds: Double, phoneDegS: Double, tiltDeg: Double, can: Boolean = true): Long {
        var t = t0
        for (i in 1..(seconds * 50).toInt()) {
            t = t0 + i * 20 * MS
            val a = Math.toRadians(tiltDeg)
            f.onPhoneUp(Math.sin(a), Math.cos(a), 0.0, t)
            f.onPhoneRate(-Math.toRadians(phoneDegS), t)
            if (can && i % 2 == 0) f.onCanYaw(CanSignals.CAN_YAW_STOP_BIAS_DEG_S + CanSignals.CAN_YAW_MOVING_OFFSET_DEG_S, t)
            if (can && i % 5 == 0) {
                f.onWheelsStopped(false, t)
                eng.onSpeed(MotionSource.CAN_SPEED, 8.0, t)
            }
        }
        return t
    }

    @Test fun turningThePhoneInTheHandDoesNotTurnTheCar() {
        val eng = DeadReckoningEngine(); val f = HeadingFusion(eng)
        var t = run(f, eng, S, 10.0, 0.0, 0.0)
        eng.anchor(50.45, 30.52, 0.0, t)
        t = run(f, eng, t, 2.0, 40.0, 60.0) // picked up: 80 deg in the hand
        assertTrue(f.status(t).phoneMoving)
        t = run(f, eng, t, 300.0, 0.0, 60.0) // and nothing is "corrected" back afterwards
        assertFalse(f.status(t).phoneMoving)
        val off = (eng.estimate(t).headingDegrees + 180) % 360 - 180
        assertEquals(0.0, off, 2.0)
        assertEquals(0.0, f.status(t).phoneMinusCarDegS, 0.01)
    }

    @Test fun turnWithoutTiltIsCaughtByTheCarSensor() {
        val eng = DeadReckoningEngine(); val f = HeadingFusion(eng)
        var t = run(f, eng, S, 10.0, 0.0, 0.0)
        eng.anchor(50.45, 30.52, 0.0, t)
        t = run(f, eng, t, 2.0, 40.0, 0.0)
        t = run(f, eng, t, 10.0, 0.0, 0.0)
        val off = (eng.estimate(t).headingDegrees + 180) % 360 - 180
        assertEquals(0.0, off, 4.0)
    }

    @Test fun withoutTheCarTheMoveIsOnlyReported() {
        val eng = DeadReckoningEngine(); val f = HeadingFusion(eng)
        var t = run(f, eng, S, 10.0, 0.0, 0.0, can = false)
        assertEquals(null, f.lastPhoneMove())
        t = run(f, eng, t, 1.0, 40.0, 60.0, can = false)
        assertTrue(f.lastPhoneMove()!! > 11 * S)
    }
}
