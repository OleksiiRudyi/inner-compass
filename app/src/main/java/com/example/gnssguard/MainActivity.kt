package com.example.gnssguard

import android.Manifest
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.GnssMeasurement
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlin.math.abs
import java.util.Locale

class MainActivity : ComponentActivity() {

    private lateinit var gnssMonitor: GnssMonitor
    private lateinit var locationRepository: LocationRepository
    private lateinit var csvLogger: CsvLogger
    private var monitoringStarted by mutableStateOf(false)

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

        csvLogger = CsvLogger(this)
        gnssMonitor = GnssMonitor(
            this,
            onRawMeasurements = csvLogger::appendRawMeasurements,
            shouldCollectRawMeasurements = { csvLogger.isRecording }
        )
        locationRepository = LocationRepository(this)

        setContent {
            val snapshot by gnssMonitor.snapshot.collectAsState()
            val rawMeasurements by gnssMonitor.rawMeasurements.collectAsState()
            val location by locationRepository.location.collectAsState()
            val recording by csvLogger.state.collectAsState()

            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    GnssScreen(
                        location = location,
                        snapshot = snapshot,
                        rawMeasurements = rawMeasurements,
                        recording = recording,
                        monitoringStarted = monitoringStarted,
                        onMonitoringToggle = {
                            if (monitoringStarted) stopMonitoring()
                            else requestLocationPermission()
                        },
                        onRecordingToggle = {
                            if (recording.isRecording) csvLogger.stop()
                            else csvLogger.start({ gnssMonitor.snapshot.value }, { locationRepository.location.value })
                        }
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
        if (monitoringStarted) return
        monitoringStarted = true
        gnssMonitor.start()
        locationRepository.start()
    }

    private fun stopMonitoring() {
        if (!monitoringStarted) return
        gnssMonitor.stop()
        locationRepository.stop()
        monitoringStarted = false
    }

    override fun onDestroy() {
        stopMonitoring()
        csvLogger.shutdown()
        super.onDestroy()
    }
}

@androidx.compose.runtime.Composable
private fun GnssScreen(
    location: android.location.Location?,
    snapshot: GnssSnapshot,
    rawMeasurements: List<RawGnssMeasurement>,
    recording: CsvLogger.RecordingState,
    monitoringStarted: Boolean,
    onMonitoringToggle: () -> Unit,
    onRecordingToggle: () -> Unit
) {
    val used = snapshot.satellites.count { it.usedInFix }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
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
        Text(if (recording.isRecording) "Recording: ${recording.message}" else recording.message)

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

        Text("GNSS SUMMARY", style = MaterialTheme.typography.titleMedium)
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

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = onMonitoringToggle,
                modifier = Modifier.weight(1f),
                colors = if (monitoringStarted) {
                    ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFEF9A9A),
                        contentColor = Color(0xFF3E1717)
                    )
                } else {
                    ButtonDefaults.buttonColors()
                }
            ) {
                Text(
                    if (monitoringStarted) "STOP MONITORING" else "START MONITORING",
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
            }
            Button(
                onClick = onRecordingToggle,
                modifier = Modifier.weight(1f),
                colors = if (recording.isRecording) {
                    ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFEF9A9A),
                        contentColor = Color(0xFF3E1717)
                    )
                } else {
                    ButtonDefaults.buttonColors()
                }
            ) {
                Text(
                    if (recording.isRecording) "STOP RECORDING" else "START RECORDING",
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        ConstellationDashboard(snapshot, rawMeasurements)
    }
}

