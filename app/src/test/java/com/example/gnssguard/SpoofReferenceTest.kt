package com.example.gnssguard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpoofReferenceTest {
    private val now = 1_798_230_653_000L
    private val march2028 = 1_836_274_193_000L

    private fun epoch(i: Int, gnssTime: Long? = now + i * 1000, reachable: Boolean? = null, fixAge: Long = 200) = DetectorInput(
        timestampMillis = now + i * 1000, latitude = 50.4501 + i * 1e-4, longitude = 30.5234, accuracyMeters = 5f,
        reportedSpeedMps = 11.1f, fixTimeMillis = now + i * 1000 - fixAge, gnssTimeMillis = gnssTime,
        reachableFromTrustedPlace = reachable, satellitesVisible = 40, satellitesUsedInFix = 30, rawMeasurementCount = 40,
        averageCn0DbHz = 34.0
    )

    @Test fun signalFrom2028IsSpoofingWithinSeconds() {
        val d = GnssIntegrityDetector()
        val states = (0..5).map { d.update(epoch(it, gnssTime = march2028 + it * 1000)).integrity }
        assertTrue(states.toString(), states.none { it == IntegrityState.NORMAL })
        assertEquals(IntegrityState.SPOOF_SUSPECTED, states[1])
    }

    @Test fun placeThatCannotBeReachedIsSpoofing() {
        val kyiv = TrustedPlace(50.4501, 30.5234, now)
        assertFalse(kyiv.canReach(-12.048, -77.052, now + 3_600_000))
        assertTrue(kyiv.canReach(-12.048, -77.052, now + 24 * 3_600_000)) // after a flight
        assertTrue(kyiv.canReach(50.40, 30.60, now + 600_000))
        val d = GnssIntegrityDetector()
        assertEquals(IntegrityState.SPOOF_SUSPECTED, (0..1).map { d.update(epoch(it, reachable = false)).integrity }.last())
    }

    @Test fun matchingTimeStaysNormal() {
        val d = GnssIntegrityDetector()
        assertTrue((0..60).map { d.update(epoch(it, reachable = true)).integrity }.drop(6).all { it == IntegrityState.NORMAL })
    }

    @Test fun oldFixIsNotNormal() {
        val d = GnssIntegrityDetector()
        for (i in 0..10) d.update(epoch(i))
        val last = (11..30).map { d.update(epoch(it, gnssTime = now + 10_000, fixAge = (it - 10) * 1000L)) }.last()
        assertEquals(IntegrityState.UNKNOWN, last.integrity)
        assertEquals(GnssQualityState.GNSS_DEGRADED, last.quality)
    }
}
