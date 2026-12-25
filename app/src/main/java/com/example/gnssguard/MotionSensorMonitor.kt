package com.example.gnssguard

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Handler
import android.os.HandlerThread

/**
 * Motion sample recorded alongside GNSS for offline dead-reckoning analysis.
 *
 * [elapsedRealtimeNanos] is SensorEvent.timestamp for sensor rows and
 * Location.elapsedRealtimeNanos for FIX rows. On current Android devices both are
 * in the SystemClock.elapsedRealtimeNanos() domain, so they can be compared directly.
 * They are NOT comparable with GnssClock.timeNanos.
 */
data class MotionSample(
    val type: String,
    val elapsedRealtimeNanos: Long,
    val wallTimeMillis: Long? = null,
    val values: FloatArray = FloatArray(0),
    val accuracy: Int? = null,
    val location: Location? = null
)

/**
 * Collects accelerometer, gyroscope, gravity and game-rotation-vector samples at about 50 Hz.
 * Sensors are only registered while [start]ed (i.e. while recording) to save battery.
 * Callbacks run on a dedicated thread and only enqueue samples; file I/O happens in CsvLogger.
 */
class MotionSensorMonitor(
    context: Context,
    private val onSample: (MotionSample) -> Unit
) {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var thread: HandlerThread? = null

    private val sensorTypes = mapOf(
        Sensor.TYPE_ACCELEROMETER to "ACC",
        Sensor.TYPE_GYROSCOPE to "GYRO",
        Sensor.TYPE_GRAVITY to "GRAV",
        Sensor.TYPE_GAME_ROTATION_VECTOR to "GRV"
    )

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val type = sensorTypes[event.sensor.type] ?: return
            onSample(MotionSample(type, event.timestamp, values = event.values.copyOf(), accuracy = event.accuracy))
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    /** Returns the short names of sensors that were actually registered. */
    @Synchronized
    fun start(): List<String> {
        if (thread != null) return emptyList()
        val handlerThread = HandlerThread("motion-sensors").apply { start() }
        thread = handlerThread
        val handler = Handler(handlerThread.looper)
        return sensorTypes.mapNotNull { (type, name) ->
            val sensor = sensorManager.getDefaultSensor(type) ?: return@mapNotNull null
            if (sensorManager.registerListener(listener, sensor, SAMPLING_PERIOD_US, handler)) name else null
        }
    }

    @Synchronized
    fun stop() {
        sensorManager.unregisterListener(listener)
        thread?.quitSafely()
        thread = null
    }

    companion object {
        // 50 Hz. Rates above 200 Hz would need the HIGH_SAMPLING_RATE_SENSORS permission.
        private const val SAMPLING_PERIOD_US = 20_000
    }
}
