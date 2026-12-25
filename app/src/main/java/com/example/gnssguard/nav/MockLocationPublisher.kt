package com.example.gnssguard.nav

import android.content.Context
import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock

/**
 * Publishes the dead-reckoned position as Android mock locations so Google Maps and Waze follow it.
 *
 * Needs GNSS Resilience selected in Developer options > "Select mock location app".
 * While running, the test providers replace the real GPS / network / fused providers for every app,
 * including GNSS Resilience's own LocationRepository (which ignores mock fixes). Raw GNSS measurements
 * still arrive. [stop] removes the test providers and real locations come back.
 */
class MockLocationPublisher(context: Context) {

    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val active = mutableListOf<String>()

    private val providers: List<String> = buildList {
        add(LocationManager.GPS_PROVIDER)
        add(LocationManager.NETWORK_PROVIDER)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
    }

    val isRunning: Boolean get() = synchronized(active) { active.isNotEmpty() }

    /** Returns null on success, or a message for the user. */
    @Suppress("DEPRECATION")
    fun start(): String? = synchronized(active) {
        if (active.isNotEmpty()) return null
        for (provider in providers) {
            try {
                runCatching { locationManager.removeTestProvider(provider) }
                locationManager.addTestProvider(
                    provider,
                    false, provider == LocationManager.GPS_PROVIDER, false, false,
                    true, true, true,
                    Criteria.POWER_LOW, Criteria.ACCURACY_FINE
                )
                locationManager.setTestProviderEnabled(provider, true)
                active += provider
            } catch (e: SecurityException) {
                stopLocked()
                return "Select GNSS Resilience as the mock location app: Settings > Developer options > Select mock location app."
            } catch (e: IllegalArgumentException) {
                // Provider not mockable on this device: carry on with the others.
                android.util.Log.w("GnssGuard", "mock provider $provider unavailable", e)
            }
        }
        if (active.isEmpty()) "No location provider could be mocked on this phone." else null
    }

    fun publish(e: DeadReckoningEngine.Estimate) = synchronized(active) {
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtimeNanos()
        // Honest-ish accuracy that grows with distance since the anchor, capped so Maps keeps using it.
        val accuracy = (5.0 + 0.02 * e.metersSinceAnchor).coerceAtMost(30.0).toFloat()
        for (provider in active) {
            val location = Location(provider).apply {
                latitude = e.latitude
                longitude = e.longitude
                this.accuracy = accuracy
                // Location speed/bearing describe travel: while reversing, travel is opposite to where the car points.
                speed = kotlin.math.abs(e.speedMps).toFloat()
                bearing = (if (e.speedMps < 0) (e.headingDegrees + 180.0) % 360.0 else e.headingDegrees).toFloat()
                time = now
                elapsedRealtimeNanos = elapsed
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    speedAccuracyMetersPerSecond = 1f
                    bearingAccuracyDegrees = 10f
                }
            }
            try {
                locationManager.setTestProviderLocation(provider, location)
            } catch (ex: Exception) {
                android.util.Log.w("GnssGuard", "mock publish to $provider failed", ex)
            }
        }
    }

    fun stop() = synchronized(active) { stopLocked() }

    private fun stopLocked() {
        for (provider in active) runCatching { locationManager.removeTestProvider(provider) }
        active.clear()
    }
}
