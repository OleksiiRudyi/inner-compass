package com.example.gnssguard.nav

import com.example.gnssguard.nav.can.CanFrameRing
import com.example.gnssguard.nav.can.CandumpFormat
import org.junit.Assert.assertEquals
import org.junit.Test

class CanRecordingTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    @Test fun candumpLineMatchesMacScriptFormat() {
        val sb = StringBuilder()
        // A recorded frame, with a made-up time
        CandumpFormat.appendLine(sb, 1_800_000_000_754_706_000L, 0x158, hex("000002F500000004"), 0, 8)
        assertEquals("(1800000000.754706) can0 158#000002F500000004\n", sb.toString())
        sb.setLength(0)
        CandumpFormat.appendLine(sb, 1_800_000_000_000_007_999L, 0x97, hex("0102"), 0, 2)
        assertEquals("(1800000000.000007) can0 097#0102\n", sb.toString())
        sb.setLength(0)
        CandumpFormat.appendLine(sb, 1_800_000_000_000_007_999L, 0x18DAF110, hex("01"), 0, 1)
        assertEquals("(1800000000.000007) can0 18DAF110#01\n", sb.toString())
    }

    @Test fun ringKeepsOrderAndDataFromPacketOffset() {
        val r = CanFrameRing(4)
        val packet = ByteArray(24)
        hex("02C002AE02C0203F").copyInto(packet, 12)
        r.put(0x158, packet, 12, 8, 100)
        r.put(0x097, hex("7FE0"), 0, 2, 200)
        val got = ArrayList<String>()
        val n = r.drain { id, d, off, len, t ->
            val sb = StringBuilder(); CandumpFormat.appendLine(sb, t, id, d, off, len); got += sb.toString()
        }
        assertEquals(2, n)
        assertEquals("(0.000000) can0 158#02C002AE02C0203F\n", got[0])
        assertEquals("(0.000000) can0 097#7FE0\n", got[1])
    }

    @Test fun ringDropsWhenFullInsteadOfBlocking() {
        val r = CanFrameRing(3)
        repeat(5) { r.put(0x158, ByteArray(8), 0, 8, it.toLong()) }
        assertEquals(2L, r.dropped)
        val times = ArrayList<Long>()
        r.drain { _, _, _, _, t -> times += t }
        assertEquals(listOf(0L, 1L, 2L), times)
        r.put(0x158, ByteArray(8), 0, 8, 9) // space again after draining
        r.drain { _, _, _, _, t -> times += t }
        assertEquals(9L, times.last())
    }
}
