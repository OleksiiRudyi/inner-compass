package com.example.gnssguard.nav

import java.time.Instant

/**
 * One row of gnss_nav_<session>.csv: what the app's own navigation believed, and what the user did.
 *
 * Events: ESTIMATE (once a second while navigation is on), PICKER_OPEN, IM_HERE, PICKER_CLOSED
 * (closed without setting a position), NAV_ON, NAV_OFF, SEND_TO_MAPS_ON / _OFF, AUTO_SAVED / AUTO_GPS (counting starts
 * from the saved place / the real GPS before "I'm here"; sentToMaps is false until the tap), REMINDER (the signal).
 *
 * For IM_HERE, latitude / longitude / heading are what the user set, and the before* columns are the
 * app's own estimate just before it, so the difference is the drift the user corrected.
 * [elapsedRealtimeNanos] is the clock of gnss_motion and (with the offset in its header) gnss_can.
 */
data class NavLogRow(
    val event: String,
    val elapsedRealtimeNanos: Long,
    val wallTimeMillis: Long,
    val estimate: DeadReckoningEngine.Estimate? = null,
    val latitude: Double? = estimate?.takeIf { it.anchored }?.latitude,
    val longitude: Double? = estimate?.takeIf { it.anchored }?.longitude,
    val headingDegrees: Double? = estimate?.takeIf { it.anchored }?.headingDegrees,
    val before: DeadReckoningEngine.Estimate? = null,
    val headingSetByUser: Boolean? = null,
    val landscape: Boolean? = null,
    val startedFrom: String? = null,
    val fusion: HeadingFusion.Status? = null,
    val sentToMaps: Boolean? = null,
    /** Road snapping: the columns before it hold the snapped position, raw* the plain dead reckoning since "I'm here". */
    val roads: String? = null,
    val roadConfidence: Double? = null,
    val raw: DeadReckoningEngine.Estimate? = null
) {
    fun toCsv(): String {
        val b = before?.takeIf { it.anchored }
        return listOf(
            event, elapsedRealtimeNanos, Instant.ofEpochMilli(wallTimeMillis),
            latitude, longitude, headingDegrees,
            estimate?.speedMps, estimate?.speedSource, estimate?.headingSource,
            estimate?.takeIf { it.anchored }?.secondsSinceAnchor, estimate?.takeIf { it.anchored }?.metersSinceAnchor,
            b?.latitude, b?.longitude, b?.headingDegrees, b?.secondsSinceAnchor, b?.metersSinceAnchor,
            headingSetByUser, landscape, startedFrom,
            fusion?.phoneBiasDegS, fusion?.phoneMinusCarDegS, fusion?.canLive, fusion?.phoneMoving,
            sentToMaps, roads, roadConfidence,
            raw?.takeIf { it.anchored }?.latitude, raw?.takeIf { it.anchored }?.longitude, raw?.takeIf { it.anchored }?.headingDegrees
        ).joinToString(",") { it?.toString().orEmpty() }
    }

    companion object {
        const val HEADER = "event,elapsedRealtimeNanos,wallTime,latitude,longitude,heading,speed,speedSource,headingSource," +
            "secondsSinceImHere,metersSinceImHere,beforeLatitude,beforeLongitude,beforeHeading,beforeSecondsSinceImHere," +
            "beforeMetersSinceImHere,headingSetByUser,landscape,startedFrom,phoneBiasDegS,phoneMinusCarDegS,carLive," +
            "phoneMoving,sentToMaps,roads,roadConfidence,rawLatitude,rawLongitude,rawHeading"
    }
}
