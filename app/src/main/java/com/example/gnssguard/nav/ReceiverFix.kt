package com.example.gnssguard.nav

import java.time.Instant
import java.util.Locale

/**
 * A position computed by the GNSS chip itself, taken from its NMEA output.
 * The mock location only replaces Android's location providers, so this is the way to see the real
 * GPS position while Google Maps follows the app. It is still GPS: under spoofing it is spoofed too.
 */
data class ReceiverFix(
    /** Phone clocks at the moment the sentence arrived. */
    val wallTimeMillis: Long,
    val elapsedRealtimeNanos: Long,
    /** Receiver UTC time of day, hhmmss.sss as sent. */
    val utcTime: String,
    val latitude: Double,
    val longitude: Double,
    val altitudeMeters: Double? = null,
    /** GGA quality: 1 GPS, 2 differential, 4/5 RTK, 6 estimated. */
    val quality: Int? = null,
    val satellites: Int? = null,
    val hdop: Double? = null,
    val speedMps: Double? = null,
    val bearingDegrees: Double? = null
) {
    fun toCsv(): String = listOf(
        Instant.ofEpochMilli(wallTimeMillis).toString(), elapsedRealtimeNanos.toString(), utcTime,
        String.format(Locale.US, "%.7f", latitude), String.format(Locale.US, "%.7f", longitude),
        altitudeMeters, quality, satellites, hdop,
        speedMps?.let { String.format(Locale.US, "%.2f", it) }, bearingDegrees
    ).joinToString(",") { it?.toString().orEmpty() }

    companion object {
        const val HEADER = "timestamp,elapsedRealtimeNanos,utcTime,latitude,longitude,altitude,quality,satellites,hdop,speed,bearing"
    }
}

/**
 * Joins the GGA (position, quality) and RMC (speed, course) sentences of one epoch into a [ReceiverFix].
 * Sentences without a valid fix or with a wrong checksum are ignored. Not thread-safe.
 */
class NmeaFixParser {
    private var pending: ReceiverFix? = null
    private var pendingType = ""

    /** Returns a finished fix: when both sentences of an epoch are in, or when the next epoch starts. */
    fun add(sentence: String, wallTimeMillis: Long, elapsedRealtimeNanos: Long): ReceiverFix? {
        val f = fields(sentence) ?: return null
        val type = f[0].takeLast(3)
        val fix = when (type) {
            "GGA" -> gga(f, wallTimeMillis, elapsedRealtimeNanos)
            "RMC" -> rmc(f, wallTimeMillis, elapsedRealtimeNanos)
            else -> null
        } ?: return null
        val previous = pending
        if (previous != null && previous.utcTime == fix.utcTime && pendingType != type) {
            pending = null
            val gga = if (type == "GGA") fix else previous
            val rmc = if (type == "GGA") previous else fix
            return gga.copy(
                wallTimeMillis = previous.wallTimeMillis, elapsedRealtimeNanos = previous.elapsedRealtimeNanos,
                speedMps = rmc.speedMps, bearingDegrees = rmc.bearingDegrees
            )
        }
        pending = fix
        pendingType = type
        // The same sentence repeated for one epoch (another talker) is not a new fix.
        return previous?.takeIf { it.utcTime != fix.utcTime }
    }

    private fun gga(f: List<String>, wall: Long, elapsed: Long): ReceiverFix? {
        if (f.size < 10) return null
        val quality = f[6].toIntOrNull() ?: return null
        if (quality == 0) return null
        return ReceiverFix(
            wall, elapsed, f[1], degrees(f[2], f[3]) ?: return null, degrees(f[4], f[5]) ?: return null,
            altitudeMeters = f[9].toDoubleOrNull(), quality = quality,
            satellites = f[7].toIntOrNull(), hdop = f[8].toDoubleOrNull()
        )
    }

    private fun rmc(f: List<String>, wall: Long, elapsed: Long): ReceiverFix? {
        if (f.size < 9 || f[2] != "A") return null
        return ReceiverFix(
            wall, elapsed, f[1], degrees(f[3], f[4]) ?: return null, degrees(f[5], f[6]) ?: return null,
            speedMps = f[7].toDoubleOrNull()?.times(KNOT), bearingDegrees = f[8].toDoubleOrNull()
        )
    }

    /** "5027.0060","N" (degrees and minutes) to signed degrees. */
    private fun degrees(value: String, hemisphere: String): Double? {
        val raw = value.toDoubleOrNull() ?: return null
        val whole = (raw / 100).toInt()
        val result = whole + (raw - whole * 100) / 60
        return when (hemisphere) { "N", "E" -> result; "S", "W" -> -result; else -> null }
    }

    private fun fields(sentence: String): List<String>? {
        val s = sentence.trim()
        val star = s.lastIndexOf('*')
        if (!s.startsWith("$") || star < 6 || star + 3 > s.length) return null
        val body = s.substring(1, star)
        val sum = body.fold(0) { acc, c -> acc xor c.code }
        if (s.substring(star + 1, star + 3).toIntOrNull(16) != sum) return null
        return body.split(',')
    }

    private companion object { const val KNOT = 1852.0 / 3600.0 }
}
