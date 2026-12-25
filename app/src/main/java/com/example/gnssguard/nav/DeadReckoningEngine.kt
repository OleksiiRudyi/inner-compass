package com.example.gnssguard.nav

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Where a motion input comes from. Higher [priority] wins while it is fresh (seen in the last
 * [DeadReckoningEngine.SOURCE_TIMEOUT_NANOS]); a lower one is used only when the better one is silent.
 *
 * Heading comes from [HeadingFusion]: phone gyro + car yaw when the car is connected, otherwise
 * whichever of the two is alive.
 * Speed: CAN 0x158 (signed by the reverse gear) first, manual speed from the overlay as fallback.
 */
enum class MotionSource(val priority: Int) {
    MANUAL_SPEED(1),
    CAN_SPEED(2),
    CAN_YAW(1),
    PHONE_GYRO(2),
    PHONE_GYRO_CAN_YAW(3)
}

/**
 * Dead reckoning from a manual "I'm here" anchor.
 *
 * Inputs are pushed by sources ([PhoneGyroHeadingSource], manual speed from the overlay, and later
 * a CAN reader) with SystemClock.elapsedRealtimeNanos() / SensorEvent.timestamp times:
 * - [onHeadingRate]: heading change rate in rad/s, positive = clockwise (turning right).
 * - [onSpeed]: ground speed in m/s along the heading; negative while reversing.
 *
 * Pure Kotlin (no Android APIs) so it can be unit-tested and replayed on a JVM. Thread-safe.
 */
class DeadReckoningEngine {

    data class Estimate(
        val anchored: Boolean,
        val latitude: Double,
        val longitude: Double,
        /** Bearing of travel, degrees clockwise from north, 0..360. */
        val headingDegrees: Double,
        val speedMps: Double,
        val speedSource: MotionSource?,
        val headingSource: MotionSource?,
        val secondsSinceAnchor: Double,
        val metersSinceAnchor: Double,
        val stoppedSeconds: Double
    )

    /** Distance driven (signed, metres) and heading so far. Counted with or without an anchor. */
    data class Motion(val odometerMeters: Double, val headingDegrees: Double)

    private val lock = Any()
    private var anchored = false
    private var odometer = 0.0
    private var lat = 0.0
    private var lon = 0.0
    private var heading = 0.0 // rad, clockwise from north
    private var speed = 0.0
    private var anchorNanos = 0L
    private var positionNanos = NEVER
    private var distanceSinceAnchor = 0.0
    private var stoppedSinceNanos: Long? = null

    private var speedSource: MotionSource? = null
    private var speedSourceNanos = 0L
    private var headingSource: MotionSource? = null
    private var headingSourceNanos = 0L
    private var lastHeadingSampleNanos = 0L

    fun anchor(latitude: Double, longitude: Double, headingDegrees: Double?, nowNanos: Long) = synchronized(lock) {
        lat = latitude
        lon = longitude
        if (headingDegrees != null) heading = Math.toRadians(headingDegrees)
        anchored = true
        anchorNanos = nowNanos
        positionNanos = nowNanos
        distanceSinceAnchor = 0.0
    }

    /** Moves the car to a better known place without starting a new trip from there. */
    fun correct(latitude: Double, longitude: Double, headingDegrees: Double) = synchronized(lock) {
        lat = latitude
        lon = longitude
        heading = wrap(Math.toRadians(headingDegrees))
    }

    fun clearAnchor() = synchronized(lock) { anchored = false }

    fun onSpeed(source: MotionSource, metersPerSecond: Double, timestampNanos: Long) = synchronized(lock) {
        if (!accept(source, speedSource, speedSourceNanos, timestampNanos)) return
        advanceLocked(timestampNanos)
        speedSource = source
        speedSourceNanos = timestampNanos
        speed = metersPerSecond.coerceIn(-MAX_REVERSE_MPS, MAX_SPEED_MPS)
        if (abs(speed) < STOPPED_SPEED_MPS) {
            if (stoppedSinceNanos == null) stoppedSinceNanos = timestampNanos
        } else {
            stoppedSinceNanos = null
        }
    }

