package com.example.gnssguard.nav

import org.junit.Assert.assertEquals
import org.junit.Test

class MapHeadingTest {

    private fun heading(degrees: Double, northUp: Boolean = false) = MapHeading().apply {
        set(degrees)
        if (northUp) northness = toggleNorth()
    }

    @Test
    fun `direction of travel is up by default`() {
        val h = heading(250.0)
        assertEquals(250.0, h.up, 1e-9)
        assertEquals(0.0, h.arrow, 1e-9)
    }

    @Test
    fun `compass turns the map to north and back without changing the direction of travel`() {
        val h = heading(250.0, northUp = true)
        assertEquals(0.0, h.up, 1e-9)
        assertEquals(250.0, h.arrow, 1e-9)
        assertEquals(250.0, h.travel, 1e-9)
        h.northness = h.toggleNorth()
        assertEquals(250.0, h.up, 1e-9)
        assertEquals(250.0, h.travel, 1e-9)
    }

    @Test
    fun `map turns to north the short way`() {
        val h = heading(300.0)
        h.toggleNorth()
        h.northness = 0.5
        assertEquals(330.0, h.up, 1e-9)
    }

    @Test
    fun `map stays north up while the car turns`() {
        val h = heading(170.0, northUp = true)
        h.carTurned(30.0)
        assertEquals(0.0, h.up, 1e-9)
        assertEquals(200.0, h.travel, 1e-9)
    }

    @Test
    fun `turning on the screen turns the map, or the arrow when north is up`() {
        val map = heading(10.0)
        map.turnOnScreen(15.0)
        assertEquals(355.0, map.travel, 1e-9)
        val arrow = heading(350.0, northUp = true)
        arrow.turnOnScreen(15.0)
        assertEquals(5.0, arrow.travel, 1e-9)
        assertEquals(0.0, arrow.up, 1e-9)
    }
}
