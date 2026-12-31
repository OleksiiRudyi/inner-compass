package com.example.gnssguard.nav

import kotlin.math.abs

/**
 * Turns raw CAN frames into the few inputs dead reckoning needs, at the rates it needs. Which frames these are comes
 * from the car's [CarProfile]. Everything else is dropped after a few integer compares.
 *  - yaw rate -> mean over 40 ms -> 25 Hz
 *  - speed -> mean over 100 ms -> 10 Hz, negative while in reverse
 *  - standstill: all wheel speeds at their stopped value (or speed 0 without wheels), with each speed update
 *
 * Pure Kotlin, no allocation per frame. Called from the USB reader thread only.
 */
class CarCanDecoder(private val profile: CarProfile, private val sink: Sink) {

    interface Sink {
        /** Signed speed in m/s (negative in reverse), 10 Hz. */
        fun onCanSpeed(signedMps: Double, wheelsStopped: Boolean, timestampNanos: Long)
        /** Raw yaw rate in deg/s, positive = clockwise, 25 Hz. Bias is handled by [HeadingFusion]. */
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

    private var lastSpeedNanos = 0L

    private var reverse = false
    private var reverseNanos = 0L
    private var wheelsStopped = false
    private var wheelsNanos = 0L

    private val speedId = profile.speed.id
    private val yawId = profile.yaw?.id ?: -1
    private val gearId = profile.reverse?.id ?: -1
    private val wheelsId = profile.wheels.firstOrNull()?.id ?: -1

    fun onFrame(id: Int, data: ByteArray, off: Int, len: Int, timestampNanos: Long) {
        if (id != speedId && id != yawId && id != gearId && id != wheelsId) return
        if (profile.hondaChecksum && !CanSignals.hondaChecksumOk(id, data, off, len)) {
            badChecksums++
            return
        }
        usedFrames++
        val t = timestampNanos
        // One frame may carry several of the signals.
        if (id == gearId && profile.reverse!!.fits(len)) {
            reverse = profile.reverse.raw(data, off) in profile.reverseValues
            reverseNanos = t
        }
        if (id == wheelsId) {
            var stopped = true
            for (w in profile.wheels) if (!w.fits(len) || w.raw(data, off) != profile.wheelStoppedValue) stopped = false
            wheelsStopped = stopped
            wheelsNanos = t
        }
        if (id == yawId && profile.yaw!!.fits(len)) {
            if (yawCount == 0) yawWindowStart = t
            yawSum += profile.yawDegPerSecCw(data, off)
            yawCount++
            if (t - yawWindowStart >= YAW_PERIOD_NANOS) {
                sink.onCanYaw(yawSum / yawCount, t)
                yawSum = 0.0; yawCount = 0
            }
        }
        if (id == speedId && profile.speed.fits(len)) {
            // A car that sends its speed rarely gets every value passed on at once.
            val rare = lastSpeedNanos != 0L && t - lastSpeedNanos >= SPEED_PERIOD_NANOS
            if (rare) { speedSum = 0.0; speedCount = 0 }
            if (speedCount == 0) speedWindowStart = t
            speedSum += profile.speedMps(data, off)
            speedCount++
            if (t - speedWindowStart >= SPEED_PERIOD_NANOS || rare) {
                val inReverse = reverse && t - reverseNanos < STALE_NANOS
                val v = speedSum / speedCount
                val stopped = if (wheelsId >= 0) wheelsStopped && t - wheelsNanos < STALE_NANOS else abs(v) < 0.05
                sink.onCanSpeed(if (inReverse) -abs(v) else v, stopped, t)
                speedSum = 0.0; speedCount = 0
            }
            lastSpeedNanos = t
        }
    }

    companion object {
        const val YAW_PERIOD_NANOS = 40_000_000L    // 25 Hz
        const val SPEED_PERIOD_NANOS = 100_000_000L // 10 Hz
        private const val STALE_NANOS = 500_000_000L
    }
}
