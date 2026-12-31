package com.example.gnssguard

import android.Manifest
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.GnssMeasurement
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlin.math.abs
import java.util.Locale

class MainActivity : ComponentActivity() {

    private lateinit var controller: MonitoringController

    /** What to do once location permission is granted (the button the user pressed). */
    private var pendingStartRecording = false

    /** True when the permission request came from the "I'm here" button, not from monitoring. */
    private var pendingStartNav = false

    private val permissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { result ->
            if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
                if (pendingStartNav) startNavAssist()
                else MonitoringService.start(this, startRecording = pendingStartRecording)
            }
            pendingStartRecording = false
            pendingStartNav = false
        }

    private val profileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                // Navigation or recording may have been started while the file list was open.
                val problem = if (carInUse()) "stop navigation and recording first"
                    else withCarReleased { com.example.gnssguard.nav.CarProfiles.open(this, uri) }
                android.widget.Toast.makeText(
                    this,
                    if (problem == null) "Car: ${com.example.gnssguard.nav.CarProfiles.get(this).name}"
                    else "Car profile not opened: $problem",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }

    private fun carInUse() =
        com.example.gnssguard.nav.NavAssistService.status.value.running || controller.csvLogger.state.value.isRecording

    private var visible = false

    /** While the screen is open the CANable is read, so its status can be checked before a drive. Listen-only, as always. */
    override fun onStart() {
        super.onStart()
        visible = true
        com.example.gnssguard.nav.can.CarBus.acquire(this, SCREEN_CAR_USER)
    }

    override fun onStop() {
        visible = false
        com.example.gnssguard.nav.can.CarBus.release(SCREEN_CAR_USER)
        super.onStop()
    }

    /** The bit rate comes from the profile, so the adapter is reopened when the profile changes. */
    private fun <T> withCarReleased(change: () -> T): T {
        com.example.gnssguard.nav.can.CarBus.release(SCREEN_CAR_USER)
        return try {
            change()
        } finally {
            if (visible) com.example.gnssguard.nav.can.CarBus.acquire(this, SCREEN_CAR_USER)
        }
    }

    /** Dark status bar icons on the light theme. Before Android 15 the bars have their own dark background. */
    private fun setBarIcons(light: Boolean) {
        if (Build.VERSION.SDK_INT < 35) return
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        reconnectCarIfUsbAttached(intent)
    }

    /** Opened by plugging in the CANable: USB permission is granted now, connect if navigation or recording needs it. */
    private fun reconnectCarIfUsbAttached(intent: android.content.Intent?) {
        if (intent?.action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            com.example.gnssguard.nav.can.CarBus.reconnect()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        reconnectCarIfUsbAttached(intent)
        controller = MonitoringController.get(this)
        com.example.gnssguard.nav.CarProfiles.get(this)
        ThemeSetting.load(this)

        setContent {
            val light by ThemeSetting.light.collectAsState()
            androidx.compose.runtime.LaunchedEffect(light) { setBarIcons(light) }
            val snapshot by controller.gnssMonitor.snapshot.collectAsState()
            val receiverFix by controller.gnssMonitor.receiverFix.collectAsState()
            val rawMeasurements by controller.gnssMonitor.rawMeasurements.collectAsState()
            val location by controller.locationRepository.location.collectAsState()
            val recording by controller.csvLogger.state.collectAsState()
            val monitoring by controller.monitoring.collectAsState()
            val detector by controller.detectorState.collectAsState()
            val navStatus by com.example.gnssguard.nav.NavAssistService.status.collectAsState()
            val carState by com.example.gnssguard.nav.can.CarBus.state.collectAsState()
            val car by com.example.gnssguard.nav.CarProfiles.current.collectAsState()
            val canRecording by controller.canRecorder.status.collectAsState()

            AppTheme(light) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    GnssScreen(
                        location = location,
                        snapshot = snapshot,
                        rawMeasurements = rawMeasurements,
                        receiverFix = receiverFix,
                        recording = recording,
                        lightTheme = light,
                        onLightTheme = { ThemeSetting.setLight(this, it) },
                        carLink = com.example.gnssguard.nav.can.CarLink.of(carState),
                        carMessage = if (canRecording.recording) "" else canRecording.message,
                        carDetails = carState.label +
                            (if (canRecording.recording) " • ${canRecording.frames} frames recorded" else "") +
                            if (canRecording.dropped > 0) " (${canRecording.dropped} dropped)" else "",
                        car = car,
                        carInUse = navStatus.running || recording.isRecording,
                        onOpenCarProfile = { profileLauncher.launch(arrayOf("*/*")) },
                        onBuiltInCar = { if (!carInUse()) withCarReleased { com.example.gnssguard.nav.CarProfiles.useBuiltIn(this) } },
                        monitoringStarted = monitoring,
                        detector = detector,
                        navRunning = navStatus.running,
                        onNavToggle = {
                            if (navStatus.running) com.example.gnssguard.nav.NavAssistService.stop(this)
                            else startNavAssist()
                        },
                        onMonitoringToggle = {
                            if (monitoring) MonitoringService.stop(this)
                            else startMonitoring(startRecording = false)
                        },
                        onRecordingToggle = {
                            when {
                                recording.isRecording -> controller.stopRecording()
                                monitoring -> controller.startRecording()
                                // Recording needs monitoring: start both together.
                                else -> startMonitoring(startRecording = true)
                            }
                        }
                    )
                }
            }
        }
        // Monitoring is intentionally NOT started automatically; the user presses START MONITORING.
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    /** "I'm here" floating button: needs location permission and "Display over other apps". */
    private fun startNavAssist() {
        if (!hasLocationPermission()) {
            pendingStartNav = true
            permissionLauncher.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            )
            return
        }
        if (!android.provider.Settings.canDrawOverlays(this)) {
            android.widget.Toast.makeText(
                this, "Allow Inner Compass to display over other apps, then tap the button again",
                android.widget.Toast.LENGTH_LONG
            ).show()
            startActivity(
                android.content.Intent(
                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:$packageName")
                )
            )
            return
        }
        com.example.gnssguard.nav.NavAssistService.start(this)
    }

    private fun startMonitoring(startRecording: Boolean) {
        val needsNotificationPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        if (hasLocationPermission() && !needsNotificationPermission) {
            MonitoringService.start(this, startRecording)
            return
        }
        pendingStartRecording = startRecording
        val permissions = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            // Optional: without it the service still runs, its notification is just hidden.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(permissions.toTypedArray())
    }

    private companion object {
        const val SCREEN_CAR_USER = "screen"
    }
}

