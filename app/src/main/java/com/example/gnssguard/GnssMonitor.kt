package com.example.gnssguard

import android.content.Context
import android.location.GnssMeasurementsEvent
import android.location.GnssStatus
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class GnssMonitor(context: Context) {

    private val locationManager =
        context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private val _snapshot = MutableStateFlow(GnssSnapshot())
    val snapshot: StateFlow<GnssSnapshot> = _snapshot.asStateFlow()

    private val statusCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            val satellites = buildList {
                for (i in 0 until status.satelliteCount) {
                    add(
                        SatelliteInfo(
                            svid = status.getSvid(i),
                            constellation = status.getConstellationType(i),
                            cn0DbHz = status.getCn0DbHz(i),
                            agcDb = null,
                            usedInFix = status.usedInFix(i)
                        )
                    )
                }
            }

            updateSnapshot(satellites = satellites)
        }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private val measurementsCallback =
        object : GnssMeasurementsEvent.Callback() {

            override fun onGnssMeasurementsReceived(
                event: GnssMeasurementsEvent
            ) {
                val measurements = event.measurements

                val cn0Values = measurements
                    .map { it.cn0DbHz }
                    .filter { it.isFinite() && it > 0f }

                val agcValues = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    measurements
                        .mapNotNull { it.agcDb }
                        .filter { it.isFinite() }
                } else {
                    emptyList()
                }

                val now = SystemClock.elapsedRealtime()

                updateSnapshot(
                    measurementCount = measurements.size,
                    averageCn0 = cn0Values.averageOrZero(),
                    maxCn0 = cn0Values.maxOrNull() ?: 0f,
                    averageAgc = agcValues.averageOrNull(),
                    gnssTimeNanos = event.clock.timeNanos,
                    lastMeasurementAgeMs = now - event.clock.timeNanos.toMillisApprox()
                )
            }
        }

    fun start() {
        locationManager.registerGnssStatusCallback(statusCallback)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            locationManager.registerGnssMeasurementsCallback(measurementsCallback)
        }
    }

    fun stop() {
        runCatching {
            locationManager.unregisterGnssStatusCallback(statusCallback)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                locationManager.unregisterGnssMeasurementsCallback(measurementsCallback)
            }
        }
    }

    private fun updateSnapshot(
        satellites: List<SatelliteInfo>? = null,
        measurementCount: Int? = null,
        averageCn0: Double? = null,
        maxCn0: Float? = null,
        averageAgc: Double? = null,
        gnssTimeNanos: Long? = null,
        lastMeasurementAgeMs: Long? = null
    ) {
        val current = _snapshot.value
        _snapshot.value = current.copy(
            satellites = satellites ?: current.satellites,
            measurementCount = measurementCount ?: current.measurementCount,
            averageCn0 = averageCn0 ?: current.averageCn0,
            maxCn0 = maxCn0 ?: current.maxCn0,
            averageAgc = when {
                averageAgc != null -> averageAgc
                else -> current.averageAgc
            },
            gnssTimeNanos = gnssTimeNanos ?: current.gnssTimeNanos,
            lastMeasurementAgeMs = lastMeasurementAgeMs ?: current.lastMeasurementAgeMs
        )
    }

    private fun List<Float>.averageOrZero(): Double =
        if (isEmpty()) 0.0 else average()

    private fun List<Float>.averageOrNull(): Double? =
        if (isEmpty()) null else average()

    private fun Long.toMillisApprox(): Long = this / 1_000_000L
}
