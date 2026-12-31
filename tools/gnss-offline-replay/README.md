# GNSS detector offline replay

This repository-local replay runs the production `GnssIntegrityDetector` over paired CSV captures in `GNSS_data/`. It does not alter detector configuration, copy the input data, or integrate detector behavior into the Android app.

## Run

From the repository root:

```sh
./gradlew :app:testDebugUnitTest --tests com.example.gnssguard.GnssOfflineReplayTest
```

The recordings are not in the repository. Without a `GNSS_data/` folder the test is skipped.

The test discovers pairs named `gnss_log_<session>.csv` and `gnss_measurements_<session>.csv`. The scenario label is the session suffix with its file timestamp prefix removed. It writes one `<scenario>_detector_replay.csv` per pair and a `summary.md` into `GNSS_data/replay_output/`; the report includes the raw row count and maximum nearest-time alignment offset for each pair.

## Timestamp and raw feature mapping

- Snapshot `timestamp` is parsed as its recorded ISO-8601 instant and converted to epoch milliseconds for `DetectorInput.timestampMillis`.
- Raw rows use their recorded ISO-8601 `recordedAt` timestamp only to associate each measurement with the nearest snapshot epoch. This nearest-time association uses the actual recorded timestamps; it assumes no fixed one-second cadence.
- Raw `measurementClockTimeNanos` (and the older `epochGnssTimeNanos` header) is deliberately not used as a UTC timestamp or compared with snapshot time.
- Snapshot position, accuracy, speed, counts, average C/N0 and average AGC map directly from their columns. Blank optional position/speed/accuracy/AGC fields become null. Missing average C/N0 becomes `NaN`; absent integer counts use the non-null model's zero value.
- An epoch without associated raw rows receives `rawFeatures = null`. Otherwise signal IDs/frequencies, latest available received-SV-time per signal, TOW-known/TOW-decoded counts, full-bias availability and finite pseudorange-rate aggregates are derived from raw CSV columns. No raw value is synthesized.

`summary.md` contains per-scenario state percentages, first state timestamps, recovery notes, maximum integrity score and a compact first/last state-transition timeline. The per-epoch CSV retains every valid snapshot epoch and its detector output.
