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
    val gnssTimeNanos: Long? = null,
    val lastMeasurementAgeMs: Long? = null
)
