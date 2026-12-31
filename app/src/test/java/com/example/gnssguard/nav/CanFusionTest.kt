package com.example.gnssguard.nav

import com.example.gnssguard.nav.can.GsUsbProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
private const val S = 1_000_000_000L
private const val MS = 1_000_000L

class CanSignalsRealFramesTest {
    // Frames copied from a recorded drive
    @Test fun checksumsOfRealFrames() {
        for ((id, d) in listOf(
            0x097 to "802010020900003F", 0x158 to "0064005800640009", 0x1D0 to "000000000000000A",
            0x188 to "070600020008", 0x1D0 to "05820B1815E02CAB", 0x158 to "02C002AE02C0203F", 0x097 to "7FE000020300003C"
        )) {
            val b = hex(d)
            assertTrue("0x%03X %s".format(id, d), CanSignals.hondaChecksumOk(id, b, 0, b.size))
        }
        val bad = hex("02C002AE02C0203E")
        assertFalse(CanSignals.hondaChecksumOk(0x158, bad, 0, bad.size))
    }

    @Test fun realValues() {
        assertEquals(7.04 / 3.6, CanSignals.speedMps0x158(hex("02C002AE02C0203F")), 1e-9)
        assertEquals(7.05 / 3.6, CanSignals.wheelSpeedMps0x1D0(hex("05820B1815E02CAB"), 0), 1e-9)
        assertFalse(CanSignals.allWheelsStopped0x1D0(hex("05820B1815E02CAB")))
        assertTrue(CanSignals.allWheelsStopped0x1D0(hex("000000000000000A")))
        assertTrue(CanSignals.isReverse0x188(hex("070600020008")))
        assertFalse(CanSignals.isReverse0x188(hex("070100080034")))
        assertEquals(-32 * 0.00372, CanSignals.yawRateDegPerSec0x097(hex("7FE000020300003C")), 1e-9)
    }

    @Test fun offsetIntoPacketBuffer() {
        val packet = ByteArray(24)
        hex("02C002AE02C0203F").copyInto(packet, 12)
        assertTrue(CanSignals.hondaChecksumOk(0x158, packet, 12, 8))
        assertEquals(7.04 / 3.6, CanSignals.speedMps0x158(packet, 12), 1e-9)
    }
}

/** Builds valid Honda frames (correct checksum) for synthetic tests. */
private fun honda(id: Int, payload: ByteArray): ByteArray {
    val d = payload.copyOf()
    d[d.size - 1] = (d[d.size - 1].toInt() and 0xF0).toByte()
    for (c in 0..15) {
        d[d.size - 1] = ((d[d.size - 1].toInt() and 0xF0) or c).toByte()
        if (CanSignals.hondaChecksumOk(id, d, 0, d.size)) return d
    }
    error("no checksum")
}
private fun speedFrame(kph: Double) = honda(0x158, ByteArray(8).also { val r = Math.round(kph * 100).toInt(); it[0] = (r shr 8).toByte(); it[1] = r.toByte() })
private fun yawFrame(degS: Double) = honda(0x097, ByteArray(8).also { val r = 32768 + Math.round(degS / 0.00372).toInt(); it[0] = (r shr 8).toByte(); it[1] = r.toByte() })
private fun gearFrame(reverse: Boolean) = honda(0x188, hex(if (reverse) "070600020000" else "070100080000"))
private fun wheelsFrame(moving: Boolean) = honda(0x1D0, hex(if (moving) "05820B1815E02CA0" else "0000000000000000"))

class CarCanDecoderTest {
    private val accord = CarProfile.parse(java.io.File("src/main/assets/cars/honda_accord_2011.json").readText())

    private class Rec : CarCanDecoder.Sink {
        val speeds = ArrayList<Pair<Double, Boolean>>()
        val yaws = ArrayList<Double>()
        override fun onCanSpeed(signedMps: Double, wheelsStopped: Boolean, timestampNanos: Long) { speeds += signedMps to wheelsStopped }
        override fun onCanYaw(degPerSecCw: Double, timestampNanos: Long) { yaws += degPerSecCw }
    }