    fun onHeadingRate(source: MotionSource, radiansPerSecondClockwise: Double, timestampNanos: Long) = synchronized(lock) {
        if (!accept(source, headingSource, headingSourceNanos, timestampNanos)) return
        val dt = if (source == headingSource && lastHeadingSampleNanos > 0L) {
            (timestampNanos - lastHeadingSampleNanos) / 1e9
        } else 0.0
        advanceLocked(timestampNanos)
        headingSource = source
        headingSourceNanos = timestampNanos
        lastHeadingSampleNanos = timestampNanos
        // Gaps (sensor pause, source switch) are skipped rather than integrated at a stale rate.
        if (dt > 0.0 && dt < MAX_HEADING_GAP_S) heading = wrap(heading + radiansPerSecondClockwise * dt)
    }

    /** Moves the position forward to [nowNanos] at the current speed and heading. */
    fun advance(nowNanos: Long) = synchronized(lock) { advanceLocked(nowNanos) }

    /** For the map picker, which keeps moving with the car while the user is choosing a spot. */
    fun motion(nowNanos: Long): Motion = synchronized(lock) {
        advanceLocked(nowNanos)
        Motion(odometer, Math.toDegrees(heading))
    }

    /** Seconds the car has been stopped according to the active speed source, 0 if moving. */
    fun stoppedSeconds(nowNanos: Long): Double = synchronized(lock) {
        stoppedSinceNanos?.let { (nowNanos - it) / 1e9 } ?: 0.0
    }

    fun estimate(nowNanos: Long): Estimate = synchronized(lock) {
        advanceLocked(nowNanos)
        Estimate(
            anchored = anchored,
            latitude = lat,
            longitude = lon,
            headingDegrees = (Math.toDegrees(heading) + 360.0) % 360.0,
            speedMps = speed,
            speedSource = speedSource?.takeIf { nowNanos - speedSourceNanos < SOURCE_TIMEOUT_NANOS },
            headingSource = headingSource?.takeIf { nowNanos - headingSourceNanos < SOURCE_TIMEOUT_NANOS },
            secondsSinceAnchor = if (anchored) (nowNanos - anchorNanos) / 1e9 else 0.0,
            metersSinceAnchor = distanceSinceAnchor,
            stoppedSeconds = stoppedSinceNanos?.let { (nowNanos - it) / 1e9 } ?: 0.0
        )
    }

    private fun accept(source: MotionSource, current: MotionSource?, currentNanos: Long, t: Long): Boolean {
        if (current == null || current == source) return true
        val currentFresh = t - currentNanos < SOURCE_TIMEOUT_NANOS
        return !currentFresh || source.priority >= current.priority
    }

    private fun advanceLocked(nowNanos: Long) {
        if (positionNanos == NEVER) positionNanos = nowNanos
        val dt = (nowNanos - positionNanos) / 1e9
        if (dt <= 0.0) return
        positionNanos = nowNanos
        // A stale speed (source went silent) must not keep moving the car.
        val v = if (nowNanos - speedSourceNanos < SOURCE_TIMEOUT_NANOS) speed else 0.0
        val d = v * dt
        if (d == 0.0) return
        odometer += d
        if (!anchored) return
        val north = d * cos(heading)
        val east = d * sin(heading)
        lat += Math.toDegrees(north / EARTH_RADIUS_M)
        lon += Math.toDegrees(east / (EARTH_RADIUS_M * cos(Math.toRadians(lat))))
        distanceSinceAnchor += abs(d)
    }

    private fun wrap(a: Double): Double {
        var x = a % (2 * PI)
        if (x < 0) x += 2 * PI
        return x
    }

    companion object {
        const val EARTH_RADIUS_M = 6_371_000.0
        const val SOURCE_TIMEOUT_NANOS = 1_000_000_000L
        const val STOPPED_SPEED_MPS = 0.3
        private const val MAX_SPEED_MPS = 70.0
        private const val MAX_REVERSE_MPS = 10.0
        private const val MAX_HEADING_GAP_S = 0.5
        private const val NEVER = Long.MIN_VALUE
    }
}
