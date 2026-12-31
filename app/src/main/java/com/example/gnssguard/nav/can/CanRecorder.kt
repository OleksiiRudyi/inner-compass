package com.example.gnssguard.nav.can

import com.example.gnssguard.nav.CarProfiles
import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Writer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

/**
 * Records every CAN frame while GNSS Guard records, to
 * Downloads/GNSS Resilience/gnss_can_<session>.log.gz next to gnss_log / gnss_motion / gnss_measurements
 * of the same session.
 *
 * Format: candump text, the same as the Mac script (can_capture.py), gzip-compressed
 * (~1,500 frames/s is ~65 KB/s raw, about 10-15 MB per hour compressed).
 * Frame times are the phone's elapsedRealtimeNanos (the clock of gnss_motion's sensor and FIX rows)
 * shifted to Unix time by one offset taken at the start, so the two files line up exactly:
 *   elapsedRealtimeNanos = (candump time in ns) - unixMinusElapsedNanos   (from the header)
 *
 * The file is only kept if at least one frame arrived (no adapter = no empty file).
 */
class CanRecorder(context: Context) {

    private val appContext = context.applicationContext
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val ring = CanFrameRing(32_768) // ~20 s of bus traffic

    private var task: ScheduledFuture<*>? = null
    private var uri: android.net.Uri? = null
    private var stream: OutputStream? = null
    private var writer: Writer? = null
    private var fileName: String? = null
    private var unixMinusElapsedNanos = 0L
    private var written = 0L
    private val line = StringBuilder(64)

    @Volatile private var accepting = false

    data class Status(val recording: Boolean = false, val frames: Long = 0, val dropped: Long = 0, val message: String = "")

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val listener = CarBus.FrameListener { id, packet, off, dlc, t ->
        if (accepting) ring.put(id, packet, off, dlc, t)
    }

    /** Main thread. [sessionTime] is the same yyyyMMdd_HHmmss stamp as the CSV files. */
    fun start(sessionTime: String) {
        if (_status.value.recording) return
        val name = "gnss_can_$sessionTime.log.gz"
        fileName = name
        unixMinusElapsedNanos = System.currentTimeMillis() * 1_000_000L - SystemClock.elapsedRealtimeNanos()
        written = 0
        while (ring.takeIndex() != null) ring.advance()
        accepting = true
        _status.value = Status(true, 0, 0, "Car data: waiting for the adapter")
        CarBus.addListener(listener)
        CarBus.acquire(appContext, USER)
        task = executor.scheduleWithFixedDelay({ flushRing() }, 250, 250, TimeUnit.MILLISECONDS)
    }

    /** Main thread. Writes what is buffered, then closes and publishes (or deletes an empty file). */
    fun stop() {
        if (!_status.value.recording) return
        accepting = false
        CarBus.removeListener(listener)
        CarBus.release(USER)
        task?.cancel(false)
        task = null
        executor.execute {
            flushRing()
            close()
        }
    }

    private fun flushRing() {
        try {
            if (ring.takeIndex() == null) return
            val w = writer ?: openFile()
            var n = 0
            ring.drain { id, data, off, len, t ->
                line.setLength(0)
                CandumpFormat.appendLine(line, t + unixMinusElapsedNanos, id, data, off, len)
                w.append(line)
                n++
            }
            written += n
            _status.value = Status(true, written, ring.dropped, "Car data: $written frames recorded")
        } catch (e: Exception) {
            accepting = false
            _status.value = Status(false, written, ring.dropped, "Car data recording failed: ${e.message}")
            task?.cancel(false)
            close(keep = written > 0)
        }
    }

    private fun openFile(): Writer {
        val name = fileName!!
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/gzip")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/GNSS Resilience")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val u = appContext.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create $name in Downloads")
        uri = u
        val s = GZIPOutputStream(appContext.contentResolver.openOutputStream(u) ?: error("Could not open $name"), 64 * 1024)
        stream = s
        val profile = CarProfiles.get(appContext)
        val w = OutputStreamWriter(s, Charsets.US_ASCII).buffered(64 * 1024)
        w.write("# GNSS Guard CAN log, CANable Pro LISTEN_ONLY ${profile.bitrate / 1000} kbit/s, candump format\n")
        w.write("# car profile: ${profile.name.replace('\n', ' ')}\n")
        w.write("# unixMinusElapsedNanos=$unixMinusElapsedNanos (elapsedRealtimeNanos = candump time in ns - this)\n")
        writer = w
        return w
    }

    private fun close(keep: Boolean = written > 0) {
        val w = writer
        runCatching {
            w?.write("# end: $written frames written, ${ring.dropped} dropped by the phone\n")
            w?.close() // also finishes the gzip stream
        }
        writer = null
        stream = null
        val u = uri
        uri = null
        if (u != null) {
            if (keep) {
                runCatching {
                    appContext.contentResolver.update(u, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                }
            } else {
                runCatching { appContext.contentResolver.delete(u, null, null) }
            }
        }
        val msg = if (keep && written > 0) "Car data: saved $fileName ($written frames)" else "Car data: no adapter, nothing recorded"
        _status.value = Status(false, written, ring.dropped, msg)
    }

    companion object {
        private const val USER = "recording"
    }
}
