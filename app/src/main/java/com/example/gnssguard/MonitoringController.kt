package com.example.gnssguard

import android.content.Context
import android.location.GnssMeasurement
import android.location.Location
import android.os.SystemClock
import android.telephony.TelephonyManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * Process-wide owner of monitoring, recording and the live integrity detector.
 *
 * The Activity only displays state and forwards button presses; [MonitoringService] keeps the
 * process in the foreground so monitoring and recording continue with the screen off.
 * All start/stop calls must be made on the main thread (GNSS callbacks use the main looper).
 */
class MonitoringController private constructor(context: Context) {

    val csvLogger = CsvLogger(context)
    /** Car CAN frames, recorded alongside the CSVs whenever the CANable is plugged in. */
    val canRecorder = com.example.gnssguard.nav.can.CanRecorder(context)
    val gnssMonitor = GnssMonitor(
        context,
        onRawMeasurements = ::onRawMeasurements,
        onReceiverFix = csvLogger::appendReceiverFix
    )
    val locationRepository = LocationRepository(context, onLocation = csvLogger::appendLocationFix)
    private val motionSensorMonitor = MotionSensorMonitor(context, onSample = csvLogger::appendMotionSample)

    private val _monitoring = MutableStateFlow(false)
    val monitoring: StateFlow<Boolean> = _monitoring.asStateFlow()

    private val _detectorState = MutableStateFlow<DetectorState?>(null)
    val detectorState: StateFlow<DetectorState?> = _detectorState.asStateFlow()

    private val detectorExecutor = Executors.newSingleThreadScheduledExecutor()
    private var detectorTask: ScheduledFuture<*>? = null
    private var detector = GnssIntegrityDetector()
    /** Its country codes need no permission. */
    private val telephony = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val prefs = context.getSharedPreferences("trusted_place", Context.MODE_PRIVATE)
    @Volatile
    private var trustedPlace: TrustedPlace? = prefs.takeIf { it.contains("time") }?.let {
        TrustedPlace(it.getFloat("lat", 0f).toDouble(), it.getFloat("lon", 0f).toDouble(), it.getLong("time", 0L))
    }
    private var normalEpochs = 0
    private val rawLock = Any()
    private val rawSinceLastEpoch = mutableListOf<RawGnssMeasurement>()

    private fun onRawMeasurements(measurements: List<RawGnssMeasurement>) {
        if (csvLogger.isRecording) csvLogger.appendRawMeasurements(measurements)
        synchronized(rawLock) { rawSinceLastEpoch += measurements }
    }

    fun startMonitoring() {
        if (_monitoring.value) return
        _monitoring.value = true
        detector = GnssIntegrityDetector()
        _detectorState.value = null
        synchronized(rawLock) { rawSinceLastEpoch.clear() }
        gnssMonitor.start()
        locationRepository.start()
        // Same ~1 Hz epoch cadence as the CSV snapshot log the detector was validated on.
        detectorTask = detectorExecutor.scheduleAtFixedRate({ runDetectorEpoch() }, 1, 1, TimeUnit.SECONDS)
    }

    /** Stopping monitoring also stops any recording, so a recording never silently logs nothing. */
    fun stopMonitoring() {
        if (!_monitoring.value) return
        stopRecording()
        detectorTask?.cancel(false)
        detectorTask = null
        gnssMonitor.stop()
        locationRepository.stop()
        _detectorState.value = null
        _monitoring.value = false
    }

    /** Recording requires monitoring; the caller must have started monitoring first. */
    fun startRecording() {
        if (!_monitoring.value || csvLogger.isRecording) return
        val session = CsvLogger.newSessionTime()
        csvLogger.start(
            sessionTime = session,
            snapshot = { gnssMonitor.snapshot.value },
            location = { locationRepository.location.value },
            detector = { _detectorState.value }
        )
        motionSensorMonitor.start()
        canRecorder.start(session)
    }

    fun stopRecording() {
        motionSensorMonitor.stop()
        csvLogger.stop()
        canRecorder.stop()
    }

    /** Remembers where the phone surely is, so that a spoofed fix on another continent is recognised at once. */
    fun setTrustedPlace(latitude: Double, longitude: Double) {
        val place = TrustedPlace(latitude, longitude, System.currentTimeMillis())
        trustedPlace = place
        prefs.edit().putFloat("lat", latitude.toFloat()).putFloat("lon", longitude.toFloat()).putLong("time", place.timeMillis).apply()
    }

