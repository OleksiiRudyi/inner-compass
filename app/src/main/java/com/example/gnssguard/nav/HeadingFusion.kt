package com.example.gnssguard.nav

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Heading rate for [DeadReckoningEngine] from the phone gyro and, when the car is connected,
 * the car's yaw-rate sensor (CAN 0x097). Single producer of heading for the engine.
 *
 * What the replay of both 2026-12-20 drives showed (FUSION_REPLAY.md):
 *  1. The phone gyro is the better short-term sensor, the car's sensor has the more stable bias.
 *     A complementary filter (phone minus a 10-minute low-pass of "phone - car") keeps the phone's
 *     detail and the car's long-term stability: whole-drive error 603 -> 107 m (drive 1) and
 *     352 -> 85 m (drive 2) against v0.4.0 logic with CAN speed, replayed through this code.
 *  2. Re-measuring the gyro bias at stops only helps if the stop is real. Wheel speeds read 0
 *     while creeping in a car park, and learning the bias there wrecked it.
 *     A "clean stop" is: all wheels at 0 for > 2 s AND the car's yaw sensor at its rest value.
 *  3. The car sensor's rest value is learned slowly (2-minute time constant, clamped to
 *     0.14 +/- 0.15 deg/s): a fast learner tracked noise and cost accuracy.
 *
 *  4. Picking the phone up turns the gyro without the car turning (2026-12-25 drive: up to 80 deg per
 *     pick-up), and the 10-minute low-pass then kept turning the heading for minutes. While the phone
 *     is being moved ([phoneMoving]) the car's sensor alone drives the heading and nothing is learned
 *     from the phone. Replayed on the driven route with 5 taps: 90th percentile position error 222 -> 63 m.
 *
 * Without CAN, behaviour is the v0.4.0 one: bias learned while the engine's speed source says 0
 * for > 2 s and the phone is not visibly turning.
 *
 * Units inside: deg/s, positive = clockwise. Thread-safe (phone sensor thread + USB thread).
 */
