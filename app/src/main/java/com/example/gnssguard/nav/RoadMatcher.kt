package com.example.gnssguard.nav

import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Keeps the dead-reckoned car on the roads of a [RoadGraph].
 *
 * A particle filter: several hundred guesses of where the car is, each on a road (or, for car parks and
 * yards missing from the map, off it) with its own correction of the heading. All of them drive the
 * measured distance; at a junction they spread over the possible roads. A guess whose road does not
 * turn the way the car turned loses weight and dies out, so turns fix both the position along the
 * road and the heading error, including a wrongly set direction at "I'm here".
 *
 * Input is only the odometer and heading of [DeadReckoningEngine.Motion]. Pure Kotlin, one thread.
 */
class RoadMatcher(private var roads: RoadGraph, seed: Long = 1) {

    data class Match(
        val latitude: Double,
        val longitude: Double,
        /** Where the car points, degrees 0..360. */
        val headingDegrees: Double,
        /** False in a yard or car park that the map does not have. */
        val onRoad: Boolean,
        /** Share of the guesses that agree with this place, 0..1. */
        val confidence: Double
    )

    private val random = Random(seed)
    private var edge = IntArray(N)
    private var s = DoubleArray(N)
    private var facing = BooleanArray(N) // true: the car points towards increasing s
    private var lat = DoubleArray(N)
    private var lon = DoubleArray(N)
    private var correction = DoubleArray(N) // true heading minus dead-reckoned heading, degrees
    private var weight = DoubleArray(N)
    private var lastOdometer = 0.0
    private var heading = 0.0

    var match: Match? = null
        private set

    /**
     * Starts from an "I'm here" tap. [motion] is the dead reckoning at that moment. [otherHeading] is the direction the
     * app itself had here, if the user set another one: some guesses keep it, and the first turns show which was right.
     */
    fun start(
        latitude: Double, longitude: Double, headingDegrees: Double, motion: DeadReckoningEngine.Motion,
        otherHeading: Double? = null
    ) {
        lastOdometer = motion.odometerMeters
        heading = motion.headingDegrees
        for (i in 0 until N) {
            val (la, lo) = WebMercator.offset(
                latitude + Math.toDegrees(random.nextGaussian() * START_POSITION_M / R), longitude,
                random.nextGaussian() * START_POSITION_M, 90.0
            )
            // Some guesses assume that the direction was set badly.
            val h = (if (otherHeading != null && i % 4 == 1) otherHeading else headingDegrees) +
                random.nextGaussian() * if (i % 4 == 0) START_BAD_HEADING_DEG else START_HEADING_DEG
            lat[i] = la; lon[i] = lo
            correction[i] = wrap(h - heading)
            edge[i] = OFF_ROAD
            weight[i] = 1.0 / N
            if (i % 8 != 0) putOnRoad(i, START_POSITION_M * 2, 60.0)
            if (edge[i] == OFF_ROAD) weight[i] *= 0.3
        }
        normalise()
        summarise()
    }

    fun stop() { match = null }

    /** Goes on with other squares of the same road map; every guess stays on its road. */
    fun useRoads(other: RoadGraph) {
        if (match != null) for (i in 0 until N) if (edge[i] != OFF_ROAD) {
            val same = roads.edgeIn(other, edge[i])
            if (same < 0) leaveRoad(i) else edge[i] = same
        }
        roads = other
    }

    /** Call often (10 times a second); does the work every [STEP_M] metres driven. */
    fun update(motion: DeadReckoningEngine.Motion) {
        if (match == null) return
        val driven = motion.odometerMeters - lastOdometer
        if (abs(driven) < STEP_M) return
        // Turning is spread over the distance, so a late call does not cut a corner.
        val turn = wrap(motion.headingDegrees - heading)
        val steps = (abs(driven) / (2 * STEP_M)).toInt().coerceIn(1, 50)
        repeat(steps) {
            heading += turn / steps
            step(driven / steps)
        }
        heading = motion.headingDegrees
        lastOdometer = motion.odometerMeters
        summarise()
    }

