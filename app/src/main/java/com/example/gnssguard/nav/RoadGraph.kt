package com.example.gnssguard.nav

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot

/**
 * Drivable roads (OpenStreetMap, from main streets to courtyard driveways) as a graph, joined
 * from squares of the map ([RoadTiles]). Flat arrays, because the squares around a city have some 300 000 road pieces.
 *
 * An edge is a piece of road between two junctions; "s" is the distance in metres from its first point.
 * Roads that only cross on the map (bridges, tunnels) share no node, so one cannot turn between them.
 */
class RoadGraph private constructor(
    private val from: IntArray,
    private val to: IntArray,
    private val flags: ByteArray,
    private val firstPoint: IntArray,
    private val lat: IntArray,
    private val lon: IntArray,
    /** Distance of every point from the start of its edge. */
    private val along: FloatArray,
    nodeCount: Int,
    private val tiles: List<RoadTile.Key>,
    /** First edge of each of the [tiles], plus the number of edges at the end. */
    private val firstEdge: IntArray
) {
    val edgeCount: Int get() = from.size

    // Edges at each node: value = edge * 2 + (1 if the node is the end of the edge).
    private val nodeStart = IntArray(nodeCount + 1)
    private val nodeEdges = IntArray(from.size * 2)

    // Grid of cells listing the edges that touch them.
    private val minLat = lat.min()
    private val minLon = lon.min()
    private val rows = (lat.max() - minLat) / CELL_LAT + 1
    private val cols = (lon.max() - minLon) / CELL_LON + 1
    private val cellStart = IntArray(rows * cols + 1)
    private val cellEdges: IntArray

    init {
        for (e in from.indices) { nodeStart[from[e] + 1]++; nodeStart[to[e] + 1]++ }
        for (n in 0 until nodeCount) nodeStart[n + 1] += nodeStart[n]
        val fill = nodeStart.copyOf()
        for (e in from.indices) { nodeEdges[fill[from[e]]++] = e * 2; nodeEdges[fill[to[e]]++] = e * 2 + 1 }

        for (e in from.indices) cellsOf(e) { cellStart[it + 1]++ }
        for (c in 0 until rows * cols) cellStart[c + 1] += cellStart[c]
        cellEdges = IntArray(cellStart.last())
        val next = cellStart.copyOf()
        for (e in from.indices) cellsOf(e) { cellEdges[next[it]++] = e }
    }

    private inline fun cellsOf(edge: Int, use: (Int) -> Unit) {
        var r0 = Int.MAX_VALUE; var r1 = 0; var c0 = Int.MAX_VALUE; var c1 = 0
        for (i in firstPoint[edge] until firstPoint[edge + 1]) {
            val r = (lat[i] - minLat) / CELL_LAT
            val c = (lon[i] - minLon) / CELL_LON
            r0 = minOf(r0, r); r1 = maxOf(r1, r); c0 = minOf(c0, c); c1 = maxOf(c1, c)
        }
        for (r in r0..r1) for (c in c0..c1) use(r * cols + c)
    }

    /** True inside the area of the road map, away from its edge. */
    fun covers(latitude: Double, longitude: Double): Boolean {
        val r = ((latitude * 1e6 - minLat) / CELL_LAT).toInt()
        val c = ((longitude * 1e6 - minLon) / CELL_LON).toInt()
        if (r !in 0 until rows || c !in 0 until cols) return false
        // Roads that leave the area stick out of it, so ask for roads nearby (within about 1 km).
        for (y in maxOf(0, r - 4)..minOf(rows - 1, r + 4)) for (x in maxOf(0, c - 4)..minOf(cols - 1, c + 4)) {
            if (cellStart[y * cols + x + 1] > cellStart[y * cols + x]) return true
        }
        return false
    }

    /** The number that [edge] of this graph has in [other], or -1 if its square of the map is not loaded there. */
    fun edgeIn(other: RoadGraph, edge: Int): Int {
        val here = tiles.indices.first { edge < firstEdge[it + 1] }
        val there = other.tiles.indexOf(tiles[here])
        return if (there < 0) -1 else other.firstEdge[there] + edge - firstEdge[here]
    }

    fun length(edge: Int): Double = along[firstPoint[edge + 1] - 1].toDouble()

    /** 0 main street, 1 residential, 2 service / courtyard, 3 track. */
    fun roadClass(edge: Int): Int = flags[edge].toInt() and 3

    /** True if driving towards increasing s ([forward]) or against it is forbidden (one-way street). */
    fun isWrongWay(edge: Int, forward: Boolean): Boolean = flags[edge].toInt() and (if (forward) 4 else 8) != 0

    fun node(edge: Int, atEnd: Boolean): Int = if (atEnd) to[edge] else from[edge]
    fun degree(node: Int): Int = nodeStart[node + 1] - nodeStart[node]
    /** The [k]-th edge at [node], as edge * 2 + (1 if the node is the end of that edge). */
    fun edgeAt(node: Int, k: Int): Int = nodeEdges[nodeStart[node] + k]

    /** Point index i such that s lies between points i and i + 1. */
    private fun piece(edge: Int, s: Double): Int {
        var i = firstPoint[edge]
        val last = firstPoint[edge + 1] - 2
        while (i < last && along[i + 1] < s) i++
        return i
    }

    fun latitude(edge: Int, s: Double): Double = interpolate(lat, edge, s)
    fun longitude(edge: Int, s: Double): Double = interpolate(lon, edge, s)

    private fun interpolate(values: IntArray, edge: Int, s: Double): Double {
        val i = piece(edge, s)
        val length = along[i + 1] - along[i]
        val u = if (length > 0) ((s - along[i]) / length).coerceIn(0.0, 1.0) else 0.0
        return (values[i] + u * (values[i + 1] - values[i])) / 1e6
    }

    /** Bearing of the road at [s] towards increasing s, degrees clockwise from north. */
    fun bearing(edge: Int, s: Double): Double {
        val i = piece(edge, s)
        val east = (lon[i + 1] - lon[i]) * cos(Math.toRadians(lat[i] / 1e6))
        return Math.toDegrees(atan2(east, (lat[i + 1] - lat[i]).toDouble()))
    }

    /** Calls [found] (edge, s, distance) for every road within [radius] metres (at most about 150) of the point. */
    fun near(latitude: Double, longitude: Double, radius: Double, found: (Int, Double, Double) -> Unit) {
        val y = latitude * 1e6
        val x = longitude * 1e6
        val my = METERS_PER_MICRODEGREE
        val mx = my * cos(Math.toRadians(latitude))
        val r0 = floor((y - radius / my - minLat) / CELL_LAT).toInt().coerceAtLeast(0)
        val r1 = floor((y + radius / my - minLat) / CELL_LAT).toInt().coerceAtMost(rows - 1)
        val c0 = floor((x - radius / mx - minLon) / CELL_LON).toInt().coerceAtLeast(0)
        val c1 = floor((x + radius / mx - minLon) / CELL_LON).toInt().coerceAtMost(cols - 1)
        val seen = HashSet<Int>()
        for (r in r0..r1) for (c in c0..c1) for (k in cellStart[r * cols + c] until cellStart[r * cols + c + 1]) {
            val e = cellEdges[k]
            if ((r1 > r0 || c1 > c0) && !seen.add(e)) continue
            var best = Double.MAX_VALUE
            var bestS = 0.0
            for (i in firstPoint[e] until firstPoint[e + 1] - 1) {
                val ax = (lon[i] - x) * mx; val ay = (lat[i] - y) * my
                val dx = (lon[i + 1] - lon[i]) * mx; val dy = (lat[i + 1] - lat[i]) * my
                val n = dx * dx + dy * dy
                val u = if (n > 0) (-(ax * dx + ay * dy) / n).coerceIn(0.0, 1.0) else 0.0
                val d = hypot(ax + u * dx, ay + u * dy)
                if (d < best) { best = d; bestS = along[i] + u * (along[i + 1] - along[i]) }
            }
            if (best <= radius) found(e, bestS, best)
        }
    }

    companion object {
        private const val CELL_LAT = 2000 // microdegrees, about 220 m
        private const val CELL_LON = 3000
        private val METERS_PER_MICRODEGREE = Math.toRadians(1e-6) * DeadReckoningEngine.EARTH_RADIUS_M

        /** Joins squares of the road map into one graph; roads meet where their junction numbers are the same. */
        fun join(tiles: List<RoadTile>): RoadGraph {
            val edges = tiles.sumOf { it.from.size }
            val points = tiles.sumOf { it.lat.size }
            // Junction numbers of the whole country -> 0, 1, 2...
            val all = IntArray(edges * 2)
            var k = 0
            for (t in tiles) { t.from.copyInto(all, k); k += t.from.size; t.to.copyInto(all, k); k += t.to.size }
            all.sort()
            var nodes = 0
            for (i in all.indices) if (i == 0 || all[i] != all[i - 1]) all[nodes++] = all[i]

            val from = IntArray(edges); val to = IntArray(edges); val flags = ByteArray(edges)
            val first = IntArray(edges + 1)
            val lat = IntArray(points); val lon = IntArray(points); val along = FloatArray(points)
            val firstEdge = IntArray(tiles.size + 1)
            var e = 0
            var p = 0
            for ((n, t) in tiles.withIndex()) {
                t.flags.copyInto(flags, e); t.lat.copyInto(lat, p); t.lon.copyInto(lon, p)
                for (i in t.from.indices) {
                    from[e] = all.binarySearch(t.from[i], 0, nodes)
                    to[e] = all.binarySearch(t.to[i], 0, nodes)
                    first[e] = p + t.firstPoint[i]
                    for (q in first[e] + 1 until p + t.firstPoint[i + 1]) along[q] = along[q - 1] + (hypot(
                        (lat[q] - lat[q - 1]).toDouble(), (lon[q] - lon[q - 1]) * cos(Math.toRadians(lat[q] / 1e6))
                    ) * METERS_PER_MICRODEGREE).toFloat()
                    e++
                }
                p += t.lat.size
                firstEdge[n + 1] = e
            }
            first[edges] = p
            return RoadGraph(from, to, flags, first, lat, lon, along, nodes, tiles.map { it.key }, firstEdge)
        }
    }
}
