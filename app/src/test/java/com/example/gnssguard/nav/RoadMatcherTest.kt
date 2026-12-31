package com.example.gnssguard.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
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

    private fun tile(column: Int, vararg roads: Road): RoadTile {
        val points = roads.flatMap { it.points.toList() }
        return RoadTile(
            RoadTile.Key(0, column), IntArray(roads.size) { roads[it].from }, IntArray(roads.size) { roads[it].to },
            ByteArray(roads.size) { roads[it].flags.toByte() }, roads.runningFold(0) { n, r -> n + r.points.size }.toIntArray(),
            IntArray(points.size) { Math.round((lat0 + points[it].second / my) * 1e6).toInt() },
            IntArray(points.size) { Math.round((lon0 + points[it].first / mx) * 1e6).toInt() }
        )
    }

    private fun graph(vararg roads: Road) = RoadGraph.join(listOf(tile(0, *roads)))

    /** A main road north with streets to the east every 100 m, and a road on a bridge across it at y = 250. */
    private val town = graph(
        Road(0, 1, 0, 0 to 0, 0 to 100), Road(1, 2, 0, 0 to 100, 0 to 200),
        Road(2, 3, 0, 0 to 200, 0 to 300), Road(3, 4, 0, 0 to 300, 0 to 700),
        Road(1, 5, 1, 0 to 100, 400 to 100), Road(2, 6, 1, 0 to 200, 400 to 200), Road(3, 7, 1, 0 to 300, 400 to 300),
        Road(8, 9, 0, -400 to 250, 400 to 250), Road(6, 7, 1, 400 to 200, 400 to 300)
    )

    /** Drives straight legs (true bearing, metres); [headingError] is how wrong the dead-reckoned heading is. */
    private fun RoadMatcher.drive(headingError: Double, tapError: Double, vararg legs: Pair<Double, Double>, reverse: Boolean = false, otherHeading: Double? = null): Pair<Double, Double> {
        var x = 0.0; var y = 10.0; var odometer = 0.0
        fun motion(b: Double) = DeadReckoningEngine.Motion(odometer, b + headingError)
        val (la, lo) = WebMercator.offset(lat0 + y / my, lon0, tapError, 60.0)
        start(la, lo, legs[0].first + headingError, motion(legs[0].first), otherHeading)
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

    @Test fun wrongDirectionAtTheTapIsRejectedIfTheAppKnewBetter() {
        for (seed in 1L..5L) {
            val m = RoadMatcher(town, seed)
            val end = m.drive(-90.0, 5.0, 0.0 to 290.0, 90.0 to 150.0, otherHeading = 0.0)
            assertTrue("seed $seed: ${m.errorTo(end)} m", m.errorTo(end) < 15)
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
        val asked = ArrayList<RoadTile.Key>()
        val snapper = RoadSnapper(engine) { asked += it }
        snapper.estimate(1)
        assertTrue("nothing to load before the car has a place", asked.isEmpty())
        var t = 1_000_000_000L
        engine.anchor(lat0 + 10 / my, lon0 + 6 / mx, 15.0, t)
        snapper.onAnchor()
        engine.onSpeed(MotionSource.MANUAL_SPEED, 10.0, t)
        assertEquals(RoadSnapper.State.LOADING, snapper.also { it.estimate(t) }.state)
        snapper.onRoads(asked.single(), town)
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

    /** The street of the first test, cut at y = 300 into two squares of the map; the third square is somewhere else. */
    @Test fun drivesOnWhenTheLoadedSquaresChange() {
        val south = tile(0, Road(100, 101, 0, 0 to 0, 0 to 100), Road(101, 102, 0, 0 to 100, 0 to 300))
        val north = tile(1, Road(102, 103, 0, 0 to 300, 0 to 700), Road(102, 104, 0, 0 to 300, 400 to 300))
        val far = tile(2, Road(900, 901, 0, 5000 to 0, 5000 to 100))
        val before = RoadGraph.join(listOf(south, north))
        val after = RoadGraph.join(listOf(far, north))
        assertEquals(1, before.edgeIn(after, 2)); assertEquals(2, before.edgeIn(after, 3)); assertEquals(-1, before.edgeIn(after, 0))
        for (seed in 1L..5L) {
            val m = RoadMatcher(before, seed)
            m.start(lat0 + 10 / my, lon0, 0.0, DeadReckoningEngine.Motion(0.0, 0.0))
            for (i in 1..690) {
                if (i == 400) {
                    val old = m.match!!
                    m.useRoads(after)
                    assertEquals(old, m.match)
                }
                m.update(DeadReckoningEngine.Motion(i.toDouble(), 0.0))
            }
            assertTrue(m.errorTo(0.0 to 700.0) < 15)
            assertTrue(m.match!!.onRoad)
        }
        // The square with the car itself is gone: no crash, the guesses go on off the road.
        val m = RoadMatcher(before, 1)
        m.start(lat0 + 10 / my, lon0, 0.0, DeadReckoningEngine.Motion(0.0, 0.0))
        m.useRoads(RoadGraph.join(listOf(far)))
        for (i in 1..50) m.update(DeadReckoningEngine.Motion(i.toDouble(), 0.0))
        assertFalse(m.match!!.onRoad)
        assertTrue(m.errorTo(0.0 to 60.0) < 15)
    }

    @Test fun centreSquareChangesOnlyWellPastItsEdge() {
        val kyiv = RoadTiles.center(50.45, 30.52, null)
        assertEquals(RoadTile.Key(201, 81), kyiv)
        assertEquals(kyiv, RoadTiles.center(50.54, 30.52, kyiv)) // the square ends at 50.50
        assertEquals(RoadTile.Key(202, 81), RoadTiles.center(50.56, 30.52, kyiv))
        assertNull(RoadTiles { null }.load(kyiv))
    }

    /** The map in the app itself: big cities all over the country have roads, and squares fit together. */
    @Test fun builtInMapCoversUkraine() {
        val tiles = RoadTiles { name -> java.io.File("src/main/assets/roads/$name").takeIf { it.exists() }?.inputStream() }
        for ((la, lo) in listOf(50.4501 to 30.5234, 49.8397 to 24.0297, 46.4825 to 30.7233, 49.9935 to 36.2304, 48.4647 to 35.0462, 44.9521 to 34.1024, 48.0159 to 37.8028)) {
            val roads = tiles.load(RoadTiles.center(la, lo, null))!!
            assertTrue(roads.covers(la, lo))
            var nearest = 999.0
            roads.near(la, lo, 150.0) { _, _, d -> nearest = minOf(nearest, d) }
            assertTrue("$la $lo: $nearest m", nearest < 150)
            // Nearly every road end that is not a dead end joins another road, also across squares.
            val joined = (0 until roads.edgeCount).count { roads.degree(roads.node(it, true)) > 1 }
            assertTrue(joined > roads.edgeCount * 0.6)
        }
    }

    @Test fun standingCarStaysWhereItWasPut() {
        val engine = DeadReckoningEngine()
        lateinit var snapper: RoadSnapper
        snapper = RoadSnapper(engine) { snapper.onRoads(it, town) }
        var t = 1_000_000_000L
        // In a yard 20 m beside the main road: the road must not pull the standing car.
        val lat = lat0 + 50 / my; val lon = lon0 + 20 / mx
        engine.anchor(lat, lon, 0.0, t)
        snapper.onAnchor()
        for (i in 0 until 100) {
            t += 100_000_000L
            engine.onSpeed(MotionSource.CAN_SPEED, 0.0, t)
            val e = snapper.estimate(t)
            assertEquals(lat, e.latitude, 1e-9); assertEquals(lon, e.longitude, 1e-9)
        }
        assertEquals(RoadSnapper.State.STARTING, snapper.state)
        // "I'm here" at the shown place starts from the same place.
        engine.anchor(lat, lon, 0.0, t)
        snapper.onAnchor()
        assertEquals(lon, snapper.estimate(t).longitude, 1e-9)
        for (i in 0 until 300) { t += 100_000_000L; engine.onSpeed(MotionSource.CAN_SPEED, 5.0, t); snapper.estimate(t) }
        assertTrue(snapper.state == RoadSnapper.State.ON_ROAD || snapper.state == RoadSnapper.State.OFF_ROAD)
    }
}
