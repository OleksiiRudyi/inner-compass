package com.example.gnssguard

import android.content.ContentValues
import android.content.Context
import android.location.GnssStatus
import android.location.Location
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import com.example.gnssguard.nav.NavLogRow
import com.example.gnssguard.nav.ReceiverFix
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class CsvLogger(context: Context) {
    private val appContext = context.applicationContext
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val _state = MutableStateFlow(RecordingState())
    val state: StateFlow<RecordingState> = _state.asStateFlow()
    val isRecording: Boolean
        get() = _state.value.isRecording
    private var task: ScheduledFuture<*>? = null
    private var snapshotOutput: BufferedWriter? = null
    private var measurementOutput: BufferedWriter? = null
    private var motionOutput: BufferedWriter? = null
    private var fileUri: android.net.Uri? = null
    private var measurementFileUri: android.net.Uri? = null
    private var motionFileUri: android.net.Uri? = null
    private var currentFileName: String? = null
    private val rawQueueLock = Any()
    private val rawQueue = ArrayDeque<RawGnssMeasurement>()
    private var acceptingRawMeasurements = false
    private val motionQueue = ArrayDeque<MotionSample>()
    private var navOutput: BufferedWriter? = null
    private var navFileUri: android.net.Uri? = null
    private var navSessionTime = ""
    private val navQueue = ArrayDeque<NavLogRow>()
    private var receiverOutput: BufferedWriter? = null
    private var receiverFileUri: android.net.Uri? = null
    private val receiverQueue = ArrayDeque<ReceiverFix>()

    @Synchronized
    fun start(
        sessionTime: String = newSessionTime(),
        snapshot: () -> GnssSnapshot,
        location: () -> Location?,
        detector: () -> DetectorState? = { null }
    ) {
        if (_state.value.isRecording) return
        synchronized(rawQueueLock) {
            rawQueue.clear()
            motionQueue.clear()
            navQueue.clear()
            receiverQueue.clear()
            acceptingRawMeasurements = true
        }
        _state.value = RecordingState(isRecording = true, message = "Creating CSV…")
        executor.execute {
            try {
                val name = "gnss_log_$sessionTime.csv"
                val measurementName = "gnss_measurements_$sessionTime.csv"
                val motionName = "gnss_motion_$sessionTime.csv"
                currentFileName = name
                navSessionTime = sessionTime
                fileUri = createCsv(name)
                measurementFileUri = createCsv(measurementName)
                motionFileUri = createCsv(motionName)
                snapshotOutput = openWriter(fileUri!!).apply { write(SNAPSHOT_HEADER); newLine(); flush() }
                measurementOutput = openWriter(measurementFileUri!!).apply { write(MEASUREMENT_HEADER); newLine(); flush() }
                motionOutput = openWriter(motionFileUri!!).apply { write(MOTION_HEADER); newLine(); flush() }
                _state.value = RecordingState(true, name)
                task = executor.scheduleAtFixedRate({
                    writeRow(snapshot(), location(), detector())
                    writeRawRows(drainRawQueue())
                    writeMotionRows(drainMotionQueue())
                    writeNavRows(drainNavQueue())
                    writeReceiverRows(drainReceiverQueue())
                }, 0, 1, TimeUnit.SECONDS)
            } catch (error: Exception) {
                synchronized(rawQueueLock) {
                    acceptingRawMeasurements = false
                    rawQueue.clear()
                }
                closeAndPublish(
                    message = "Recording failed: ${error.localizedMessage ?: "storage error"}",
                    deleteFiles = true
                )
            }
        }
    }

    @Synchronized
    fun stop() {
        if (!_state.value.isRecording) return
        synchronized(rawQueueLock) { acceptingRawMeasurements = false }
        _state.value = _state.value.copy(message = "Finishing CSV…")
        executor.execute {
            writeRawRows(drainRawQueue())
            writeMotionRows(drainMotionQueue())
            writeNavRows(drainNavQueue())
            writeReceiverRows(drainReceiverQueue())
            closeAndPublish()
        }
    }

    fun appendRawMeasurements(measurements: List<RawGnssMeasurement>) {
        if (measurements.isEmpty()) return
        synchronized(rawQueueLock) {
            if (acceptingRawMeasurements) rawQueue.addAll(measurements)
        }
    }

    fun appendMotionSample(sample: MotionSample) {
        synchronized(rawQueueLock) {
            if (acceptingRawMeasurements) motionQueue.addLast(sample)
        }
    }

    /** Records every GNSS location fix with its elapsedRealtimeNanos for alignment with motion sensors. */
    fun appendLocationFix(location: Location) {
        appendMotionSample(
            MotionSample(
                type = "FIX",
                elapsedRealtimeNanos = location.elapsedRealtimeNanos,
                wallTimeMillis = location.time,
                location = Location(location)
            )
        )
    }

    /** "I'm here" taps and the app's own position estimate; only kept while recording. */
    fun appendNavRow(row: NavLogRow) {
        synchronized(rawQueueLock) {
            if (acceptingRawMeasurements) navQueue.addLast(row)
        }
    }

    /** The GNSS chip's own position, recorded in every mode, also while Maps is given the app's position. */
    fun appendReceiverFix(fix: ReceiverFix) {
        synchronized(rawQueueLock) {
            if (acceptingRawMeasurements) receiverQueue.addLast(fix)
        }
    }

    private fun drainReceiverQueue(): List<ReceiverFix> = synchronized(rawQueueLock) {
        receiverQueue.toList().also { receiverQueue.clear() }
    }

    private fun writeReceiverRows(rows: List<ReceiverFix>) {
        if (rows.isEmpty() || fileUri == null) return
        try {
            val writer = receiverOutput ?: run {
                val uri = createCsv("gnss_receiver_$navSessionTime.csv")
                receiverFileUri = uri
                openWriter(uri).also { it.write(ReceiverFix.HEADER); it.newLine(); receiverOutput = it }
            }
            rows.forEach { writer.write(it.toCsv()); writer.newLine() }
            writer.flush()
        } catch (error: Exception) {
            task?.cancel(false)
            closeAndPublish("Recording stopped: ${error.localizedMessage ?: "write error"}")
        }
    }

    private fun drainNavQueue(): List<NavLogRow> = synchronized(rawQueueLock) {
        navQueue.toList().also { navQueue.clear() }
    }

    /** The file is created with the first row, so recordings without navigation have no empty gnss_nav file. */
    private fun writeNavRows(rows: List<NavLogRow>) {
        if (rows.isEmpty() || fileUri == null) return
        try {
            val writer = navOutput ?: run {
                val uri = createCsv("gnss_nav_$navSessionTime.csv")
                navFileUri = uri
                openWriter(uri).also { it.write(NavLogRow.HEADER); it.newLine(); navOutput = it }
            }
            rows.forEach { writer.write(it.toCsv()); writer.newLine() }
            writer.flush()
        } catch (error: Exception) {
            task?.cancel(false)
            closeAndPublish("Recording stopped: ${error.localizedMessage ?: "write error"}")
        }
    }

    private fun drainMotionQueue(): List<MotionSample> = synchronized(rawQueueLock) {
        buildList(motionQueue.size) {
            while (motionQueue.isNotEmpty()) add(motionQueue.removeFirst())
        }
    }

    private fun writeMotionRows(rows: List<MotionSample>) {
        val writer = motionOutput ?: return
        try {
            rows.forEach { row ->
                val v = row.values
                val loc = row.location
                val fields = listOf(
                    row.type,
                    row.elapsedRealtimeNanos.toString(),
                    row.wallTimeMillis?.let { Instant.ofEpochMilli(it).toString() }.orEmpty(),
                    v.getOrNull(0)?.toDouble().csv(), v.getOrNull(1)?.toDouble().csv(),
                    v.getOrNull(2)?.toDouble().csv(), v.getOrNull(3)?.toDouble().csv(),
                    row.accuracy?.toString().orEmpty(),
                    loc?.latitude.csv(), loc?.longitude.csv(),
                    loc?.takeIf { it.hasAccuracy() }?.accuracy?.toDouble().csv(),
                    loc?.takeIf { it.hasSpeed() }?.speed?.toDouble().csv(),
                    loc?.takeIf { it.hasBearing() }?.bearing?.toDouble().csv(),
                    loc?.provider.orEmpty()
                )
                writer.write(fields.joinToString(","))
                writer.newLine()
            }
            if (rows.isNotEmpty()) writer.flush()
        } catch (error: Exception) {
            task?.cancel(false)
            closeAndPublish("Recording stopped: ${error.localizedMessage ?: "write error"}")
        }
    }

    private fun drainRawQueue(): List<RawGnssMeasurement> = synchronized(rawQueueLock) {
        buildList(rawQueue.size) {
            while (rawQueue.isNotEmpty()) add(rawQueue.removeFirst())
        }
    }

    private fun writeRow(snapshot: GnssSnapshot, location: Location?, detector: DetectorState?) {
        try {
            val satellites = snapshot.satellites
            val counts = listOf(
                GnssStatus.CONSTELLATION_GPS,
                GnssStatus.CONSTELLATION_GLONASS,
                GnssStatus.CONSTELLATION_GALILEO,
                GnssStatus.CONSTELLATION_BEIDOU,
                GnssStatus.CONSTELLATION_QZSS,
                GnssStatus.CONSTELLATION_IRNSS,
                GnssStatus.CONSTELLATION_SBAS
            ).map { type -> satellites.count { it.constellation == type } }
            val fields = listOf(
                Instant.now().toString(), location?.latitude.csv(), location?.longitude.csv(),
                location?.takeIf { it.hasAccuracy() }?.accuracy?.toDouble().csv(),
                location?.takeIf { it.hasSpeed() }?.speed?.toDouble().csv(),
                location?.takeIf { it.hasBearing() }?.bearing?.toDouble().csv(),
                satellites.size.toString(), satellites.count { it.usedInFix }.toString(),
                snapshot.measurementCount.toString(), snapshot.averageCn0.csv(), snapshot.maxCn0.toDouble().csv(),
                snapshot.averageAgc.csv(), snapshot.measurementClockTimeNanos?.toString().orEmpty()
            ) + counts.map(Int::toString) + listOf(
                // When the fix was actually produced, so an old (e.g. spoofed) fix is not mistaken for a fresh one.
                location?.time?.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).toString() }.orEmpty(),
                location?.let {
                    ((SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1_000_000L).toString()
                }.orEmpty(),
                detector?.integrity?.name.orEmpty(),
                detector?.quality?.name.orEmpty(),
                detector?.integrityScore.csv()
            )
            snapshotOutput?.apply { write(fields.joinToString(",")); newLine(); flush() }
        } catch (error: Exception) {
            task?.cancel(false)
            closeAndPublish("Recording stopped: ${error.localizedMessage ?: "write error"}")
        }
    }

    private fun writeRawRows(rows: List<RawGnssMeasurement>) {
        val writer = measurementOutput ?: return
        try {
            rows.forEach { row ->
                val fields = listOf(
                    Instant.ofEpochMilli(row.recordedAtMillis).toString(),
                    row.measurementClockTimeNanos.toString(), row.svid.toString(), row.constellationType.toString(),
                    row.cn0DbHz.csv(), row.automaticGainControlLevelDb.csv(), row.carrierFrequencyHz.csv(),
                    row.state.toString(), row.receivedSvTimeNanos.csv(),
                    row.receivedSvTimeUncertaintyNanos.csv(), row.fullBiasNanos.csv(), row.biasNanos.csv(),
                    row.timeOffsetNanos.csv(), row.accumulatedDeltaRangeState.toString(),
                    row.accumulatedDeltaRangeMeters.csv(), row.accumulatedDeltaRangeUncertaintyMeters.csv(),
                    row.multipathIndicator.toString(), row.basebandCn0DbHz.csv(),
                    row.pseudorangeRateMetersPerSecond.csv(), row.pseudorangeRateUncertaintyMetersPerSecond.csv(),
                    row.snrInDb.csv(), row.codeType.csv(), row.fullInterSignalBiasNanos.csv(),
                    row.satelliteInterSignalBiasNanos.csv(), row.hardwareClockDiscontinuityCount.toString()
                )
                writer.write(fields.joinToString(","))
                writer.newLine()
            }
            if (rows.isNotEmpty()) writer.flush()
        } catch (error: Exception) {
            task?.cancel(false)
            closeAndPublish("Recording stopped: ${error.localizedMessage ?: "write error"}")
        }
    }

    private fun createCsv(name: String): android.net.Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/csv")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/GNSS Resilience")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
        }
        return appContext.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create $name in Downloads")
    }

    private fun openWriter(uri: android.net.Uri): BufferedWriter = BufferedWriter(
        OutputStreamWriter(appContext.contentResolver.openOutputStream(uri) ?: error("Could not open CSV"))
    )

    @Synchronized
    private fun closeAndPublish(message: String? = null, deleteFiles: Boolean = false) {
        synchronized(rawQueueLock) {
            acceptingRawMeasurements = false
            rawQueue.clear()
            motionQueue.clear()
            navQueue.clear()
            receiverQueue.clear()
        }
        task?.cancel(false)
        task = null
        runCatching { snapshotOutput?.flush() }
        runCatching { measurementOutput?.flush() }
        runCatching { motionOutput?.flush() }
        runCatching { navOutput?.flush() }
        runCatching { receiverOutput?.flush() }
        runCatching { snapshotOutput?.close() }
        runCatching { measurementOutput?.close() }
        runCatching { motionOutput?.close() }
        runCatching { navOutput?.close() }
        runCatching { receiverOutput?.close() }
        snapshotOutput = null
        measurementOutput = null
        motionOutput = null
        navOutput = null
        receiverOutput = null
        listOfNotNull(fileUri, measurementFileUri, motionFileUri, navFileUri, receiverFileUri).forEach { uri ->
            if (deleteFiles) {
                runCatching { appContext.contentResolver.delete(uri, null, null) }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    appContext.contentResolver.update(uri, ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }, null, null)
                }
            }
        }
        fileUri = null
        measurementFileUri = null
        motionFileUri = null
        navFileUri = null
        receiverFileUri = null
        val savedName = currentFileName
        currentFileName = null
        _state.value = RecordingState(
            message = message ?: if (savedName != null) {
                "Saved $savedName to Downloads/GNSS Resilience"
            } else {
                "Not recording"
            }
        )
    }

    fun shutdown() {
        stop()
        executor.shutdown()
    }

    data class RecordingState(val isRecording: Boolean = false, val message: String = "Not recording")

    companion object {
        private val FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US)

        /** The yyyyMMdd_HHmmss stamp shared by all files of one recording (CSV and CAN). */
        fun newSessionTime(): String = LocalDateTime.now().format(FILE_TIME)
        private const val SNAPSHOT_HEADER = "timestamp,latitude,longitude,accuracy,speed,bearing,satellitesVisible,satellitesUsedInFix,rawMeasurementCount,averageCn0,maxCn0,averageAgc,measurementClockTimeNanos,gpsCount,glonassCount,galileoCount,beidouCount,qzssCount,navicCount,sbasCount,fixTime,fixAgeMillis,integrityState,qualityState,integrityScore"
        private const val MEASUREMENT_HEADER = "recordedAt,measurementClockTimeNanos,svid,constellationType,cn0DbHz,automaticGainControlLevelDb,carrierFrequencyHz,state,receivedSvTimeNanos,receivedSvTimeUncertaintyNanos,fullBiasNanos,biasNanos,timeOffsetNanos,accumulatedDeltaRangeState,accumulatedDeltaRangeMeters,accumulatedDeltaRangeUncertaintyMeters,multipathIndicator,basebandCn0DbHz,pseudorangeRateMetersPerSecond,pseudorangeRateUncertaintyMetersPerSecond,snrInDb,codeType,fullInterSignalBiasNanos,satelliteInterSignalBiasNanos,hardwareClockDiscontinuityCount"
        private const val MOTION_HEADER = "type,elapsedRealtimeNanos,wallTime,x,y,z,w,sensorAccuracy,latitude,longitude,horizontalAccuracy,speed,bearing,provider"
        private fun Number?.csv(): String = when (this) {
            null -> ""
            is Double -> takeIf { isFinite() }?.toString() ?: ""
            is Float -> takeIf { isFinite() }?.toString() ?: ""
            else -> toString()
        }
        private fun String?.csv(): String = this?.let { "\"${it.replace("\"", "\"\"")}\"" } ?: ""
    }
}
