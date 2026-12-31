# Inner Compass — Project Context

## 1. Project overview

**Project name:** Inner Compass: Car Navigation (short name, used under the app icon: Inner Compass)

Inner Compass is an Android application for investigating and improving navigation resilience during GNSS jamming and spoofing.

Primary test device:

- Samsung Galaxy S24
- Android 16
- Kotlin
- Jetpack Compose

State on 31 December 2026: version 0.9.4. GNSS monitoring, recording, a live integrity detector and navigation without GPS are implemented. `README.md` describes how they work and how accurate they are; this file gives the background and the decisions behind them.

---

## 2. Problem being investigated

The relevant threat is not only GNSS signal loss.

During GNSS interference in Ukraine, a phone can receive a plausible-looking but incorrect position rather than simply reporting no location.

The observed behavior motivating this project includes the phone being spoofed to a geographically incorrect location, potentially thousands of kilometers away.

Therefore the application must distinguish between:

- GNSS unavailable
- GNSS weak/degraded
- GNSS apparently healthy
- GNSS measurements that are internally suspicious/inconsistent

The long-term objective is to maintain useful navigation information despite GNSS interference.

---

## 3. Long-term roadmap

### Phase 1 — GNSS Monitor (implemented)

Collects:

- latitude / longitude
- accuracy
- speed
- bearing
- visible satellites
- satellites used in fix
- raw GNSS measurement count
- C/N0
- AGC
- constellation
- GNSS time
- frequency/band information
- carrier phase / ADR where available
- persistent logs

### Phase 2 — External GNSS reference station

Potential hardware:

- external GNSS antenna in a suitable balcony/roof location
- GNSS receiver
- Raspberry Pi or similar computer
- trusted reference position

Purpose:

Provide an independent GNSS reference and potentially enable real corrections later.

This phase is not implemented yet.

### Phase 3 — Reference server

Potential future architecture:

GNSS reference station
→ local/network server
→ phone

Potential data:

- reference position
- integrity information
- differential GNSS / DGNSS corrections
- RTK-related data if supported by hardware

Not implemented yet.

### Phase 4 — Phone/reference comparison

Potentially compare:

- phone GNSS observations
- reference station observations
- expected position
- GNSS time
- signal characteristics

Purpose:

Detect and potentially compensate for spoofing.

Not implemented yet.

### Phase 5 — Dead reckoning (implemented)

Speed, yaw rate, wheel speeds and reverse gear come from the car's CAN bus (CANable Pro, listen-only); the phone adds its gyroscope and gravity sensor. The result is kept on an offline road map of Ukraine. Which signals an individual car has is described by a car profile (`AI_CAR_SETUP.md`).

Purpose:

Continue estimating movement while GNSS is unreliable.

### Phase 6 — Navigation-app integration (implemented)

The calculated position is given to Google Maps, or to all apps, as an Android mock location.

---

## 4. Important conceptual decisions

### Raw GNSS is important

Do not rely exclusively on Android's final/fused location.

The project is specifically interested in raw GNSS observations because they can expose information about the signal environment and receiver behavior.

Important signals include:

- C/N0
- AGC, when available
- satellite/constellation distribution
- measurement availability
- GNSS time
- carrier phase/ADR where available
- location/velocity consistency

### AGC is optional

Android does not guarantee AGC support on every device.

Always check:

```kotlin
measurement.hasAutomaticGainControlLevelDb()
```

before reading:

```kotlin
measurement.automaticGainControlLevelDb
```

Do not use the nonexistent property:

```kotlin
measurement.agcDb
```

### Do not use simplistic spoofing rules

Avoid rules such as:

- accuracy > X means spoofing
- location moved > X means spoofing
- AGC < X means spoofing

These can produce false positives.

The detector (`GnssIntegrityDetector.kt`) therefore uses temporal behavior and multiple indicators. Check changes to it against recorded data with `tools/gnss-offline-replay`.

---

## 5. Current project status

The application successfully builds and runs on the Samsung Galaxy S24.

Main screen, top to bottom:

- GNSS integrity state, with START / STOP MONITORING
- car card: car profile with CHANGE, and the CANable status (green, amber, grey)
- NAVIGATE WITHOUT GPS / BACK TO REAL GPS
- START / STOP RECORDING
- DETAILS (hidden by default): location, GNSS summary, constellations, signal frequencies
- SETTINGS: light theme (dark is the default), app version

A floating "I'm here" button opens a map over other apps, where the driver sets the place and direction.

Not implemented: a GNSS reference station, a reference server and GNSS corrections (phases 2 to 4).

---

## 6. First hardware test (autumn 2026)

Tested on Samsung Galaxy S24.

Initial observation:

- Satellites visible: 8
- Used in fix: 0
- Raw measurements: 8
- Average C/N0: 22.1 dB-Hz
- Max C/N0: 26.0 dB-Hz
- Average AGC: 5.20 dB
- BeiDou: 4
- GPS: 3
- Galileo: 1
- Accuracy: 75 m

After approximately 2–3 minutes:

- Satellites visible: 11
- Used in fix: 9
- Raw measurements: 11
- Average C/N0: 21.0 dB-Hz
- Max C/N0: 26.0 dB-Hz
- Average AGC: 6.50 dB
- Accuracy: 0.5 m
- BeiDou: 4
- GLONASS: 1
- GPS: 5
- Galileo: 1

The coordinates stayed stable.

This confirms that the S24 exposes:

- raw GNSS measurements
- C/N0
- AGC
- constellation information
- satellites used in fix

The GNSS monitor therefore has the required basic data pipeline working.

---

## 7. Current source structure

Package:

```text
com.example.gnssguard
```

The main source files are listed in `AGENTS.md`.

