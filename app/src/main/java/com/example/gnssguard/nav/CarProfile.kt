package com.example.gnssguard.nav

/**
 * Where a car keeps the signals the app needs on its CAN bus, read from a small JSON file (format: AI_CAR_SETUP.md).
 * Only the speed is required. [parse] throws [IllegalArgumentException] with a text for the user when a file is wrong.
 */
class CarProfile(
    val name: String,
    val verified: Boolean,
    val bitrate: Int,
    val hondaChecksum: Boolean,
    val speed: Signal,
    /** Raw speed to m/s. */
    private val speedUnit: Double,
    val yaw: Signal?,
    /** Raw yaw rate to deg/s clockwise. */
    private val yawUnit: Double,
    val yawStopBias: Double,
    val yawMovingOffset: Double,
    val wheels: List<Signal>,
    val wheelStoppedValue: Long,
    val reverse: Signal?,
    val reverseValues: Set<Long>
) {
    class Signal(
        val id: Int, private val start: Int, private val length: Int, private val big: Boolean, private val signed: Boolean,
        private val scale: Double = 1.0, private val offset: Double = 0.0
    ) {
        private val lastByte = if (big) (start / 8 * 8 + 7 - start % 8 + length - 1) / 8 else (start + length - 1) / 8

        init {
            require(id in 0..0x1FFFFFFF) { "wrong ID" }
            require(length in 1..32 && start in 0..63 && lastByte < 8) { "bits outside the frame in 0x%X".format(id) }
            require(scale != 0.0 && scale.isFinite() && offset.isFinite()) { "wrong scale in 0x%X".format(id) }
        }

        fun fits(len: Int) = lastByte < len

        /** The number as it is in the frame. Call only if [fits]. */
        fun raw(d: ByteArray, off: Int): Long {
            var all = 0L
            val shift: Int
            if (big) {
                for (i in 0..lastByte) all = (all shl 8) or (d[off + i].toLong() and 0xFF)
                shift = (lastByte + 1) * 8 - (start / 8 * 8 + 7 - start % 8) - length
            } else {
                for (i in lastByte downTo 0) all = (all shl 8) or (d[off + i].toLong() and 0xFF)
                shift = start
            }
            val v = (all ushr shift) and ((1L shl length) - 1)
            return if (signed && v >= (1L shl (length - 1))) v - (1L shl length) else v
        }

        fun value(d: ByteArray, off: Int) = raw(d, off) * scale + offset
    }

    fun speedMps(d: ByteArray, off: Int) = speed.value(d, off) * speedUnit

    fun yawDegPerSecCw(d: ByteArray, off: Int) = yaw!!.value(d, off) * yawUnit

    companion object {
        fun parse(json: String): CarProfile {
            val root = try { MiniJson(json).read() } catch (e: RuntimeException) { throw IllegalArgumentException("not a valid JSON file") }
            val p = Node(root as? Map<*, *> ?: throw IllegalArgumentException("not a car profile"), "profile")
            require(p.number("format") == 1.0) { "unknown profile format" }
            val speed = p.node("speed") ?: throw IllegalArgumentException("speed is missing")
            val yaw = p.node("yaw")
            val wheels = p.node("wheels")
            val reverse = p.node("reverse")
            val checksum = p.text("checksum", "none")
            require(checksum == "honda" || checksum == "none") { "unknown checksum" }
            val bitrate = p.number("bitrate", 500_000.0).toInt()
            require(bitrate in setOf(125_000, 250_000, 500_000, 1_000_000)) { "unknown bitrate" }
            return CarProfile(
                name = p.text("name"),
                verified = p.text("status", "experimental") == "verified",
                bitrate = bitrate,
                hondaChecksum = checksum == "honda",
                speed = speed.signal(),
                speedUnit = when (speed.text("unit", "km/h")) {
                    "km/h" -> 1 / 3.6
                    "mph" -> 0.44704
                    "m/s" -> 1.0
                    else -> throw IllegalArgumentException("unknown speed unit")
                },
                yaw = yaw?.signal(),
                yawUnit = if (yaw == null) 1.0 else when (yaw.text("unit", "deg/s")) {
                    "deg/s" -> 1.0
                    "rad/s" -> Math.toDegrees(1.0)
                    else -> throw IllegalArgumentException("unknown yaw unit")
                } * when (yaw.text("positive")) {
                    "right" -> 1.0
                    "left" -> -1.0
                    else -> throw IllegalArgumentException("yaw: positive must be right or left")
                },
                yawStopBias = yaw?.number("stopBias", 0.0) ?: 0.0,
                yawMovingOffset = yaw?.number("movingOffset", 0.0) ?: 0.0,
                wheels = wheels?.list("fields")?.map { f ->
                    Node(f as? Map<*, *> ?: throw IllegalArgumentException("wheels: wrong fields"), "wheels").signal(wheels)
                }?.also { require(it.isNotEmpty()) { "wheels: no fields" } } ?: emptyList(),
                wheelStoppedValue = wheels?.number("stoppedValue", 0.0)?.toLong() ?: 0L,
                reverse = reverse?.signal(),
                reverseValues = reverse?.list("equals")?.map { (it as? Double ?: throw IllegalArgumentException("reverse: wrong values")).toLong() }?.toSet() ?: emptySet()
            )
        }
    }

    private class Node(private val m: Map<*, *>, private val where: String) {
        fun node(key: String) = m[key]?.let { Node(it as? Map<*, *> ?: bad(key), key) }
        fun list(key: String) = m[key] as? List<*> ?: bad(key)
        fun number(key: String, default: Double? = null) = if (key !in m) default ?: bad(key) else m[key] as? Double ?: bad(key)
        fun text(key: String, default: String? = null) = if (key !in m) default ?: bad(key) else m[key] as? String ?: bad(key)
        private fun flag(key: String) = if (key !in m) false else m[key] as? Boolean ?: bad(key)

        fun signal(shared: Node = this) = Signal(
            id = shared.text("id").let { if (it.startsWith("0x", true)) it.drop(2).toIntOrNull(16) else null } ?: bad("id"),
            start = number("start").toInt(), length = number("length").toInt(),
            big = when (shared.text("order", "big")) { "big" -> true; "little" -> false; else -> bad("order") },
            signed = shared.flag("signed"), scale = number("scale", 1.0), offset = number("offset", 0.0)
        )

        private fun bad(key: String): Nothing = throw IllegalArgumentException("$where: \"$key\" is missing or wrong")
    }
}

