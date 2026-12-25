package com.example.gnssguard.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TileGridTest {
    /** v0.6.0 needed about 140 tiles with room for 96: the map flickered and kept reloading. */
    @Test fun aFullScreenNeverNeedsMoreThanHalfTheCache() {
        for ((w, h) in listOf(1080 to 2340, 2340 to 1080)) for (z in 30..200) for (b in 0 until 360 step 15) {
            val n = TileGrid(w, h, 3f, z / 10.0, WebMercator.x(30.52), WebMercator.y(50.45), b.toDouble()).tiles.size
            assertTrue("$w x $h zoom ${z / 10.0} bearing $b: $n tiles", n in 1..OsmTileCache.MEMORY_TILES / 2)
        }
    }

    /** Every screen corner is covered by some tile, at any bearing. */
    @Test fun cornersAreCovered() {
        for (b in 0 until 360 step 7) {
            val g = TileGrid(1080, 2340, 3f, 18.4, WebMercator.x(30.52), WebMercator.y(50.45), b.toDouble())
            for (sx in listOf(-540.0, 540.0)) for (sy in listOf(-1170.0, 1170.0)) {
                val (mx, my) = WebMercator.rotate(sx, sy, b.toDouble())
                assertTrue(g.tiles.any { mx >= it.left && mx <= it.left + g.tileSize && my >= it.top && my <= it.top + g.tileSize })
            }
        }
    }

    @Test fun standInShowsTheSamePlaceFromAbove() {
        val part = TileGrid.partOfParent(x = 7, y = 9, levels = 2, imageSize = 256) // parent 1/2, column 3, row 1
        assertEquals(listOf(192, 64, 64), listOf(part.left, part.top, part.size))
    }
}
