# Honda Accord 2011 F-CAN: decode status and capture plan

From labelled captures (01 to 06 parked, engine running) and a drive, `09_drive`, time-aligned with the phone's `gnss_motion` log.

## Headline

- **Yaw rate found: 0x097 bytes 0-1** (100 Hz). Correlation with the phone gyro 0.994. Not KINEMATICS 0x094, but a Honda VSA yaw frame in the same family. 0x1B0 bytes 0-1 carries the same signal (corr 0.993, 50 Hz).
- **Speed and distance confirmed.** Over the drive: GNSS path 5,002 m, CAN odometer 5,010 m, 0x158 speed integrated 5,009 m. 0x158 speed is within 0.4% of GNSS speed; the wheel speeds read 1.5 to 2% high (tyre size); 0x309 (dash) reads 5.4% high, as speedometers do.
- **Steering, brake, gas flag, RPM, gear selector, blinkers, headlights confirmed** from the parked diffs.
- **Time alignment:** CAN time = phone fix time + offset; on this drive the two clocks agreed to within about 0.2 s (Mac clock vs phone `wallTime`), RMS speed difference 0.17 m/s after alignment. No sync manoeuvre is needed if both clocks are network-synced.
- **No capture gap from the laptop lid:** 1,756,551 frames, one 0.5 s gap while the car was stopped, otherwise continuous.

## Second drive, 10_drive_back (validation)

- The phone log covers the whole drive. CAN time = phone fix time - 0.3 s, the same before and after the log gap, so the Mac clock is stable.
- **CAN log gap of 29.2 s** even with caffeinate: the capture process stalled. The car was stopping at that moment, so only about 3 m of motion was lost. After the gap about 0.13 s of stale buffered frames arrive first. Fix for later: log the adapter's hardware timestamp (`frame.timestamp_us`) next to host time, and flag gaps over 0.5 s.
- Speed again matched GNSS (RMS 0.2 m/s), odometer 3,960 m.

### Yaw-bias correction, tested out of sample

The +0.0435 deg/s moving offset was learned on 09_drive and applied unchanged to 10_drive_back (GNSS hidden after the anchor, speed = CAN 0x158):

| Heading source | 1 min | 2 min | 5 min | 10 min | end (≈15 min) | median |
|---|---|---|---|---|---|---|
| CAN yaw, bias from stops only | 24 m | 69 m | 132 m | 367 m | 627 m | 275 m |
| **CAN yaw + drive-1 moving offset** | 16 m | 43 m | 60 m | 83 m | **127 m** | 73 m |
| CAN yaw, fixed zero 0.178 deg/s (drive-1) | 16 m | 42 m | 48 m | 73 m | 114 m | 64 m |
| Phone gyro (bias at stops) | 8 m | 17 m | 26 m | 42 m | 92 m | 36 m |
| CAN yaw + offset, re-anchor every 2 min | | | | | 23 m (max 43 m) | 4 m |
| Phone gyro, re-anchor every 2 min | | | | | 21 m (max 25 m) | 4 m |

- The correction carries over: CAN-only error at the end drops from 627 m to 127 m. The best offset on drive 2 alone would be about 0.05 deg/s (75 m), close to the 0.0435 learned on drive 1, so it looks like a stable property of the sensor, not noise.
- The phone gyro was still slightly better on this drive (heading error 2 deg at the end vs 10 deg for CAN). Plan: fuse both. Use CAN speed always, and use the phone gyro for heading when the phone is mounted and still, with CAN yaw (with the 0.0435 offset) as fallback and as a check that the phone has not moved in its mount.

### GNSS Guard "red while moving" is a detector bug, not jamming

On the second drive: horizontal accuracy 0.5 m, AGC and C/N0 identical moving and stopped, yet integrity was SPOOF_SUSPECTED for 442 of 968 s, 99% of it while moving. The score jumps to 0.35 exactly when speed passes 5 m/s (18 km/h) and clears above about 11 m/s (40 km/h) or when slowing down. Cause: `STATIONARY_POSITION_WITH_REPORTED_SPEED` in `GnssIntegrityDetector.collectGeographicEvidence` flags any 1 s step shorter than `stationaryDistanceMeters` (10 m) + both accuracies (1 m) while reported speed ≥ 5 m/s. At 1 Hz fixes, a car at 18 to 40 km/h always moves less than 11 m per fix, so every normal city speed fires it. The check should compare distance with `reportedSpeed × elapsed` (flag only if the expected travel is much larger than the distance plus tolerance).