@androidx.compose.runtime.Composable
private fun GnssScreen(
    location: android.location.Location?,
    snapshot: GnssSnapshot,
    rawMeasurements: List<RawGnssMeasurement>,
    receiverFix: com.example.gnssguard.nav.ReceiverFix?,
    recording: CsvLogger.RecordingState,
    lightTheme: Boolean,
    onLightTheme: (Boolean) -> Unit,
    carLink: com.example.gnssguard.nav.can.CarLink,
    carMessage: String,
    carDetails: String,
    car: com.example.gnssguard.nav.CarProfile?,
    carInUse: Boolean,
    onOpenCarProfile: () -> Unit,
    onBuiltInCar: () -> Unit,
    monitoringStarted: Boolean,
    detector: DetectorState?,
    navRunning: Boolean,
    onNavToggle: () -> Unit,
    onMonitoringToggle: () -> Unit,
    onRecordingToggle: () -> Unit
) {
    // Ticks once per second so "N s ago" labels stay current even when no new data arrives.
    val nowElapsedMillis by androidx.compose.runtime.produceState(SystemClock.elapsedRealtime()) {
        while (true) {
            value = SystemClock.elapsedRealtime()
            kotlinx.coroutines.delay(1_000)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            // targetSdk 35 draws edge-to-edge: keep content clear of the status and navigation bars.
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        val context = androidx.compose.ui.platform.LocalContext.current
        val versionLabel = remember {
            runCatching {
                val info = context.packageManager.getPackageInfo(context.packageName, 0)
                "v${info.versionName} (${info.longVersionCode})"
            }.getOrDefault("v?")
        }
        Column {
            Text("Inner Compass", style = MaterialTheme.typography.headlineMedium)
            Text("Car Navigation", style = MaterialTheme.typography.titleMedium)
        }

        Spacer(Modifier.height(6.dp))
        val lastFixAgeSeconds = location?.let { (nowElapsedMillis - it.elapsedRealtimeNanos / 1_000_000L) / 1000 }
        IntegrityBanner(monitoringStarted, detector, lastFixAgeSeconds, onMonitoringToggle)

        Spacer(Modifier.height(6.dp))
        if (car != null) CarCard(car, carLink, carInUse, onOpenCarProfile, onBuiltInCar)
        if (carMessage.isNotEmpty()) Text(carMessage, style = MaterialTheme.typography.bodySmall)

        Spacer(Modifier.height(6.dp))
        MainButton(
            if (navRunning) "BACK TO REAL GPS" else "NAVIGATE WITHOUT GPS",
            active = navRunning, color = AppColors.Action, contentColor = Color.White, onClick = onNavToggle
        )
        MainButton(
            if (recording.isRecording) "STOP RECORDING" else "START RECORDING",
            active = recording.isRecording, color = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurface, onClick = onRecordingToggle
        )
        // The file being written, the saved file or an error; nothing before the first recording.
        if (recording.isRecording) Text("Recording: ${recording.message}", style = MaterialTheme.typography.bodySmall)
        else if (recording != CsvLogger.RecordingState()) Text(recording.message, style = MaterialTheme.typography.bodySmall)

        var showDetails by rememberSaveable { mutableStateOf(false) }
        var settingsOpen by remember { mutableStateOf(false) }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            androidx.compose.material3.TextButton(onClick = { showDetails = !showDetails }) {
                Text(if (showDetails) "▼  HIDE DETAILS" else "▶  DETAILS")
            }
            androidx.compose.material3.TextButton(onClick = { settingsOpen = true }) { Text("SETTINGS") }
        }
        if (settingsOpen) SettingsDialog(lightTheme, onLightTheme, versionLabel) { settingsOpen = false }
        if (showDetails) {
            Details(location, snapshot, rawMeasurements, receiverFix, monitoringStarted, detector, carDetails, nowElapsedMillis)
        }
    }
}

