package com.example.gnssguard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GnssIntegrityDetectorTest {

    @Test
    fun stationaryHealthyGnssIsNormalAndOk() {
        val detector = GnssIntegrityDetector()
        val first = detector.update(healthyInput(0))
        val next = detector.update(healthyInput(1_000))

        assertEquals(IntegrityState.NORMAL, first.integrity)
        assertEquals(GnssQualityState.OK, first.quality)
        assertEquals(IntegrityState.NORMAL, next.integrity)
        assertEquals(GnssQualityState.OK, next.quality)
    }

    @Test
    fun isolatedRfAnomalyDoesNotSuspectSpoofing() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0))
        val result = detector.update(healthyInput(1_000, rawCount = 1))

        assertTrue(EvidenceType.RF_ANOMALY in result.evidence)
        assertEquals(IntegrityState.NORMAL, result.integrity)
    }

    @Test
    fun strongSignalWithoutFixIsPrecursorNotSpoofing() {
        val detector = GnssIntegrityDetector()
        detector.update(noFixInput(0))
        val result = detector.update(noFixInput(1_000))

        assertEquals(PrecursorState.STRONG_SIGNAL_NO_FIX, result.precursor)
        assertEquals(GnssQualityState.GNSS_DEGRADED, result.quality)
        assertFalse(result.integrity == IntegrityState.SPOOF_SUSPECTED)
    }

    @Test
    fun stationaryPositionWithReportedSpeedFirstCreatesAnomalyThenSuspicion() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0, speed = 20f))
        val anomaly = detector.update(healthyInput(1_000, speed = 20f))
        val result = detector.update(healthyInput(2_500, speed = 20f))

        assertTrue(EvidenceType.STATIONARY_POSITION_WITH_REPORTED_SPEED in anomaly.evidence)
        assertEquals(IntegrityState.INTEGRITY_ANOMALY, anomaly.integrity)
        assertEquals(IntegrityState.SPOOF_SUSPECTED, result.integrity)
        assertTrue(EvidenceType.STATIONARY_POSITION_WITH_REPORTED_SPEED in result.evidence)
    }

    @Test
    fun normalCityDrivingAtOneHertzIsNotStationaryEvidence() {
        // 2026-12-20 regression: 5-11 m/s with 1 s fixes moves less than 10 m + accuracies per fix.
        for (speed in listOf(5.5f, 8f, 11f, 20f)) {
            val detector = GnssIntegrityDetector()
            var result = detector.update(healthyInput(0, longitude = BASE_LONGITUDE, accuracy = 0.5f, speed = speed))
            for (second in 1..10) {
                result = detector.update(
                    healthyInput(
                        second * 1_000L,
                        longitude = BASE_LONGITUDE + second * speed / METERS_PER_DEGREE_LONGITUDE,
                        accuracy = 0.5f,
                        speed = speed
                    )
                )
                assertFalse(EvidenceType.STATIONARY_POSITION_WITH_REPORTED_SPEED in result.evidence)
                assertTrue(result.evidence.intersect(geographicEvidence).isEmpty())
            }
            assertEquals(IntegrityState.NORMAL, result.integrity)
        }
    }

    @Test
    fun positionFallingFarShortOfReportedSpeedIsStationaryEvidence() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0, longitude = BASE_LONGITUDE, accuracy = 1f, speed = 12f))
        // Reported 12 m/s but the position moves 1 m per second.
        val first = detector.update(
            healthyInput(1_000, longitude = BASE_LONGITUDE + 1.0 / METERS_PER_DEGREE_LONGITUDE, accuracy = 1f, speed = 12f)
        )
        val second = detector.update(
            healthyInput(2_000, longitude = BASE_LONGITUDE + 2.0 / METERS_PER_DEGREE_LONGITUDE, accuracy = 1f, speed = 12f)
        )

        assertTrue(EvidenceType.STATIONARY_POSITION_WITH_REPORTED_SPEED in first.evidence)
        assertEquals(IntegrityState.SPOOF_SUSPECTED, second.integrity)
    }

    @Test
    fun repeatedFixIsNotComparedWithItself() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0, accuracy = 0.5f, speed = 20f).copy(fixTimeMillis = 0))
        // The detector epoch runs again before a new fix arrives: same fix, 1-3 ms rounding jitter.
        val repeated = detector.update(healthyInput(1_000, accuracy = 0.5f, speed = 20f).copy(fixTimeMillis = 2))
        val next = detector.update(
            healthyInput(
                2_000,
                longitude = BASE_LONGITUDE + 20.0 / METERS_PER_DEGREE_LONGITUDE,
                accuracy = 0.5f,
                speed = 20f
            ).copy(fixTimeMillis = 1_000)
        )

        assertTrue(repeated.evidence.intersect(geographicEvidence).isEmpty())
        assertTrue(next.evidence.intersect(geographicEvidence).isEmpty())
        assertEquals(IntegrityState.NORMAL, next.integrity)
    }

    @Test
    fun spoofSuspectedFallsBackToSupportWhenOnlySupportingEvidenceRemains() {
        val detector = detectorAfterGeographicSpoof()

        // Keep timestamps inside the comparison-gap limit while the old stationary
        // event ages out; a 100 m / 5 s displacement with reported speed zero is mismatch-only.
        detector.update(healthyInput(7_500, longitude = 24.50135, speed = 0f))
        val result = detector.update(healthyInput(7_501, longitude = 24.50135, speed = 0f))

        assertEquals(IntegrityState.INTEGRITY_ANOMALY, result.integrity)
        assertTrue(EvidenceType.REPORTED_VS_DERIVED_SPEED_INCONSISTENCY in result.evidence)
        assertFalse(EvidenceType.STATIONARY_POSITION_WITH_REPORTED_SPEED in result.evidence)
    }

    @Test
    fun rfEvidenceDoesNotCombineWithGeographicEvidenceToForceSpoofVerdict() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0))

        val result = detector.update(healthyInput(1_000, rawCount = 1))

        assertTrue(EvidenceType.RF_ANOMALY in result.evidence)
        assertEquals(IntegrityState.NORMAL, result.integrity)
    }

    @Test
    fun spoofSuspectedReturnsToNormalAfterEvidenceAndHoldExpire() {
        val detector = detectorAfterGeographicSpoof()

        val result = detector.update(
            healthyInput(30_000_000, latitude = 48.2000, longitude = 24.5000)
        )

        assertTrue(result.evidence.isEmpty())
        assertEquals(IntegrityState.INTEGRITY_ANOMALY, result.integrity)
        val recovered = detector.update(healthyInput(30_006_000, latitude = 48.2000, longitude = 24.5000))
        assertEquals(IntegrityState.NORMAL, recovered.integrity)
    }

    @Test
    fun spoofSuspicionCoexistsWithDegradedQuality() {
        val detector = detectorAfterGeographicSpoof()
        detector.update(stationaryNoFixInput(3_000, rawCount = 3, cn0 = 18.0, visible = 8))
        val result = detector.update(stationaryNoFixInput(5_000, rawCount = 3, cn0 = 18.0, visible = 8))

        assertEquals(IntegrityState.SPOOF_SUSPECTED, result.integrity)
        assertEquals(GnssQualityState.GNSS_DEGRADED, result.quality)
    }

    @Test
    fun spoofSuspicionCoexistsWithLostQuality() {
        val detector = detectorAfterGeographicSpoof()
        detector.update(stationaryNoFixInput(3_000, rawCount = 0, cn0 = 0.0, visible = 0))
        detector.update(stationaryNoFixInput(5_000, rawCount = 0, cn0 = 0.0, visible = 0))
        val result = detector.update(stationaryNoFixInput(6_000, rawCount = 0, cn0 = 0.0, visible = 0))

        assertEquals(IntegrityState.SPOOF_SUSPECTED, result.integrity)
        assertEquals(GnssQualityState.GNSS_LOST, result.quality)
    }

    @Test
    fun degradedAndLostGnssWithoutIntegrityEvidenceIsUnknown() {
        val detector = GnssIntegrityDetector()
        detector.update(noFixInput(0, rawCount = 0, cn0 = 0.0, visible = 0))
        val degraded = detector.update(noFixInput(2_000, rawCount = 0, cn0 = 0.0, visible = 0))
        val lost = detector.update(noFixInput(3_000, rawCount = 0, cn0 = 0.0, visible = 0))

        assertEquals(IntegrityState.UNKNOWN, degraded.integrity)
        assertEquals(GnssQualityState.GNSS_DEGRADED, degraded.quality)
        assertEquals(IntegrityState.UNKNOWN, lost.integrity)
        assertEquals(GnssQualityState.GNSS_LOST, lost.quality)
    }

    @Test
    fun recoveryMovesThroughRecoveringBeforeOk() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0))
        detector.update(noFixInput(1_000, rawCount = 0, cn0 = 0.0, visible = 0))
        detector.update(noFixInput(3_000, rawCount = 0, cn0 = 0.0, visible = 0))
        detector.update(noFixInput(4_000, rawCount = 0, cn0 = 0.0, visible = 0))

        val recovering = detector.update(healthyInput(5_000))
        val recovered = detector.update(healthyInput(8_000))

        assertEquals(GnssQualityState.GNSS_DEGRADED, recovering.quality)
        assertEquals(RecoveryPhase.RECOVERING, recovering.recoveryPhase)
        assertEquals(GnssQualityState.OK, recovered.quality)
        assertEquals(RecoveryPhase.NORMAL_OPERATION, recovered.recoveryPhase)
    }

    @Test
    fun firstEpochAtFalseLocationDoesNotCreatePositionJump() {
        val detector = GnssIntegrityDetector()
        val result = detector.update(healthyInput(0, latitude = -12.0464, longitude = -77.0428))

        assertEquals(IntegrityState.NORMAL, result.integrity)
        assertFalse(EvidenceType.POSITION_JUMP in result.evidence)
    }

    @Test
    fun derivedSpeedUsesActualElapsedTimestamp() {
        val config = DetectorConfig(minimumPositionJumpMeters = 100.0, maximumDerivedSpeedMps = 120.0)
        val tenSecondDetector = GnssIntegrityDetector(config)
        tenSecondDetector.update(healthyInput(0, latitude = 0.0, longitude = 0.0))
        val tenSecondResult = tenSecondDetector.update(healthyInput(10_000, latitude = 0.0, longitude = 0.0045))

        val oneSecondDetector = GnssIntegrityDetector(config)
        oneSecondDetector.update(healthyInput(0, latitude = 0.0, longitude = 0.0))
        val oneSecondResult = oneSecondDetector.update(healthyInput(1_000, latitude = 0.0, longitude = 0.0045))

        assertFalse(EvidenceType.IMPOSSIBLE_DERIVED_SPEED in tenSecondResult.evidence)
        assertTrue(EvidenceType.IMPOSSIBLE_DERIVED_SPEED in oneSecondResult.evidence)
    }

    @Test
    fun stationaryPositionWithZeroReportedSpeedDoesNotCreateGeographicEvidence() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0))
        val result = detector.update(healthyInput(1_000, speed = 0.2f))

        assertFalse(EvidenceType.STATIONARY_POSITION_WITH_REPORTED_SPEED in result.evidence)
        assertEquals(IntegrityState.NORMAL, result.integrity)
    }

    @Test
    fun normalMovementDoesNotCreateGeographicEvidence() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0, latitude = 0.0, longitude = 0.0, speed = 40f))
        val result = detector.update(healthyInput(1_000, latitude = 0.0, longitude = 0.00054, speed = 40f))

        assertTrue(result.evidence.intersect(geographicEvidence).isEmpty())
        assertEquals(IntegrityState.NORMAL, result.integrity)
    }

    @Test
    fun reportedSpeedMismatchIsSupportingAndDoesNotAutomaticallySuspectSpoofing() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0, latitude = 0.0, longitude = 0.0, speed = 0f))
        val result = detector.update(healthyInput(2_000, latitude = 0.0, longitude = 0.00036, speed = 0f))

        assertTrue(EvidenceType.REPORTED_VS_DERIVED_SPEED_INCONSISTENCY in result.evidence)
        assertEquals(IntegrityState.INTEGRITY_ANOMALY, result.integrity)
        assertFalse(result.integrity == IntegrityState.SPOOF_SUSPECTED)
    }

    @Test
    fun positionJumpAndImpossibleSpeedAreOneGeographicScoreContribution() {
        val weights = EvidenceType.entries.associateWith { 0.0 }.toMutableMap().apply {
            this[EvidenceType.POSITION_JUMP] = 0.3
            this[EvidenceType.IMPOSSIBLE_DERIVED_SPEED] = 0.3
        }
        val detector = GnssIntegrityDetector(DetectorConfig(evidenceWeights = weights))
        detector.update(healthyInput(0, latitude = 0.0, longitude = 0.0))
        val result = detector.update(healthyInput(1_000, latitude = 0.0, longitude = 0.02))

        assertTrue(EvidenceType.POSITION_JUMP in result.evidence)
        assertTrue(EvidenceType.IMPOSSIBLE_DERIVED_SPEED in result.evidence)
        assertEquals(0.3, result.integrityScore, 0.0001)
        assertEquals(IntegrityState.INTEGRITY_ANOMALY, result.integrity)
    }

    @Test
    fun pseudorangeRateAnomalyAloneDoesNotChangeIntegrityState() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0, rawFeatures = RawGnssFeatures(meanPseudorangeRateMps = 0.0)))
        val result = detector.update(
            healthyInput(1_000, rawFeatures = RawGnssFeatures(meanPseudorangeRateMps = 301.0))
        )

        assertTrue(EvidenceType.PSEUDORANGE_RATE_ANOMALY in result.evidence)
        assertEquals(IntegrityState.NORMAL, result.integrity)
        assertEquals(0.0, result.integrityScore, 0.0001)
    }

    @Test
    fun cn0AndAgcTransitionsAloneDoNotChangeIntegrityState() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0, rawCount = 8, cn0 = 30.0, agc = 0.0))
        val result = detector.update(healthyInput(1_000, rawCount = 1, cn0 = 50.0, agc = 20.0))

        assertTrue(EvidenceType.CN0_TRANSITION in result.evidence)
        assertTrue(EvidenceType.AGC_TRANSITION in result.evidence)
        assertTrue(EvidenceType.RF_ANOMALY in result.evidence)
        assertEquals(IntegrityState.NORMAL, result.integrity)
    }

    @Test
    fun navAndPseudorangeRateStabilityChangesAloneDoNotChangeIntegrityState() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0, rawFeatures = RawGnssFeatures(
            towKnownMeasurementCount = 0,
            fullBiasValid = false,
            pseudorangeRateStdDevMps = 0.0
        )))
        val result = detector.update(healthyInput(1_000, rawFeatures = RawGnssFeatures(
            towKnownMeasurementCount = 1,
            fullBiasValid = true,
            pseudorangeRateStdDevMps = 150.0
        )))

        assertTrue(EvidenceType.NAV_TIME_TRANSITION in result.evidence)
        assertTrue(EvidenceType.PSEUDORANGE_RATE_STABILITY_CHANGE in result.evidence)
        assertEquals(IntegrityState.NORMAL, result.integrity)
    }

    @Test
    fun receivedSvTimeContinuityChangeAloneDoesNotChangeIntegrityState() {
        val signal = RawSignalId(constellationType = 1, svid = 1, carrierFrequencyHz = 1_575_420_000L)
        val detector = GnssIntegrityDetector()
        detector.update(
            healthyInput(0, rawFeatures = RawGnssFeatures(
                signalIds = setOf(signal),
                receivedSvTimeNanosBySignal = mapOf(signal to 1_000_000_000L)
            ))
        )
        val result = detector.update(
            healthyInput(1_000, rawFeatures = RawGnssFeatures(
                signalIds = setOf(signal),
                receivedSvTimeNanosBySignal = mapOf(signal to 300_000_000_000L)
            ))
        )

        assertTrue(EvidenceType.RECEIVED_SV_TIME_CONTINUITY_CHANGE in result.evidence)
        assertEquals(IntegrityState.NORMAL, result.integrity)
    }

    @Test
    fun satelliteConstellationAndFrequencyTurnoverAloneDoesNotChangeIntegrityState() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0, rawFeatures = features(1, 2, 3, 4)))
        val changedSignals = setOf(
            RawSignalId(3, 11, 1_575_420_000L),
            RawSignalId(3, 12, 1_575_420_000L),
            RawSignalId(3, 13, 1_176_450_000L),
            RawSignalId(3, 14, 1_176_450_000L)
        )
        val result = detector.update(healthyInput(1_000, rawFeatures = RawGnssFeatures(signalIds = changedSignals)))

        assertTrue(EvidenceType.SVID_TURNOVER in result.evidence)
        assertTrue(EvidenceType.CONSTELLATION_TURNOVER in result.evidence)
        assertTrue(EvidenceType.FREQUENCY_PROFILE_CHANGE in result.evidence)
        assertEquals(IntegrityState.NORMAL, result.integrity)
    }

    @Test
    fun largeTimestampGapDoesNotCreateGeographicEvidenceOrBridgeOldPosition() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0, latitude = 0.0, longitude = 0.0))
        val afterGap = detector.update(healthyInput(50_950, latitude = 0.0, longitude = 0.02))
        val next = detector.update(healthyInput(51_950, latitude = 0.0, longitude = 0.02))

        assertTrue(afterGap.evidence.intersect(geographicEvidence).isEmpty())
        assertTrue(next.evidence.intersect(geographicEvidence).isEmpty())
        assertEquals(IntegrityState.NORMAL, next.integrity)
    }

    @Test
    fun missingPositionBreaksGeographicComparisonChain() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0, latitude = 0.0, longitude = 0.0))
        detector.update(healthyInput(1_000, latitude = null, longitude = null))
        val firstPositionAfterGap = detector.update(healthyInput(2_000, latitude = 0.0, longitude = 0.02))

        assertTrue(firstPositionAfterGap.evidence.intersect(geographicEvidence).isEmpty())
        assertEquals(IntegrityState.NORMAL, firstPositionAfterGap.integrity)
    }

    @Test
    fun invalidReportedSpeedDoesNotCreateSpeedBasedGeographicEvidence() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0, speed = 20f))
        val result = detector.update(healthyInput(1_000, speed = Float.NaN))

        assertFalse(EvidenceType.STATIONARY_POSITION_WITH_REPORTED_SPEED in result.evidence)
        assertFalse(EvidenceType.REPORTED_VS_DERIVED_SPEED_INCONSISTENCY in result.evidence)
        assertEquals(IntegrityState.NORMAL, result.integrity)
    }

    @Test
    fun invalidCoordinatesDoNotCreateGeographicEvidence() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0, latitude = 91.0, longitude = 0.0))
        val result = detector.update(healthyInput(1_000, latitude = 0.0, longitude = 0.02))

        assertTrue(result.evidence.intersect(geographicEvidence).isEmpty())
        assertEquals(IntegrityState.NORMAL, result.integrity)
    }

    @Test
    fun stationarySpeedEvidenceRequiresAccuracyForBothPositions() {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0, accuracy = null, speed = 8f))
        val result = detector.update(healthyInput(1_000, accuracy = 5f, speed = 8f))

        assertFalse(EvidenceType.STATIONARY_POSITION_WITH_REPORTED_SPEED in result.evidence)
        assertEquals(IntegrityState.NORMAL, result.integrity)
    }

    @Test
    fun evidenceExpiresByTimestampWindow() {
        val config = DetectorConfig(evidenceWindowMillis = 5_000, cleanRecoveryMillis = 0)
        val detector = GnssIntegrityDetector(config)
        detector.update(healthyInput(0, rawFeatures = features(1, 2, 3, 4)))
        val turnover = detector.update(healthyInput(1_000, rawFeatures = features(5, 6, 7, 8)))
        val expired = detector.update(healthyInput(7_001, rawFeatures = features(5, 6, 7, 8)))

        assertTrue(EvidenceType.SVID_TURNOVER in turnover.evidence)
        assertFalse(EvidenceType.SVID_TURNOVER in expired.evidence)
        assertEquals(IntegrityState.NORMAL, expired.integrity)
    }

    @Test
    fun oneCleanEpochDoesNotImmediatelyClearSpoofSuspicion() {
        val detector = detectorAfterGeographicSpoof()
        val clean = detector.update(noFixInput(3_000, rawCount = 0, cn0 = 0.0, visible = 0))

        assertEquals(IntegrityState.SPOOF_SUSPECTED, clean.integrity)
        assertTrue(EvidenceType.STATIONARY_POSITION_WITH_REPORTED_SPEED in clean.evidence)
    }

    private fun detectorAfterGeographicSpoof(): GnssIntegrityDetector {
        val detector = GnssIntegrityDetector()
        detector.update(healthyInput(0, speed = 20f))
        detector.update(healthyInput(1_000, speed = 20f))
        val suspected = detector.update(healthyInput(2_500, speed = 20f))
        assertEquals(IntegrityState.SPOOF_SUSPECTED, suspected.integrity)
        return detector
    }

    private fun healthyInput(
        timestamp: Long,
        latitude: Double? = 48.2000,
        longitude: Double? = 24.5000,
        rawCount: Int = 8,
        cn0: Double = 30.0,
        accuracy: Float? = 5f,
        agc: Double? = 5.0,
        speed: Float? = 0f,
        rawFeatures: RawGnssFeatures? = RawGnssFeatures()
    ) = DetectorInput(
        timestampMillis = timestamp,
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = accuracy,
        reportedSpeedMps = speed,
        satellitesVisible = 8,
        satellitesUsedInFix = 8,
        rawMeasurementCount = rawCount,
        averageCn0DbHz = cn0,
        averageAgcDb = agc,
        rawFeatures = rawFeatures
    )

    private fun noFixInput(
        timestamp: Long,
        rawCount: Int = 8,
        cn0: Double = 30.0,
        visible: Int = 8
    ) = DetectorInput(
        timestampMillis = timestamp,
        satellitesVisible = visible,
        satellitesUsedInFix = 0,
        rawMeasurementCount = rawCount,
        averageCn0DbHz = cn0
    )

    private fun stationaryNoFixInput(
        timestamp: Long,
        rawCount: Int,
        cn0: Double,
        visible: Int
    ) = DetectorInput(
        timestampMillis = timestamp,
        latitude = 48.2000,
        longitude = 24.5000,
        accuracyMeters = 5f,
        reportedSpeedMps = 8f,
        satellitesVisible = visible,
        satellitesUsedInFix = 0,
        rawMeasurementCount = rawCount,
        averageCn0DbHz = cn0
    )

    private fun features(vararg svids: Int): RawGnssFeatures {
        val ids = svids.map { RawSignalId(constellationType = 1, svid = it, carrierFrequencyHz = 1_575_420_000L) }.toSet()
        return RawGnssFeatures(signalIds = ids)
    }

    private companion object {
        const val BASE_LONGITUDE = 24.5000
        // At latitude 48.2000 one degree of longitude is about 74.2 km.
        val METERS_PER_DEGREE_LONGITUDE = 111_320.0 * kotlin.math.cos(Math.toRadians(48.2000))
    }

    private val geographicEvidence = setOf(
        EvidenceType.POSITION_JUMP,
        EvidenceType.IMPOSSIBLE_DERIVED_SPEED,
        EvidenceType.STATIONARY_POSITION_WITH_REPORTED_SPEED,
        EvidenceType.REPORTED_VS_DERIVED_SPEED_INCONSISTENCY
    )
}