## Signal map

| Signal | CAN ID | Bits / formula | Status |
|---|---|---|---|
| Yaw rate | 0x097 | `deg/s = (u16 BE bytes0-1 - 32768) * 0.00372`, positive = clockwise (right turn). Low 4 bits always 0, so effective resolution 0.06 deg/s | **confirmed** (scale ±3% from phone gyro/GNSS bearing; see bias note) |
| Yaw rate (copy) | 0x1B0 | bytes 0-1, same scale, low nibble 0xF | confirmed, 50 Hz |
| Lateral accel? | 0x097 | bytes 3-4 u16 BE, centre 0x200, about 0.027 m/s² per count | tentative (corr 0.76 with v·yaw) |
| Vehicle speed | 0x158 | bytes 0-1 * 0.01 kph | **confirmed**, 0.4% vs GNSS. Best speed source |
| Odometer | 0x158 | byte 6, +1 per 10 m, wraps at 256 | **confirmed** (5,010 m vs GNSS 5,002 m) |
| Engine RPM | 0x158 | bytes 2-3, 1 rpm | **confirmed** (04_throttle: up to ~2,900) |
| Wheel speeds | 0x1D0 | opendbc layout, 0.01 kph | **confirmed**, read ~1.5-2% high: use factor ≈ 0.00982 for true speed. Magnitude only (reverse also positive) |
| Dash speed | 0x309 | bytes 0-1 * 0.01 kph | confirmed, 5.4% high (speedometer) |
| Steering angle | 0x156 | `deg = s16 BE bytes0-1 * -0.1`, positive = left | **confirmed**: ±470 deg lock-to-lock, sign matches yaw; steering ratio ≈ 16 |
| Steering rate | 0x156 | bytes 2-3, **unsigned magnitude**, 1 deg/s | fixed: opendbc's signed -1 factor is wrong here |
| Brake pressed | 0x17C | byte 6 bit 5 (0x20); also byte 4 bit 0 | **confirmed** (03_brake, every press and tap) |
| Brake pressure | 0x1A4 | bytes 0-1 * 0.015625 - 1.609375 (USER_BRAKE) | **confirmed**, proportional to pedal force |
| Gas pressed flag | 0x17C | byte 4 bit 7 (0x80) | **confirmed** |
| Accelerator / throttle | 0x13A byte 1 (fast, 0..~100), 0x136 byte 4 (slower) | | likely; opendbc PEDAL_GAS (0x17C byte 0) stays 0 on this car |
| Gear selector | 0x188 | byte 3 one-hot: P=0x01, R=0x02, N=0x04, D=0x08; byte 4 bit 4 (0x10) = lower position (only one lower position was tried) | **confirmed** |
| Gear engaged | 0x188 | bytes 0-1 (R: 07/06, D 1st: 01/01) | partly |
| Reverse | 0x374 byte 4 = 0xA1, 0x405 byte 1 = 0x02, 0x15A byte 6 = 0x01 | | confirmed (R in 05_gears and both parking manoeuvres in the drive) |
| Blinker lever | 0x294 | byte 0: 0x08 idle, 0x28 left (bit 5), 0x48 right (bit 6) | **confirmed** (06 and the drive) |
| Headlights | 0x294 byte 1 (0x96 -> 0x15), 0x1A6 byte 0 (0..2) | | likely |
| Coolant temp? | 0x324 | byte 2 rises 0x09 -> 0x0F across the session | guess |

0x1AA bytes 0-1 and 0x1B0 bytes 2-3 stay at 0x7FFF the whole drive: they are "no data" fillers, not yaw.

## Yaw bias note (important for dead reckoning)

Bias measured while stopped is ~0.00-0.03 deg/s. While moving, 0x097 shows an extra offset of about +0.04 deg/s relative to the phone gyro, which accumulates to about 30 deg of heading error over 17 min. The phone gyro (bias re-estimated at stops) drifted only about 4 deg against GNSS bearing over the same drive. So for now: phone gyro for heading, CAN 0x158 for speed, and 0x097 as a check or once an online bias estimate exists (for example, update the bias when steering angle ≈ 0 and speed > 20 kph, or fuse with the phone gyro).