@androidx.compose.runtime.Composable
private fun ConstellationDashboard(
    snapshot: GnssSnapshot,
    rawMeasurements: List<RawGnssMeasurement>
) {
    var constellationsExpanded by remember { mutableStateOf(true) }
    var frequenciesExpanded by remember { mutableStateOf(false) }
    val expandedConstellations = remember { mutableStateMapOf<Int, Boolean>() }
    val expandedSatellites = remember { mutableStateMapOf<String, Boolean>() }
    val supportedConstellations = listOf(
        GnssStatus.CONSTELLATION_GPS to "GPS",
        GnssStatus.CONSTELLATION_GALILEO to "Galileo",
        GnssStatus.CONSTELLATION_BEIDOU to "BeiDou",
        GnssStatus.CONSTELLATION_GLONASS to "GLONASS",
        GnssStatus.CONSTELLATION_IRNSS to "NavIC",
        GnssStatus.CONSTELLATION_QZSS to "QZSS",
        GnssStatus.CONSTELLATION_SBAS to "SBAS"
    )
    val knownTypes = supportedConstellations.map { it.first }.toSet()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { constellationsExpanded = !constellationsExpanded },
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(if (constellationsExpanded) "▼" else "▶", style = MaterialTheme.typography.titleMedium)
        Text("CONSTELLATIONS", style = MaterialTheme.typography.titleMedium)
    }

    if (constellationsExpanded) {
        val otherStatus = snapshot.satellites.filter { it.constellation !in knownTypes }
        val otherRaw = rawMeasurements.filter { it.constellationType !in knownTypes }
        val activeConstellations = supportedConstellations.filter { (type, _) ->
            snapshot.satellites.any { it.constellation == type } ||
                rawMeasurements.any { it.constellationType == type }
        }.map { (type, name) -> Triple(type, name, false) }.toMutableList()
        if (otherStatus.isNotEmpty() || otherRaw.isNotEmpty()) {
            activeConstellations += Triple(GnssStatus.CONSTELLATION_UNKNOWN, "Other", true)
        }

        if (activeConstellations.isEmpty()) {
            Text("Waiting for satellite data…", style = MaterialTheme.typography.bodySmall)
        }

        activeConstellations.forEach { (type, name, isOther) ->
            val statusSatellites = if (isOther) otherStatus else snapshot.satellites.filter { it.constellation == type }
            val signals = if (isOther) otherRaw else rawMeasurements.filter { it.constellationType == type }
            val usedCount = statusSatellites.count { it.usedInFix }
            val isExpanded = expandedConstellations[type] ?: true

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expandedConstellations[type] = !isExpanded },
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(if (isExpanded) "▼" else "▶", style = MaterialTheme.typography.bodySmall)
                Text(name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Text("${statusSatellites.size} / $usedCount used", style = MaterialTheme.typography.bodySmall)
            }

            if (isExpanded) {
                val cn0 = statusSatellites.map { it.cn0DbHz }.filter { it.isFinite() }
                val agc = signals.mapNotNull { it.automaticGainControlLevelDb }.filter { it.isFinite() }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text("Visible ${statusSatellites.size} • Used in fix $usedCount", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "C/N0 avg ${cn0.takeIf { it.isNotEmpty() }?.average()?.let { "%.1f".format(Locale.US, it) } ?: "N/A"} • " +
                            "max ${cn0.maxOrNull()?.let { "%.1f".format(Locale.US, it) } ?: "N/A"} dB-Hz",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "AGC avg ${agc.takeIf { it.isNotEmpty() }?.average()?.let { "%.2f dB".format(Locale.US, it) } ?: "N/A"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text("SATELLITES", style = MaterialTheme.typography.labelLarge)

                    val svids = (statusSatellites.map { it.svid } + signals.map { it.svid }).distinct().sorted()
                    if (svids.isEmpty()) {
                        Text("No satellite details available", style = MaterialTheme.typography.bodySmall)
                    }
                    svids.forEach { svid ->
                        val satelliteStatus = statusSatellites.firstOrNull { it.svid == svid }
                        val satelliteSignals = signals
                            .filter { it.svid == svid }
                            .sortedBy { it.carrierFrequencyHz ?: Float.POSITIVE_INFINITY }
                        val satelliteKey = "$type:$svid"
                        val satelliteExpanded = expandedSatellites[satelliteKey] ?: false
                        val cn0Value = satelliteSignals.maxOfOrNull { it.cn0DbHz }
                            ?: satelliteStatus?.cn0DbHz?.toDouble()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { expandedSatellites[satelliteKey] = !satelliteExpanded },
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(if (satelliteExpanded) "▼" else "▶", style = MaterialTheme.typography.bodySmall)
                            Text("SVID $svid", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Text(
                                when (satelliteStatus?.usedInFix) {
                                    true -> "✓"
                                    false -> "—"
                                    null -> "?"
                                },
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                cn0Value?.let { "%.1f dB-Hz".format(Locale.US, it) } ?: "C/N0 N/A",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        if (satelliteExpanded) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                if (satelliteSignals.isEmpty()) {
                                    Text("No raw signal data currently available", style = MaterialTheme.typography.bodySmall)
                                }
                                satelliteSignals.forEach { signal ->
                                    val frequency = signal.carrierFrequencyHz?.let { hz ->
                                        val band = signalBandName(signal.constellationType, hz)
                                        val bandLabel = band?.let { "$it • " }.orEmpty()
                                        "$bandLabel%.3f MHz".format(Locale.US, hz / 1_000_000.0)
                                    } ?: "Frequency N/A"
                                    Text(
                                        "$frequency • C/N0 ${"%.1f".format(Locale.US, signal.cn0DbHz)} dB-Hz",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    val details = buildList {
                                        signal.automaticGainControlLevelDb?.let { add("AGC ${"%.2f".format(Locale.US, it)} dB") }
                                        signal.snrInDb?.let { add("SNR ${"%.1f".format(Locale.US, it)} dB") }
                                        add("Used-in-fix ${when (satelliteStatus?.usedInFix) { true -> "yes"; false -> "no"; null -> "unknown" }}")
                                        if (signal.multipathIndicator != GnssMeasurement.MULTIPATH_INDICATOR_UNKNOWN) {
                                            add("Multipath ${if (signal.multipathIndicator == GnssMeasurement.MULTIPATH_INDICATOR_DETECTED) "detected" else "not detected"}")
                                        }
                                        signal.codeType?.takeIf { it.isNotBlank() }?.let { add("Code $it") }
                                    }
                                    Text(details.joinToString(" • "), style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
            HorizontalDivider()
        }
    }

    val frequencies = rawMeasurements
        .mapNotNull { measurement ->
            measurement.carrierFrequencyHz?.let { hz ->
                (hz to signalBandName(measurement.constellationType, hz))
            }
        }
        .groupingBy { it }
        .eachCount()
        .entries
        .sortedBy { it.key.first }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { frequenciesExpanded = !frequenciesExpanded },
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(if (frequenciesExpanded) "▼" else "▶", style = MaterialTheme.typography.titleMedium)
        Text("SIGNAL FREQUENCIES", style = MaterialTheme.typography.titleMedium)
    }
    if (frequenciesExpanded) {
        Text("Current measurement epoch", style = MaterialTheme.typography.labelSmall)
        if (frequencies.isEmpty()) {
            Text("No carrier frequency data available", style = MaterialTheme.typography.bodySmall)
        }
        frequencies.forEach { (frequencyAndBand, count) ->
            val (frequencyHz, band) = frequencyAndBand
            Row(modifier = Modifier.fillMaxWidth()) {
                val label = band?.let { "$it • " }.orEmpty()
                Text("$label%.3f MHz".format(Locale.US, frequencyHz / 1_000_000.0), modifier = Modifier.weight(1f))
                Text(count.toString())
            }
        }
    }
}

private fun signalBandName(constellation: Int, carrierFrequencyHz: Float): String? {
    val mhz = carrierFrequencyHz / 1_000_000.0
    fun isAt(nominalMhz: Double): Boolean = abs(mhz - nominalMhz) <= 0.02

    return when (constellation) {
        GnssStatus.CONSTELLATION_GPS -> when {
            isAt(1575.42) -> "L1"
            isAt(1227.60) -> "L2"
            isAt(1176.45) -> "L5"
            else -> null
        }
        GnssStatus.CONSTELLATION_GALILEO -> when {
            isAt(1575.42) -> "E1"
            isAt(1278.75) -> "E6"
            isAt(1191.795) -> "E5"
            isAt(1176.45) -> "E5a"
            isAt(1207.14) -> "E5b"
            else -> null
        }
        GnssStatus.CONSTELLATION_BEIDOU -> when {
            isAt(1561.098) -> "B1I"
            isAt(1575.42) -> "B1C"
            isAt(1176.45) -> "B2a"
            isAt(1207.14) -> "B2"
            isAt(1268.52) -> "B3I"
            else -> null
        }
        GnssStatus.CONSTELLATION_GLONASS -> when {
            mhz in 1598.0..1606.0 -> "G1"
            mhz in 1242.0..1249.5 -> "G2"
            isAt(1202.025) -> "G3"
            else -> null
        }
        GnssStatus.CONSTELLATION_IRNSS -> when {
            isAt(1176.45) -> "L5"
            isAt(1575.42) -> "L1"
            isAt(2492.028) -> "S"
            else -> null
        }
        GnssStatus.CONSTELLATION_QZSS -> when {
            isAt(1575.42) -> "L1"
            isAt(1227.60) -> "L2"
            isAt(1176.45) -> "L5"
            isAt(1278.75) -> "L6"
            else -> null
        }
        GnssStatus.CONSTELLATION_SBAS -> when {
            isAt(1575.42) -> "L1"
            isAt(1176.45) -> "L5"
            else -> null
        }
        else -> null
    }
}
