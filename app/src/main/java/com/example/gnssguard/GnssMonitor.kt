package com.example.gnssguard

import android.content.Context
import android.location.GnssMeasurementsEvent
import android.location.GnssStatus
import android.location.LocationManager
import android.location.OnNmeaMessageListener
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import com.example.gnssguard.nav.NmeaFixParser
import com.example.gnssguard.nav.ReceiverFix
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class GnssMonitor(
    context: Context,
    private val onRawMeasurements: (List<RawGnssMeasurement>) -> Unit = {},
    private val shouldCollectRawMeasurements: () -> Boolean = { true },
    private val onReceiverFix: (ReceiverFix) -> Unit = {}
) {

    private val locationManager =
        context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private val _snapshot = MutableStateFlow(GnssSnapshot())
    val snapshot: StateFlow<GnssSnapshot> = _snapshot.asStateFlow()
    private val _rawMeasurements = MutableStateFlow<List<RawGnssMeasurement>>(emptyList())
    val rawMeasurements: StateFlow<List<RawGnssMeasurement>> = _rawMeasurements.asStateFlow()

    private val _receiverFix = MutableStateFlow<ReceiverFix?>(null)
    /** The GNSS chip's own position; expected to stay real while the app's mock location is on. */
    val receiverFix: StateFlow<ReceiverFix?> = _receiverFix.asStateFlow()
    private var nmeaParser = NmeaFixParser()
    private val nmeaListener = OnNmeaMessageListener { message, _ ->
        nmeaParser.add(message, System.currentTimeMillis(), SystemClock.elapsedRealtimeNanos())?.let {
            _receiverFix.value = it
            onReceiverFix(it)
        }
    }

    private val statusCallback = object : GnssStatus.Callback() {

        override fun onStarted() {
            _snapshot.value = _snapshot.value.copy(engineRunning = true)
        }

        override fun onStopped() {
            _snapshot.value = _snapshot.value.copy(engineRunning = false)
        }

        override fun onFirstFix(ttffMillis: Int) {
            // First GNSS fix
        }

        override fun onSatelliteStatusChanged(status: GnssStatus) {

            val satellites = mutableListOf<SatelliteInfo>()

            for (i in 0 until status.satelliteCount) {

                satellites.add(
                    SatelliteInfo(
                        svid = status.getSvid(i),
                        constellation = status.getConstellationType(i),
                        cn0DbHz = status.getCn0DbHz(i),
                        agcDb = null,
                        usedInFix = status.usedInFix(i)
                    )
                )
            }

            updateSnapshot(
                satellites = satellites
            )
            _snapshot.value = _snapshot.value.copy(statusUpdatedAtElapsedMillis = SystemClock.elapsedRealtime())
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private val measurementsCallback =
        object : GnssMeasurementsEvent.Callback() {

            override fun onGnssMeasurementsReceived(
                event: GnssMeasurementsEvent
            ) {

                val measurements = event.measurements
                val recordedAtMillis = System.currentTimeMillis()
                val clock = event.clock
                val rawMeasurements = measurements.map { measurement ->
                        val adrState = measurement.accumulatedDeltaRangeState
                        RawGnssMeasurement(
                            recordedAtMillis = recordedAtMillis,
                            measurementClockTimeNanos = clock.timeNanos,
                            svid = measurement.svid,
                            constellationType = measurement.constellationType,
                            cn0DbHz = measurement.cn0DbHz,
                            automaticGainControlLevelDb = if (
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                                measurement.hasAutomaticGainControlLevelDb()
                            ) measurement.automaticGainControlLevelDb else null,
                            carrierFrequencyHz = if (measurement.hasCarrierFrequencyHz()) {
                                measurement.carrierFrequencyHz
                            } else null,
                            state = measurement.state,
                            receivedSvTimeNanos = measurement.receivedSvTimeNanos
                                .takeUnless { it == Long.MAX_VALUE },
                            receivedSvTimeUncertaintyNanos = measurement.receivedSvTimeUncertaintyNanos
                                .takeUnless { it == Long.MAX_VALUE },
                            fullBiasNanos = if (clock.hasFullBiasNanos()) clock.fullBiasNanos else null,
                            biasNanos = if (clock.hasBiasNanos()) clock.biasNanos else null,
                            timeOffsetNanos = measurement.timeOffsetNanos,
                            accumulatedDeltaRangeState = adrState,
                            accumulatedDeltaRangeMeters = if (
                                adrState and android.location.GnssMeasurement.ADR_STATE_VALID != 0
                            ) measurement.accumulatedDeltaRangeMeters else null,
                            accumulatedDeltaRangeUncertaintyMeters = if (
                                adrState and android.location.GnssMeasurement.ADR_STATE_VALID != 0
                            ) measurement.accumulatedDeltaRangeUncertaintyMeters else null,
                            multipathIndicator = measurement.multipathIndicator,
                            basebandCn0DbHz = if (
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && measurement.hasBasebandCn0DbHz()
                            ) measurement.basebandCn0DbHz else null,
                            pseudorangeRateMetersPerSecond = measurement.pseudorangeRateMetersPerSecond,
                            pseudorangeRateUncertaintyMetersPerSecond = measurement.pseudorangeRateUncertaintyMetersPerSecond,
                            snrInDb = if (measurement.hasSnrInDb()) measurement.snrInDb else null,
                            codeType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && measurement.hasCodeType()) {
                                measurement.codeType
                            } else null,
                            fullInterSignalBiasNanos = if (
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && measurement.hasFullInterSignalBiasNanos()
                            ) measurement.fullInterSignalBiasNanos else null,
                            satelliteInterSignalBiasNanos = if (
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && measurement.hasSatelliteInterSignalBiasNanos()
                            ) measurement.satelliteInterSignalBiasNanos else null,
                            hardwareClockDiscontinuityCount = clock.hardwareClockDiscontinuityCount
                        )
                }
                _rawMeasurements.value = rawMeasurements
                if (shouldCollectRawMeasurements()) onRawMeasurements(rawMeasurements)
                _snapshot.value = _snapshot.value.copy(measurementsUpdatedAtElapsedMillis = SystemClock.elapsedRealtime())

                val cn0Values: List<Float> = measurements
                    .map { measurement ->
                        measurement.cn0DbHz.toFloat()
                    }
                    .filter { cn0 ->
                        cn0.isFinite() && cn0 > 0f
                    }

                /*
                 * AGC is optional in Android raw GNSS measurements.
                 *
                 * The correct Android API property is:
                 * automaticGainControlLevelDb
                 */
                val agcValues =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {

                        measurements
                            .mapNotNull { measurement ->

                                if (
                                    measurement.hasAutomaticGainControlLevelDb()
                                ) {
                                    measurement.automaticGainControlLevelDb
                                } else {
                                    null
                                }
                            }
                            .filter { agc ->
                                agc.isFinite()
                            }

                    } else {
                        emptyList()
                    }

                updateSnapshot(
                    measurementCount = measurements.size,
                    averageCn0 =
                        if (cn0Values.isNotEmpty()) {
                            cn0Values.average()
                        } else {
                            0.0
                        },
                    maxCn0 =
                        cn0Values.maxOrNull() ?: 0f,
                    clearAgc = agcValues.isEmpty(),
                    averageAgc =
                        if (agcValues.isNotEmpty()) {
                            agcValues.average()
                        } else {
                            null
                        },
                    measurementClockTimeNanos = event.clock.timeNanos
                )
            }
        }

    fun start() {

        locationManager.registerGnssStatusCallback(
            statusCallback
        )
        nmeaParser = NmeaFixParser()
        locationManager.addNmeaListener(nmeaListener, Handler(Looper.getMainLooper()))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {

            locationManager.registerGnssMeasurementsCallback(
                measurementsCallback
            )
        }
    }

    fun stop() {
        // Clear everything so the UI never shows values from a previous session as if current.
        _snapshot.value = GnssSnapshot()
        _rawMeasurements.value = emptyList()
        runCatching { locationManager.removeNmeaListener(nmeaListener) }
        _receiverFix.value = null

        runCatching {
            locationManager.unregisterGnssStatusCallback(
                statusCallback
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {

            runCatching {
                locationManager.unregisterGnssMeasurementsCallback(
                    measurementsCallback
                )
            }
        }
    }

    private fun updateSnapshot(
        satellites: List<SatelliteInfo>? = null,
        measurementCount: Int? = null,
        averageCn0: Double? = null,
        maxCn0: Float? = null,
        averageAgc: Double? = null,
        measurementClockTimeNanos: Long? = null,
        clearAgc: Boolean = false
    ) {

        val current = _snapshot.value

        _snapshot.value = current.copy(

            satellites =
                satellites ?: current.satellites,

            measurementCount =
                measurementCount ?: current.measurementCount,

            averageCn0 =
                averageCn0 ?: current.averageCn0,

            maxCn0 =
                maxCn0 ?: current.maxCn0,

            averageAgc =
                if (clearAgc) null else averageAgc ?: current.averageAgc,

            measurementClockTimeNanos =
                measurementClockTimeNanos ?: current.measurementClockTimeNanos
        )
    }
}
