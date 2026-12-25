package com.example.gnssguard.nav

import kotlin.math.abs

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
 * Without CAN, behaviour is the v0.4.0 one: bias learned while the engine's speed source says 0
 * for > 2 s and the phone is not visibly turning.
 *
 * Units inside: deg/s, positive = clockwise. Thread-safe (phone sensor thread + USB thread).
 */
class HeadingFusion(private val engine: DeadReckoningEngine) {

    private val lock = Any()

    // Phone gyro
    private var phoneBias = 0.0
    private var lastPhoneNanos = NEVER

    // Car yaw sensor
    private var canBias = CanSignals.CAN_YAW_STOP_BIAS_DEG_S
    private var canRaw1s = CanSignals.CAN_YAW_STOP_BIAS_DEG_S
    private var canCorrected = 0.0
    private var lastCanNanos = NEVER

    // Standstill from wheel speeds (via the speed updates)
    private var wheelsStoppedSince: Long? = null
    private var lastWheelsNanos = NEVER

    /** Low-passed (phone - car) difference: the phone bias as seen by the car's sensor while moving. */
    private var phoneMinusCar = 0.0

    data class Status(val phoneBiasDegS: Double, val canBiasDegS: Double, val phoneMinusCarDegS: Double, val canLive: Boolean)

    fun status(nowNanos: Long) = synchronized(lock) {
        Status(phoneBias, canBias, phoneMinusCar, canLive(nowNanos))
    }

    /** Phone gyro projected on "up": counter-clockwise rad/s, as SensorEvent gives it, bias included. */
    fun onPhoneRate(ccwRadPerSec: Double, t: Long) = synchronized(lock) {
        val p = -Math.toDegrees(ccwRadPerSec)
        val dt = if (lastPhoneNanos != NEVER) ((t - lastPhoneNanos) / 1e9).coerceIn(0.0, MAX_DT_S) else 0.0
        lastPhoneNanos = t
        if (canLive(t)) {
            if (cleanStop(t) && abs(p) < BIAS_MAX_RATE_DEG_S) phoneBias += dt / PHONE_BIAS_TAU_S * (p - phoneBias)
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

    /** Raw 0x097 yaw rate (deg/s clockwise), ~25 Hz from [HondaFCanDecoder]. */
    fun onCanYaw(rawDegPerSec: Double, t: Long) = synchronized(lock) {
        val dt = if (lastCanNanos != NEVER) ((t - lastCanNanos) / 1e9).coerceIn(0.0, MAX_DT_S) else 0.0
        lastCanNanos = t
        canRaw1s += (dt / 1.0).coerceAtMost(1.0) * (rawDegPerSec - canRaw1s)
        if (cleanStop(t)) {
            canBias += dt / CAN_BIAS_TAU_S * (rawDegPerSec - canBias)
            canBias = canBias.coerceIn(
                CanSignals.CAN_YAW_STOP_BIAS_DEG_S - CAN_BIAS_MAX_DRIFT_DEG_S,
                CanSignals.CAN_YAW_STOP_BIAS_DEG_S + CAN_BIAS_MAX_DRIFT_DEG_S
            )
        }
        val moving = !wheelsStoppedNow(t)
        canCorrected = rawDegPerSec - canBias - if (moving) CanSignals.CAN_YAW_MOVING_OFFSET_DEG_S else 0.0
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
        private const val MAX_DT_S = 0.2
        private const val SOURCE_TIMEOUT_NANOS = 1_000_000_000L
        private const val NEVER = Long.MIN_VALUE / 2
    }
}
