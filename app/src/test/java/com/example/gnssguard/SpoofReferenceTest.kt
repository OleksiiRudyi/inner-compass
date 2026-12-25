package com.example.gnssguard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpoofReferenceTest {
    private val now = 1_798_230_653_000L
    private val march2028 = 1_836_274_193_000L

    private fun epoch(i: Int, gnssTime: Long? = now + i * 1000, reachable: Boolean? = null, inCountry: Boolean? = null, fixAge: Long = 200) = DetectorInput(
        timestampMillis = now + i * 1000, latitude = 50.4501 + i * 1e-4, longitude = 30.5234, accuracyMeters = 5f,
        reportedSpeedMps = 11.1f, fixTimeMillis = now + i * 1000 - fixAge, gnssTimeMillis = gnssTime,
        reachableFromTrustedPlace = reachable, insideNetworkCountry = inCountry, satellitesVisible = 40, satellitesUsedInFix = 30, rawMeasurementCount = 40,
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

    /** Feeds a steady position with the CORRECT date through the same checks the app uses. */
    private fun run(
        lat: Double, lon: Double, trusted: TrustedPlace? = null, network: String? = null, sim: String? = null, seconds: Int = 120
    ): List<IntegrityState> {
        val d = GnssIntegrityDetector()
        return (0..seconds).map {
            val p = PlaceCheck.of(lat, lon, now + it * 1000, trusted, network, sim)
            d.update(
                epoch(it, reachable = p.reachable, inCountry = p.inCountry)
                    .copy(latitude = lat, longitude = lon, reportedSpeedMps = 0f)
            ).integrity
        }
    }

    private fun assertCaughtAtOnce(states: List<IntegrityState>) {
        assertTrue(states.toString(), states.none { it == IntegrityState.NORMAL })
        assertTrue(states.toString(), states.drop(1).all { it == IntegrityState.SPOOF_SUSPECTED })
    }

    @Test fun limaWithCorrectDateRightAfterStart() {
        // First launch, no trusted place: the Ukrainian network is enough, and so is the SIM without a network.
        assertCaughtAtOnce(run(-12.048, -77.052, network = "ua"))
        assertCaughtAtOnce(run(-12.048, -77.052, sim = "ua"))
    }

    @Test fun limaWithCorrectDateDaysAfterTheTrustedPlace() {
        val kyiv = TrustedPlace(50.4501, 30.5234, now - 5L * 24 * 3_600_000)
        assertCaughtAtOnce(run(-12.048, -77.052, trusted = kyiv, network = "ua"))
        assertCaughtAtOnce(run(-12.048, -77.052, trusted = kyiv)) // no mobile network at all
    }

    @Test fun limaNeverBecomesTheTrustedPlace() {
        val kyiv = TrustedPlace(50.4501, 30.5234, now - 5L * 24 * 3_600_000)
        assertFalse(PlaceCheck.of(-12.048, -77.052, now, null, "ua", "ua").canBeTrusted)
        assertFalse(PlaceCheck.of(-12.048, -77.052, now, kyiv, null, "ua").canBeTrusted)
        assertFalse(PlaceCheck.of(-12.048, -77.052, now, null, null, null).canBeTrusted)
    }

    @Test fun realPlacesAreNotAccused() {
        val kyiv = TrustedPlace(50.4501, 30.5234, now - 24L * 3_600_000)
        assertTrue(run(50.4501, 30.5234, network = "ua").drop(6).all { it == IntegrityState.NORMAL })
        // Near the border on a Polish network, and really in Lima with a Ukrainian SIM after a flight.
        assertTrue(run(49.84, 24.03, trusted = kyiv, network = "pl", sim = "ua").drop(6).all { it == IntegrityState.NORMAL })
        assertTrue(run(-12.048, -77.052, trusted = kyiv, network = "pe", sim = "ua").drop(6).all { it == IntegrityState.NORMAL })
        assertTrue(PlaceCheck.of(-12.048, -77.052, now, kyiv, "pe", "ua").canBeTrusted)
    }

    @Test fun countriesCoverTheirCities() {
        val cities = listOf(
            Triple("ua", 44.95, 34.10), Triple("ua", 50.45, 30.52), Triple("us", 21.3, -157.9), Triple("us", 51.9, 179.5),
            Triple("ru", 64.7, -177.5), Triple("fj", -16.8, -179.9), Triple("GB", 51.5, -0.1), Triple("no", 78.2, 15.6)
        )
        for ((country, lat, lon) in cities) assertEquals(country, true, CountryAreas.contains(country, lat, lon))
        assertEquals(false, CountryAreas.contains("ua", 55.75, 37.62))
        assertEquals(null, CountryAreas.contains("zz", 0.0, 0.0))
    }
}
