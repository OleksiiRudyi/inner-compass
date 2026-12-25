package com.example.gnssguard.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Roads in metres east / north of a point in Kyiv. */
class RoadMatcherTest {
    private val lat0 = 50.45
    private val lon0 = 30.52
    private val my = Math.toRadians(1.0) * DeadReckoningEngine.EARTH_RADIUS_M
    private val mx = my * cos(Math.toRadians(lat0))

    private class Road(val from: Int, val to: Int, val flags: Int, vararg val points: Pair<Int, Int>)

    private fun graph(nodes: Int, vararg roads: Road): RoadGraph {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(GZIPOutputStream(bytes)).use { d ->
            d.writeInt(0x52443031); d.writeInt(nodes); d.writeInt(roads.size)
            for (r in roads) {
                d.writeInt(r.from); d.writeInt(r.to); d.writeByte(r.flags); d.writeShort(r.points.size)
                val p = r.points.map { (x, y) -> Math.round((lat0 + y / my) * 1e6).toInt() to Math.round((lon0 + x / mx) * 1e6).toInt() }
                d.writeInt(p[0].first); d.writeInt(p[0].second)
                for ((a, b) in p.zipWithNext()) { d.writeShort(b.first - a.first); d.writeShort(b.second - a.second) }
            }
        }
        return RoadGraph.read(bytes.toByteArray().inputStream())
    }

    /** A main road north with streets to the east every 100 m, and a road on a bridge across it at y = 250. */
    private val town = graph(
        12,
        Road(0, 1, 0, 0 to 0, 0 to 100), Road(1, 2, 0, 0 to 100, 0 to 200),
        Road(2, 3, 0, 0 to 200, 0 to 300), Road(3, 4, 0, 0 to 300, 0 to 700),
        Road(1, 5, 1, 0 to 100, 400 to 100), Road(2, 6, 1, 0 to 200, 400 to 200), Road(3, 7, 1, 0 to 300, 400 to 300),
        Road(8, 9, 0, -400 to 250, 400 to 250), Road(6, 7, 1, 400 to 200, 400 to 300)
    )

    /** Drives straight legs (true bearing, metres); [headingError] is how wrong the dead-reckoned heading is. */
    private fun RoadMatcher.drive(headingError: Double, tapError: Double, vararg legs: Pair<Double, Double>, reverse: Boolean = false): Pair<Double, Double> {
        var x = 0.0; var y = 10.0; var odometer = 0.0
        fun motion(b: Double) = DeadReckoningEngine.Motion(odometer, b + headingError)
        val (la, lo) = WebMercator.offset(lat0 + y / my, lon0, tapError, 60.0)
        start(la, lo, legs[0].first + headingError, motion(legs[0].first))
        for ((b, length) in legs) repeat(length.toInt()) {
            val d = if (reverse) -1.0 else 1.0
            odometer += d
            x += d * sin(Math.toRadians(b)); y += d * cos(Math.toRadians(b))
            update(motion(b))
        }
        return x to y
    }

    private fun RoadMatcher.errorTo(p: Pair<Double, Double>) =
        match!!.let { hypot((it.longitude - lon0) * mx - p.first, (it.latitude - lat0) * my - p.second) }

    @Test fun badTapAndHeadingAreFixedByATurn() {
        for (seed in 1L..5L) for (error in listOf(0.0, 20.0, -20.0, 35.0)) {
            val m = RoadMatcher(town, seed)
            val end = m.drive(error, 12.0, 0.0 to 290.0, 90.0 to 150.0)
            assertTrue("seed $seed heading $error: ${m.errorTo(end)} m", m.errorTo(end) < 15)
            assertTrue(m.match!!.onRoad)
            assertTrue(abs((m.match!!.headingDegrees - 90 + 540) % 360 - 180) < 8)
        }
    }

    @Test fun staysOnItsRoadWhenAnotherCrossesOnABridge() {
        for (seed in 1L..5L) {
            val m = RoadMatcher(town, seed)
            assertTrue(m.errorTo(m.drive(5.0, 5.0, 0.0 to 600.0)) < 15)
        }
    }

    @Test fun yardWithoutRoadsIsFollowedOffRoad() {
        val m = RoadMatcher(town, 3)
        // East along y = 100, then a turn at x = 200 where the map has no road.
        val end = m.drive(0.0, 3.0, 0.0 to 90.0, 90.0 to 200.0, 180.0 to 60.0)
        assertFalse(m.match!!.onRoad)
        assertTrue("${m.errorTo(end)} m", m.errorTo(end) < 25)
    }

    @Test fun reversingKeepsTheDirectionTheCarPoints() {
        val m = RoadMatcher(town, 2)
        val lat = lat0 + 500 / my
        m.start(lat, lon0, 0.0, DeadReckoningEngine.Motion(0.0, 0.0))
        for (i in 1..100) m.update(DeadReckoningEngine.Motion(-i.toDouble(), 0.0))
        assertEquals(400.0, (m.match!!.latitude - lat0) * my, 15.0)
        assertEquals(0.0, (m.match!!.headingDegrees + 180) % 360 - 180, 5.0)
    }

    @Test fun nearestRoadAndCoverage() {
        var found = Triple(-1, 0.0, 99.0)
        town.near(lat0 + 50 / my, lon0 + 7 / mx, 20.0) { e, s, d -> if (d < found.third) found = Triple(e, s, d) }
        assertEquals(0, found.first); assertEquals(50.0, found.second, 0.5); assertEquals(7.0, found.third, 0.3)
        assertTrue(town.covers(lat0, lon0))
        assertFalse(town.covers(lat0 + 0.2, lon0))
    }

    @Test fun snapperNeedsCarSpeedAndHandsThePlaceBack() {
        val engine = DeadReckoningEngine()
        val snapper = RoadSnapper(engine)
        assertEquals(RoadSnapper.State.LOADING, snapper.also { it.estimate(1) }.state)
        snapper.roads = town
        var t = 1_000_000_000L
        engine.anchor(lat0 + 10 / my, lon0 + 6 / mx, 15.0, t)
        snapper.onAnchor()
        engine.onSpeed(MotionSource.MANUAL_SPEED, 10.0, t)
        assertEquals(lon0 + 6 / mx, snapper.estimate(t).longitude, 1e-9)
        assertEquals(RoadSnapper.State.WAITING, snapper.state)
        for (i in 0 until 400) { t += 100_000_000L; engine.onSpeed(MotionSource.CAN_SPEED, 10.0, t); snapper.estimate(t) }
        val snapped = snapper.estimate(t)
        assertEquals(RoadSnapper.State.ON_ROAD, snapper.state)
        assertEquals(lon0, snapped.longitude, 1 / mx) // 15 degrees off for 400 m would be 100 m aside
        assertEquals(410.0, (snapped.latitude - lat0) * my, 15.0)
        snapper.enabled = false
        val after = snapper.estimate(t)
        assertNull(snapper.match)
        assertEquals(RoadSnapper.State.OFF, snapper.state)
        assertEquals(snapped.latitude, after.latitude, 1e-9)
        assertEquals(snapped.headingDegrees, after.headingDegrees, 1e-6)
    }
}