/** One of the two everyday actions. Red while [active], when a tap stops it. */
@androidx.compose.runtime.Composable
private fun MainButton(label: String, active: Boolean, color: Color, contentColor: Color, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
        shape = MaterialTheme.shapes.medium,
        colors = if (active) {
            ButtonDefaults.buttonColors(containerColor = Color(0xFFEF9A9A), contentColor = Color(0xFF3E1717))
        } else {
            ButtonDefaults.buttonColors(containerColor = color, contentColor = contentColor)
        }
    ) {
        Text(label, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    }
}

/** Raw GNSS readings for people who want to see how the receiver behaves. Hidden until asked for. */
@androidx.compose.runtime.Composable
private fun Details(
    location: android.location.Location?,
    snapshot: GnssSnapshot,
    rawMeasurements: List<RawGnssMeasurement>,
    receiverFix: com.example.gnssguard.nav.ReceiverFix?,
    monitoringStarted: Boolean,
    detector: DetectorState?,
    carDetails: String,
    nowElapsedMillis: Long
) {
    val used = snapshot.satellites.count { it.usedInFix }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            "Navigation needs Inner Compass as the mock location app (Developer options > Select mock location app).",
            style = MaterialTheme.typography.bodySmall
        )
        Text(carDetails, style = MaterialTheme.typography.bodySmall)
        if (monitoringStarted && detector != null) {
            Text(
                "Detector: ${qualityText(detector.quality)} • " +
                    (detector.evidence.joinToString(", ") { it.name.lowercase().replace('_', ' ') }.ifEmpty { "no signs of a problem" }),
                style = MaterialTheme.typography.bodySmall
            )
        }
        HorizontalDivider()

        Text("LOCATION", style = MaterialTheme.typography.titleMedium)

        if (!monitoringStarted) {
            Text("Monitoring is off")
        } else {
            // Stays real while "I'm here" replaces the phone's location, so it shows that real GPS is being recorded.
            val age = receiverFix?.let { (nowElapsedMillis - it.elapsedRealtimeNanos / 1_000_000L).coerceAtLeast(0) / 1000 }
            Text(
                if (receiverFix == null || age == null) "Real GPS (receiver): no position yet"
                else "Real GPS (receiver): %.5f, %.5f • %s".format(
                    Locale.US, receiverFix.latitude, receiverFix.longitude, ageText(age)
                ),
                color = if (age == null || age > 5) MaterialTheme.colorScheme.error else Color.Unspecified
            )
        }
        if (location != null) {
            val ageSeconds = (nowElapsedMillis - location.elapsedRealtimeNanos / 1_000_000L) / 1000
            Text(
                "Last fix: ${ageText(ageSeconds)}",
                color = if (ageSeconds > 5) MaterialTheme.colorScheme.error else Color.Unspecified
            )
            Text("Latitude: %.7f".format(Locale.US, location.latitude))
            Text("Longitude: %.7f".format(Locale.US, location.longitude))
            Text(
                "Accuracy: " + if (location.hasAccuracy()) "%.1f m".format(Locale.US, location.accuracy) else "N/A"
            )
            Text(
                "Speed: " + if (location.hasSpeed()) "%.1f km/h".format(Locale.US, location.speed * 3.6f) else "N/A"
            )
            Text(
                "Bearing: " + if (location.hasBearing()) "%.1f°".format(Locale.US, location.bearing) else "N/A"
            )
        } else if (monitoringStarted) {
            Text("Waiting for GNSS location...")
        }

        Spacer(Modifier.height(10.dp))
        HorizontalDivider()
        Spacer(Modifier.height(10.dp))

        Text("GNSS SUMMARY", style = MaterialTheme.typography.titleMedium)
        if (monitoringStarted) {
            Text(
                "GNSS engine: ${if (snapshot.engineRunning) "running" else "not running"}",
                style = MaterialTheme.typography.bodySmall
            )
            val statusAge = snapshot.statusUpdatedAtElapsedMillis?.let { (nowElapsedMillis - it) / 1000 }
            val rawAge = snapshot.measurementsUpdatedAtElapsedMillis?.let { (nowElapsedMillis - it) / 1000 }
            val stale = statusAge == null || statusAge > 5
            Text(
                "Satellite data: " + (statusAge?.let(::ageText) ?: "none received this session") +
                    " • Raw: " + (rawAge?.let(::ageText) ?: "none"),
                style = MaterialTheme.typography.bodySmall,
                color = if (stale) MaterialTheme.colorScheme.error else Color.Unspecified
            )
        }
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

        HorizontalDivider()
        ConstellationDashboard(snapshot, rawMeasurements)
    }
}