    private fun step(driven: Double) {
        val share = abs(driven) / CORRELATION_M
        for (i in 0 until N) {
            val d = driven + random.nextGaussian() * DISTANCE_NOISE * kotlin.math.sqrt(abs(driven))
            correction[i] = wrap(correction[i] + random.nextGaussian() * HEADING_NOISE_DEG * kotlin.math.sqrt(abs(driven)))
            var cost: Double
            if (edge[i] == OFF_ROAD) {
                val (la, lo) = WebMercator.offset(lat[i], lon[i], d, heading + correction[i])
                lat[i] = la; lon[i] = lo
                cost = OFF_ROAD_COST
                if (random.nextDouble() < 0.1 * abs(driven)) putOnRoad(i, 7.0, 25.0)
            } else {
                drive(i, d)
                if (edge[i] == OFF_ROAD) cost = OFF_ROAD_COST else {
                    val error = wrap(heading + correction[i] - bearing(i))
                    cost = min(error * error / (2 * ROAD_HEADING_DEG * ROAD_HEADING_DEG), MAX_COST)
                    if (abs(error) < 15) correction[i] = wrap(correction[i] - error * abs(driven) / HEADING_PULL_M)
                    if (roads.isWrongWay(edge[i], facing[i] == (driven > 0))) cost += WRONG_WAY_COST
                    val leave = if (roads.roadClass(edge[i]) == 0) 0.0002 else 0.0015
                    if (random.nextDouble() < leave * abs(driven)) leaveRoad(i)
                }
            }
            weight[i] *= exp(-cost * share)
        }
        if (normalise() < N / 2) resample()
    }

    private fun bearing(i: Int) = roads.bearing(edge[i], s[i]) + if (facing[i]) 0.0 else 180.0

    /** Moves guess [i] along its road by [d] metres (negative: reversing), choosing a road at random at junctions. */
    private fun drive(i: Int, d: Double) {
        var left = d
        repeat(20) {
            val towardsEnd = facing[i] == (left > 0)
            val room = if (towardsEnd) roads.length(edge[i]) - s[i] else s[i]
            if (abs(left) <= room) {
                s[i] += if (towardsEnd) abs(left) else -abs(left)
                return
            }
            left = if (left > 0) left - room else left + room
            val node = roads.node(edge[i], towardsEnd)
            val arrived = edge[i] * 2 + if (towardsEnd) 1 else 0
            val n = roads.degree(node)
            if (n < 2) { // dead end: the car goes on where the map has no road
                s[i] = if (towardsEnd) roads.length(edge[i]) else 0.0
                leaveRoad(i)
                val (la, lo) = WebMercator.offset(lat[i], lon[i], left, heading + correction[i])
                lat[i] = la; lon[i] = lo
                return
            }
            var next: Int
            do next = roads.edgeAt(node, random.nextInt(n)) while (next == arrived)
            edge[i] = next / 2
            val entersAtEnd = next % 2 == 1
            s[i] = if (entersAtEnd) roads.length(edge[i]) else 0.0
            facing[i] = entersAtEnd != (left > 0)
        }
    }

    private fun leaveRoad(i: Int) {
        lat[i] = roads.latitude(edge[i], s[i])
        lon[i] = roads.longitude(edge[i], s[i])
        edge[i] = OFF_ROAD
    }

    /** Puts guess [i] on the nearest road that runs within [maxAngle] of its heading, if there is one. */
    private fun putOnRoad(i: Int, radius: Double, maxAngle: Double) {
        val h = heading + correction[i]
        var best = Double.MAX_VALUE
        roads.near(lat[i], lon[i], radius) { e, at, distance ->
            val difference = abs(wrap(h - roads.bearing(e, at)))
            val forward = difference < 90
            val angle = if (forward) difference else 180 - difference
            val score = distance + angle / 5
            if (angle < maxAngle && score < best) {
                best = score
                edge[i] = e; s[i] = at; facing[i] = forward
            }
        }
    }

