# Inner Compass — Codex Instructions

## Project context

This repository contains **Inner Compass**, an Android/Kotlin project investigating navigation resilience during GNSS spoofing and jamming.

Read `PROJECT_CONTEXT.md` before making significant changes.

The primary test device is:

- Samsung Galaxy S24
- Android 16

GNSS monitoring, recording, the live integrity detector and navigation without GPS (dead reckoning with car data, road matching, mock location) are implemented. `README.md` describes how they work.

---

## General development rules

- Work with the existing repository.
- Make the smallest reasonable change.
- Preserve working functionality.
- Do not regenerate the project from scratch.
- Do not replace whole files when a focused change is sufficient.
- Do not upgrade AGP, Kotlin, Compose, or other dependencies unless explicitly requested or required by a concrete build problem.
- Prefer official Android APIs.
- When API behavior is uncertain, check the official Android documentation.
- When a button, screen or behavior changes, update `README.md` (Ukrainian), `README.en.md` (English, kept in step with it), `AI_CAR_SETUP.md` and `COMPATIBILITY.md` where they mention it.

---

## Build/debugging workflow

When a build fails:

1. Inspect the actual compiler/build output.
2. Identify the first meaningful error.
3. Determine the root cause.
4. Make the smallest fix.
5. Rebuild.
6. Verify the result before making additional changes.

Do not guess at compiler errors or perform broad refactors to solve a localized problem.

When reporting a fix, state:

1. what changed
2. why it changed
3. which files changed
4. build/test result
5. any remaining issue

---

## GNSS requirements

The raw GNSS measurement pipeline is core functionality.

Do not remove or bypass:

- `GnssMeasurementsEvent.Callback`
- C/N0
- AGC
- GNSS time
- constellation information

AGC is optional.

Always check:

```kotlin
measurement.hasAutomaticGainControlLevelDb()
```

before reading:

```kotlin
measurement.automaticGainControlLevelDb
```

Never use:

```kotlin
measurement.agcDb
```

because that is not the Android `GnssMeasurement` API.

---

## GNSS clock handling

Do not directly compare or subtract:

```kotlin
event.clock.timeNanos
```

with:

```kotlin
SystemClock.elapsedRealtime()
```

without correctly accounting for their different clock domains.

---

## Logging architecture

CSV logging at approximately 1 Hz is implemented in `CsvLogger.kt`; CAN frames are recorded by `nav/can/CanRecorder.kt`.

Do not perform file I/O directly from high-frequency GNSS callbacks.

Keep this architecture:

```text
GNSS callback
    ↓
in-memory state/snapshot
    ↓
periodic logger (~1 Hz)
    ↓
CSV file
```

The logger should be independent from the GNSS callback as much as practical.

---

## Spoofing/jamming detection

Do not introduce simplistic hard-coded rules such as:

- accuracy > X = spoofing
- location jump > X = spoofing
- AGC < X = spoofing

Changes to the detector should be checked against the recorded data (`tools/gnss-offline-replay`).

Detection should consider temporal behavior and multiple indicators.

---

## Current scope

Do not implement the following unless explicitly requested:

- external GNSS reference station
- DGNSS/RTK correction infrastructure
- anything that transmits on the car's CAN bus: the adapter stays listen-only

The first two belong to later phases.

---

## Existing implementation details

Current package:

```text
com.example.gnssguard
```

Do not rename the package/application ID merely because the project display name is **Inner Compass**.

Current important source files:

```text
app/src/main/java/com/example/gnssguard/
├── MainActivity.kt              main screen
├── AppTheme.kt                  dark and light theme
├── MonitoringController.kt      owner of monitoring, recording and the detector
├── MonitoringService.kt         keeps them running in the background
├── GnssMonitor.kt, LocationRepository.kt, GnssModels.kt
├── GnssIntegrityDetector.kt     spoofing detector
├── CsvLogger.kt
└── nav/                         navigation without GPS
    ├── NavAssistService.kt      ties it together
    ├── NavOverlay.kt, MiniMapView.kt, MapHeading.kt   "I'm here" button and map
    ├── DeadReckoningEngine.kt, HeadingFusion.kt
    ├── RoadSnapper.kt, RoadMatcher.kt, RoadTiles.kt
    ├── CarProfile.kt, CarCanDecoder.kt
    ├── MockLocationPublisher.kt
    └── can/                     CANable reader, listen-only
```

Current Android configuration:

- compileSdk 35
- minSdk 29
- targetSdk 35
- Java 17
- Kotlin 2.0.21
- AGP 8.7.3
- Compose BOM 2025.01.01

---

## Preserve known fixes

Do not regress the following fixes:

### Compose BOM

Compose dependencies use:

```kotlin
implementation(platform("androidx.compose:compose-bom:2025.01.01"))
```

### AGC API

Use:

```kotlin
measurement.hasAutomaticGainControlLevelDb()
measurement.automaticGainControlLevelDb
```

### C/N0 type

The current implementation explicitly uses:

```kotlin
val cn0Values: List<Float>
```

and:

```kotlin
measurement.cn0DbHz.toFloat()
```

This avoids a Kotlin numeric type inference problem previously encountered around `maxOrNull()`.

---

## Quality expectations

Prefer simple, readable Kotlin over clever abstractions.

Avoid unnecessary architecture changes.

Do not hide compiler warnings/errors by suppressing them unless there is a clear, documented reason.

Do not remove diagnostic data simply because it is inconvenient to display.

When adding a feature, preserve the ability to inspect raw GNSS behavior.

