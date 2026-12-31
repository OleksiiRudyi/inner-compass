package com.example.gnssguard.nav

import java.io.File
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

class CarProfileTest {
    private val json = (File("src/main/assets/cars/honda_accord_2011.json").takeIf { it.exists() } ?: File("app/src/main/assets/cars/honda_accord_2011.json")).readText()

    private fun wrong(text: String, message: String) {
        val e = assertThrows(IllegalArgumentException::class.java) { CarProfile.parse(text) }
        assertTrue("${e.message}", e.message!!.contains(message))
    }

    @Test fun accordProfileReadsLikeTheOldCode() {
        val p = CarProfile.parse(json)
        val r = Random(1)
        val d = ByteArray(12)
        assertTrue(p.verified && p.hondaChecksum && p.bitrate == 500_000)
        repeat(20_000) {
            r.nextBytes(d)
            if (it % 5 == 0) d.fill(0)
            if (it % 3 == 0) d[2 + 3] = 2
            assertEquals(CanSignals.speedMps0x158(d, 2), p.speedMps(d, 2), 1e-9)
            assertEquals(CanSignals.yawRateDegPerSec0x097(d, 2), p.yawDegPerSecCw(d, 2), 1e-9)
            assertEquals(CanSignals.isReverse0x188(d, 2, 8), p.reverse!!.raw(d, 2) in p.reverseValues)
            assertEquals(CanSignals.allWheelsStopped0x1D0(d, 2, 8), p.wheels.all { w -> w.raw(d, 2) == p.wheelStoppedValue })
        }
    }

    @Test fun littleEndianSignedAndUnits() {
        val p = CarProfile.parse(
            """{"format":1,"name":"T","speed":{"id":"0x10","start":4,"length":12,"order":"little","scale":0.1,"unit":"mph"},
               "yaw":{"id":"0x18DAF110","start":8,"length":16,"order":"little","signed":true,"scale":0.001,"unit":"rad/s","positive":"left"}}"""
        )
        assertEquals(0xABC * 0.1 * 0.44704, p.speedMps(byteArrayOf(0xC0.toByte(), 0xAB.toByte()), 0), 1e-9)
        assertEquals(Math.toDegrees(0.002), p.yawDegPerSecCw(byteArrayOf(0, 0xFE.toByte(), 0xFF.toByte()), 0), 1e-9)
        assertFalse(p.verified)
        assertTrue(p.wheels.isEmpty() && p.reverse == null)
        assertFalse(p.speed.fits(1))
    }

    @Test fun wrongFilesAreRefusedWithAReason() {
        wrong("hello", "not a valid JSON")
        wrong("", "not a valid JSON")
        wrong("[1]", "not a car profile")
        wrong("{\"format\":2}", "unknown profile format")
        wrong("{\"format\":1,\"name\":\"x\"}", "speed is missing")
        wrong(json.replace("\"0x158\"", "\"158\""), "id")
        wrong(json.replace("\"start\": 42", "\"start\": 63").replace("\"length\": 15 } ]", "\"length\": 32 } ]"), "outside the frame")
        wrong(json.replace("\"right\"", "\"up\""), "right or left")
        wrong(json.replace("500000", "123"), "bitrate")
    }

    @Test fun carWithSpeedOnly() {
        val p = CarProfile.parse("""{"format":1,"name":"T","speed":{"id":"0x10","start":7,"length":8,"scale":1}}""")
        val got = ArrayList<Pair<Double, Boolean>>()
        val dec = CarCanDecoder(p, object : CarCanDecoder.Sink {
            override fun onCanSpeed(signedMps: Double, wheelsStopped: Boolean, timestampNanos: Long) { got += signedMps to wheelsStopped }
            override fun onCanYaw(degPerSecCw: Double, timestampNanos: Long) = fail()
        })
        // Speed only every 200 ms: each value must arrive as it is (the first only starts the clock).
        for ((k, v) in listOf(36, 72, 0).withIndex()) dec.onFrame(0x10, byteArrayOf(v.toByte()), 0, 1, (k + 1) * 200_000_000L)
        dec.onFrame(0x10, ByteArray(0), 0, 0, 900_000_000L)
        assertEquals(listOf(20.0 to false, 0.0 to true), got)
    }
}