/** Just enough JSON for a profile: Android's own parser does not exist in the JVM tests. Numbers are Double. */
private class MiniJson(private val s: String) {
    private var i = 0

    fun read(): Any? = value(0).also { space(); check(i == s.length) }

    private fun space() { while (i < s.length && (s[i].isWhitespace() || s[i] == '\uFEFF')) i++ }
    private fun next(c: Char): Boolean { space(); return (s[i] == c).also { if (it) i++ } }

    private fun more(end: Char): Boolean { if (next(',')) return true; check(next(end)); return false }

    private fun value(depth: Int): Any? {
        check(depth < 20)
        space()
        return when (s[i]) {
            '{' -> {
                i++
                val m = LinkedHashMap<String, Any?>()
                if (!next('}')) do { space(); val k = string(); check(next(':')); m[k] = value(depth + 1) } while (more('}'))
                m
            }
            '[' -> {
                i++
                val l = ArrayList<Any?>()
                if (!next(']')) do l += value(depth + 1) while (more(']'))
                l
            }
            '"' -> string()
            else -> {
                val from = i
                while (i < s.length && s[i] !in ",]}" && !s[i].isWhitespace()) i++
                when (val word = s.substring(from, i)) { "true" -> true; "false" -> false; "null" -> null; else -> word.toDouble() }
            }
        }
    }

    private fun string(): String {
        check(s[i++] == '"')
        val out = StringBuilder()
        while (s[i] != '"') {
            var c = s[i++]
            if (c == '\\') c = when (val e = s[i++]) {
                'n' -> '\n'; 't' -> '\t'; 'r' -> '\r'; 'b' -> '\b'; 'f' -> '\u000C'
                'u' -> s.substring(i, i + 4).toInt(16).toChar().also { i += 4 }
                else -> e
            }
            out.append(c)
        }
        i++
        return out.toString()
    }
}