## Dead-reckoning results on this drive (GNSS hidden after anchor, error vs GNSS)

| Method | 30 s | 1 min | 2 min | 5 min | end (≈17 min) |
|---|---|---|---|---|---|
| Phone only (dr_replay `imu`) | 101 m | 202 m | 326 m | 749 m | 2,176 m |
| Phone gyro + GNSS speed (dr_replay `gyro+gnssv`) | 6 m | 15 m | 22 m | 25 m | 332 m |
| **Phone gyro + CAN speed** | 19 m | 16 m | 26 m | 90 m | 351 m |
| same, re-anchor every 2 min | | | | | median 9 m, max 98 m |
| CAN yaw + CAN speed, raw | 16 m | 11 m | 10 m | 60 m | 880 m |
| CAN yaw with moving bias removed + CAN speed* | 14 m | 10 m | 11 m | 26 m | 40 m |

\* bias fitted on this same drive, so optimistic. It shows what an online bias estimate could reach.

Why phone-only speed fails: the S24 `GRAV` sensor follows sustained acceleration, so accel minus gravity loses the forward acceleration (fit R² 0.03). Using a fixed "up" vector from the raw accelerometer at each stop gives R² 0.84. `dr_replay.py` should take "up" from stops, not from `GRAV`. Its stop detector also missed 246 of 371 stopped seconds (thresholds too tight with the engine idling); CAN wheel speed = 0 solves that when CAN is available.

## GNSS quality on this drive

The phone's own fixes looked healthy throughout: horizontal accuracy 0.5 m median (2 m at the 99th percentile), speed matching CAN within 0.17 m/s RMS, path length within 0.2% of the CAN odometer, and the L1 AGC was the same moving (4.3 dB) as stopped (4.4 dB). So the yellow/red integrity while moving is probably the app's detector reacting to motion, not real jamming.

## Next captures

- 08 circles in an empty car park (left and right) would pin down the yaw scale and the left/right asymmetry (0.967 vs 0.988 ratio seen today).
- A drive with a longer straight stretch would help estimate the moving yaw bias.

---

# Earlier notes


From the first capture (ignition II, engine off, parked, 8.9 s, 13,547 frames).

## What the first capture shows

- 35 CAN IDs, all 11-bit, at 100 / 50 / 25 / 10 / 5 / 3.4 Hz.
- Every frame passes the Honda 4-bit checksum and the 2-bit rolling counter has no gaps. So wiring, bitrate and listen-only capture are clean, and this is a Honda F-CAN bus.
- Most IDs match comma.ai opendbc's Honda definitions (Nidec-era cars such as Acura ILX 2016 and Civic 2016). opendbc does not list the 2011 Accord, so each mapping below is tentative until a drive confirms it.

## Signals for the GNSS resilience app

| Need | CAN ID | opendbc message | Parked value | Status |
|---|---|---|---|---|
| 4 wheel speeds (best speed source, 50 Hz) | 0x1D0 | WHEEL_SPEEDS | 0.00 kph | likely; confirm when driving |
| Vehicle speed (100 Hz) | 0x158 | ENGINE_DATA.XMISSION_SPEED | 0.00 kph | likely; confirm |
| Vehicle speed (10 Hz, dash) | 0x309 | CAR_SPEED | 0.00 kph | likely; confirm |
| Distance | 0x158 | ENGINE_DATA.ODOMETER (10 m steps, rolls at 2550 m) | 0 | confirm |
| Engine RPM | 0x158 / 0x17C | ENGINE_DATA / POWERTRAIN_DATA | 0 | confirm with engine on |
| Steering angle and rate (100 Hz) | 0x156 | STEERING_SENSORS | +21.4 deg | likely; sign and zero to confirm |
| Gear / reverse | 0x188, 0x1A6 | GEARBOX_AUTO (RDX layout), SCM_BUTTONS.REVERSE_LIGHT | shifter raw 1 | value map unknown |
| Moving / standstill | 0x1B0 | STANDSTILL.WHEELS_MOVING | 0 | confirm |
| Brake | 0x17C, 0x1A4 | BRAKE_PRESSED, VSA_STATUS.USER_BRAKE | 0 | confirm |
| **Yaw rate, lateral accel** | none found | KINEMATICS 0x094 and VEHICLE_DYNAMICS 0x1EA are **absent** | | open question |

