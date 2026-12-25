package com.example.gnssguard.nav

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.sqrt

/**
 * Phone gyroscope projected on the "up" axis from the gravity sensor, so the phone can sit in any
 * mount orientation. Being picked up or turned in the hand is handled in [HeadingFusion].
 *
 * Sign: heading rate (clockwise) = -(gyro . up), as confirmed by dr_replay calibration on real drives.
 * Bias removal and fusion with the car's yaw sensor happen in [HeadingFusion].
 */
class PhoneGyroHeadingSource(
    context: Context,
    private val fusion: HeadingFusion
) {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var thread: HandlerThread? = null

    private var up: FloatArray? = null

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_GRAVITY -> {
                    val v = event.values
                    val n = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
                    if (n > 1f) {
                        up = floatArrayOf(v[0] / n, v[1] / n, v[2] / n)
                        fusion.onPhoneUp((v[0] / n).toDouble(), (v[1] / n).toDouble(), (v[2] / n).toDouble(), event.timestamp)
                    }
                }
                Sensor.TYPE_GYROSCOPE -> {
                    val u = up ?: return
                    val w = event.values
                    val ccwAboutUp = (w[0] * u[0] + w[1] * u[1] + w[2] * u[2]).toDouble()
                    fusion.onPhoneRate(ccwAboutUp, event.timestamp)
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    /** Returns false if the phone has no gyroscope or gravity sensor. */
    @Synchronized
    fun start(): Boolean {
        if (thread != null) return true
        val gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return false
        val gravity = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: return false
        val handlerThread = HandlerThread("dr-gyro").apply { start() }
        thread = handlerThread
        val handler = Handler(handlerThread.looper)
        sensorManager.registerListener(listener, gravity, SAMPLING_PERIOD_US, handler)
        sensorManager.registerListener(listener, gyro, SAMPLING_PERIOD_US, handler)
        return true
    }

    @Synchronized
    fun stop() {
        sensorManager.unregisterListener(listener)
        thread?.quitSafely()
        thread = null
        up = null
    }

    companion object {
        private const val SAMPLING_PERIOD_US = 20_000 // 50 Hz, as recorded for the replays
    }
}
