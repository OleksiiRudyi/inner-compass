package com.example.gnssguard.nav

import java.io.InputStream
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.floor

/** One square of the road map, as stored in assets/roads by tools/roads/build_ukraine.py. Coordinates in microdegrees. */
class RoadTile(
    val key: Key,
    /** Junction numbers, the same in all tiles. */
    val from: IntArray,
    val to: IntArray,
    val flags: ByteArray,
    /** Index of every road's first point, plus the total number of points at the end. */
    val firstPoint: IntArray,
    val lat: IntArray,
    val lon: IntArray
) {
    data class Key(val row: Int, val column: Int) {
        val fileName get() = "${row}_$column.bin"
    }

    companion object {
        const val LAT = 250_000 // about 28 km
        const val LON = 375_000 // about 27 km in Ukraine
        private const val MAGIC = 0x52443032 // "RD02"

        /** Reads and closes [input] (gzip). */
        fun read(key: Key, input: InputStream): RoadTile {
            val b = GZIPInputStream(input, 1 shl 16).use { it.readBytes() }
            var p = 0
            fun int(): Int { var v = 0; repeat(4) { v = (v shl 8) or (b[p++].toInt() and 255) }; return v }
            fun varint(): Int {
                var v = 0
                var shift = 0
                while (true) {
                    val x = b[p++].toInt()
                    v = v or ((x and 127) shl shift)
                    if (x >= 0) return v
                    shift += 7
                }
            }
            fun signed(): Int { val v = varint(); return (v ushr 1) xor -(v and 1) }

            require(int() == MAGIC) { "not a road tile" }
            val n = int()
            val flags = b.copyOfRange(p, p + n)
            p += n
            val first = IntArray(n + 1)
            for (e in 0 until n) first[e + 1] = first[e] + varint()
            val from = IntArray(n)
            var last = 0
            // First junctions refer to the last junction of the road before, which is in the next column: finish below.
            for (e in 0 until n) from[e] = signed()
            val to = IntArray(n)
            for (e in 0 until n) { from[e] += last; to[e] = from[e] + signed(); last = to[e] }
            val lat = IntArray(first[n])
            var v = key.row * LAT
            for (i in lat.indices) { v += signed(); lat[i] = v }
            val lon = IntArray(first[n])
            v = key.column * LON
            for (i in lon.indices) { v += signed(); lon[i] = v }
            return RoadTile(key, from, to, flags, first, lat, lon)
        }
    }
}

/**
 * The road map of a whole country in squares, of which only the one with the car and its eight neighbours are in memory:
 * all of Ukraine at once would take about half a gigabyte. [open] returns a square's file, or null if there is none.
 */
class RoadTiles(private val open: (String) -> InputStream?) {

    /** Roads of the square [center] and its neighbours, or null if the map has none there. Takes up to a few seconds. */
    fun load(center: RoadTile.Key): RoadGraph? {
        val tiles = ArrayList<RoadTile>()
        for (r in center.row - 1..center.row + 1) for (c in center.column - 1..center.column + 1) {
            val key = RoadTile.Key(r, c)
            open(key.fileName)?.let { tiles += RoadTile.read(key, it) }
        }
        return if (tiles.sumOf { it.from.size } == 0) null else RoadGraph.join(tiles)
    }

    companion object {
        /** How far from the middle of the loaded centre square the car may go, in squares; its edge is at 0.5. */
        private const val KEEP = 0.7

        /**
         * The square to have in the centre for a car at this place. Stays with [current] a little past its edge, so
         * driving along an edge does not load again and again; there are still some 20 km of roads ahead then.
         */
        fun center(latitude: Double, longitude: Double, current: RoadTile.Key?): RoadTile.Key {
            val r = latitude * 1e6 / RoadTile.LAT
            val c = longitude * 1e6 / RoadTile.LON
            if (current != null && abs(r - current.row - 0.5) < KEEP && abs(c - current.column - 0.5) < KEEP) return current
            return RoadTile.Key(floor(r).toInt(), floor(c).toInt())
        }
    }
}
