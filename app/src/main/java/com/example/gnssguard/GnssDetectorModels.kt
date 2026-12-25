package com.example.gnssguard

enum class IntegrityState {
    NORMAL,
    INTEGRITY_ANOMALY,
    SPOOF_SUSPECTED,
    UNKNOWN
}

enum class GnssQualityState {
    OK,
    GNSS_DEGRADED,
    GNSS_LOST
}

enum class PrecursorState {
    NONE,
    STRONG_SIGNAL_NO_FIX
}

enum class RecoveryPhase {
    INITIAL_ACQUISITION,
    NORMAL_OPERATION,
    DEGRADED,
    LOST,
    RECOVERING
}

enum class EvidenceType {
    POSITION_JUMP,
    IMPOSSIBLE_DERIVED_SPEED,
    STATIONARY_POSITION_WITH_REPORTED_SPEED,
    REPORTED_VS_DERIVED_SPEED_INCONSISTENCY,
    /** The time in the satellite signal is not the phone's (network) time. */
    GNSS_TIME_MISMATCH,
    /** Too far from the last trusted place for the time that has passed. */
    UNREACHABLE_PLACE,
    /** Outside the country of the mobile network the phone is on. */
    OUTSIDE_NETWORK_COUNTRY,
    RF_ANOMALY,
    AGC_TRANSITION,
    CN0_TRANSITION,
    SVID_TURNOVER,
    CONSTELLATION_TURNOVER,
    FREQUENCY_PROFILE_CHANGE,
    NAV_TIME_TRANSITION,
    RECEIVED_SV_TIME_CONTINUITY_CHANGE,
    PSEUDORANGE_RATE_ANOMALY,
    PSEUDORANGE_RATE_STABILITY_CHANGE
}

data class RawSatelliteId(
    val constellationType: Int,
    val svid: Int
)

data class RawSignalId(
    val constellationType: Int,
    val svid: Int,
    val carrierFrequencyHz: Long?
)

/** Aggregated raw-GNSS features; this deliberately omits individual CSV measurement rows. */
data class RawGnssFeatures(
    val signalIds: Set<RawSignalId> = emptySet(),
    val receivedSvTimeNanosBySignal: Map<RawSignalId, Long> = emptyMap(),
    val towKnownMeasurementCount: Int = 0,
    val towDecodedMeasurementCount: Int = 0,
    val fullBiasValid: Boolean? = null,
    val meanPseudorangeRateMps: Double? = null,
    val pseudorangeRateStdDevMps: Double? = null
) {
    val satelliteIds: Set<RawSatelliteId>
        get() = signalIds.mapTo(mutableSetOf()) { RawSatelliteId(it.constellationType, it.svid) }

    val constellationTypes: Set<Int>
        get() = signalIds.mapTo(mutableSetOf()) { it.constellationType }

    val frequencyProfileHz: Set<Long>
        get() = signalIds.mapNotNullTo(mutableSetOf()) { it.carrierFrequencyHz }
}

data class DetectorInput(
    val timestampMillis: Long,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val accuracyMeters: Float? = null,
    val reportedSpeedMps: Float? = null,
    /** When the fix was computed, on the same clock as [timestampMillis] (now - fix age). Null falls back to [timestampMillis]. */
    val fixTimeMillis: Long? = null,
    /** UTC the satellites gave for this fix (Location.time of the GPS provider). */
    val gnssTimeMillis: Long? = null,
    /** Result of [TrustedPlace.canReach]; null if no trusted place is known. */
    val reachableFromTrustedPlace: Boolean? = null,
    val insideNetworkCountry: Boolean? = null,
    val satellitesVisible: Int = 0,
    val satellitesUsedInFix: Int = 0,
    val rawMeasurementCount: Int = 0,
    val averageCn0DbHz: Double = 0.0,
    val averageAgcDb: Double? = null,
    val rawFeatures: RawGnssFeatures? = null
)

data class DetectorState(
    val integrity: IntegrityState,
    val quality: GnssQualityState,
    val precursor: PrecursorState,
    /** Evidence strength indicator, not a probability. */
    val integrityScore: Double,
    /** GNSS usability indicator, not a probability. */
    val qualityScore: Double,
    val evidence: Set<EvidenceType>,
    val recoveryPhase: RecoveryPhase,
    val timestampMillis: Long,
    val ttffMillis: Long? = null
)

