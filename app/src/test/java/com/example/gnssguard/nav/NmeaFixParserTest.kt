package com.example.gnssguard.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NmeaFixParserTest {
    private fun nmea(body: String) = "$" + body + "*%02X\r\n".format(body.fold(0) { a, c -> a xor c.code })
    private val gga = nmea("GNGGA,120000.00,5027.00600,N,03031.40400,E,1,12,0.6,180.5,M,25.0,M,,")
    private val rmc = nmea("GNRMC,120000.00,A,5027.00600,N,03031.40400,E,19.438,332.6,251226,,,A")

    @Test fun joinsPositionAndSpeedOfOneEpoch() {
        for (order in listOf(listOf(gga, rmc), listOf(rmc, gga))) {
            val p = NmeaFixParser()
            assertNull(p.add(order[0], 1000, 5))
            val fix = p.add(order[1], 1010, 6)!!
            assertEquals(50.4501, fix.latitude, 1e-6)
            assertEquals(30.5234, fix.longitude, 1e-6)
            assertEquals(10.0, fix.speedMps!!, 0.001)
            assertEquals(332.6, fix.bearingDegrees!!, 0.0)
            assertEquals(12, fix.satellites)
            assertEquals(1000L, fix.wallTimeMillis)
            assertEquals(ReceiverFix.HEADER.split(',').size, fix.toCsv().split(',').size)
        }
    }

    @Test fun oneSentenceTypeAloneStillGivesFixes() {
        val p = NmeaFixParser()
        assertNull(p.add(gga, 1, 1))
        assertNull(p.add(gga, 1, 1))
        assertNotNull(p.add(nmea("GPGGA,120001.00,5027.00600,N,03031.40400,E,1,12,0.6,180.5,M,25.0,M,,"), 2, 2))
    }

    @Test fun ignoresNoFixBadChecksumAndOtherSentences() {
        val p = NmeaFixParser()
        val next = nmea("GNGGA,120002.00,5027.00600,N,03031.40400,E,1,12,0.6,180.5,M,25.0,M,,")
        for (s in listOf(
            nmea("GNGGA,120000.00,,,,,0,00,99.9,,M,,M,,"), nmea("GNRMC,120000.00,V,,,,,,,251226,,,N"),
            gga.replace("5027", "5028"), nmea("GPGSV,3,1,11,01,02,03,04"), "", "$", "garbage"
        )) assertNull(p.add(s, 1, 1))
        assertNull(p.add(next, 1, 1)) // nothing was kept from the bad ones
    }

    @Test fun southAndWestAreNegative() {
        val p = NmeaFixParser()
        p.add(nmea("GPGGA,1,1203.0000,S,07702.4000,W,1,8,1.0,150,M,,M,,"), 1, 1)
        val fix = p.add(nmea("GPRMC,1,A,1203.0000,S,07702.4000,W,0.0,,251226,,,A"), 1, 1)!!
        assertEquals(-12.05, fix.latitude, 1e-9)
        assertEquals(-77.04, fix.longitude, 1e-9)
        assertNull(fix.bearingDegrees)
    }
}
