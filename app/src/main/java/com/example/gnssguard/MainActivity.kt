package com.example.gnssguard

import android.Manifest
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private lateinit var gnssMonitor: GnssMonitor
    private lateinit var locationRepository: LocationRepository

    private val permissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { result ->
            if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
                startMonitoring()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        gnssMonitor = GnssMonitor(this)
        locationRepository = LocationRepository(this)

        setContent {
            val snapshot by gnssMonitor.snapshot.collectAsState()
            val location by locationRepository.location.collectAsState()

            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    GnssScreen(
                        location = location,
                        snapshot = snapshot,
                        onStart = { requestLocationPermission() }
                    )
                }
            }
        }

        if (hasLocationPermission()) {
            startMonitoring()
        }
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    private fun requestLocationPermission() {
        permissionLauncher.launch(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        )
    }

    private fun startMonitoring() {
        gnssMonitor.start()
        locationRepository.start()
    }

    override fun onDestroy() {
        gnssMonitor.stop()
        locationRepository.stop()
        super.onDestroy()
    }
}

@androidx.compose.runtime.Composable
private fun GnssScreen(
    location: android.location.Location?,
    snapshot: GnssSnapshot,
    onStart: () -> Unit
) {
    val used = snapshot.satellites.count { it.usedInFix }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = "GNSS Guard",
            style = MaterialTheme.typography.headlineMedium
        )

        Text(
            text = "Phase 1 • GNSS Monitor",
            style = MaterialTheme.typography.bodyMedium
        )

        Spacer(Modifier.height(10.dp))
        HorizontalDivider()
        Spacer(Modifier.height(10.dp))

        Text("LOCATION", style = MaterialTheme.typography.titleMedium)

        if (location != null) {
            Text("Latitude: %.7f".format(location.latitude))
            Text("Longitude: %.7f".format(location.longitude))
            Text("Accuracy: %.1f m".format(location.accuracy))

            val speed = if (location.hasSpeed()) {
                location.speed * 3.6f
            } else {
                0f
            }

            val bearing = if (location.hasBearing()) {
                location.bearing
            } else {
                0f
            }

            Text("Speed: %.1f km/h".format(speed))
            Text("Bearing: %.1f°".format(bearing))
        } else {
            Text("Waiting for GNSS location...")
        }

        Spacer(Modifier.height(10.dp))
        HorizontalDivider()
        Spacer(Modifier.height(10.dp))

        Text("GNSS STATUS", style = MaterialTheme.typography.titleMedium)
        Text("Satellites visible: ${snapshot.satellites.size}")
        Text("Used in fix: $used")
        Text("Raw measurements: ${snapshot.measurementCount}")
        Text("Average C/N0: %.1f dB-Hz".format(snapshot.averageCn0))
        Text("Max C/N0: %.1f dB-Hz".format(snapshot.maxCn0))

        Text(
            "Average AGC: ${
                snapshot.averageAgc?.let { "%.2f dB".format(it) } ?: "N/A"
            }"
        )

        Spacer(Modifier.height(10.dp))
        HorizontalDivider()
        Spacer(Modifier.height(10.dp))

        Text("CONSTELLATIONS", style = MaterialTheme.typography.titleMedium)

        val grouped = snapshot.satellites
            .groupingBy { constellationName(it.constellation) }
            .eachCount()

        grouped.entries
            .sortedBy { it.key }
            .forEach {
                Text("${it.key}: ${it.value}")
            }

        Spacer(Modifier.weight(1f))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = onStart,
                modifier = Modifier.weight(1f)
            ) {
                Text("START")
            }
        }
    }
}

private fun constellationName(type: Int): String =
    when (type) {
        GnssStatus.CONSTELLATION_GPS -> "GPS"
        GnssStatus.CONSTELLATION_GLONASS -> "GLONASS"
        GnssStatus.CONSTELLATION_GALILEO -> "Galileo"
        GnssStatus.CONSTELLATION_BEIDOU -> "BeiDou"
        GnssStatus.CONSTELLATION_QZSS -> "QZSS"
        GnssStatus.CONSTELLATION_IRNSS -> "NavIC"
        GnssStatus.CONSTELLATION_SBAS -> "SBAS"
        else -> "Other"
    }