Yaw rate candidates: 0x1AA bytes 0-1 and 0x1B0 bytes 2-3 both sit at 0x7FFF while parked, which is a typical zero for an offset-coded sensor. They may also be "no data" fillers. Turning in place will show which (if any) moves. If none do, yaw can be derived from the rear wheel speed difference (left vs right) divided by track width, which is a standard odometry method, or the 2011 VSA may keep its yaw sensor on a private bus not reachable at the OBD port.

Unknown IDs to watch while driving: 0x039, 0x097, 0x136, 0x13A, 0x13F, 0x15A, 0x18E, 0x1AA, 0x1DC, 0x320, 0x377, 0x378, 0x3D7, 0x40C.

## Capture checklist (all passive, listen-only, nothing transmitted)

Run from `tools/can_capture` with the venv active (`source ~/can-env/bin/activate`). Each command writes one file, e.g. `captures/can_<date>_<time>_500k_02_steer_sweep.log`. Use `--quiet` so the terminal stays readable. Keep the car still for the parked steps.

| # | Label | Car state | Command | What to do during the capture |
|---|---|---|---|---|
| 01 | `01_idle_baseline` | engine on, P, wheel straight, hands off, foot off brake | `python can_capture.py --quiet --seconds 30 --label 01_idle_baseline` | Nothing. Touch nothing. This is the reference for every diff below. |
| 02 | `02_steer_sweep` | engine on, P | `python can_capture.py --quiet --seconds 60 --label 02_steer_sweep` | Centre 5 s, slowly to full left, hold 5 s, back to centre 5 s, slowly to full right, hold 5 s, centre 5 s. Then 3 fast left-right wiggles. |
| 03 | `03_brake` | engine on, P | `python can_capture.py --quiet --seconds 40 --label 03_brake` | 5 s off, light press 5 s, off 5 s, hard press 5 s, off 5 s, three quick taps. |
| 04 | `04_throttle` | engine on, P | `python can_capture.py --quiet --seconds 30 --label 04_throttle` | 5 s idle, rev gently to about 2000 rpm and hold 5 s, release, rev to 3000 briefly, release. |
| 05 | `05_gears` | engine on, foot firmly on brake, parking brake on | `python can_capture.py --quiet --seconds 50 --label 05_gears` | P, R, N, D, then each lower position, 5 s each, then back to P. Say the order out loud or write it down. |
| 06 | `06_blinkers_lights` | engine on, P | `python can_capture.py --quiet --seconds 30 --label 06_blinkers` | Left blinker 5 s, off, right blinker 5 s, off, headlights on/off. Easy wins that confirm the DBC fits. |
| 07 | `07_straight_30_50` | driving, phone GNSS logger on | `python can_capture.py --quiet --seconds 180 --label 07_straight_30_50` | Hard-ish stop from about 20 km/h first (sync mark), then steady 30 km/h, then 50 km/h on a straight road. |
| 08 | `08_circles` | empty car park | `python can_capture.py --quiet --seconds 120 --label 08_circles` | One slow full-lock circle left, one right. This is the yaw-rate hunt. |
| 09 | `09_drive` | normal driving, phone GNSS logger on | `python can_capture.py --quiet --seconds 900 --label 09_drive` | 10 to 15 min with stops and turns, sync stop at start and end. |

Steps 01 to 06 need no driving and can be done parked. Do 01 first.

Note the wall-clock time when each action starts (or film the dash on the phone); that lets us line actions up with the log afterwards.

## Finding what changed

```bash
# which bytes move during the steering sweep but not at idle
python can_decode.py captures/<..._02_steer_sweep>.log --diff captures/<..._01_idle_baseline>.log

# per-ID byte activity for one log
python can_decode.py captures/<file>.log --survey

# decoded 50 Hz CSV of the known signals -> decoded/<file>_signals.csv
python can_decode.py captures/<file>.log
```

Expected: the steering diff should show 0x156 bytes 0-3 (angle and rate). Anything else that moves only in that log is a new lead. Send the logs over and I will do the analysis and update the signal map.

## Time alignment with the phone

The CAN log uses the MacBook clock (`t_unix` in the CSV). The S24 GNSS log uses the phone clock. For the first drives, do a clear event both logs see, such as a hard stop from about 20 km/h at the start and end, and align on that. Later, sync both devices to network time before driving.