Note: the current Android application/package identifiers still use `com.example.gnssguard`. The project display/name is being treated as **Inner Compass**. Do not rename package/application IDs unless explicitly requested.

---

## 8. Current data models

See `GnssModels.kt` (satellites, snapshot, raw measurements) and `GnssDetectorModels.kt` (detector input, evidence and state).

---

## 9. Current GNSS monitor

`GnssMonitor` uses:

- `LocationManager`
- `GnssStatus.Callback`
- `GnssMeasurementsEvent.Callback`

Satellite status currently collects:

- `getSvid()`
- `getConstellationType()`
- `getCn0DbHz()`
- `usedInFix()`

Raw measurements currently collect:

- `measurement.cn0DbHz`
- `measurement.hasAutomaticGainControlLevelDb()`
- `measurement.automaticGainControlLevelDb`
- `event.clock.timeNanos`
- the other per-signal fields of `RawGnssMeasurement` in `GnssModels.kt`

The C/N0 list is explicitly typed as `List<Float>` to avoid Kotlin numeric type inference issues:

```kotlin
val cn0Values: List<Float> = measurements
    .map { measurement ->
        measurement.cn0DbHz.toFloat()
    }
    .filter { cn0 ->
        cn0.isFinite() && cn0 > 0f
    }
```

---

## 10. Known issues already fixed

### Compose dependency resolution

Initial build failed because Compose dependencies had no version/BOM.

Fixed by adding:

```kotlin
implementation(platform("androidx.compose:compose-bom:2025.01.01"))
```

and using versionless Compose dependencies.

### Incorrect AGC property

Incorrect:

```kotlin
measurement.agcDb
```

Correct:

```kotlin
measurement.hasAutomaticGainControlLevelDb()
measurement.automaticGainControlLevelDb
```

### Clock-domain mistake

Do not directly subtract:

```kotlin
event.clock.timeNanos
```

from:

```kotlin
SystemClock.elapsedRealtime()
```

They are different clock domains.

The receiver clock value is stored as `measurementClockTimeNanos` and is not compared with other clocks.

Any future time-consistency implementation must account for Android GNSS clock semantics correctly.

### Kotlin numeric type inference

`cn0Values.maxOrNull()` caused a compiler type mismatch.

Fixed by explicitly declaring:

```kotlin
val cn0Values: List<Float>
```

and converting:

```kotlin
measurement.cn0DbHz.toFloat()
```

The current project builds successfully after these fixes.

---

## 11. Current LocationRepository

`LocationRepository` uses:

```kotlin
LocationManager.GPS_PROVIDER
```

rather than fused location.

This is intentional, because the project is focused on GNSS behavior.

It provides:

- latitude
- longitude
- accuracy
- speed
- bearing

for display, recording and the integrity detector.

---

## 12. Current MainActivity

`MainActivity` only shows state and forwards button presses:

- requests the location, notification and "display over other apps" permissions
- `MonitoringController` owns monitoring, recording and the detector; `MonitoringService` keeps them running with the screen off
- `NavAssistService` runs the navigation without GPS
- monitoring does not start by itself: the user presses START MONITORING, or START RECORDING, which starts both
- while the screen is visible, the CANable is read (listen-only) to show its status

---

## 13. Gradle configuration

Current versions:

- Android Gradle Plugin: 8.7.3
- Kotlin: 2.0.21
- Compose Kotlin plugin: 2.0.21
- compileSdk: 35
- minSdk: 29
- targetSdk: 35
- Java: 17

Dependencies include:

```kotlin
implementation("androidx.core:core-ktx:1.15.0")
implementation("com.google.android.gms:play-services-location:21.3.0")
implementation("androidx.activity:activity-compose:1.10.0")
implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

implementation(platform("androidx.compose:compose-bom:2025.01.01"))

implementation("androidx.compose.ui:ui")
implementation("androidx.compose.ui:ui-tooling-preview")
implementation("androidx.compose.material3:material3")

debugImplementation("androidx.compose.ui:ui-tooling")
```

Do not upgrade these versions unless explicitly requested or required by a concrete build problem.

---

## 14. Recording

START RECORDING writes these files to `Downloads/GNSS Resilience` (the folder keeps the project's old name on purpose, so that new recordings stay beside the old ones):

| File | Content |
|---|---|
| `gnss_log_*.csv` | One row a second: position, satellites, C/N0, AGC, detector state |
| `gnss_measurements_*.csv` | Raw measurements of every signal |
| `gnss_motion_*.csv` | Phone sensors at about 50 Hz and GNSS fixes |
| `gnss_receiver_*.csv` | Position straight from the GNSS receiver, also while the phone's location is replaced |
| `gnss_nav_*.csv` | What the navigation without GPS did |
| `gnss_can_*.log.gz` | All CAN frames, if the CANable is connected |

### Logging architecture

Do not perform file I/O inside the high-frequency GNSS callbacks.

Prefer:

```text
GNSS callback
    ↓
in-memory snapshot
    ↓
periodic logger (~1 Hz)
    ↓
CSV file
```

This keeps storage and UI work away from the GNSS callback.

---

## 15. Future analysis plan

1. Record more normal drives, in different places and seasons.
2. Record real interference and spoofing when it happens.
3. Compare the temporal behavior of C/N0, AGC, satellites, constellations, position, speed and GNSS time.
4. Replay the recordings through the detector and the navigation before changing thresholds or constants.

---

## 16. Official Android references

Raw GNSS measurements:

https://developer.android.com/develop/sensors-and-location/sensors/gnss

Android spoof/jam documentation:

https://developer.android.com/develop/sensors-and-location/sensors/gnss-spoof-jam

Prefer official Android documentation when resolving API behavior.