data class DetectorConfig(
    val evidenceWindowMillis: Long = 5_000L,
    /** Position pairs farther apart than this are not comparable for geographic evidence. */
    val maximumGeographicComparisonGapMillis: Long = evidenceWindowMillis,
    /** Position pairs closer together than this are treated as the same fix and not compared. */
    val minimumGeographicComparisonIntervalMillis: Long = 200L,
    val cleanRecoveryMillis: Long = 5_000L,
    val suspicionHoldMillis: Long = 10_000L,
    val minimumPersistentEvidenceSpanMillis: Long = 1_000L,
    val minimumGeographicEventsForSpoof: Int = 2,
    val minimumRfEventsForSpoof: Int = 3,
    val minimumAccuracyForPositionMeters: Float = 100f,
    val minimumPositionJumpMeters: Double = 1_000.0,
    val maximumDerivedSpeedMps: Double = 120.0,
    /**
     * Stationary-with-speed evidence fires when the distance between two fixes falls short of
     * reportedSpeed x elapsed by more than this + both accuracies + [stationaryShortfallRelative]
     * of the expected distance. Clean 1 Hz driving data (2026-12-20) shows at most ~1.6 m shortfall.
     */
    val stationaryShortfallMeters: Double = 2.0,
    val stationaryShortfallRelative: Double = 0.2,
    /** Live spoofing in Kyiv on 2026-12-25 broadcast March 2028. Real GNSS and network time agree within seconds. */
    val maximumGnssTimeDifferenceMillis: Long = 60_000L,
    /** A fix older than this says nothing about the signal now. */
    val maximumFixAgeMillis: Long = 5_000L,
    val stationaryReportedSpeedMps: Double = 5.0,
    val speedMismatchAbsoluteMps: Double = 15.0,
    val speedMismatchRelative: Double = 0.75,
    val minimumSatellitePopulationForTurnover: Int = 4,
    val populationTurnoverFraction: Double = 0.5,
    val cn0TransitionDbHz: Double = 12.0,
    val agcTransitionDb: Double = 10.0,
    val rawMeasurementDropFraction: Double = 0.7,
    val pseudorangeRateLimitMps: Double = 300.0,
    val pseudorangeRateStabilityChangeMps: Double = 100.0,
    val receivedSvTimeContinuityToleranceNanos: Long = 500_000_000L,
    val minimumRawMeasurementsForHealthy: Int = 4,
    val minimumSatellitesUsedForHealthy: Int = 4,
    val minimumCn0ForHealthyDbHz: Double = 15.0,
    val degradedAfterMillis: Long = 2_000L,
    val lostAfterMillis: Long = 3_000L,
    val qualityRecoveryMillis: Long = 3_000L,
    val strongNoFixMinimumRawMeasurements: Int = 8,
    val strongNoFixMinimumCn0DbHz: Double = 25.0,
    val qualityScoreRawMeasurementNormalizationCount: Double = 8.0,
    val qualityScoreSatellitesUsedNormalizationCount: Double = 8.0,
    val qualityScoreCn0NormalizationDbHz: Double = 30.0,
    val qualityScoreRawMeasurementWeight: Double = 0.4,
    val qualityScoreSatellitesUsedWeight: Double = 0.35,
    val qualityScoreCn0Weight: Double = 0.25,
    val evidenceWeights: Map<EvidenceType, Double> = defaultEvidenceWeights()
) {
    init {
        require(evidenceWindowMillis > 0)
        require(stationaryShortfallMeters.isFinite() && stationaryShortfallMeters >= 0.0)
        require(stationaryShortfallRelative.isFinite() && stationaryShortfallRelative >= 0.0)
        require(maximumGeographicComparisonGapMillis > 0)
        require(cleanRecoveryMillis >= 0)
        require(suspicionHoldMillis >= 0)
        require(minimumPersistentEvidenceSpanMillis >= 0)
        require(minimumGeographicEventsForSpoof > 0)
        require(minimumRfEventsForSpoof > 0)
        require(qualityScoreRawMeasurementNormalizationCount > 0.0)
        require(qualityScoreSatellitesUsedNormalizationCount > 0.0)
        require(qualityScoreCn0NormalizationDbHz > 0.0)
        require(qualityScoreRawMeasurementWeight.isFinite() && qualityScoreRawMeasurementWeight >= 0.0)
        require(qualityScoreSatellitesUsedWeight.isFinite() && qualityScoreSatellitesUsedWeight >= 0.0)
        require(qualityScoreCn0Weight.isFinite() && qualityScoreCn0Weight >= 0.0)
        require(evidenceWeights.values.all { it.isFinite() && it >= 0.0 })
    }

    companion object {
        private fun defaultEvidenceWeights(): Map<EvidenceType, Double> =
            EvidenceType.entries.associateWith { type ->
                when (type) {
                    EvidenceType.POSITION_JUMP,
                    EvidenceType.IMPOSSIBLE_DERIVED_SPEED,
                    EvidenceType.STATIONARY_POSITION_WITH_REPORTED_SPEED,
                    EvidenceType.REPORTED_VS_DERIVED_SPEED_INCONSISTENCY -> 0.35
                    EvidenceType.GNSS_TIME_MISMATCH,
                    EvidenceType.UNREACHABLE_PLACE,
                    EvidenceType.OUTSIDE_NETWORK_COUNTRY -> 0.5
                    EvidenceType.RF_ANOMALY,
                    EvidenceType.AGC_TRANSITION,
                    EvidenceType.CN0_TRANSITION -> 0.15
                    else -> 0.10
                }
            }
    }
}
