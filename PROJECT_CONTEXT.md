# GNSS Resilience — Project Context

## 1. Project overview

**Project name:** GNSS Resilience

GNSS Resilience is an Android application for investigating and improving navigation resilience during GNSS jamming and spoofing.

Primary test device:

- Samsung Galaxy S24
- Android 16
- Kotlin
- Jetpack Compose

The project is currently in **Phase 1: GNSS monitoring and data collection**.

The immediate goal is to characterize the GNSS receiver's normal behavior and collect data that can later be compared with GNSS spoofing/jamming conditions.

The project should not jump directly to hard-coded spoofing decisions. First collect real measurements and establish a baseline.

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

### Phase 1 — GNSS Monitor

Collect:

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
- later: frequency/band information
- later: carrier phase / ADR if available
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

### Phase 5 — Dead reckoning

Potential future sensors:

- accelerometer
- gyroscope
- magnetometer
- rotation vector
- GNSS velocity
- GNSS bearing
- barometer if useful

Purpose:

Continue estimating movement while GNSS is unreliable.

Not implemented yet.

### Phase 6 — Navigation-app integration

Potential future goal:

- provide corrected/mock location to Android
- potentially allow applications such as Waze or Google Maps to use the corrected position

Not implemented yet.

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

The eventual detector should use temporal behavior and multiple independent indicators.

---

## 5. Current project status

The application successfully builds and runs on the Samsung Galaxy S24.

Current UI displays:

### LOCATION

- Latitude
- Longitude
- Accuracy
- Speed
- Bearing

### GNSS STATUS

- Satellites visible
- Used in fix
- Raw measurements
- Average C/N0
- Max C/N0
- Average AGC

### CONSTELLATIONS

- GPS
- GLONASS
- Galileo
- BeiDou
- QZSS
- NavIC
- SBAS
- Other

The current application is diagnostic only.

It does not:

- replace Android system location
- inject mock locations
- integrate with Waze/Google Maps
- perform dead reckoning
- correct spoofed coordinates
- communicate with a reference station
- persist GNSS logs yet

---

## 6. Confirmed hardware test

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

Current files:

```text
app/src/main/java/com/example/gnssguard/
├── GnssModels.kt
├── GnssMonitor.kt
├── LocationRepository.kt
└── MainActivity.kt
```

Note: the current Android application/package identifiers still use `com.example.gnssguard`. The project display/name is being treated as **GNSS Resilience**. Do not rename package/application IDs unless explicitly requested.

---

## 8. Current data models

`GnssModels.kt`:

```kotlin
data class SatelliteInfo(
    val svid: Int,
    val constellation: Int,
    val cn0DbHz: Float,
    val agcDb: Float?,
    val usedInFix: Boolean
)

data class GnssSnapshot(
    val satellites: List<SatelliteInfo> = emptyList(),
    val measurementCount: Int = 0,
    val averageCn0: Double = 0.0,
    val maxCn0: Float = 0f,
    val averageAgc: Double? = null,
    val gnssTimeNanos: Long? = null
)
```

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

Currently GNSS time is simply stored:

```kotlin
gnssTimeNanos = event.clock.timeNanos
```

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

This is intentional for Phase 1 because the project is focused on GNSS behavior.

It provides:

- latitude
- longitude
- accuracy
- speed
- bearing

for display and future consistency analysis.

---

## 12. Current MainActivity

`MainActivity`:

- requests fine/coarse location permission
- initializes `GnssMonitor`
- initializes `LocationRepository`
- displays the Compose UI
- starts monitoring
- stops monitoring in `onDestroy()`

Potential cleanup item:

`startMonitoring()` may potentially be invoked both after permission is granted and from `onCreate()` when permission is already granted.

Review this before adding more complex callbacks/logging.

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

## 14. Immediate next milestone: CSV logging

The next development task is persistent GNSS logging.

Desired behavior:

- START begins monitoring
- user can start/stop recording
- measurements are written to CSV
- target logging interval is approximately 1 second

At minimum record:

```text
timestamp
latitude
longitude
accuracy
speed
bearing
satellitesVisible
satellitesUsedInFix
rawMeasurementCount
averageCn0
maxCn0
averageAgc
gnssTimeNanos
constellation counts
```

Later consider per-satellite data:

- SVID
- constellation
- frequency
- C/N0
- AGC
- measurement state
- ADR/carrier phase
- multipath-related fields where available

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

After CSV logging is implemented:

1. Record normal GNSS operation.
2. Record different environments and conditions.
3. Record real GNSS interference/spoofing events when available.
4. Compare temporal behavior of:
   - C/N0
   - AGC
   - satellite count
   - constellation distribution
   - used-in-fix count
   - measurement availability
   - location
   - accuracy
   - speed/bearing
   - GNSS time

The first objective is receiver characterization and baseline collection.

Only after obtaining real data should spoofing/jamming detection thresholds or models be designed.

---

## 16. Official Android references

Raw GNSS measurements:

https://developer.android.com/develop/sensors-and-location/sensors/gnss

Android spoof/jam documentation:

https://developer.android.com/develop/sensors-and-location/sensors/gnss-spoof-jam

Prefer official Android documentation when resolving API behavior.
