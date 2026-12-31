package com.example.gnssguard.nav.can

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * gs_usb (candleLight firmware) protocol for the CANable Pro, receive-only.
 *
 * Mirrors tools/can_capture/can_capture.py: HOST_FORMAT, read BT_CONST, MODE=RESET, BITTIMING,
 * MODE=START with the hardware LISTEN_ONLY flag. In LISTEN_ONLY the CAN controller never drives
 * the bus: no frames, no ACK bits, no error frames.
 *
 * HARD RULE (Oleksii): read-only on the car bus. This file has no way to build a TX frame, and
 * [startModePayload] refuses to produce anything without LISTEN_ONLY. The Android reader never
 * looks up the OUT endpoint.
 *
 * Pure Kotlin (no Android) so it can be unit-tested; the USB calls go through [Control].
 */
object GsUsbProtocol {
    const val VENDOR_ID = 0x1D50
    const val PRODUCT_ID = 0x606F

    // Control requests (vendor, interface recipient)
    const val REQ_OUT = 0x41
    const val REQ_IN = 0xC1
    const val BREQ_HOST_FORMAT = 0
    const val BREQ_BITTIMING = 1
    const val BREQ_MODE = 2
    const val BREQ_BT_CONST = 4

    const val MODE_RESET = 0
    const val MODE_START = 1

    const val FLAG_LISTEN_ONLY = 1 shl 0
    const val FLAG_LOOP_BACK = 1 shl 1
    const val FLAG_ONE_SHOT = 1 shl 3
    const val FLAG_HW_TIMESTAMP = 1 shl 4

    const val CAN_EFF_FLAG = 0x80000000.toInt()
    const val CAN_RTR_FLAG = 0x40000000
    const val CAN_ERR_FLAG = 0x20000000
    const val CAN_SFF_MASK = 0x7FF
    const val CAN_EFF_MASK = 0x1FFFFFFF

    /** echo_id of a received frame. Anything else is the echo of a frame WE sent: must never happen. */
    const val RX_ECHO_ID = 0xFFFFFFFF.toInt()

    const val FRAME_SIZE = 20
    const val FRAME_SIZE_HW_TIMESTAMP = 24

    /** USB control transfer, Android UsbDeviceConnection.controlTransfer semantics (returns bytes or < 0). */
    fun interface Control {
        fun transfer(requestType: Int, request: Int, value: Int, index: Int, buffer: ByteArray, length: Int): Int
    }

    data class BtConst(val feature: Int, val fclk: Int, val tseg1Min: Int, val tseg1Max: Int, val tseg2Min: Int, val tseg2Max: Int, val sjwMax: Int, val brpMin: Int, val brpMax: Int)

    data class BitTiming(val propSeg: Int, val phaseSeg1: Int, val phaseSeg2: Int, val sjw: Int, val brp: Int)

    class GsUsbException(message: String) : Exception(message)

    /**
     * Configures the adapter and starts it in LISTEN_ONLY. Returns the mode flags in use.
     * Throws (leaving the adapter in RESET, i.e. off the bus) if anything is not as expected.
     */
    fun startListenOnly(c: Control, bitrate: Int = 500_000, iface: Int = 0): Int {
        // Byte order for the firmware; old firmwares may reject it, the Linux driver and Python script ignore that.
        c.transfer(REQ_OUT, BREQ_HOST_FORMAT, 1, iface, le(0x0000BEEF), 4)

        val bt = ByteArray(40)
        val n = c.transfer(REQ_IN, BREQ_BT_CONST, 0, iface, bt, bt.size)
        if (n < 40) throw GsUsbException("BT_CONST read failed ($n)")
        val btConst = parseBtConst(bt)

        val flags = startFlags(btConst.feature) // throws if LISTEN_ONLY is not supported
        val timing = bitTiming(btConst, bitrate)

        reset(c)
        val t = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(timing.propSeg).putInt(timing.phaseSeg1).putInt(timing.phaseSeg2).putInt(timing.sjw).putInt(timing.brp).array()
        if (c.transfer(REQ_OUT, BREQ_BITTIMING, 0, iface, t, t.size) != t.size) {
            throw GsUsbException("BITTIMING not accepted")
        }
        val mode = startModePayload(flags)
        if (c.transfer(REQ_OUT, BREQ_MODE, 0, iface, mode, mode.size) != mode.size) {
            reset(c)
            throw GsUsbException("MODE START not accepted")
        }
        return flags
    }

