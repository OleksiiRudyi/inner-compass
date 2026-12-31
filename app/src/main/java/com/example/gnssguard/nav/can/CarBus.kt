package com.example.gnssguard.nav.can

import android.content.Context
import com.example.gnssguard.nav.CarProfiles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One CANable connection for the whole app, shared by everything that needs car data
 * ("I'm here" navigation, CSV recording). The adapter is opened while at least one user holds it
 * and closed (back to RESET, off the bus) when the last one releases it.
 *
 * The bit rate comes from the car profile, which cannot be changed while someone holds the adapter.
 * Still receive-only: this only fans out frames from [GsUsbCanReader].
 * acquire/release/reconnect: main thread.
 */
object CarBus {

    /** Called on the USB reader thread; [packet] is reused, copy what you keep. */
    fun interface FrameListener {
        fun onFrame(id: Int, packet: ByteArray, dataOffset: Int, dlc: Int, timestampNanos: Long)
    }

    @Volatile private var listeners: Array<FrameListener> = emptyArray()
    private val users = HashSet<String>()
    private var reader: GsUsbCanReader? = null

    private val _state = MutableStateFlow<GsUsbCanReader.State>(GsUsbCanReader.State.NoAdapter)
    val state: StateFlow<GsUsbCanReader.State> = _state.asStateFlow()

    fun acquire(context: Context, user: String) {
        users += user
        val r = reader ?: GsUsbCanReader(context.applicationContext, CarProfiles.get(context).bitrate, ::dispatch) { _state.value = it }.also { reader = it }
        r.start()
    }

    fun release(user: String) {
        users -= user
        if (users.isEmpty()) {
            reader?.stop()
            reader = null
            _state.value = GsUsbCanReader.State.NoAdapter
        }
    }

    /** The adapter was plugged in and USB access granted: connect now if anyone needs it. */
    fun reconnect() {
        if (users.isNotEmpty()) reader?.start()
    }

    @Synchronized fun addListener(l: FrameListener) { listeners = listeners + l }
    @Synchronized fun removeListener(l: FrameListener) { listeners = listeners.filter { it !== l }.toTypedArray() }

    private fun dispatch(id: Int, packet: ByteArray, off: Int, dlc: Int, t: Long) {
        for (l in listeners) l.onFrame(id, packet, off, dlc, t)
    }
}
