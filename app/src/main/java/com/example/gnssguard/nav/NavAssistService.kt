package com.example.gnssguard.nav

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.gnssguard.GnssQualityState
import com.example.gnssguard.IntegrityState
import com.example.gnssguard.MainActivity
import com.example.gnssguard.MonitoringController
import com.example.gnssguard.nav.can.CarBus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.FileNotFoundException
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Foreground service (type "location") for "I'm here" navigation:
 * floating bubble over other apps -> full-screen map -> anchor -> dead reckoning (phone gyro + car yaw
 * heading, car speed or manual speed) -> Android mock location for Google Maps / Waze.
 *
 * Car data: a CANable Pro on USB (listen-only) -> [CarCanDecoder] with the chosen [CarProfile] ->
 * [HeadingFusion] / engine.
 */
class NavAssistService : Service(), NavOverlay.Callbacks {

    private val engine = DeadReckoningEngine()
    private lateinit var fusion: HeadingFusion
    private val snapper = RoadSnapper(engine, ::loadRoads)
    private val roadTiles = RoadTiles { name -> try { assets.open("roads/$name") } catch (e: FileNotFoundException) { null } }
    private val roadLoader = Executors.newSingleThreadExecutor()
    private val canSink = object : CarCanDecoder.Sink {
        override fun onCanSpeed(signedMps: Double, wheelsStopped: Boolean, timestampNanos: Long) {
            fusion.onWheelsStopped(wheelsStopped, timestampNanos)
            engine.onSpeed(MotionSource.CAN_SPEED, signedMps, timestampNanos)
        }
        override fun onCanYaw(degPerSecCw: Double, timestampNanos: Long) {
            fusion.onCanYaw(degPerSecCw, timestampNanos)
        }
    }
    private lateinit var canListener: CarBus.FrameListener
    private lateinit var gyro: PhoneGyroHeadingSource
    private lateinit var publisher: MockLocationPublisher
    private lateinit var overlay: NavOverlay
    private val handler = Handler(Looper.getMainLooper())
    private var manualSpeedKph = 0
    private var lastPublishNanos = 0L
    private var lastSaveNanos = 0L
    private var lastLogNanos = 0L
    private var anchorNanos = 0L
    private var phoneMovedWithoutCar = false
    private var lastMotion: DeadReckoningEngine.Motion? = null
    private var pickerStart: PickerStart? = null
    /**
     * The user tapped the green "I'm here". Before that the app silently counts the way from where the car was left, so
     * that the map opens near the car, but Maps does not get this position.
     */
    private var confirmed = false
    private val reminder = ImHereReminder()
    /** false = test mode: Maps keeps the real GPS, so a recording holds both it and the app's position. */
    private var sendToMaps = true
    /** The user's choice: true = always replace the location for all apps. */
    private var allApps = false
    /**
     * What is used now. [MockScope.GOOGLE] keeps the real GPS for the recording, but only while that GPS is good: during
     * spoofing Google Maps navigation went on showing Lima with it (2026-12-26). Once left, it returns with the next start.
     */
    private var mockScope = MockScope.WHOLE_PHONE
    private var gpsGoodNanos = 0L

    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtimeNanos()
            // Manual speed is the fallback; a fresh CAN speed (higher priority) overrides it in the engine.
            engine.onSpeed(MotionSource.MANUAL_SPEED, manualSpeedKph / 3.6, now)
            if (!confirmed) followBeforeTap(now)
            val wasMatched = snapper.match != null
            val e = snapper.estimate(now)
            // The engine's heading was just corrected: that is not a turn of the car.
            if (wasMatched && snapper.match == null) lastMotion = null
            val motion = engine.motion(now)
            lastMotion?.let { last ->
                var turn = motion.headingDegrees - last.headingDegrees
                if (turn > 180) turn -= 360 else if (turn < -180) turn += 360
                // Without the car, the turn of a phone in the hand is not the car's: do not spin the map with it.
                val f = fusion.status(now)
                overlay.moveMapWithCar(motion.odometerMeters - last.odometerMeters, if (f.canLive || !f.phoneMoving) turn else 0.0)
            }
            lastMotion = motion
            if (now - lastLogNanos >= LOG_PERIOD_NANOS) {
                lastLogNanos = now
                log("ESTIMATE", e)
            }
            leaveBadGps(now, e)
            if (e.anchored && now - lastPublishNanos >= PUBLISH_PERIOD_NANOS) {
                lastPublishNanos = now
                if (sendToMaps && confirmed) publisher.publish(e, onRoad = snapper.state == RoadSnapper.State.ON_ROAD)
                // Not confirmed: save it only once the car has left the old place.
                val left = e.speedSource == MotionSource.CAN_SPEED && e.metersSinceAnchor > LEFT_PLACE_M
                if (now - lastSaveNanos >= 10_000_000_000L && (confirmed || left)) {
                    lastSaveNanos = now
                    saveLast(e.latitude, e.longitude, e.headingDegrees)
                }
            }
            val unit = when {
                !sendToMaps -> "test"
                e.speedSource == MotionSource.CAN_SPEED -> "car"
                else -> "km/h"
            }
            val fusionStatus = fusion.status(now)
            val carSpeed = if (e.speedSource == MotionSource.CAN_SPEED) e.speedMps else 0.0
            if (reminder.update(now, confirmed || !sendToMaps, fusionStatus.canLive, carSpeed, gpsGood())) {
                log("REMINDER", e)
                signal()
            }
            // Without the car nothing can tell the hand's turn from the car's: the direction has to be set again.
            val moved = fusion.lastPhoneMove()
            if (confirmed && moved != null && moved > anchorNanos && !fusionStatus.canLive) phoneMovedWithoutCar = true
            overlay.setBubbleText(
                when {
                    confirmed -> "%d\n%s".format(Locale.US, Math.round(kotlin.math.abs(e.speedMps) * 3.6), unit)
                    reminder.state == ImHereReminder.State.TAP_NOW -> "Tap\nI'm here"
                    else -> "I'm\nhere"
                },
                confirmed, phoneMovedWithoutCar || reminder.state != ImHereReminder.State.NONE
            )
            val car = CarBus.state.value.label + "\n" + snapper.state.label +
                if (phoneMovedWithoutCar) "\nThe phone was moved: check the direction and tap I'm here again." else ""
            overlay.setCarStatus(car)
            _status.value = Status(true, e.copy(anchored = confirmed), car)
            handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val car = CarProfiles.get(this)
        fusion = HeadingFusion(engine, car.yawStopBias, car.yawMovingOffset)
        canListener = CarBus.FrameListener(CarCanDecoder(car, canSink)::onFrame)
        gyro = PhoneGyroHeadingSource(this, fusion)
        publisher = MockLocationPublisher(this) { reason ->
            // Never leave Maps without a position: fall back to replacing the location of the whole phone.
            handler.post {
                log("GOOGLE_MOCK_FAILED", snapper.estimate(SystemClock.elapsedRealtimeNanos()))
                android.util.Log.w("GnssGuard", "falling back to whole-phone mock: $reason")
                mockScope = MockScope.WHOLE_PHONE
                if (sendToMaps && _status.value.running) publisher.start(mockScope)
            }
        }
        overlay = NavOverlay(this, this)
        sendToMaps = prefs().getBoolean("sendToMaps", true)
        allApps = prefs().getBoolean("mockWholePhone", false)
        snapper.enabled = prefs().getBoolean("snapToRoads", true)
    }

    /** Takes a second or more, so off the main thread; until then the roads loaded before, or none, are used. */
    private fun loadRoads(center: RoadTile.Key): Unit = roadLoader.execute {
        val roads = try {
            roadTiles.load(center)
        } catch (e: Exception) {
            android.util.Log.w("GnssGuard", "road map not loaded", e)
            null
        }
        handler.post { snapper.onRoads(center, roads) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay.onScreenChanged()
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
            log("NAV_ON", null)
            handler.post(tick)
            _status.value = Status(true, null)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (_status.value.running) log("NAV_OFF", snapper.estimate(SystemClock.elapsedRealtimeNanos()))
        handler.removeCallbacks(tick)
        roadLoader.shutdown()
        overlay.removeAll()
        CarBus.removeListener(canListener)
        CarBus.release(CAR_USER)
        gyro.stop()
        publisher.stop()
        _status.value = Status(false, null)
        super.onDestroy()
    }

    // ---- overlay callbacks ----

    override fun pickerStart(): PickerStart {
        val now = SystemClock.elapsedRealtimeNanos()
        val e = snapper.estimate(now)
        val start = PickerStart.choose(e, currentGps(now), savedStart(), DEFAULT_START, confirmed)
        pickerStart = start
        log("PICKER_OPEN", e) { it.copy(latitude = start.latitude, longitude = start.longitude, headingDegrees = start.headingDegrees) }
        return start
    }

    override fun onImHere(latitude: Double, longitude: Double, headingDegrees: Double, headingSetByUser: Boolean): String? {
        val now = SystemClock.elapsedRealtimeNanos()
        if (sendToMaps) {
            if (!publisher.isRunning) chooseScope(now)
            publisher.start(mockScope)?.let { return it }
        }
        val before = snapper.estimate(now)
        engine.anchor(latitude, longitude, headingDegrees, now)
        // The direction the map opened with, unless the place was moved too far for it to mean anything.
        val offered = pickerStart?.takeIf { headingSetByUser && it.source != PickerStart.Source.DEFAULT }
            ?.takeIf { WebMercator.distance(it.latitude, it.longitude, latitude, longitude) < SAME_PLACE_M }
        snapper.onAnchor(offered?.headingDegrees)
        confirmed = true
        anchorNanos = now
        phoneMovedWithoutCar = false
        log("IM_HERE", engine.estimate(now)) { it.copy(before = before, headingSetByUser = headingSetByUser) }
        saveLast(latitude, longitude, headingDegrees)
        MonitoringController.get(this).setTrustedPlace(latitude, longitude)
        lastPublishNanos = 0L // publish immediately
        return null
    }

    override fun onPickerClosed() = log("PICKER_CLOSED", snapper.estimate(SystemClock.elapsedRealtimeNanos()))

    override fun sendToMaps(): Boolean = sendToMaps

    override fun onSendToMaps(on: Boolean): String? {
        val e = snapper.estimate(SystemClock.elapsedRealtimeNanos())
        if (on && confirmed) {
            chooseScope(SystemClock.elapsedRealtimeNanos())
            publisher.start(mockScope)?.let { return it }
        }
        if (!on) publisher.stop()
        sendToMaps = on
        prefs().edit().putBoolean("sendToMaps", on).apply()
        log(if (on) "SEND_TO_MAPS_ON" else "SEND_TO_MAPS_OFF", e)
        return null
    }

    override fun mockWholePhone(): Boolean = allApps

    override fun onMockWholePhone(on: Boolean): String? {
        allApps = on
        // From "all apps" the state of the real GPS is unknown, so "auto" takes effect with the next start.
        if (on || !publisher.isRunning) chooseScope(SystemClock.elapsedRealtimeNanos())
        prefs().edit().putBoolean("mockWholePhone", on).apply()
        val e = snapper.estimate(SystemClock.elapsedRealtimeNanos())
        log(if (on) "MOCK_ALL_APPS" else "MOCK_AUTO", e)
        return if (sendToMaps && confirmed) publisher.start(mockScope) else null
    }

    override fun snapToRoads(): Boolean = snapper.enabled

    override fun onSnapToRoads(on: Boolean) {
        snapper.enabled = on
        prefs().edit().putBoolean("snapToRoads", on).apply()
        log(if (on) "ROADS_ON" else "ROADS_OFF", snapper.estimate(SystemClock.elapsedRealtimeNanos()))
    }

    override fun onManualSpeedKph(kph: Int) {
        manualSpeedKph = kph
    }

    override fun manualSpeedKph(): Int = manualSpeedKph

    override fun onTurnOff() = stopSelf()

    // ---- helpers ----

    /** Counts the way from where the car was left, or from the real GPS while the detector trusts it. */
    private fun followBeforeTap(now: Long) {
        val e = snapper.estimate(now)
        val gps = currentGps(now)?.takeIf {
            it.trusted && it.ageSeconds in 0.0..2.0 && it.speedMps >= PickerStart.MIN_BEARING_SPEED_MPS && it.bearingDegrees != null
        }
        if (gps != null && (!e.anchored || WebMercator.distance(e.latitude, e.longitude, gps.latitude, gps.longitude) > GPS_DISAGREES_M)) {
            startFrom(gps.latitude, gps.longitude, gps.bearingDegrees!!, now, "AUTO_GPS")
        } else if (!e.anchored && fusion.status(now).canLive) {
            savedStart()?.let { startFrom(it.latitude, it.longitude, it.headingDegrees, now, "AUTO_SAVED") }
        }
    }

    private fun startFrom(latitude: Double, longitude: Double, heading: Double, now: Long, event: String) {
        engine.anchor(latitude, longitude, heading, now)
        snapper.onAnchor()
        lastMotion = null // the new heading is not a turn of the car
        log(event, engine.estimate(now))
    }

    /** One beep and one vibration. */
    private fun signal() {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 400)
            handler.postDelayed({ tone.release() }, 1_000L)
        }
        @Suppress("DEPRECATION")
        runCatching {
            (getSystemService(Context.VIBRATOR_SERVICE) as Vibrator)
                .vibrate(VibrationEffect.createOneShot(400L, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun gpsGood(): Boolean =
        MonitoringController.get(this).detectorState.value.let {
            it?.integrity == IntegrityState.NORMAL && it.quality == GnssQualityState.OK
        }

    private fun chooseScope(now: Long) {
        mockScope = if (!allApps && gpsGood()) MockScope.GOOGLE else MockScope.WHOLE_PHONE
        gpsGoodNanos = now
    }

    /** Replaces the location for all apps as soon as the real GPS is spoofed, lost or no longer watched. */
    private fun leaveBadGps(now: Long, e: DeadReckoningEngine.Estimate) {
        if (mockScope != MockScope.GOOGLE || !publisher.isRunning) return
        if (gpsGood()) gpsGoodNanos = now
        if (now - gpsGoodNanos < BAD_GPS_NANOS) return
        mockScope = MockScope.WHOLE_PHONE
        publisher.start(mockScope)
        log("GPS_BAD_ALL_APPS", e)
    }

    private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun saveLast(lat: Double, lon: Double, heading: Double) {
        prefs().edit()
            .putFloat("lat", lat.toFloat()).putFloat("lon", lon.toFloat()).putFloat("heading", heading.toFloat())
            .apply()
    }

    private fun savedStart(): PickerStart? = prefs().takeIf { it.contains("lat") }?.let {
        PickerStart(
            it.getFloat("lat", 0f).toDouble(), it.getFloat("lon", 0f).toDouble(), it.getFloat("heading", 0f).toDouble(),
            PickerStart.Source.LAST_SAVED
        )
    }

    /** Latest real (never our own mock) fix, with the integrity detector's opinion of it. Needs monitoring to be on. */
    private fun currentGps(now: Long): PickerStart.Gps? {
        val monitoring = MonitoringController.get(this)
        val fix = monitoring.locationRepository.location.value ?: return null
        val detector = monitoring.detectorState.value
        return PickerStart.Gps(
            fix.latitude, fix.longitude,
            if (fix.hasBearing()) fix.bearing.toDouble() else null,
            if (fix.hasSpeed()) fix.speed.toDouble() else 0.0,
            (now - fix.elapsedRealtimeNanos) / 1e9,
            trusted = detector?.integrity == IntegrityState.NORMAL && detector.quality == GnssQualityState.OK
        )
    }

    /** Adds a row to gnss_nav_<session>.csv if a recording is running. */
    private fun log(event: String, estimate: DeadReckoningEngine.Estimate?, extra: (NavLogRow) -> NavLogRow = { it }) {
        val logger = MonitoringController.get(this).csvLogger
        if (!logger.isRecording) return
        val now = SystemClock.elapsedRealtimeNanos()
        val row = NavLogRow(
            event, now, System.currentTimeMillis(), estimate,
            landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE,
            startedFrom = if (event == "PICKER_OPEN" || event == "IM_HERE") pickerStart?.source?.name else null,
            fusion = fusion.status(now),
            sentToMaps = sendToMaps && confirmed,
            roads = snapper.state.name,
            roadConfidence = snapper.match?.confidence,
            raw = engine.estimate(now)
        )
        logger.appendNavRow(extra(row))
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Navigation without GPS", NotificationManager.IMPORTANCE_LOW)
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
            .setContentTitle("Navigation without GPS is on")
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
        private const val SAME_PLACE_M = 150.0
        private const val LEFT_PLACE_M = 50.0
        private const val GPS_DISAGREES_M = 100.0
        private const val BAD_GPS_NANOS = 3_000_000_000L
        private const val PUBLISH_PERIOD_NANOS = 1_000_000_000L
        private const val LOG_PERIOD_NANOS = 1_000_000_000L
        private val DEFAULT_START = PickerStart(50.4501, 30.5234, 0.0, PickerStart.Source.DEFAULT) // Kyiv centre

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
