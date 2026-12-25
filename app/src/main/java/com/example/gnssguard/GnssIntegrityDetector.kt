package com.example.gnssguard

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Stateful, offline detector. Scores describe accumulated evidence strength, not probability. */
class GnssIntegrityDetector(
    private val config: DetectorConfig = DetectorConfig()
) {
    private data class PositionSample(
        val timestampMillis: Long,
        val latitude: Double,
        val longitude: Double,
        val accuracyMeters: Double?,
        val reportedSpeedMps: Double?
    )

    private data class EvidenceEvent(
        val timestampMillis: Long,
        val type: EvidenceType
    )

    private data class GeographicEpoch(
        val timestampMillis: Long,
        val evidence: Set<EvidenceType>
    )

    private val evidenceEvents = mutableListOf<EvidenceEvent>()
    private var previousPosition: PositionSample? = null
    private var previousInput: DetectorInput? = null
    private var lastInputTimestampMillis: Long? = null
    private var sessionStartMillis: Long? = null
    private var firstFixTimestampMillis: Long? = null
    private var qualityState = GnssQualityState.GNSS_DEGRADED
    private var integrityState = IntegrityState.UNKNOWN
    private var qualityIssueSinceMillis: Long? = null
    private var noSignalSinceMillis: Long? = null
    private var healthySinceMillis: Long? = null
    private var cleanSinceMillis: Long? = null
    private var lastStrongEvidenceMillis: Long? = null
    private var recovering = false
    private var hasSeenHealthyQuality = false

    fun update(input: DetectorInput): DetectorState {
        val logicalNow = max(input.timestampMillis, lastInputTimestampMillis ?: input.timestampMillis)
        if (sessionStartMillis == null) sessionStartMillis = input.timestampMillis
        val newEvidence = linkedSetOf<EvidenceType>()
        val position = validPosition(input)

        collectGeographicEvidence(input, position, newEvidence)
        if (position != null) collectReferenceEvidence(input, position, newEvidence)
        if (lastInputTimestampMillis == null || input.timestampMillis >= lastInputTimestampMillis!!) {
            collectFeatureEvidence(previousInput, input, newEvidence)
        }
        newEvidence.forEach { evidenceEvents += EvidenceEvent(logicalNow, it) }
        evidenceEvents.removeAll { logicalNow - it.timestampMillis > config.evidenceWindowMillis }

        val qualityScore = calculateQualityScore(input)
        val nextQuality = updateQualityState(input, position, logicalNow)
        val activeEvidence = evidenceEvents.mapTo(linkedSetOf()) { it.type }
        val integrityScore = calculateIntegrityScore(logicalNow)
        val geographicEvidence = activeEvidence intersect GEOGRAPHIC_EVIDENCE
        val strongEvidence = qualifiesForSpoofing(logicalNow)
        if (strongEvidence) lastStrongEvidenceMillis = logicalNow
        updateIntegrityState(
            logicalNow = logicalNow,
            quality = nextQuality,
            activeGeographicEvidence = geographicEvidence,
            strongEvidence = strongEvidence
        )

        if (position != null && firstFixTimestampMillis == null) {
            firstFixTimestampMillis = input.timestampMillis
        }
        if (input.timestampMillis >= (lastInputTimestampMillis ?: Long.MIN_VALUE)) {
            previousInput = input
            lastInputTimestampMillis = input.timestampMillis
        }

        return DetectorState(
            integrity = integrityState,
            quality = qualityState,
            precursor = detectPrecursor(input, position),
            integrityScore = integrityScore,
            qualityScore = qualityScore,
            evidence = activeEvidence,
            recoveryPhase = recoveryPhase(position),
            timestampMillis = input.timestampMillis,
            ttffMillis = firstFixTimestampMillis?.let { it - (sessionStartMillis ?: it) }
        )
    }

    /** Checks against things a spoofer does not control: the phone's clock and where the phone was before. */
    private fun collectReferenceEvidence(input: DetectorInput, position: PositionSample, evidence: MutableSet<EvidenceType>) {
        val gnssTime = input.gnssTimeMillis
        if (gnssTime != null && abs(gnssTime - position.timestampMillis) > config.maximumGnssTimeDifferenceMillis) {
            evidence += EvidenceType.GNSS_TIME_MISMATCH
        }
        if (input.reachableFromTrustedPlace == false) evidence += EvidenceType.UNREACHABLE_PLACE
        if (input.insideNetworkCountry == false) evidence += EvidenceType.OUTSIDE_NETWORK_COUNTRY
    }

    private fun validPosition(input: DetectorInput): PositionSample? {
        if (input.fixTimeMillis != null && input.timestampMillis - input.fixTimeMillis > config.maximumFixAgeMillis) return null
        val lat = input.latitude ?: return null
        val lon = input.longitude ?: return null
        if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        val accuracy = input.accuracyMeters?.toDouble()
        if (accuracy != null && (!accuracy.isFinite() || accuracy < 0.0 || accuracy > config.minimumAccuracyForPositionMeters)) {
            return null
        }
        val speed = input.reportedSpeedMps?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 }
        // Compare positions by the time the fix was computed, not by when this epoch ran, so a
        // repeated (not yet refreshed) fix is not mistaken for a car that stopped moving.
        return PositionSample(input.fixTimeMillis ?: input.timestampMillis, lat, lon, accuracy, speed)
    }

    private fun collectGeographicEvidence(
        input: DetectorInput,
        position: PositionSample?,
        evidence: MutableSet<EvidenceType>
    ) {
        if (position == null) {
            // Do not bridge a missing/invalid-fix interval with a stale coordinate pair.
            previousPosition = null
            return
        }
        val previous = previousPosition
        if (previous != null && position.timestampMillis > previous.timestampMillis) {
            val elapsedMillis = position.timestampMillis - previous.timestampMillis
            // The same fix seen again (fix-time rounding gives a few ms of jitter) carries no new
            // geographic information; keep the older sample as the comparison baseline.
            if (elapsedMillis < config.minimumGeographicComparisonIntervalMillis) return
            if (elapsedMillis > config.maximumGeographicComparisonGapMillis) {
                previousPosition = position
                return
            }
            val elapsedSeconds = elapsedMillis / 1_000.0
            val distance = distanceMeters(previous, position)
            val derivedSpeed = distance / elapsedSeconds
            if (derivedSpeed > config.maximumDerivedSpeedMps) {
                evidence += EvidenceType.IMPOSSIBLE_DERIVED_SPEED
                if (distance >= config.minimumPositionJumpMeters) {
                    evidence += EvidenceType.POSITION_JUMP
                }
            }
            val reportedSpeed = position.reportedSpeedMps
            val previousAccuracy = previous.accuracyMeters
            val currentAccuracy = position.accuracyMeters
            if (previousAccuracy != null && currentAccuracy != null && reportedSpeed != null &&
                reportedSpeed >= config.stationaryReportedSpeedMps
            ) {
                // The position must fall short of the distance the reported speed implies for this
                // interval. A fixed distance threshold is wrong: at 1 Hz a car at 18-40 km/h moves
                // less than 11 m per fix, which the old rule read as "stationary".
                val meanSpeed = previous.reportedSpeedMps?.let { (it + reportedSpeed) / 2.0 } ?: reportedSpeed
                val expectedDistance = meanSpeed * elapsedSeconds
                val tolerance = config.stationaryShortfallMeters + previousAccuracy + currentAccuracy +
                    config.stationaryShortfallRelative * expectedDistance
                if (expectedDistance - distance > tolerance) {
                    evidence += EvidenceType.STATIONARY_POSITION_WITH_REPORTED_SPEED
                }
            }
            if (reportedSpeed != null) {
                val difference = abs(derivedSpeed - reportedSpeed)
                val scale = max(max(derivedSpeed, reportedSpeed), 1.0)
                if (difference >= config.speedMismatchAbsoluteMps && difference / scale >= config.speedMismatchRelative) {
                    evidence += EvidenceType.REPORTED_VS_DERIVED_SPEED_INCONSISTENCY
                }
            }
        }
        if (previous == null || position.timestampMillis > previous.timestampMillis) previousPosition = position
    }

    private fun collectFeatureEvidence(
        previous: DetectorInput?,
        current: DetectorInput,
        evidence: MutableSet<EvidenceType>
    ) {
        if (previous == null) return
        if (previous.timestampMillis >= current.timestampMillis) return
        if (current.rawMeasurementCount > 0 && previous.rawMeasurementCount > 0) {
            val drop = (previous.rawMeasurementCount - current.rawMeasurementCount).toDouble() /
                previous.rawMeasurementCount
            if (drop >= config.rawMeasurementDropFraction && current.satellitesVisible > 0) {
                evidence += EvidenceType.RF_ANOMALY
            }
            if (abs(current.averageCn0DbHz - previous.averageCn0DbHz) >= config.cn0TransitionDbHz) {
                evidence += EvidenceType.CN0_TRANSITION
            }
            val oldAgc = previous.averageAgcDb?.takeIf { it.isFinite() }
            val newAgc = current.averageAgcDb?.takeIf { it.isFinite() }
            if (oldAgc != null && newAgc != null && abs(newAgc - oldAgc) >= config.agcTransitionDb) {
                evidence += EvidenceType.AGC_TRANSITION
            }
        }

        val oldFeatures = previous.rawFeatures ?: return
        val newFeatures = current.rawFeatures ?: return
        if (oldFeatures.satelliteIds.size >= config.minimumSatellitePopulationForTurnover &&
            newFeatures.satelliteIds.size >= config.minimumSatellitePopulationForTurnover &&
            jaccardDistance(oldFeatures.satelliteIds, newFeatures.satelliteIds) >= config.populationTurnoverFraction
        ) evidence += EvidenceType.SVID_TURNOVER
        if (oldFeatures.constellationTypes.isNotEmpty() && newFeatures.constellationTypes.isNotEmpty() &&
            oldFeatures.constellationTypes != newFeatures.constellationTypes
        ) evidence += EvidenceType.CONSTELLATION_TURNOVER
        if (oldFeatures.frequencyProfileHz.isNotEmpty() && newFeatures.frequencyProfileHz.isNotEmpty() &&
            jaccardDistance(oldFeatures.frequencyProfileHz, newFeatures.frequencyProfileHz) >= config.populationTurnoverFraction
        ) evidence += EvidenceType.FREQUENCY_PROFILE_CHANGE

        val oldTowKnown = oldFeatures.towKnownMeasurementCount > 0
        val newTowKnown = newFeatures.towKnownMeasurementCount > 0
        val oldTowDecoded = oldFeatures.towDecodedMeasurementCount > 0
        val newTowDecoded = newFeatures.towDecodedMeasurementCount > 0
        if (oldTowKnown != newTowKnown || oldTowDecoded != newTowDecoded ||
            oldFeatures.fullBiasValid != newFeatures.fullBiasValid
        ) evidence += EvidenceType.NAV_TIME_TRANSITION

        val elapsedNanos = (current.timestampMillis - previous.timestampMillis) * 1_000_000L
        if (receivedSvTimeContinuityChanged(oldFeatures, newFeatures, elapsedNanos)) {
            evidence += EvidenceType.RECEIVED_SV_TIME_CONTINUITY_CHANGE
        }

        val rate = newFeatures.meanPseudorangeRateMps
        val rateSpread = newFeatures.pseudorangeRateStdDevMps
        if ((rate != null && rate.isFinite() && abs(rate) > config.pseudorangeRateLimitMps) ||
            (rateSpread != null && rateSpread.isFinite() && rateSpread > config.pseudorangeRateLimitMps)
        ) evidence += EvidenceType.PSEUDORANGE_RATE_ANOMALY
        val oldSpread = oldFeatures.pseudorangeRateStdDevMps?.takeIf { it.isFinite() }
        val newSpread = rateSpread?.takeIf { it.isFinite() }
        if (oldSpread != null && newSpread != null && abs(newSpread - oldSpread) >= config.pseudorangeRateStabilityChangeMps) {
            evidence += EvidenceType.PSEUDORANGE_RATE_STABILITY_CHANGE
        }
    }

    private fun receivedSvTimeContinuityChanged(
        previous: RawGnssFeatures,
        current: RawGnssFeatures,
        elapsedNanos: Long
    ): Boolean {
        if (elapsedNanos <= 0) return false
        val commonSignals = previous.receivedSvTimeNanosBySignal.keys intersect current.receivedSvTimeNanosBySignal.keys
        if (commonSignals.isEmpty()) return false
        return commonSignals.any { signal ->
            val before = previous.receivedSvTimeNanosBySignal.getValue(signal)
            val after = current.receivedSvTimeNanosBySignal.getValue(signal)
            var delta = after - before
            if (delta > GPS_WEEK_NANOS / 2) delta -= GPS_WEEK_NANOS
            if (delta < -GPS_WEEK_NANOS / 2) delta += GPS_WEEK_NANOS
            val expected = elapsedNanos % GPS_WEEK_NANOS
            abs(delta - expected) > config.receivedSvTimeContinuityToleranceNanos
        }
    }

    private fun updateQualityState(
        input: DetectorInput,
        position: PositionSample?,
        now: Long
    ): GnssQualityState {
        val hasHealthyFix = position != null &&
            input.satellitesUsedInFix >= config.minimumSatellitesUsedForHealthy &&
            input.rawMeasurementCount >= config.minimumRawMeasurementsForHealthy &&
            input.averageCn0DbHz.isFinite() && input.averageCn0DbHz >= config.minimumCn0ForHealthyDbHz
        val noSignal = input.rawMeasurementCount <= 0 && input.satellitesVisible <= 0 && input.satellitesUsedInFix <= 0

        if (hasHealthyFix) {
            noSignalSinceMillis = null
            qualityIssueSinceMillis = null
            if (!hasSeenHealthyQuality) {
                hasSeenHealthyQuality = true
                qualityState = GnssQualityState.OK
                healthySinceMillis = now
                recovering = false
                return qualityState
            }
            if (qualityState == GnssQualityState.OK) {
                healthySinceMillis = now
                recovering = false
                return qualityState
            }
            if (healthySinceMillis == null) healthySinceMillis = now
            recovering = true
            if (now - (healthySinceMillis ?: now) >= config.qualityRecoveryMillis) {
                qualityState = GnssQualityState.OK
                recovering = false
                healthySinceMillis = null
            } else if (qualityState == GnssQualityState.GNSS_LOST) {
                qualityState = GnssQualityState.GNSS_DEGRADED
            }
            return qualityState
        }

        healthySinceMillis = null
        if (noSignal) {
            if (noSignalSinceMillis == null) noSignalSinceMillis = now
            if (qualityState == GnssQualityState.OK) {
                if (qualityIssueSinceMillis == null) qualityIssueSinceMillis = now
                if (now - (qualityIssueSinceMillis ?: now) >= config.degradedAfterMillis) {
                    qualityState = GnssQualityState.GNSS_DEGRADED
                }
            } else if (qualityState == GnssQualityState.GNSS_DEGRADED &&
                now - (noSignalSinceMillis ?: now) >= config.lostAfterMillis
            ) {
                qualityState = GnssQualityState.GNSS_LOST
            }
            recovering = false
            return qualityState
        }

        noSignalSinceMillis = null
        if (qualityState == GnssQualityState.GNSS_LOST) {
            qualityState = GnssQualityState.GNSS_DEGRADED
            recovering = true
        } else if (qualityState == GnssQualityState.OK) {
            if (qualityIssueSinceMillis == null) qualityIssueSinceMillis = now
            if (now - (qualityIssueSinceMillis ?: now) >= config.degradedAfterMillis) {
                qualityState = GnssQualityState.GNSS_DEGRADED
            }
        } else {
            qualityState = GnssQualityState.GNSS_DEGRADED
            recovering = hasSeenHealthyQuality
        }
        return qualityState
    }

    private fun updateIntegrityState(
        logicalNow: Long,
        quality: GnssQualityState,
        activeGeographicEvidence: Set<EvidenceType>,
        strongEvidence: Boolean
    ) {
        if (strongEvidence) {
            integrityState = IntegrityState.SPOOF_SUSPECTED
            cleanSinceMillis = null
            return
        }
        if (activeGeographicEvidence.isNotEmpty()) {
            integrityState = IntegrityState.INTEGRITY_ANOMALY
            cleanSinceMillis = null
            return
        }

        if (integrityState == IntegrityState.SPOOF_SUSPECTED) {
            if (logicalNow - (lastStrongEvidenceMillis ?: logicalNow) <= config.suspicionHoldMillis) return
            cleanSinceMillis = logicalNow
            integrityState = IntegrityState.INTEGRITY_ANOMALY
            return
        }

        if (cleanSinceMillis == null) cleanSinceMillis = logicalNow
        val cleanLongEnough = logicalNow - (cleanSinceMillis ?: logicalNow) >= config.cleanRecoveryMillis
        integrityState = when {
            !cleanLongEnough && integrityState == IntegrityState.INTEGRITY_ANOMALY -> IntegrityState.INTEGRITY_ANOMALY
            !cleanLongEnough && integrityState == IntegrityState.SPOOF_SUSPECTED -> IntegrityState.INTEGRITY_ANOMALY
            quality != GnssQualityState.OK -> IntegrityState.UNKNOWN
            else -> IntegrityState.NORMAL
        }
    }

    private fun qualifiesForSpoofing(now: Long): Boolean {
        val epochs = evidenceEvents
            .asSequence()
            .filter { now - it.timestampMillis <= config.evidenceWindowMillis && it.type in GEOGRAPHIC_EVIDENCE }
            .groupBy(EvidenceEvent::timestampMillis)
            .map { (timestamp, events) -> GeographicEpoch(timestamp, events.mapTo(linkedSetOf()) { it.type }) }
            .sortedBy(GeographicEpoch::timestampMillis)

        fun hasPersistentFamilyEvent(type: EvidenceType): Boolean {
            val times = epochs.filter { type in it.evidence }.map(GeographicEpoch::timestampMillis)
            return times.size >= config.minimumGeographicEventsForSpoof &&
                times.last() - times.first() >= config.minimumPersistentEvidenceSpanMillis
        }

        // Each timestamp is one geographic observation, regardless of how many derived
        // evidence labels describe that same position/speed event. A speed mismatch alone
        // remains supporting evidence and cannot declare spoof suspicion.
        return hasPersistentFamilyEvent(EvidenceType.STATIONARY_POSITION_WITH_REPORTED_SPEED) ||
            hasPersistentFamilyEvent(EvidenceType.POSITION_JUMP) ||
            hasPersistentFamilyEvent(EvidenceType.IMPOSSIBLE_DERIVED_SPEED) ||
            hasPersistentFamilyEvent(EvidenceType.GNSS_TIME_MISMATCH) ||
            hasPersistentFamilyEvent(EvidenceType.UNREACHABLE_PLACE) ||
            hasPersistentFamilyEvent(EvidenceType.OUTSIDE_NETWORK_COUNTRY)
    }

    private fun calculateIntegrityScore(now: Long): Double {
        if (config.evidenceWindowMillis <= 0) return 0.0
        return evidenceEvents.groupBy(EvidenceEvent::timestampMillis).entries.sumOf { (timestamp, events) ->
            val geographicEvents = events.filter { it.type in GEOGRAPHIC_EVIDENCE }
            if (geographicEvents.isEmpty()) return@sumOf 0.0
            val ageFraction = ((now - timestamp).toDouble() / config.evidenceWindowMillis).coerceIn(0.0, 1.0)
            val geographicStrength = geographicEvents.asSequence()
                .mapNotNull { config.evidenceWeights[it.type] }
                .maxOrNull() ?: 0.0
            geographicStrength * (1.0 - ageFraction)
        }.coerceIn(0.0, 1.0)
    }

    private fun calculateQualityScore(input: DetectorInput): Double {
        val rawScore = (input.rawMeasurementCount.coerceAtLeast(0).toDouble() /
            config.qualityScoreRawMeasurementNormalizationCount).coerceIn(0.0, 1.0)
        val usedScore = (input.satellitesUsedInFix.coerceAtLeast(0).toDouble() /
            config.qualityScoreSatellitesUsedNormalizationCount).coerceIn(0.0, 1.0)
        val cn0Score = if (input.averageCn0DbHz.isFinite()) {
            (input.averageCn0DbHz / config.qualityScoreCn0NormalizationDbHz).coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        return (
            rawScore * config.qualityScoreRawMeasurementWeight +
                usedScore * config.qualityScoreSatellitesUsedWeight +
                cn0Score * config.qualityScoreCn0Weight
            ).coerceIn(0.0, 1.0)
    }

    private fun detectPrecursor(input: DetectorInput, position: PositionSample?): PrecursorState =
        if ((position == null || input.satellitesUsedInFix <= 0) &&
            input.rawMeasurementCount >= config.strongNoFixMinimumRawMeasurements &&
            input.averageCn0DbHz.isFinite() && input.averageCn0DbHz >= config.strongNoFixMinimumCn0DbHz
        ) PrecursorState.STRONG_SIGNAL_NO_FIX else PrecursorState.NONE

    private fun recoveryPhase(position: PositionSample?): RecoveryPhase = when {
        qualityState == GnssQualityState.GNSS_LOST -> RecoveryPhase.LOST
        recovering && qualityState != GnssQualityState.OK -> RecoveryPhase.RECOVERING
        qualityState == GnssQualityState.GNSS_DEGRADED && firstFixTimestampMillis != null -> RecoveryPhase.DEGRADED
        firstFixTimestampMillis == null -> RecoveryPhase.INITIAL_ACQUISITION
        position == null -> RecoveryPhase.DEGRADED
        else -> RecoveryPhase.NORMAL_OPERATION
    }

    private fun distanceMeters(a: PositionSample, b: PositionSample): Double {
        val earthRadiusMeters = 6_371_000.0
        val lat1 = Math.toRadians(a.latitude)
        val lat2 = Math.toRadians(b.latitude)
        val deltaLat = lat2 - lat1
        val deltaLon = Math.toRadians(b.longitude - a.longitude)
        val h = sin(deltaLat / 2) * sin(deltaLat / 2) +
            cos(lat1) * cos(lat2) * sin(deltaLon / 2) * sin(deltaLon / 2)
        return 2 * earthRadiusMeters * atan2(sqrt(h.coerceIn(0.0, 1.0)), sqrt((1.0 - h).coerceIn(0.0, 1.0)))
    }

    private fun <T> jaccardDistance(a: Set<T>, b: Set<T>): Double {
        val union = a union b
        if (union.isEmpty()) return 0.0
        return 1.0 - (a intersect b).size.toDouble() / union.size
    }

    companion object {
        private const val GPS_WEEK_NANOS = 604_800_000_000_000L
        private val GEOGRAPHIC_EVIDENCE = setOf(
            EvidenceType.POSITION_JUMP,
            EvidenceType.IMPOSSIBLE_DERIVED_SPEED,
            EvidenceType.STATIONARY_POSITION_WITH_REPORTED_SPEED,
            EvidenceType.REPORTED_VS_DERIVED_SPEED_INCONSISTENCY,
            EvidenceType.GNSS_TIME_MISMATCH,
            EvidenceType.UNREACHABLE_PLACE,
            EvidenceType.OUTSIDE_NETWORK_COUNTRY
        )
    }
}
