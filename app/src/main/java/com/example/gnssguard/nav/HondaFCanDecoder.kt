package com.example.gnssguard.nav

/**
 * Turns raw F-CAN frames into the few inputs dead reckoning needs, at the rates it needs.
 *
 * The bus carries ~1,500 frames/s on 35 IDs. Everything except 4 IDs is dropped after one integer
 * compare. The kept frames are checksum-checked and averaged, then handed on at reduced rates:
 *  - yaw rate 0x097 (100 Hz on the bus) -> mean over 40 ms -> 25 Hz
 *  - speed 0x158 (100 Hz) -> mean over 100 ms -> 10 Hz, signed negative while in reverse (0x188)
 *  - standstill: all four wheel speeds 0x1D0 = 0, reported with each speed update (10 Hz)
 * Replaying both 2026-12-20 drives at these rates gave the same error as at the full bus rate.
 *
 * Pure Kotlin, no allocation per frame. Called from the USB reader thread only.
 */
class HondaFCanDecoder(private val sink: Sink) {

    interface Sink {
        /** Signed speed in m/s (negative in reverse), 10 Hz. */
        fun onCanSpeed(signedMps: Double, wheelsStopped: Boolean, timestampNanos: Long)
        /** Raw 0x097 yaw rate in deg/s, positive = clockwise, 25 Hz. Bias is handled by [HeadingFusion]. */
        fun onCanYaw(degPerSecCw: Double, timestampNanos: Long)
    }

    @Volatile var badChecksums = 0L
        private set
    @Volatile var usedFrames = 0L
        private set

    private var yawSum = 0.0
    private var yawCount = 0
    private var yawWindowStart = 0L

    private var speedSum = 0.0
    private var speedCount = 0
    private var speedWindowStart = 0L

    private var reverse = false
    private var reverseNanos = 0L
    private var wheelsStopped = false
    private var wheelsNanos = 0L

    fun onFrame(id: Int, data: ByteArray, off: Int, len: Int, timestampNanos: Long) {
        when (id) {
            CanSignals.ID_YAW, CanSignals.ID_SPEED, CanSignals.ID_GEAR, CanSignals.ID_WHEELS -> Unit
            else -> return
        }
        if (!CanSignals.hondaChecksumOk(id, data, off, len)) {
            badChecksums++
            return
        }
        usedFrames++
        val t = timestampNanos
        when (id) {
            CanSignals.ID_YAW -> if (len >= 2) {
                if (yawCount == 0) yawWindowStart = t
                yawSum += CanSignals.yawRateDegPerSec0x097(data, off)
                yawCount++
                if (t - yawWindowStart >= YAW_PERIOD_NANOS) {
                    sink.onCanYaw(yawSum / yawCount, t)
                    yawSum = 0.0; yawCount = 0
                }
            }
            CanSignals.ID_SPEED -> if (len >= 2) {
                if (speedCount == 0) speedWindowStart = t
                speedSum += CanSignals.speedMps0x158(data, off)
                speedCount++
                if (t - speedWindowStart >= SPEED_PERIOD_NANOS) {
                    val inReverse = reverse && t - reverseNanos < STALE_NANOS
                    val stopped = wheelsStopped && t - wheelsNanos < STALE_NANOS
                    val v = speedSum / speedCount
                    sink.onCanSpeed(if (inReverse) -v else v, stopped, t)
                    speedSum = 0.0; speedCount = 0
                }
            }
            CanSignals.ID_GEAR -> {
                reverse = CanSignals.isReverse0x188(data, off, len)
                reverseNanos = t
            }
            CanSignals.ID_WHEELS -> {
                wheelsStopped = CanSignals.allWheelsStopped0x1D0(data, off, len)
                wheelsNanos = t
            }
        }
    }

    companion object {
        const val YAW_PERIOD_NANOS = 40_000_000L    // 25 Hz
        const val SPEED_PERIOD_NANOS = 100_000_000L // 10 Hz
        private const val STALE_NANOS = 500_000_000L
    }
}