    private fun drive(dec: CarCanDecoder, seconds: Double, kph: Double, yaw: Double, reverse: Boolean, moving: Boolean, t0: Long = 0L): Long {
        var t = t0
        val n = (seconds * 100).toInt()
        for (i in 0 until n) {
            t = t0 + i * 10 * MS
            if (i % 2 == 0) { val w = wheelsFrame(moving); dec.onFrame(0x1D0, w, 0, w.size, t) }
            val g = gearFrame(reverse); dec.onFrame(0x188, g, 0, g.size, t)
            val y = yawFrame(yaw); dec.onFrame(0x097, y, 0, y.size, t)
            val s = speedFrame(kph); dec.onFrame(0x158, s, 0, s.size, t)
            val other = hex("0000000000000000"); dec.onFrame(0x13A, other, 0, 8, t) // ignored ID
        }
        return t
    }

    @Test fun decimatesToTenAndTwentyFiveHz() {
        val r = Rec(); val dec = CarCanDecoder(accord, r)
        drive(dec, 10.0, 36.0, 2.0, reverse = false, moving = true)
        assertEquals(100.0, r.speeds.size.toDouble(), 12.0)  // ~10 Hz
        assertEquals(250.0, r.yaws.size.toDouble(), 60.0)    // 20-25 Hz
        assertEquals(10.0, r.speeds.last().first, 1e-6)
        assertEquals(2.0, r.yaws.last(), 0.004)
        assertEquals(0L, dec.badChecksums)
    }

    @Test fun reverseMakesSpeedNegative() {
        val r = Rec(); val dec = CarCanDecoder(accord, r)
        drive(dec, 1.0, 5.0, 0.0, reverse = true, moving = true)
        assertTrue(r.speeds.last().first < 0)
        assertEquals(-5.0 / 3.6, r.speeds.last().first, 1e-6)
    }

    @Test fun standstillFlag() {
        val r = Rec(); val dec = CarCanDecoder(accord, r)
        drive(dec, 1.0, 0.0, 0.14, reverse = false, moving = false)
        assertTrue(r.speeds.last().second)
    }

    @Test fun badChecksumIsDropped() {
        val r = Rec(); val dec = CarCanDecoder(accord, r)
        val f = speedFrame(50.0); f[7] = (f[7].toInt() xor 1).toByte()
        for (i in 0..20) dec.onFrame(0x158, f, 0, 8, i * 10 * MS)
        assertTrue(r.speeds.isEmpty())
        assertEquals(21L, dec.badChecksums)
    }
}

class HeadingFusionTest {
    private val phoneBiasCcwRad = Math.toRadians(-0.3) // phone reads 0.3 deg/s clockwise while still

    /** Feeds [seconds] of synchronous phone (50 Hz) and CAN (25 Hz yaw, 10 Hz speed) samples. */
    private fun run(
        f: HeadingFusion, eng: DeadReckoningEngine, t0: Long, seconds: Double,
        trueCwDegS: Double, speedMps: Double, wheelsStopped: Boolean, can: Boolean = true, phone: Boolean = true
    ): Long {
        var t = t0
        val steps = (seconds * 50).toInt()
        for (i in 1..steps) {
            t = t0 + i * 20 * MS
            if (phone) f.onPhoneRate(-Math.toRadians(trueCwDegS) + phoneBiasCcwRad, t)
            if (can && i % 2 == 0) {
                val moving = !wheelsStopped
                f.onCanYaw(trueCwDegS + CanSignals.CAN_YAW_STOP_BIAS_DEG_S + if (moving) CanSignals.CAN_YAW_MOVING_OFFSET_DEG_S else 0.0, t)
            }
            if (can && i % 5 == 0) {
                f.onWheelsStopped(wheelsStopped, t)
                eng.onSpeed(MotionSource.CAN_SPEED, speedMps, t)
            }
        }
        return t
    }

