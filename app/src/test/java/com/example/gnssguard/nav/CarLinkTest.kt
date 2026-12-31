package com.example.gnssguard.nav

import com.example.gnssguard.nav.can.CarLink
import com.example.gnssguard.nav.can.GsUsbCanReader.State
import org.junit.Assert.assertEquals
import org.junit.Test

class CarLinkTest {

    @Test
    fun `green only while car data arrives`() {
        assertEquals(CarLink.Level.OK, CarLink.of(State.Running(1480, 0)).level)
        assertEquals(CarLink.Level.ATTENTION, CarLink.of(State.Running(0, 12)).level)
        assertEquals(CarLink.Level.ATTENTION, CarLink.of(State.WaitingForPermission).level)
        assertEquals(CarLink.Level.ATTENTION, CarLink.of(State.PermissionDenied).level)
        assertEquals(CarLink.Level.ATTENTION, CarLink.of(State.Failed("cannot open adapter")).level)
        assertEquals(CarLink.Level.OFF, CarLink.of(State.NoAdapter).level)
    }
}
