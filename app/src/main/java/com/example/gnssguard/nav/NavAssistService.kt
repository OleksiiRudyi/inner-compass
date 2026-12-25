package com.example.gnssguard.nav

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.gnssguard.MainActivity
import com.example.gnssguard.nav.can.CarBus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Foreground service (type "location") for "I'm here" navigation:
 * floating bubble over other apps -> mini map -> anchor -> dead reckoning (phone gyro + car yaw
 * heading, car speed or manual speed) -> Android mock location for Google Maps / Waze.
 *
 * Car data: a CANable Pro on USB (listen-only) -> [HondaFCanDecoder] -> [HeadingFusion] / engine.
 */
class NavAssistService : Service(), NavOverlay.Callbacks {

    private val engine = DeadReckoningEngine()
    private val fusion = HeadingFusion(engine)
    private val decoder = HondaFCanDecoder(object : HondaFCanDecoder.Sink {
        override fun onCanSpeed(signedMps: Double, wheelsStopped: Boolean, timestampNanos: Long) {
            fusion.onWheelsStopped(wheelsStopped, timestampNanos)
            engine.onSpeed(MotionSource.CAN_SPEED, signedMps, timestampNanos)
        }
        override fun onCanYaw(degPerSecCw: Double, timestampNanos: Long) {
            fusion.onCanYaw(degPerSecCw, timestampNanos)
        }
    })
    private val canListener = CarBus.FrameListener(decoder::onFrame)
    private lateinit var gyro: PhoneGyroHeadingSource
    private lateinit var publisher: MockLocationPublisher
    private lateinit var overlay: NavOverlay
    private val handler = Handler(Looper.getMainLooper())
    private var manualSpeedKph = 0
    private var lastPublishNanos = 0L
    private var lastSaveNanos = 0L

    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtimeNanos()
            // Manual speed is the fallback; a fresh CAN speed (higher priority) overrides it in the engine.
            engine.onSpeed(MotionSource.MANUAL_SPEED, manualSpeedKph / 3.6, now)
            val e = engine.estimate(now)
            if (e.anchored && now - lastPublishNanos >= PUBLISH_PERIOD_NANOS) {
                lastPublishNanos = now
                publisher.publish(e)
                if (now - lastSaveNanos >= 10_000_000_000L) {
                    lastSaveNanos = now
                    saveLast(e.latitude, e.longitude, e.headingDegrees)
                }
            }
            val unit = if (e.speedSource == MotionSource.CAN_SPEED) "car" else "km/h"
            overlay.setBubbleText(
                if (e.anchored) "%d\n%s".format(Locale.US, Math.round(kotlin.math.abs(e.speedMps) * 3.6), unit) else "I'm\nhere",
                e.anchored
            )
            val car = CarBus.state.value.label
            overlay.setCarStatus(car)
            _status.value = Status(true, e, car)
            handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        gyro = PhoneGyroHeadingSource(this, fusion)
        publisher = MockLocationPublisher(this)
        overlay = NavOverlay(this, this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        )
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (_status.value.running.not()) {
            gyro.start()
            CarBus.addListener(canListener)
            CarBus.acquire(this, CAR_USER)
            overlay.showBubble()
            handler.post(tick)
            _status.value = Status(true, null)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        overlay.removeAll()
        CarBus.removeListener(canListener)
        CarBus.release(CAR_USER)
        gyro.stop()
        publisher.stop()
        _status.value = Status(false, null)
        super.onDestroy()
    }

    // ---- overlay callbacks ----

    override fun initialView(): Triple<Double, Double, Double> {
        val e = engine.estimate(SystemClock.elapsedRealtimeNanos())
        if (e.anchored) return Triple(e.latitude, e.longitude, e.headingDegrees)
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.contains("lat")) {
            return Triple(
                prefs.getFloat("lat", 0f).toDouble(),
                prefs.getFloat("lon", 0f).toDouble(),
                prefs.getFloat("heading", 0f).toDouble()
            )
        }
        lastKnownRealLocation()?.let { return Triple(it.latitude, it.longitude, if (it.hasBearing()) it.bearing.toDouble() else 0.0) }
        return Triple(50.4501, 30.5234, 0.0) // Kyiv centre
    }

    override fun onImHere(latitude: Double, longitude: Double, headingDegrees: Double): String? {
        publisher.start()?.let { return it }
        engine.anchor(latitude, longitude, headingDegrees, SystemClock.elapsedRealtimeNanos())
        saveLast(latitude, longitude, headingDegrees)
        lastPublishNanos = 0L // publish immediately
        return null
    }

    override fun onManualSpeedKph(kph: Int) {
        manualSpeedKph = kph
    }

    override fun manualSpeedKph(): Int = manualSpeedKph

    override fun onTurnOff() = stopSelf()

    // ---- helpers ----

    private fun saveLast(lat: Double, lon: Double, heading: Double) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat("lat", lat.toFloat()).putFloat("lon", lon.toFloat()).putFloat("heading", heading.toFloat())
            .apply()
    }

    @SuppressLint("MissingPermission")
    private fun lastKnownRealLocation(): Location? = runCatching {
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
    }.getOrNull()

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "I'm here navigation", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openApp = PendingIntent.getActivity(
            this, 10,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 11,
            Intent(this, NavAssistService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("I'm here navigation is on")
            .setContentText("Tap the floating button to set your position. Turn off to get real GPS back.")
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(0, "Turn off", stop)
            .build()
    }

    data class Status(val running: Boolean, val estimate: DeadReckoningEngine.Estimate?, val carData: String = "")

    companion object {
        private const val CHANNEL_ID = "nav_assist"
        private const val NOTIFICATION_ID = 2
        private const val ACTION_STOP = "com.example.gnssguard.nav.STOP"
        private const val CAR_USER = "nav"
        private const val PREFS = "nav_assist"
        private const val TICK_MS = 100L
        private const val PUBLISH_PERIOD_NANOS = 1_000_000_000L

        private val _status = MutableStateFlow(Status(false, null))
        val status: StateFlow<Status> = _status.asStateFlow()

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, NavAssistService::class.java))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, NavAssistService::class.java).setAction(ACTION_STOP))
        }
    }
}