class HeadingFusion(
    private val engine: DeadReckoningEngine,
    /** What the car's yaw sensor shows at rest, and its extra error while moving, deg/s. From the [CarProfile]. */
    private val stopBias: Double = CanSignals.CAN_YAW_STOP_BIAS_DEG_S,
    private val movingOffset: Double = CanSignals.CAN_YAW_MOVING_OFFSET_DEG_S
) {

    private val lock = Any()

    // Phone gyro
    private var phoneBias = 0.0
    private var lastPhoneNanos = NEVER

    // Car yaw sensor
    private var canBias = stopBias
    private var canRaw1s = stopBias
    private var canCorrected = 0.0
    private var lastCanNanos = NEVER

    // Standstill from wheel speeds (via the speed updates)
    private var wheelsStoppedSince: Long? = null
    private var lastWheelsNanos = NEVER

    /** Low-passed (phone - car) difference: the phone bias as seen by the car's sensor while moving. */
    private var phoneMinusCar = 0.0

    // Phone being moved in the hand
    private val up = DoubleArray(3)
    private val slowUp = DoubleArray(3)
    private var lastUpNanos = NEVER
    private var phoneVsCar = 0.0
    private var lastPhoneMoveNanos = NEVER

    data class Status(
        val phoneBiasDegS: Double,
        val canBiasDegS: Double,
        val phoneMinusCarDegS: Double,
        val canLive: Boolean,
        val phoneMoving: Boolean = false
    )

    fun status(nowNanos: Long) = synchronized(lock) {
        Status(phoneBias, canBias, phoneMinusCar, canLive(nowNanos), phoneMoving(nowNanos))
    }

    /** Time of the last sample in which the phone was being moved, or null if it never was. */
    fun lastPhoneMove(): Long? = synchronized(lock) { lastPhoneMoveNanos.takeIf { it != NEVER } }

    /** Unit "up" vector in phone axes (gravity sensor). A quick change means the phone is being handled. */
    fun onPhoneUp(x: Double, y: Double, z: Double, t: Long) = synchronized(lock) {
        up[0] = x; up[1] = y; up[2] = z
        if (lastUpNanos == NEVER || t - lastUpNanos > SOURCE_TIMEOUT_NANOS) {
            up.copyInto(slowUp)
        } else {
            val k = (t - lastUpNanos) / 1e9 / SLOW_UP_TAU_S
            for (i in 0..2) slowUp[i] += k * (up[i] - slowUp[i])
            val norm = sqrt(slowUp[0] * slowUp[0] + slowUp[1] * slowUp[1] + slowUp[2] * slowUp[2])
            val dot = up[0] * slowUp[0] + up[1] * slowUp[1] + up[2] * slowUp[2]
            if (dot < COS_MOVED_TILT * norm) lastPhoneMoveNanos = t
        }
        lastUpNanos = t
    }

    /** Phone gyro projected on "up": counter-clockwise rad/s, as SensorEvent gives it, bias included. */
    fun onPhoneRate(ccwRadPerSec: Double, t: Long) = synchronized(lock) {
        val p = -Math.toDegrees(ccwRadPerSec)
        val dt = if (lastPhoneNanos != NEVER) ((t - lastPhoneNanos) / 1e9).coerceIn(0.0, MAX_DT_S) else 0.0
        lastPhoneNanos = t
        if (canLive(t)) {
            phoneVsCar += (dt / PHONE_VS_CAR_TAU_S).coerceAtMost(1.0) * ((p - phoneBias - canCorrected) - phoneVsCar)
            if (abs(phoneVsCar) > MOVED_RATE_DEG_S) lastPhoneMoveNanos = t
            if (phoneMoving(t)) {
                engine.onHeadingRate(MotionSource.PHONE_GYRO_CAN_YAW, Math.toRadians(canCorrected), t)
                return
            }
            if (cleanStop(t) && abs(p) < BIAS_MAX_RATE_DEG_S) phoneBias += dt / PHONE_BIAS_TAU_S * (p - phoneBias)
            // The car stands still, so it cannot turn. The phone's bias can jump by 0.6 deg/s between drives, and until it
            // was learned the heading turned by 24 deg at the kerb (2026-12-26 evening drive).
            if (cleanStop(t)) {
                engine.onHeadingRate(MotionSource.PHONE_GYRO_CAN_YAW, 0.0, t)
                return
            }
            val phone = p - phoneBias
            phoneMinusCar += dt / COMPLEMENTARY_TAU_S * ((phone - canCorrected) - phoneMinusCar)
            engine.onHeadingRate(MotionSource.PHONE_GYRO_CAN_YAW, Math.toRadians(phone - phoneMinusCar), t)
        } else {
            if (engine.stoppedSeconds(t) > MIN_STOP_S && abs(p) < BIAS_MAX_RATE_DEG_S) {
                phoneBias += dt / LEGACY_PHONE_BIAS_TAU_S * (p - phoneBias)
            }
            engine.onHeadingRate(MotionSource.PHONE_GYRO, Math.toRadians(p - phoneBias), t)
        }
    }

    /** Raw 0x097 yaw rate (deg/s clockwise), ~25 Hz from [CarCanDecoder]. */
    fun onCanYaw(rawDegPerSec: Double, t: Long) = synchronized(lock) {
        val dt = if (lastCanNanos != NEVER) ((t - lastCanNanos) / 1e9).coerceIn(0.0, MAX_DT_S) else 0.0
        lastCanNanos = t
        canRaw1s += (dt / 1.0).coerceAtMost(1.0) * (rawDegPerSec - canRaw1s)
        if (cleanStop(t)) {
            canBias += dt / CAN_BIAS_TAU_S * (rawDegPerSec - canBias)
            canBias = canBias.coerceIn(
                stopBias - CAN_BIAS_MAX_DRIFT_DEG_S,
                stopBias + CAN_BIAS_MAX_DRIFT_DEG_S
            )
        }
        val moving = !wheelsStoppedNow(t)
        canCorrected = rawDegPerSec - canBias - if (moving) movingOffset else 0.0
        // Phone gyro silent (no sensor, or service paused it): the car's sensor drives the heading.
        if (t - lastPhoneNanos > SOURCE_TIMEOUT_NANOS) {
            engine.onHeadingRate(MotionSource.CAN_YAW, Math.toRadians(canCorrected), t)
        }
    }

    /** Standstill flag that comes with each CAN speed update (10 Hz). */
    fun onWheelsStopped(stopped: Boolean, t: Long) = synchronized(lock) {
        lastWheelsNanos = t
        if (stopped) {
            if (wheelsStoppedSince == null) wheelsStoppedSince = t
        } else {
            wheelsStoppedSince = null
        }
    }

    private fun canLive(t: Long) = t - lastCanNanos < SOURCE_TIMEOUT_NANOS && t - lastWheelsNanos < SOURCE_TIMEOUT_NANOS

    private fun phoneMoving(t: Long) = t - lastPhoneMoveNanos < PHONE_SETTLE_NANOS

    private fun wheelsStoppedNow(t: Long) = wheelsStoppedSince != null && t - lastWheelsNanos < SOURCE_TIMEOUT_NANOS

    private fun cleanStop(t: Long): Boolean {
        val since = wheelsStoppedSince ?: return false
        return wheelsStoppedNow(t) && (t - since) / 1e9 > MIN_STOP_S && abs(canRaw1s - canBias) < CLEAN_STOP_YAW_TOL_DEG_S
    }

    companion object {
        const val COMPLEMENTARY_TAU_S = 600.0
        const val PHONE_BIAS_TAU_S = 10.0
        const val LEGACY_PHONE_BIAS_TAU_S = 2.0
        const val CAN_BIAS_TAU_S = 120.0
        const val CAN_BIAS_MAX_DRIFT_DEG_S = 0.15
        const val MIN_STOP_S = 2.0
        const val BIAS_MAX_RATE_DEG_S = 0.6
        const val CLEAN_STOP_YAW_TOL_DEG_S = 0.1
        /** Phone counted as moved: tilted this far from its 3 s average, or turning this much faster than the car. */
        private val COS_MOVED_TILT = cos(Math.toRadians(12.0))
        const val SLOW_UP_TAU_S = 3.0
        const val MOVED_RATE_DEG_S = 4.0
        const val PHONE_VS_CAR_TAU_S = 0.3
        /** The phone is trusted again after lying still for this long. */
        const val PHONE_SETTLE_NANOS = 2_000_000_000L
        private const val MAX_DT_S = 0.2
        private const val SOURCE_TIMEOUT_NANOS = 1_000_000_000L
        private const val NEVER = Long.MIN_VALUE / 2
    }
}
