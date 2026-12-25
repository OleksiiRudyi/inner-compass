package com.example.gnssguard.nav

import android.app.AppOpsManager
import android.content.Context
import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import com.google.android.gms.location.LocationServices

/** Which apps see the app's position. */
enum class MockScope {
    /** Google's location service only (Google Maps): the phone's GPS stays real, so it can be recorded and checked. */
    GOOGLE,
    /** Android's own providers: every app, but the real GPS disappears for all of them, this one included. */
    WHOLE_PHONE
}

/**
 * Publishes the dead-reckoned position as Android mock locations so Google Maps and Waze follow it.
 *
 * Needs GNSS Resilience selected in Developer options > "Select mock location app".
 * [MockScope.GOOGLE] uses the mock mode of Google Play services. If that fails, [onGoogleFailed] is
 * called and the caller can go on with [MockScope.WHOLE_PHONE], where test providers replace GPS / network /
 * fused for every app, and the GNSS chip's NMEA stops too (seen on the S24, 2026-12-25).
 * [stop] ends both, and real locations come back.
 */
class MockLocationPublisher(private val context: Context, private val onGoogleFailed: (String) -> Unit) {

    private val google by lazy { LocationServices.getFusedLocationProviderClient(context) }
    private var googleOn = false

    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val active = mutableListOf<String>()

    private val providers: List<String> = buildList {
        add(LocationManager.GPS_PROVIDER)
        add(LocationManager.NETWORK_PROVIDER)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
    }

    val isRunning: Boolean get() = synchronized(active) { googleOn || active.isNotEmpty() }

    /** Returns null on success, or a message for the user. */
    fun start(scope: MockScope): String? = synchronized(active) {
        if (scope == MockScope.WHOLE_PHONE) {
            stopGoogleLocked()
            return startWholePhoneLocked()
        }
        if (googleOn) return null
        stopWholePhoneLocked()
        if (!isMockApp()) return NOT_MOCK_APP
        googleOn = true
        google.setMockMode(true).addOnFailureListener { googleFailed(it) }
        null
    }

    private fun googleFailed(error: Exception) {
        android.util.Log.w("GnssGuard", "Google mock mode failed", error)
        val wasOn = synchronized(active) { googleOn.also { googleOn = false } }
        if (wasOn) onGoogleFailed(error.localizedMessage ?: error.javaClass.simpleName)
    }

    private fun isMockApp(): Boolean {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        return ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_MOCK_LOCATION, android.os.Process.myUid(), context.packageName) ==
            AppOpsManager.MODE_ALLOWED
    }

    @Suppress("DEPRECATION")
    private fun startWholePhoneLocked(): String? {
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
                stopWholePhoneLocked()
                return NOT_MOCK_APP
            } catch (e: IllegalArgumentException) {
                // Provider not mockable on this device: carry on with the others.
                android.util.Log.w("GnssGuard", "mock provider $provider unavailable", e)
            }
        }
        return if (active.isEmpty()) "No location provider could be mocked on this phone." else null
    }

    /** [onRoad]: the position is held on the road map, so its error does not grow with the distance. */
    fun publish(e: DeadReckoningEngine.Estimate, onRoad: Boolean = false) = synchronized(active) {
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtimeNanos()
        // Honest-ish accuracy that grows with distance since the anchor, capped so Maps keeps using it.
        val accuracy = if (onRoad) 8f else (5.0 + 0.02 * e.metersSinceAnchor).coerceAtMost(30.0).toFloat()
        for (provider in if (googleOn) listOf(LocationManager.FUSED_PROVIDER) else active) {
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
                if (googleOn) google.setMockLocation(location).addOnFailureListener { googleFailed(it) }
                else locationManager.setTestProviderLocation(provider, location)
            } catch (ex: Exception) {
                android.util.Log.w("GnssGuard", "mock publish to $provider failed", ex)
            }
        }
    }

    fun stop() = synchronized(active) {
        stopGoogleLocked()
        stopWholePhoneLocked()
    }

    private fun stopGoogleLocked() {
        if (!googleOn) return
        googleOn = false
        google.setMockMode(false)
    }

    private fun stopWholePhoneLocked() {
        for (provider in active) runCatching { locationManager.removeTestProvider(provider) }
        active.clear()
    }

    private companion object {
        const val NOT_MOCK_APP =
            "Select GNSS Resilience as the mock location app: Settings > Developer options > Select mock location app."
    }
}
