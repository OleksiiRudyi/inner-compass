# GNSS Guard — Phase 1

Android prototype for investigating GNSS spoofing/jamming on a Samsung Galaxy S24.

## Current functionality

- GNSS location from `GPS_PROVIDER`
- Satellite count
- Satellites used in fix
- Raw GNSS measurement count
- C/N0 statistics
- AGC statistics when exposed by the device
- GNSS constellation counts
- Basic live UI

## Important

This version intentionally does NOT:
- replace system location
- provide mock locations
- perform dead reckoning
- attempt to defeat or transmit against GNSS interference
- apply spoofing thresholds yet

The goal of Phase 1 is to establish what raw measurements the S24 exposes.

## Run

Open the project in Android Studio, let Gradle sync, connect the Galaxy S24 with USB debugging enabled, and run the `app` configuration.

Grant precise location permission when requested.

For the first test, use the phone in normal GNSS conditions and take a screenshot of the GNSS section.

The next iteration will add persistent CSV logging and an event marker so we can compare normal GNSS behavior with the spoofed state.
