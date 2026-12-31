package com.example.gnssguard.nav.can

/**
 * Fixed-size buffer between the USB reader thread (one producer) and the file writer
 * (one consumer). No allocation per frame. When full, new frames are dropped and counted,
 * so a slow storage write can never stall the USB reads.
 */
class CanFrameRing(val capacity: Int) {
    private val time = LongArray(capacity)
    private val id = IntArray(capacity)
    private val dlc = ByteArray(capacity)
    private val data = ByteArray(capacity * 8)

    @Volatile private var head = 0L // next write (producer)
    @Volatile private var tail = 0L // next read (consumer)

    @Volatile var dropped = 0L
        private set

    /** Producer side. */
    fun put(frameId: Int, packet: ByteArray, off: Int, len: Int, timestampNanos: Long) {
        val h = head
        if (h - tail >= capacity) { dropped++; return }
        val i = (h % capacity).toInt()
        time[i] = timestampNanos
        id[i] = frameId
        val n = len.coerceIn(0, 8)
        dlc[i] = n.toByte()
        System.arraycopy(packet, off, data, i * 8, n)
        head = h + 1
    }

    /** Consumer side: calls [out] for every buffered frame, oldest first. Returns how many. */
    inline fun drain(out: (frameId: Int, data: ByteArray, off: Int, len: Int, timestampNanos: Long) -> Unit): Int {
        var n = 0
        while (true) {
            val i = takeIndex() ?: break
            out(idAt(i), dataArray(), i * 8, dlcAt(i), timeAt(i))
            advance()
            n++
        }
        return n
    }

    // Small accessors so the inline drain() can be used from other classes.
    fun takeIndex(): Int? = if (tail < head) (tail % capacity).toInt() else null
    fun advance() { tail += 1 }
    fun idAt(i: Int) = id[i]
    fun dlcAt(i: Int) = dlc[i].toInt()
    fun timeAt(i: Int) = time[i]
    fun dataArray() = data
}

/** candump -l text format, the same as tools/can_capture/can_capture.py writes: "(unix.micro) can0 158#00640058". */
object CandumpFormat {
    private val HEX = "0123456789ABCDEF".toCharArray()

    /** Appends one line (with '\n') to [sb]. [unixNanos] is the frame time on the Unix clock. */
    fun appendLine(sb: StringBuilder, unixNanos: Long, frameId: Int, data: ByteArray, off: Int, len: Int) {
        val sec = Math.floorDiv(unixNanos, 1_000_000_000L)
        val micros = Math.floorMod(unixNanos, 1_000_000_000L) / 1_000L
        sb.append('(').append(sec).append('.')
        var p = 100_000L
        while (p > 0) { sb.append(('0' + ((micros / p) % 10).toInt())); p /= 10 }
        sb.append(") can0 ")
        // candump style: 3 digits for 11-bit IDs, 8 for 29-bit ones.
        if (frameId > 0x7FF) for (k in 28 downTo 12 step 4) sb.append(HEX[(frameId ushr k) and 0xF])
        sb.append(HEX[(frameId shr 8) and 0xF]).append(HEX[(frameId shr 4) and 0xF]).append(HEX[frameId and 0xF])
        sb.append('#')
        for (k in 0 until len) {
            val b = data[off + k].toInt() and 0xFF
            sb.append(HEX[b shr 4]).append(HEX[b and 0xF])
        }
        sb.append('\n')
    }
}