    /** MODE=RESET: the controller leaves the bus. Safe to call any time. */
    fun reset(c: Control, iface: Int = 0) {
        val m = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(MODE_RESET).putInt(0).array()
        c.transfer(REQ_OUT, BREQ_MODE, 0, iface, m, m.size)
    }

    /** Mode flags to start with: LISTEN_ONLY always, HW_TIMESTAMP when offered. Nothing else, ever. */
    fun startFlags(feature: Int): Int {
        if (feature and FLAG_LISTEN_ONLY == 0) {
            throw GsUsbException("Adapter does not support LISTEN_ONLY. Refusing to start.")
        }
        return FLAG_LISTEN_ONLY or (feature and FLAG_HW_TIMESTAMP)
    }

    /** The MODE=START payload. Refuses any flag set without LISTEN_ONLY, or with loop-back/one-shot (TX features). */
    fun startModePayload(flags: Int): ByteArray {
        if (flags and FLAG_LISTEN_ONLY == 0) throw GsUsbException("LISTEN_ONLY flag missing. Refusing to start.")
        if (flags and (FLAG_LOOP_BACK or FLAG_ONE_SHOT) != 0) throw GsUsbException("TX-related flags are not allowed.")
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(MODE_START).putInt(flags).array()
    }

    fun parseBtConst(b: ByteArray): BtConst {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        return BtConst(bb.int, bb.int, bb.int, bb.int, bb.int, bb.int, bb.int, bb.int, bb.int)
    }

    /**
     * Bit timing with a sample point near 87.5%. For the CANable Pro (48 MHz) at 500 kbit/s this is
     * prop 1, phase1 12, phase2 2, sjw 1, brp 6: the same values python-gs-usb uses.
     */
    fun bitTiming(bt: BtConst, bitrate: Int): BitTiming {
        for (tq in intArrayOf(16, 20, 12, 10, 8, 24, 25, 15, 18, 14)) {
            val denom = bitrate.toLong() * tq
            if (bt.fclk % denom != 0L) continue
            val brp = (bt.fclk / denom).toInt()
            if (brp < bt.brpMin || brp > bt.brpMax) continue
            val phase2 = maxOf(1, Math.round(tq * 0.125).toInt())
            val tseg1 = tq - 1 - phase2
            if (tseg1 < bt.tseg1Min || tseg1 > bt.tseg1Max || phase2 < bt.tseg2Min || phase2 > bt.tseg2Max) continue
            return BitTiming(1, tseg1 - 1, phase2, 1, brp)
        }
        throw GsUsbException("No bit timing for $bitrate bit/s with a ${bt.fclk} Hz clock")
    }

    /** One received frame, parsed in place. */
    class RxFrame {
        var echoId = 0
        var canId = 0
        var dlc = 0
        var flags = 0
        /** Offset of the data bytes inside the packet buffer. */
        val dataOffset = 12
        var hwTimestampUs = 0L
        val id get() = if (isExtended) canId and CAN_EFF_MASK else canId and CAN_SFF_MASK
        val isExtended get() = canId and CAN_EFF_FLAG != 0
        val isError get() = canId and CAN_ERR_FLAG != 0
        val isRemote get() = canId and CAN_RTR_FLAG != 0
        val isOurEcho get() = echoId != RX_ECHO_ID
    }

    /** Parses a gs_usb host frame (20 or 24 bytes, little-endian header). Returns false if too short. */
    fun parse(buf: ByteArray, length: Int, hwTimestamp: Boolean, out: RxFrame): Boolean {
        val need = if (hwTimestamp) FRAME_SIZE_HW_TIMESTAMP else FRAME_SIZE
        if (length < need) return false
        out.echoId = leInt(buf, 0)
        out.canId = leInt(buf, 4)
        out.dlc = (buf[8].toInt() and 0xFF).coerceAtMost(8)
        out.flags = buf[10].toInt() and 0xFF
        out.hwTimestampUs = if (hwTimestamp) leInt(buf, 20).toLong() and 0xFFFFFFFFL else 0L
        return true
    }

    private fun le(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private fun leInt(b: ByteArray, o: Int) =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
}