    @Test fun learnsPhoneBiasAtARealStop() {
        val eng = DeadReckoningEngine(); val f = HeadingFusion(eng)
        val t = run(f, eng, 0, 60.0, 0.0, 0.0, wheelsStopped = true)
        assertEquals(0.3, f.status(t).phoneBiasDegS, 0.02)
        assertTrue(f.status(t).canLive)
    }

    @Test fun standingCarDoesNotTurnWhileThePhoneBiasIsUnknown() {
        val eng = DeadReckoningEngine(); val f = HeadingFusion(eng)
        var t = run(f, eng, 0, 3.0, 0.0, 0.0, wheelsStopped = true)
        eng.anchor(50.45, 30.52, 90.0, t)
        t = run(f, eng, t, 90.0, 0.0, 0.0, wheelsStopped = true)
        assertEquals(90.0, eng.estimate(t).headingDegrees, 1e-6)
    }

    @Test fun doesNotLearnBiasWhileCreepingWithWheelsAtZero() {
        // Car-park creep: wheel speeds read 0 but the car turns at 0.5 deg/s. The car's yaw sensor sees it.
        val eng = DeadReckoningEngine(); val f = HeadingFusion(eng)
        val t = run(f, eng, 0, 60.0, 0.5, 0.0, wheelsStopped = true)
        assertEquals(0.0, f.status(t).phoneBiasDegS, 1e-9)
    }

    @Test fun headingFollowsTurnWithBothSensors() {
        val eng = DeadReckoningEngine(); val f = HeadingFusion(eng)
        var t = run(f, eng, 0, 30.0, 0.0, 0.0, wheelsStopped = true) // learn bias
        eng.anchor(50.45, 30.52, 0.0, t)
        t = run(f, eng, t, 9.0, 10.0, 8.0, wheelsStopped = false) // 90 deg right turn
        val e = eng.estimate(t)
        assertEquals(90.0, e.headingDegrees, 1.5)
        assertEquals(MotionSource.PHONE_GYRO_CAN_YAW, e.headingSource)
        assertEquals(MotionSource.CAN_SPEED, e.speedSource)
    }

    @Test fun carYawTakesOverWhenPhoneIsSilent() {
        val eng = DeadReckoningEngine(); val f = HeadingFusion(eng)
        eng.anchor(50.45, 30.52, 0.0, 0)
        val t = run(f, eng, 0, 9.0, 10.0, 8.0, wheelsStopped = false, phone = false)
        val e = eng.estimate(t)
        assertEquals(MotionSource.CAN_YAW, e.headingSource)
        assertEquals(90.0, e.headingDegrees, 1.5)
    }

    @Test fun phoneOnlyWithoutCar() {
        val eng = DeadReckoningEngine(); val f = HeadingFusion(eng)
        // Manual 0 km/h: legacy bias learning (engine says stopped)
        var t = 0L
        for (i in 1..1500) { t = i * 20 * MS; eng.onSpeed(MotionSource.MANUAL_SPEED, 0.0, t); f.onPhoneRate(phoneBiasCcwRad, t) }
        assertEquals(0.3, f.status(t).phoneBiasDegS, 0.02)
        assertFalse(f.status(t).canLive)
        assertEquals(MotionSource.PHONE_GYRO, eng.estimate(t).headingSource)
    }
}

class ReverseTest {
    @Test fun negativeSpeedMovesBackwards() {
        val eng = DeadReckoningEngine()
        eng.anchor(50.45, 30.52, 0.0, 0) // pointing north
        for (i in 0..50) eng.onSpeed(MotionSource.CAN_SPEED, -2.0, i * S / 10)
        val e = eng.estimate(5 * S)
        val north = Math.toRadians(e.latitude - 50.45) * DeadReckoningEngine.EARTH_RADIUS_M
        assertEquals(-10.0, north, 0.3)
        assertEquals(10.0, e.metersSinceAnchor, 0.3)
        assertEquals(0.0, e.headingDegrees, 1e-9) // still pointing north
    }
}

