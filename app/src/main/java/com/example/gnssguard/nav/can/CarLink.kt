package com.example.gnssguard.nav.can

/** What the main screen says about the CANable and the car's data. Pure Kotlin. */
data class CarLink(val level: Level, val title: String, val hint: String = "") {

    enum class Level { OK, ATTENTION, OFF }

    companion object {
        fun of(state: GsUsbCanReader.State): CarLink = when (state) {
            GsUsbCanReader.State.NoAdapter ->
                CarLink(Level.OFF, "CANable not connected")
            GsUsbCanReader.State.WaitingForPermission ->
                CarLink(Level.ATTENTION, "CANable needs permission", "Allow USB access")
            GsUsbCanReader.State.PermissionDenied ->
                CarLink(Level.ATTENTION, "CANable needs permission", "USB access was denied: plug it in again and allow it")
            is GsUsbCanReader.State.Running ->
                if (state.framesPerSecond > 0) CarLink(Level.OK, "Car data OK", "CANable connected")
                else CarLink(Level.ATTENTION, "No car data", "CANable connected. Turn the ignition on.")
            is GsUsbCanReader.State.Failed ->
                CarLink(Level.ATTENTION, "CANable problem", "${state.reason}. Plug it in again.")
        }
    }
}
