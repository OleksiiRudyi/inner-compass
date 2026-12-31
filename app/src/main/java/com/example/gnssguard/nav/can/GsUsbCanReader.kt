package com.example.gnssguard.nav.can

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

/**
 * Reads the car's CAN bus through a CANable Pro (candleLight / gs_usb) on Android's USB host,
 * in hardware LISTEN_ONLY mode. Receive only: there is no transmit code, the OUT endpoint is never
 * looked up, and if the adapter ever reports an echo of a transmitted frame the reader stops it.
 *
 * Frames are handed to [onFrame] on the reader thread with the packet buffer (data at offset 12);
 * the callback must not keep the array. Timestamps are SystemClock.elapsedRealtimeNanos() at receipt,
 * the same clock as SensorEvent.timestamp.
 *
 * Works through a USB-C hub with PD pass-through (phone charges while it hosts the adapter).
 */
class GsUsbCanReader(
    private val context: Context,
    private val bitrate: Int,
    private val onFrame: (id: Int, packet: ByteArray, dataOffset: Int, dlc: Int, timestampNanos: Long) -> Unit,
    private val onState: (State) -> Unit
) {
    sealed class State(val label: String) {
        object NoAdapter : State("Car data: adapter not connected")
        object WaitingForPermission : State("Car data: allow USB access")
        object PermissionDenied : State("Car data: USB access denied")
        class Running(val framesPerSecond: Int, val errorFrames: Long) :
            State("Car data: listening ($framesPerSecond frames/s)")
        class Failed(val reason: String) : State("Car data: $reason")
    }

    private val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
    @Volatile private var thread: Thread? = null
    @Volatile private var running = false
    private var receiverRegistered = false
    private var permissionAsked = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> { permissionAsked = false; connect() }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val d = device(intent)
                    if (d == null || isCanable(d)) { stopReading(); onState(State.NoAdapter) }
                }
                ACTION_PERMISSION -> {
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) connect()
                    else onState(State.PermissionDenied)
                }
            }
        }
    }

    /** Starts watching for the adapter and reads from it whenever it is plugged in. Main thread. */
    fun start() {
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                addAction(ACTION_PERMISSION)
            }
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        }
        connect()
    }

    /** Stops reading (adapter back to RESET, off the bus) and stops watching. Main thread. */
    fun stop() {
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(receiver) }
            receiverRegistered = false
        }
        stopReading()
    }

    private fun connect() {
        if (running) return
        val dev = usb.deviceList.values.firstOrNull { isCanable(it) }
        if (dev == null) { onState(State.NoAdapter); return }
        if (!usb.hasPermission(dev)) {
            if (!permissionAsked) {
                permissionAsked = true
                val intent = Intent(ACTION_PERMISSION).setPackage(context.packageName)
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                usb.requestPermission(dev, PendingIntent.getBroadcast(context, 0, intent, flags))
            }
            onState(State.WaitingForPermission)
            return
        }
        running = true
        thread = Thread({ readLoop(dev) }, "can-gsusb").apply { start() }
    }

    private fun stopReading() {
        running = false
        thread?.let { if (it !== Thread.currentThread()) it.join(1_000) }
        thread = null
    }

    private fun readLoop(dev: UsbDevice) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        var conn: UsbDeviceConnection? = null
        var iface: UsbInterface? = null
        val requests = ArrayList<UsbRequest>()
        var control: GsUsbProtocol.Control? = null
        try {
            conn = usb.openDevice(dev) ?: throw GsUsbProtocol.GsUsbException("cannot open adapter")
            iface = dev.getInterface(0)
            if (!conn.claimInterface(iface, true)) throw GsUsbProtocol.GsUsbException("cannot claim adapter")
            val epIn = inEndpoint(iface) ?: throw GsUsbProtocol.GsUsbException("no IN endpoint")
            val c = conn
            control = GsUsbProtocol.Control { type, req, value, index, buf, len ->
                c.controlTransfer(type, req, value, index, buf, len, 1_000)
            }
            val flags = GsUsbProtocol.startListenOnly(control, bitrate)
            val hwTs = flags and GsUsbProtocol.FLAG_HW_TIMESTAMP != 0
            Log.i(TAG, "CANable started LISTEN_ONLY at $bitrate bit/s, flags 0x${flags.toString(16)}")

            // Several reads in flight so the adapter's small FIFO never overflows (~1,500 frames/s).
            repeat(IN_FLIGHT) {
                val r = UsbRequest()
                if (!r.initialize(conn, epIn)) throw GsUsbProtocol.GsUsbException("USB request init failed")
                r.clientData = ByteBuffer.allocate(epIn.maxPacketSize.coerceAtLeast(64))
                if (!r.queue(r.clientData as ByteBuffer)) throw GsUsbProtocol.GsUsbException("USB queue failed")
                requests += r
            }

            val frame = GsUsbProtocol.RxFrame()
            var count = 0
            var errors = 0L
            var windowStart = SystemClock.elapsedRealtime()
            onState(State.Running(0, 0))
            while (running) {
                val done = try {
                    conn.requestWait(250)
                } catch (_: TimeoutException) {
                    null
                }
                val now = SystemClock.elapsedRealtime()
                if (now - windowStart >= 1_000) {
                    onState(State.Running((count * 1_000L / (now - windowStart)).toInt(), errors))
                    count = 0; windowStart = now
                }
                if (done == null) {
                    if (usb.deviceList.values.none { isCanable(it) }) break // unplugged
                    continue
                }
                val buf = done.clientData as ByteBuffer
                val n = buf.position()
                val t = SystemClock.elapsedRealtimeNanos()
                if (GsUsbProtocol.parse(buf.array(), n, hwTs, frame)) {
                    if (frame.isOurEcho) {
                        // Only a transmitted frame is echoed. Listen-only must never do that: stop at once.
                        GsUsbProtocol.reset(control)
                        throw GsUsbProtocol.GsUsbException("adapter reported a transmit; stopped for safety")
                    }
                    when {
                        frame.isError -> errors++
                        // A 29-bit ID this small could be taken for an 11-bit one.
                        frame.isRemote || frame.isExtended && frame.id <= 0x7FF -> Unit
                        else -> { count++; onFrame(frame.id, buf.array(), frame.dataOffset, frame.dlc, t) }
                    }
                }
                buf.clear()
                if (running && !done.queue(buf)) throw GsUsbProtocol.GsUsbException("USB re-queue failed")
            }
            if (running) onState(State.NoAdapter)
        } catch (e: Exception) {
            Log.w(TAG, "CAN reader stopped", e)
            onState(State.Failed(e.message ?: e.javaClass.simpleName))
        } finally {
            running = false
            control?.let { runCatching { GsUsbProtocol.reset(it) } } // off the bus
            requests.forEach { runCatching { it.cancel(); it.close() } }
            iface?.let { i -> conn?.let { runCatching { it.releaseInterface(i) } } }
            runCatching { conn?.close() }
        }
    }

    private fun inEndpoint(iface: UsbInterface): UsbEndpoint? {
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) return ep
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun device(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    private fun isCanable(d: UsbDevice) =
        d.vendorId == GsUsbProtocol.VENDOR_ID && d.productId == GsUsbProtocol.PRODUCT_ID

    companion object {
        private const val TAG = "GnssGuardCan"
        private const val IN_FLIGHT = 16
        private const val ACTION_PERMISSION = "com.example.gnssguard.USB_PERMISSION"
    }
}
