# Dead-reckoning replay (no-hardware navigation test)

Goal: measure how far a phone-only position estimate (gyro heading + stop detection +
accelerometer speed) drifts on real drives. It was made before the "I'm here" navigation,
which now takes speed from the car and is described in the main [README](../../README.md).

## 1. Record a drive

Among the files of each recording, Inner Compass writes:
`Downloads/GNSS Resilience/gnss_motion_<session>.csv`
(accelerometer, gyroscope, gravity, game rotation vector at ~50 Hz, plus every GNSS fix).

Before driving:
- Use a drive where GNSS is **normal** (not spoofed); GNSS is the ground truth.
- Put the phone in a **rigid mount** and don't touch it during the drive. Moving the phone
  in the mount breaks the calibration for the rest of the recording.
- Plug the phone into the charger: GNSS + 50 Hz sensors use extra battery. From v0.3.0
  recording runs in a foreground service (notification "Inner Compass is monitoring"),
  so the screen can be off.
- Press START RECORDING while parked, before you set off. Press STOP RECORDING after parking.
  Set it up before driving and don't operate the phone while moving.

A good test drive: 15-30 min of normal city driving with traffic lights, turns, and a few
stops in the **first 3 minutes** (the replay uses that period for calibration).
A second drive with a longer stretch of open road is useful for comparison.

## 2. Replay on the Mac

```sh
python3 tools/dead-reckoning-replay/dr_replay.py "path/to/gnss_motion_<session>.csv"
# simulate tapping "I'm here" every 2 minutes:
python3 tools/dead-reckoning-replay/dr_replay.py FILE --reanchor-every 120
# options: --calib 180 (calibration seconds), --stop-acc-std, --stop-gyro (stop detector thresholds)
```

No packages needed. Output goes to `dr_output/` next to the CSV:
- `*_summary.md`: error after 30 s / 1 / 2 / 5 min and at the end, for three estimators
  - `imu`: gyro heading + IMU speed (what the phone could do alone)
  - `gyro+gnssv`: gyro heading + true speed (heading error only)
  - `gnssh+imuv`: true bearing + IMU speed (distance error only)
- `*_tracks.svg`: estimated vs GNSS tracks (open in a browser)
- per-estimator CSV of error over time

## Self-test

`make_synthetic_drive.py` generates a simulated drive to check that the pipeline runs.
Synthetic noise is idealised, so its errors are much smaller than real drives will be.

```sh
python3 tools/dead-reckoning-replay/make_synthetic_drive.py /tmp/gnss_motion_SYNTH.csv
python3 tools/dead-reckoning-replay/dr_replay.py /tmp/gnss_motion_SYNTH.csv --calib 240
```

## Assumptions to check on the first real file

- SensorEvent.timestamp and Location.elapsedRealtimeNanos share the elapsedRealtime clock
  (true on modern devices; the script warns if they differ by > 10 min).
- The yaw sign and car-forward axis are learned from GNSS during calibration; the summary
  prints both with a fit quality (R^2). A low R^2 means too little accelerating/braking
  in the calibration window.