/** The car: whose CAN signals are used (a tap on it lets the user choose another one), and whether they arrive. */
@androidx.compose.runtime.Composable
private fun CarCard(
    car: com.example.gnssguard.nav.CarProfile,
    link: com.example.gnssguard.nav.can.CarLink,
    inUse: Boolean,
    onOpen: () -> Unit,
    onBuiltIn: () -> Unit
) {
    var choosing by remember { mutableStateOf(false) }
    androidx.compose.material3.OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = !inUse, role = androidx.compose.ui.semantics.Role.Button) { choosing = true }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text("CAR PROFILE", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(car.name, style = MaterialTheme.typography.titleMedium)
                if (!car.verified) {
                    Text(
                        "Experimental profile: compare it with real GPS before you rely on it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (inUse) {
                    Text(
                        "Stop navigation and recording to change it",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (!inUse) {
                Surface(color = MaterialTheme.colorScheme.primary, shape = MaterialTheme.shapes.small) {
                    Text("CHANGE", Modifier.padding(horizontal = 14.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        CarLinkBand(link)
    }
    if (choosing) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text("Car profile") },
            text = { Text("A profile tells the app where your car keeps speed and turning on its CAN bus. AI_CAR_SETUP.md explains how to make one.") },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { choosing = false; onOpen() }) { Text("Open a file") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { choosing = false; onBuiltIn() }) { Text("Honda Accord 2011") }
            }
        )
    }
}

/** Green while car data arrives, amber when something has to be done, grey without the adapter. Always in words too. */
@androidx.compose.runtime.Composable
private fun CarLinkBand(link: com.example.gnssguard.nav.can.CarLink) {
    val (background, foreground) = when (link.level) {
        com.example.gnssguard.nav.can.CarLink.Level.OK -> AppColors.Good to Color.White
        com.example.gnssguard.nav.can.CarLink.Level.ATTENTION -> AppColors.Warning to AppColors.OnWarning
        com.example.gnssguard.nav.can.CarLink.Level.OFF ->
            MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(color = background, contentColor = foreground, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(link.title, style = MaterialTheme.typography.titleMedium)
            if (link.hint.isNotEmpty()) Text(link.hint, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@androidx.compose.runtime.Composable
private fun SettingsDialog(lightTheme: Boolean, onLightTheme: (Boolean) -> Unit, version: String, onClose: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Settings") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text("Light theme", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    androidx.compose.material3.Switch(checked = lightTheme, onCheckedChange = onLightTheme)
                }
                Text("Inner Compass $version", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { androidx.compose.material3.TextButton(onClick = onClose) { Text("Close") } }
    )
}

private fun ageText(seconds: Long): String = when {
    seconds < 2 -> "now"
    seconds < 120 -> "$seconds s ago"
    seconds < 7200 -> "${seconds / 60} min ago"
    else -> "${seconds / 3600} h ago"
}

@androidx.compose.runtime.Composable
private fun IntegrityBanner(monitoringStarted: Boolean, detector: DetectorState?, lastFixAgeSeconds: Long?, onToggle: () -> Unit) {
    val (label, background, foreground) = when {
        !monitoringStarted -> Triple("Integrity: monitoring off", MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
        detector == null -> Triple("Integrity: starting…", MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
        detector.integrity == IntegrityState.SPOOF_SUSPECTED ->
            Triple("SPOOFING SUSPECTED — do not trust position", AppColors.Bad, Color.White)
        detector.integrity == IntegrityState.INTEGRITY_ANOMALY ->
            Triple("Integrity anomaly — position may be wrong", AppColors.Warning, AppColors.OnWarning)
        detector.integrity == IntegrityState.NORMAL ->
            Triple("Integrity: normal", AppColors.Good, Color.White)
        else -> Triple("Integrity: unknown (${qualityText(detector.quality)})", MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Surface(color = background, contentColor = foreground, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Text(label, style = MaterialTheme.typography.titleLarge)
            if (monitoringStarted) {
                Text(
                    "Last fix: " + (lastFixAgeSeconds?.let(::ageText) ?: "none yet"),
                    style = MaterialTheme.typography.headlineSmall
                )
            }
            androidx.compose.material3.OutlinedButton(
                onClick = onToggle,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = foreground),
                border = androidx.compose.foundation.BorderStroke(1.dp, foreground)
            ) {
                Text(if (monitoringStarted) "STOP MONITORING" else "START MONITORING")
            }
        }
    }
}

private fun qualityText(quality: GnssQualityState): String = when (quality) {
    GnssQualityState.OK -> "GNSS ok"
    GnssQualityState.GNSS_DEGRADED -> "GNSS degraded"
    GnssQualityState.GNSS_LOST -> "GNSS lost"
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
            val statusSvids = statusSatellites.map { it.svid }.toSet()
            // Satellites with raw measurements but no entry in the latest GnssStatus callback.
            val rawOnlyCount = signals.map { it.svid }.distinct().count { it !in statusSvids }
            val rawOnlyText = if (rawOnlyCount > 0) " • +$rawOnlyCount raw only" else ""
            val isExpanded = expandedConstellations[type] ?: true

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expandedConstellations[type] = !isExpanded },
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(if (isExpanded) "▼" else "▶", style = MaterialTheme.typography.bodySmall)
                Text(name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Text("${statusSatellites.size} / $usedCount used$rawOnlyText", style = MaterialTheme.typography.bodySmall)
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
                    Text(
                        "Visible ${statusSatellites.size} • Used in fix $usedCount$rawOnlyText" +
                            if (rawOnlyCount > 0) " (marked ?)" else "",
                        style = MaterialTheme.typography.bodySmall
                    )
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
