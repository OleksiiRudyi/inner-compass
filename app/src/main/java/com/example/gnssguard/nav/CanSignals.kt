package com.example.gnssguard.nav

/**
 * Honda Accord 2011 F-CAN signals confirmed in the 2026-12-20 captures (see can/DECODE_PLAN.md).
 *
 * Only the signals that improved dead reckoning in the replay of both 2026-12-20 drives are used
 * by the app (see tools/can_capture/FUSION_REPLAY.md):
 *   0x158 vehicle speed, 0x097 yaw rate, 0x1D0 wheel speeds (standstill only), 0x188 gear (reverse only).
 * Steering angle, wheel-speed difference and the odometer were tested and left out.
 *
 * All helpers read [len] bytes starting at [off] so the USB reader can pass its packet buffer
 * without copying.
 */
object CanSignals {
    const val ID_YAW = 0x097
    const val ID_SPEED = 0x158
    const val ID_GEAR = 0x188
    const val ID_WHEELS = 0x1D0

    /** 0x097 at standstill reads about +0.14 deg/s (0.13 to 0.147 on both drives). */
    const val CAN_YAW_STOP_BIAS_DEG_S = 0.14

    /** Extra 0x097 offset while moving, learned on drive 09 and validated on drive 10. */
    const val CAN_YAW_MOVING_OFFSET_DEG_S = 0.0435

    /** 0x158 bytes 0-1 big-endian, 0.01 km/h per count. Within 0.4% of GNSS speed. Unsigned. */
    fun speedMps0x158(data: ByteArray, off: Int = 0): Double = u16(data, off) * 0.01 / 3.6

    /** 0x097 bytes 0-1 big-endian: deg/s = (u16 - 32768) * 0.00372, positive = clockwise (right turn). */
    fun yawRateDegPerSec0x097(data: ByteArray, off: Int = 0): Double = (u16(data, off) - 32768) * 0.00372

    /** Heading rate (rad/s clockwise) with the fixed standstill bias and moving offset removed. */
    fun headingRateRad0x097(data: ByteArray, moving: Boolean): Double {
        val degPerSec = yawRateDegPerSec0x097(data) - CAN_YAW_STOP_BIAS_DEG_S -
            if (moving) CAN_YAW_MOVING_OFFSET_DEG_S else 0.0
        return Math.toRadians(degPerSec)
    }

    /** 0x188 byte 3 is one-hot: P=0x01, R=0x02, N=0x04, D=0x08. */
    fun isReverse0x188(data: ByteArray, off: Int = 0, len: Int = data.size - off): Boolean =
        len >= 4 && (data[off + 3].toInt() and 0xFF) == 0x02

    /**
     * 0x1D0 WHEEL_SPEEDS (opendbc layout): four 15-bit big-endian fields at DBC start bits 7, 8, 25, 42.
     * True when all four read exactly 0. Note: they also read 0 when creeping below ~1 km/h,
     * which is why [HeadingFusion] also checks the yaw sensor before calling it a real stop.
     */
    fun allWheelsStopped0x1D0(data: ByteArray, off: Int = 0, len: Int = data.size - off): Boolean {
        if (len < 7) return false
        for (start in WHEEL_START_BITS) if (motorola(data, off, len, start, 15) != 0L) return false
        return true
    }

    /** One wheel speed in m/s (0 = FL, 1 = FR, 2 = RL, 3 = RR); reads ~1.5-2% high. For tests and logging. */
    fun wheelSpeedMps0x1D0(data: ByteArray, wheel: Int, off: Int = 0, len: Int = data.size - off): Double =
        motorola(data, off, len, WHEEL_START_BITS[wheel], 15) * 0.01 / 3.6

    /**
     * Honda 4-bit checksum (low nibble of the last byte): 8 - (sum of the ID nibbles and all data
     * nibbles except the checksum nibble), mod 16. Every frame in the 2026-12 captures passes it.
     */
    fun hondaChecksumOk(id: Int, data: ByteArray, off: Int, len: Int): Boolean {
        if (len < 1) return false
        var s = 0
        var a = id
        while (a > 0) { s += a and 0xF; a = a ushr 4 }
        for (i in 0 until len) {
            var x = data[off + i].toInt() and 0xFF
            if (i == len - 1) x = x ushr 4
            s += (x and 0xF) + (x ushr 4)
        }
        return ((8 - s) and 0xF) == (data[off + len - 1].toInt() and 0xF)
    }

    private val WHEEL_START_BITS = intArrayOf(7, 8, 25, 42)

    private fun u16(d: ByteArray, off: Int): Int =
        ((d[off].toInt() and 0xFF) shl 8) or (d[off + 1].toInt() and 0xFF)

    /** DBC big-endian (@0) signal; [start] is the DBC start bit (MSB). */
    private fun motorola(d: ByteArray, off: Int, len: Int, start: Int, size: Int): Long {
        var all = 0L
        for (i in 0 until len) all = (all shl 8) or (d[off + i].toLong() and 0xFF)
        val msb = (start / 8) * 8 + (7 - start % 8)
        val shift = len * 8 - msb - size
        if (shift < 0) return 0L
        return (all ushr shift) and ((1L shl size) - 1)
    }
}
