# Which car signals improve dead reckoning (replay of the 2026-12-20 drives)

GNSS Guard v0.5.0 (code 7). Both drives replayed with GNSS hidden after an anchor (true position and bearing taken from the phone's GNSS fix, as a perfect "I'm here" tap). Error = distance to the GNSS fix.

- **Anchors every 30 s** while moving: median / 90th percentile error after 1, 2 and 5 minutes. This is what you see between "I'm here" taps.
- **Whole drive**: one anchor 70 s in, no re-anchor: error at the end / median over the drive.
- Drive 1 = `09_drive` (19 min, 5.0 km). Drive 2 = `10_drive_back` (16 min, 4.0 km). Speed is CAN 0x158 in every row.

> This is the record of the tests on v0.5.0. Changed since then: `HondaFCanDecoder` became `CarCanDecoder`, which reads the IDs from a car profile; the app does detect a phone moved by hand and then uses the car's yaw sensor alone; road matching was added. The app is now called Inner Compass. Current accuracy: main [README](../../README.md).

## Result: what made the cut

| Signal | CAN | Kept? | Why |
|---|---|---|---|
| Vehicle speed | 0x158 | **yes** | Already the speed source. Within 0.2% of GNSS distance on both drives. |
| Yaw rate | 0x097 | **yes, fused with the phone gyro** | Phone gyro is better short-term, the car sensor has a more stable bias. A complementary filter (10-min time constant) cut the whole-drive error by 3-6x. |
| Standstill | 0x1D0 all wheels 0 **and** 0x097 at its rest value | **yes** | Re-measuring the gyro bias at stops is the biggest single win, but only at real stops: wheel speeds read 0 while creeping in a car park and learning there wrecked the bias. |
| Reverse gear | 0x188 byte 3 = 0x02 | **yes** | Speed has no sign. Drive 2: whole-drive end error 27 -> 10 m, 1-min p90 15 -> 10 m. Drive 1: neutral (79 vs 86 m). One byte, physically required for parking. |
| Rear wheel-speed difference | 0x1D0 | no | Worse in every mix (e.g. drive 1 whole drive 86 -> 129 m). Wheel speeds have 0.1 deg/s resolution per count and the left/right scale differs between drives. |
| Steering angle x speed | 0x156 | no | Much worse (5-min p90 37 -> 191 m): understeer and slip make it a poor yaw source. |
| Odometer | 0x158 byte 6 | no | Agrees with integrated 0x158 speed to 0.05% (5,010 vs 5,009 m, 3,960 vs 3,958 m): nothing to correct. |
| Blinkers, brake, RPM, throttle | | no | No position value now. Blinkers may help the later "snap to intersection". |
| Phone-moved-in-mount guard | | no | Mixed results (better on one drive, worse on the other). |

## Ablation (Python, `final.py`)

### Drive 1

| variant | 1 min | 2 min | 5 min | whole drive: end / median |
|---|---|---|---|---|
| v0.4 logic + CAN speed (phone gyro, wheels-only stop) | 6 / 18 m | 11 / 35 m | 46 / 96 m | 475 / 230 m |
| **v0.5: phone + CAN yaw, clean standstill, reverse sign** | 5 / 14 m | 8 / 18 m | 28 / 37 m | 86 / 39 m |
| without reverse sign | 6 / 13 m | 9 / 19 m | 27 / 38 m | 79 / 39 m |
| without clean standstill | 5 / 15 m | 7 / 20 m | 32 / 48 m | 119 / 74 m |
| without CAN yaw (phone only) | 6 / 15 m | 10 / 20 m | 19 / 44 m | 227 / 77 m |
| + rear wheel difference (20%) | 6 / 19 m | 12 / 29 m | 26 / 47 m | 129 / 43 m |
| + steering (10%) | 7 / 18 m | 24 / 50 m | 111 / 191 m | 1086 / 195 m |
| v0.5 with CAN at 25 Hz yaw / 10 Hz speed | 5 / 14 m | 8 / 18 m | 28 / 37 m | 86 / 39 m |

### Drive 2

| variant | 1 min | 2 min | 5 min | whole drive: end / median |
|---|---|---|---|---|
| v0.4 logic + CAN speed | 5 / 16 m | 12 / 24 m | 25 / 56 m | 444 / 255 m |
| **v0.5** | 4 / 10 m | 8 / 27 m | 20 / 31 m | 10 / 12 m |
| without reverse sign | 5 / 15 m | 8 / 28 m | 20 / 33 m | 27 / 13 m |
| without clean standstill | 5 / 12 m | 10 / 24 m | 30 / 50 m | 91 / 71 m |
| without CAN yaw (phone only) | 5 / 9 m | 8 / 32 m | 15 / 48 m | 58 / 17 m |
| + rear wheel difference (20%) | 6 / 17 m | 15 / 32 m | 31 / 45 m | 80 / 42 m |
| + steering (10%) | 6 / 12 m | 15 / 25 m | 80 / 109 m | 470 / 168 m |
| v0.5 with CAN at 25 Hz yaw / 10 Hz speed | 4 / 10 m | 8 / 27 m | 20 / 31 m | 10 / 12 m |

## End to end through the app's Kotlin code (`Replay.kt`)

Logged frames -> `HondaFCanDecoder` -> `HeadingFusion` -> `DeadReckoningEngine`, with the shipped constants. Slightly different anchor set than above (every 30 s from 60 s in).

| drive | mode | 1 min | 2 min | 5 min | whole drive: end / median |
|---|---|---|---|---|---|
| 1 | v0.4 logic + CAN speed | 6 / 18 m | 9 / 33 m | 27 / 121 m | 603 / 240 m |
| 1 | **v0.5** | 5 / 15 m | 8 / 21 m | 20 / 52 m | **107 / 67 m** |
| 2 | v0.4 logic + CAN speed | 5 / 18 m | 13 / 22 m | 20 / 45 m | 352 / 192 m |
| 2 | **v0.5** | 5 / 14 m | 8 / 31 m | 15 / 45 m | **85 / 15 m** |

The 1-2 minute errors barely change (they are dominated by the anchor). The gain is in drift: the 5-minute 90th percentile and the long run without a tap.

## Things learned on the way

- **The car's yaw sensor bias is very stable:** 0x097 reads +0.130 to +0.147 deg/s at every real stop on both drives, plus +0.0435 while moving. The phone's bias wanders more.
- **Wheel speeds read 0 below ~1-2 km/h.** "Stops" in car parks included real turning at up to 0.9 deg/s. Both sensors see it; the rule "the car's yaw sensor must be at its rest value" filters these out.
- **The phone gyro at a stop is noisy** (engine vibration, 0.13-0.19 deg/s std), so the bias learner needs about a 10 s time constant over stopped time, not 2 s.
- Learning the car sensor's rest value quickly (10 s) cost accuracy; 2 minutes (and clamped to 0.14 +/- 0.15 deg/s) is as good as a fixed value and still follows slow temperature drift.
- **Rates:** averaging yaw to 25 Hz and speed to 10 Hz gave identical results to the full 100 Hz bus rate, so the app does that.

## Constants (in `HeadingFusion` / `CanSignals`)

Complementary time constant 600 s, phone bias 10 s, car yaw rest value 0.14 deg/s learned with 120 s, moving offset 0.0435 deg/s, clean stop = wheels 0 for > 2 s and car yaw within 0.1 deg/s of its rest value.

All tuned on these two drives (the 0.0435 offset was learned on drive 1 and held on drive 2). More drives, especially in another season, will tell whether they hold.

## Files

- Python: `load.py` (CAN log -> npz), `phone.py` (phone CSV -> npz), `common.py`, `final.py` (ablation table), `export.py` (events CSV for the Kotlin replay).
- `Replay.kt` (+ `Dump.kt`) and `build.gradle.kts`: JVM project that runs the app's pure-Kotlin files over the exported events.
