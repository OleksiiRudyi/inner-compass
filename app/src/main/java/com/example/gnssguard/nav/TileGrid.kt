package com.example.gnssguard.nav

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.pow

/**
 * Which OSM tiles a rotated map view needs. Pure Kotlin.
 *
 * Tiles are 256 px, tiny on a dense phone screen, so a lower tile zoom is drawn enlarged ([scale]):
 * readable labels and far fewer tiles. The number of tiles on screen must stay well below
 * [OsmTileCache.MEMORY_TILES], otherwise tiles evict each other while drawing and the map flickers.
 */
class TileGrid(width: Int, height: Int, density: Float, zoom: Double, centerX: Double, centerY: Double, bearingUp: Double) {

    val tileZoom: Int = floor(zoom - log2(density / 1.5).coerceAtLeast(0.0)).toInt().coerceIn(MIN_TILE_ZOOM, MAX_TILE_ZOOM)
    /** Screen pixels per tile pixel. */
    val scale: Double = 2.0.pow(zoom - tileZoom)

    class Tile(val x: Int, val y: Int, /** Top-left corner relative to the view centre, before rotation, screen px. */ val left: Double, val top: Double)

    val tileSize: Double = WebMercator.TILE_SIZE * scale
    val tiles: List<Tile>

    init {
        val n = 1 shl tileZoom
        val cx = centerX * n
        val cy = centerY * n
        val radius = hypot(width.toDouble(), height.toDouble()) / 2 / tileSize
        val halfDiagonal = tileSize * 0.7072
        val found = ArrayList<Tile>()
        for (tx in floor(cx - radius).toInt()..floor(cx + radius).toInt()) {
            for (ty in floor(cy - radius).toInt()..floor(cy + radius).toInt()) {
                val left = (tx - cx) * tileSize
                val top = (ty - cy) * tileSize
                // Tile centre on the screen, with the map turned so that bearingUp points up.
                val (sx, sy) = WebMercator.rotate(left + tileSize / 2, top + tileSize / 2, -bearingUp)
                if (abs(sx) < width / 2.0 + halfDiagonal && abs(sy) < height / 2.0 + halfDiagonal) found += Tile(tx, ty, left, top)
            }
        }
        tiles = found
    }

    /** A square of a tile image, in its own pixels. */
    class Part(val left: Int, val top: Int, val size: Int)

    companion object {
        /** Where tile ([x], [y]) lies in the image of the tile [levels] zoom levels above it. */
        fun partOfParent(x: Int, y: Int, levels: Int, imageSize: Int): Part {
            val size = imageSize shr levels
            val mask = (1 shl levels) - 1
            return Part((x and mask) * size, (y and mask) * size, size)
        }

        const val MIN_TILE_ZOOM = 1
        const val MAX_TILE_ZOOM = 19
    }
}
