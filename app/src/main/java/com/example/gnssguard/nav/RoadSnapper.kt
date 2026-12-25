package com.example.gnssguard.nav

/**
 * Decides when road matching is used, and turns the engine's estimate into the position shown on roads.
 *
 * Only with car speed: a speed chosen by hand is too rough, and would put the car on a wrong street.
 * When matching ends (car data lost, switched off, edge of the road map) the engine goes on from the
 * matched place, so the position does not jump back to the drifted one.
 */
class RoadSnapper(private val engine: DeadReckoningEngine) {

    enum class State(val label: String) {
        OFF("Roads: snapping is off"),
        LOADING("Roads: loading the map"),
        NO_MAP("Roads: no road map here"),
        WAITING("Roads: waiting for car speed"),
        ON_ROAD("Roads: on a road"),
        OFF_ROAD("Roads: off the mapped roads")
    }

    var enabled = true
    /** Set once, when the map is loaded. */
    var roads: RoadGraph? = null
        set(value) { field = value; matcher = value?.let(::RoadMatcher) }

    private var matcher: RoadMatcher? = null

    var state = State.LOADING
        private set
    /** Current match, null when the plain dead reckoning is used. */
    val match: RoadMatcher.Match? get() = matcher?.match

    /** After a new "I'm here": forget the old place. */
    fun onAnchor() { matcher?.stop() }

    /** The estimate to show and publish. Call it regularly; one thread only. */
    fun estimate(nowNanos: Long): DeadReckoningEngine.Estimate {
        val raw = engine.estimate(nowNanos)
        val m = matcher
        val place = m?.match
        val here = roads?.covers(place?.latitude ?: raw.latitude, place?.longitude ?: raw.longitude) == true
        state = when {
            !enabled -> State.OFF
            m == null -> State.LOADING
            raw.anchored && !here -> State.NO_MAP
            !raw.anchored || raw.speedSource != MotionSource.CAN_SPEED -> State.WAITING
            else -> State.ON_ROAD
        }
        if (m == null) return raw
        if (state != State.ON_ROAD) {
            if (place == null) return raw
            m.stop()
            if (raw.anchored) engine.correct(place.latitude, place.longitude, place.headingDegrees)
            return engine.estimate(nowNanos)
        }
        val motion = engine.motion(nowNanos)
        if (place == null) m.start(raw.latitude, raw.longitude, raw.headingDegrees, motion) else m.update(motion)
        val now = m.match ?: return raw
        if (!now.onRoad) state = State.OFF_ROAD
        return raw.copy(latitude = now.latitude, longitude = now.longitude, headingDegrees = now.headingDegrees)
    }
}