class GsUsbProtocolTest {
    private class FakeAdapter(val feature: Int, val fclk: Int = 48_000_000) : GsUsbProtocol.Control {
        val log = ArrayList<Pair<Int, ByteArray>>()
        override fun transfer(requestType: Int, request: Int, value: Int, index: Int, buffer: ByteArray, length: Int): Int {
            if (requestType == GsUsbProtocol.REQ_IN && request == GsUsbProtocol.BREQ_BT_CONST) {
                ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(feature).putInt(fclk).putInt(1).putInt(16).putInt(1).putInt(8).putInt(4).putInt(1).putInt(1024).putInt(1)
                return 40
            }
            assertEquals(GsUsbProtocol.REQ_OUT, requestType)
            log += request to buffer.copyOf(length)
            return length
        }
        fun modes() = log.filter { it.first == GsUsbProtocol.BREQ_MODE }.map {
            val b = ByteBuffer.wrap(it.second).order(ByteOrder.LITTLE_ENDIAN); b.int to b.int
        }
    }

    @Test fun startsInListenOnlyAt500k() {
        val a = FakeAdapter(feature = GsUsbProtocol.FLAG_LISTEN_ONLY or GsUsbProtocol.FLAG_HW_TIMESTAMP or GsUsbProtocol.FLAG_LOOP_BACK or GsUsbProtocol.FLAG_ONE_SHOT)
        val flags = GsUsbProtocol.startListenOnly(a)
        assertEquals(GsUsbProtocol.FLAG_LISTEN_ONLY or GsUsbProtocol.FLAG_HW_TIMESTAMP, flags)
        // RESET first, then START with LISTEN_ONLY; never anything else
        assertEquals(listOf(0 to 0, 1 to flags), a.modes())
        val timing = a.log.first { it.first == GsUsbProtocol.BREQ_BITTIMING }.second
        val expected = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).putInt(1).putInt(12).putInt(2).putInt(1).putInt(6).array()
        assertArrayEquals(expected, timing) // same as python-gs-usb for 48 MHz, 500 kbit/s
    }

    @Test fun refusesAdapterWithoutListenOnly() {
        val a = FakeAdapter(feature = GsUsbProtocol.FLAG_HW_TIMESTAMP)
        try {
            GsUsbProtocol.startListenOnly(a); fail("must refuse")
        } catch (_: GsUsbProtocol.GsUsbException) { }
        assertTrue(a.modes().none { it.first == GsUsbProtocol.MODE_START })
    }

    @Test fun startPayloadNeverWithoutListenOnly() {
        for (bad in listOf(0, GsUsbProtocol.FLAG_HW_TIMESTAMP, GsUsbProtocol.FLAG_LISTEN_ONLY or GsUsbProtocol.FLAG_LOOP_BACK)) {
            try { GsUsbProtocol.startModePayload(bad); fail("flags $bad must be refused") } catch (_: GsUsbProtocol.GsUsbException) { }
        }
    }

    @Test fun bitTiming80MHz() {
        val bt = GsUsbProtocol.BtConst(1, 80_000_000, 1, 16, 1, 8, 4, 1, 1024)
        assertEquals(GsUsbProtocol.BitTiming(1, 12, 2, 1, 10), GsUsbProtocol.bitTiming(bt, 500_000))
    }

    @Test fun parsesReceivedFrame() {
        val p = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(-1).putInt(0x158).put(8).put(0).put(0).put(0).put(hex("02C002AE02C0203F")).putInt(123456).array()
        val f = GsUsbProtocol.RxFrame()
        assertTrue(GsUsbProtocol.parse(p, 24, true, f))
        assertEquals(0x158, f.id); assertEquals(8, f.dlc); assertFalse(f.isOurEcho); assertFalse(f.isError)
        assertEquals(123456L, f.hwTimestampUs)
        assertEquals(7.04 / 3.6, CanSignals.speedMps0x158(p, f.dataOffset), 1e-9)
        // an echo of a transmitted frame is recognised
        p[0] = 0; p[1] = 0; p[2] = 0; p[3] = 0
        assertTrue(GsUsbProtocol.parse(p, 24, true, f)); assertTrue(f.isOurEcho)
    }
}
