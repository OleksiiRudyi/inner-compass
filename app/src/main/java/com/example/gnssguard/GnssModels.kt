package com.example.gnssguard

data class SatelliteInfo(
    val svid: Int,
    val constellation: Int,
    val cn0DbHz: Float,
    val agcDb: Float?,
    val usedInFix: Boolean
)

data class GnssSnapshot(
    val satellites: List<SatelliteInfo> = emptyList(),
    val measurementCount: Int = 0,
    val averageCn0: Double = 0.0,
    val maxCn0: Float = 0f,
    val averageAgc: Double? = null,
    val measurementClockTimeNanos: Long? = null,
    /** True between GnssStatus.Callback onStarted and onStopped. */
    val engineRunning: Boolean = false,
    /** SystemClock.elapsedRealtime() of the last satellite status callback, null if none this session. */
    val statusUpdatedAtElapsedMillis: Long? = null,
    /** SystemClock.elapsedRealtime() of the last raw measurement callback, null if none this session. */
    val measurementsUpdatedAtElapsedMillis: Long? = null
)

data class RawGnssMeasurement(
    val recordedAtMillis: Long,
    val measurementClockTimeNanos: Long,
    val svid: Int,
    val constellationType: Int,
    val cn0DbHz: Double,
    val automaticGainControlLevelDb: Double?,
    val carrierFrequencyHz: Float?,
    val state: Int,
    val receivedSvTimeNanos: Long?,
    val receivedSvTimeUncertaintyNanos: Long?,
    val fullBiasNanos: Long?,
    val biasNanos: Double?,
    val timeOffsetNanos: Double,
    val accumulatedDeltaRangeState: Int,
    val accumulatedDeltaRangeMeters: Double?,
    val accumulatedDeltaRangeUncertaintyMeters: Double?,
    val multipathIndicator: Int,
    val basebandCn0DbHz: Double?,
    val pseudorangeRateMetersPerSecond: Double,
    val pseudorangeRateUncertaintyMetersPerSecond: Double,
    val snrInDb: Double?,
    val codeType: String?,
    val fullInterSignalBiasNanos: Double?,
    val satelliteInterSignalBiasNanos: Double?,
    val hardwareClockDiscontinuityCount: Int
)