    private fun runDetectorEpoch() {
        try {
            val raw = synchronized(rawLock) { rawSinceLastEpoch.toList().also { rawSinceLastEpoch.clear() } }
            val snapshot = gnssMonitor.snapshot.value
            val location: Location? = locationRepository.location.value
            val nowMillis = System.currentTimeMillis()
            // Fix time on the same wall-clock scale, derived from the device's monotonic clock
            // (not the GNSS-reported Location.time, which a spoofer controls).
            val fixTimeMillis = location?.elapsedRealtimeNanos?.takeIf { it > 0L }?.let {
                nowMillis - (SystemClock.elapsedRealtimeNanos() - it) / 1_000_000L
            }
            val place = location?.let {
                PlaceCheck.of(
                    it.latitude, it.longitude, nowMillis, trustedPlace,
                    telephony?.networkCountryIso?.ifEmpty { null }, telephony?.simCountryIso?.ifEmpty { null }
                )
            }
            val input = DetectorInput(
                timestampMillis = nowMillis,
                latitude = location?.latitude,
                longitude = location?.longitude,
                accuracyMeters = location?.takeIf { it.hasAccuracy() }?.accuracy,
                reportedSpeedMps = location?.takeIf { it.hasSpeed() }?.speed,
                fixTimeMillis = fixTimeMillis,
                gnssTimeMillis = location?.time?.takeIf { it > 0L },
                reachableFromTrustedPlace = place?.reachable,
                insideNetworkCountry = place?.inCountry,
                satellitesVisible = snapshot.satellites.size,
                satellitesUsedInFix = snapshot.satellites.count { it.usedInFix },
                rawMeasurementCount = snapshot.measurementCount,
                averageCn0DbHz = snapshot.averageCn0,
                averageAgcDb = snapshot.averageAgc,
                rawFeatures = raw.takeIf { it.isNotEmpty() }?.let(::rawFeaturesOf)
            )
            val state = detector.update(input)
            normalEpochs = if (state.integrity == IntegrityState.NORMAL && state.quality == GnssQualityState.OK) normalEpochs + 1 else 0
            // Only after a minute without any doubt, then once a minute, and only if something besides GNSS confirms it.
            if (location != null && place?.canBeTrusted == true && normalEpochs > 0 && normalEpochs % 60 == 0) setTrustedPlace(location.latitude, location.longitude)
            if (_monitoring.value) _detectorState.value = state
        } catch (error: Exception) {
            // Never let a detector problem kill the scheduled task or the app.
            android.util.Log.w("GnssGuard", "detector epoch failed", error)
        }
    }

    companion object {
        @Volatile
        private var instance: MonitoringController? = null

        fun get(context: Context): MonitoringController =
            instance ?: synchronized(this) {
                instance ?: MonitoringController(context.applicationContext).also { instance = it }
            }
    }
}

/** Same aggregation the offline replay (GnssOfflineReplayTest) uses for raw rows of one epoch. */
internal fun rawFeaturesOf(rows: List<RawGnssMeasurement>): RawGnssFeatures {
    fun signalId(row: RawGnssMeasurement) = RawSignalId(
        row.constellationType,
        row.svid,
        row.carrierFrequencyHz?.toDouble()?.takeIf { it.isFinite() && it > 0.0 }?.toLong()
    )
    val signalIds = rows.mapTo(mutableSetOf(), ::signalId)
    val latestReceivedSvTimes = mutableMapOf<RawSignalId, Pair<Long, Long>>()
    rows.forEach { row ->
        val receivedTime = row.receivedSvTimeNanos ?: return@forEach
        val key = signalId(row)
        val previous = latestReceivedSvTimes[key]
        if (previous == null || row.recordedAtMillis >= previous.first) {
            latestReceivedSvTimes[key] = row.recordedAtMillis to receivedTime
        }
    }
    val validRates = rows.map { it.pseudorangeRateMetersPerSecond }.filter(Double::isFinite)
    val meanRate = validRates.takeIf { it.isNotEmpty() }?.average()
    val rateStdDev = meanRate?.let { mean ->
        sqrt(validRates.sumOf { (it - mean) * (it - mean) } / validRates.size)
    }
    return RawGnssFeatures(
        signalIds = signalIds,
        receivedSvTimeNanosBySignal = latestReceivedSvTimes.mapValues { it.value.second },
        towKnownMeasurementCount = rows.count { (it.state and GnssMeasurement.STATE_TOW_KNOWN) != 0 },
        towDecodedMeasurementCount = rows.count { (it.state and GnssMeasurement.STATE_TOW_DECODED) != 0 },
        fullBiasValid = rows.any { it.fullBiasNanos != null },
        meanPseudorangeRateMps = meanRate,
        pseudorangeRateStdDevMps = rateStdDev
    )
}
