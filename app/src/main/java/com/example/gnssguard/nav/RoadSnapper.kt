package com.example.gnssguard.nav

/**
 * Decides when road matching is used, and turns the engine's estimate into the position shown on roads.
 *
 * Only with car speed: a speed chosen by hand is too rough, and would put the car on a wrong street.
 * When matching ends (car data lost, switched off, edge of the road map) the engine goes on from the
 * matched place, so the position does not jump back to the drifted one.
 *
 * A standing car stays exactly where it was put: matching starts when it drives, so it is not drawn to a driveway nearby.
 *
 * [load] is asked for the squares of the road map around the car and answers with [onRoads], on the same thread.
 */
class RoadSnapper(private val engine: DeadReckoningEngine, private val load: (RoadTile.Key) -> Unit) {

    enum class State(val label: String) {
        OFF("Roads: snapping is off"),
        LOADING("Roads: loading the map"),
        NO_MAP("Roads: no road map here"),
        WAITING("Roads: waiting for car speed"),
        STARTING("Roads: waiting for the car to move"),
        ON_ROAD("Roads: on a road"),
        OFF_ROAD("Roads: off the mapped roads")
    }

    var enabled = true
    private var roads: RoadGraph? = null
    /** Middle of the squares asked for, and of those that have arrived. */
    private var wanted: RoadTile.Key? = null
    private var loaded: RoadTile.Key? = null
    private var matcher: RoadMatcher? = null

    var state = State.LOADING
        private set
    /** Current match, null when the plain dead reckoning is used. */
    val match: RoadMatcher.Match? get() = matcher?.match

    private var otherHeading: Double? = null

    /** The roads around [center] are loaded; null if the map has none there. */
    fun onRoads(center: RoadTile.Key, graph: RoadGraph?) {
        loaded = center
        if (graph == null) return // the old roads stay: they do not cover this place, so matching ends in estimate()
        roads = graph
        matcher?.useRoads(graph) ?: run { matcher = RoadMatcher(graph) }
    }

    /** After a new "I'm here": forget the old place. [otherHeading]: see [RoadMatcher.start]. */
    fun onAnchor(otherHeading: Double? = null) {
        matcher?.stop()
        this.otherHeading = otherHeading
    }

    /** The estimate to show and publish. Call it regularly; one thread only. */
    fun estimate(nowNanos: Long): DeadReckoningEngine.Estimate {
        val raw = engine.estimate(nowNanos)
        val m = matcher
        val place = m?.match
        val latitude = place?.latitude ?: raw.latitude
        val longitude = place?.longitude ?: raw.longitude
        if (enabled && raw.anchored) {
            val center = RoadTiles.center(latitude, longitude, wanted)
            if (center != wanted) { wanted = center; load(center) }
        }
        val here = roads?.covers(latitude, longitude) == true
        state = when {
            !enabled -> State.OFF
            raw.anchored && !here -> if (loaded == wanted) State.NO_MAP else State.LOADING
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
        if (place == null && raw.metersSinceAnchor < START_AFTER_M) { state = State.STARTING; return raw }
        val motion = engine.motion(nowNanos)
        if (place == null) m.start(raw.latitude, raw.longitude, raw.headingDegrees, motion, otherHeading.also { otherHeading = null }) else m.update(motion)
        val now = m.match ?: return raw
        if (!now.onRoad) state = State.OFF_ROAD
        return raw.copy(latitude = now.latitude, longitude = now.longitude, headingDegrees = now.headingDegrees)
    }

    private companion object {
        /** The car has really moved. */
        const val START_AFTER_M = 2.0
    }
}