    /** Scales the weights to sum 1 and returns the effective number of guesses. */
    private fun normalise(): Double {
        var sum = 0.0
        for (w in weight) sum += w
        if (sum <= 0 || sum.isNaN()) { weight.fill(1.0 / N); return N.toDouble() }
        var squares = 0.0
        for (i in 0 until N) { weight[i] /= sum; squares += weight[i] * weight[i] }
        return 1 / squares
    }

    private fun resample() {
        val pick = IntArray(N)
        var sum = weight[0]
        var j = 0
        val start = random.nextDouble() / N
        for (i in 0 until N) {
            val u = start + i.toDouble() / N
            while (u > sum && j < N - 1) sum += weight[++j]
            pick[i] = j
        }
        edge = IntArray(N) { edge[pick[it]] }
        s = DoubleArray(N) { s[pick[it]] }
        facing = BooleanArray(N) { facing[pick[it]] }
        lat = DoubleArray(N) { lat[pick[it]] }
        lon = DoubleArray(N) { lon[pick[it]] }
        correction = DoubleArray(N) { correction[pick[it]] }
        weight.fill(1.0 / N)
    }

    /** The place where most of the weight is. */
    private fun summarise() {
        for (i in 0 until N) if (edge[i] != OFF_ROAD) {
            lat[i] = roads.latitude(edge[i], s[i]); lon[i] = roads.longitude(edge[i], s[i])
        }
        val my = Math.toRadians(1.0) * R
        val mx = my * cos(Math.toRadians(lat[0]))
        fun distance(i: Int, la: Double, lo: Double) = hypot((lat[i] - la) * my, (lon[i] - lo) * mx)
        var center = 0
        var mass = -1.0
        for (c in 0 until N step N / CENTERS) {
            var m = 0.0
            for (i in 0 until N) if (distance(i, lat[c], lon[c]) < CLUSTER_M) m += weight[i]
            if (m > mass) { mass = m; center = c }
        }
        val cLat = lat[center]; val cLon = lon[center]
        var la = 0.0; var lo = 0.0; var x = 0.0; var y = 0.0; var road = 0.0
        for (i in 0 until N) if (distance(i, cLat, cLon) < CLUSTER_M) {
            val w = weight[i]
            la += w * lat[i]; lo += w * lon[i]
            val h = Math.toRadians(heading + correction[i])
            x += w * sin(h); y += w * cos(h)
            if (edge[i] != OFF_ROAD) road += w
        }
        la /= mass; lo /= mass
        val h = Math.toDegrees(kotlin.math.atan2(x, y))
        val onRoad = road > mass / 2
        if (onRoad) {
            // The average of guesses on a bend or at a junction lies beside the road: use the road point nearest to it.
            var best = Double.MAX_VALUE
            for (i in 0 until N) if (edge[i] != OFF_ROAD && weight[i] > 0) {
                val d = distance(i, la, lo)
                if (d < best) { best = d; center = i }
            }
            la = lat[center]; lo = lon[center]
        }
        match = Match(la, lo, (h + 360) % 360, onRoad, mass.coerceIn(0.0, 1.0))
    }

    private fun wrap(degrees: Double): Double {
        var x = degrees % 360
        if (x > 180) x -= 360 else if (x < -180) x += 360
        return x
    }

    companion object {
        private const val N = 600
        private const val CENTERS = 30
        private const val OFF_ROAD = -1
        private const val R = DeadReckoningEngine.EARTH_RADIUS_M
        const val STEP_M = 1.0
        private const val START_POSITION_M = 12.0
        private const val START_HEADING_DEG = 12.0
        private const val START_BAD_HEADING_DEG = 45.0
        /** How far the car's heading normally is from the drawn road (lanes, bends drawn as corners). */
        private const val ROAD_HEADING_DEG = 10.0
        /** Heading errors stay alike over about this distance, so more metres are not more evidence. */
        private const val CORRELATION_M = 15.0
        private const val MAX_COST = 5.0
        private const val OFF_ROAD_COST = 0.6
        private const val WRONG_WAY_COST = 0.7
        private const val HEADING_PULL_M = 150.0
        private const val DISTANCE_NOISE = 0.12
        private const val HEADING_NOISE_DEG = 0.08
        private const val CLUSTER_M = 20.0
    }
}
