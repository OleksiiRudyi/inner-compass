# Inner Compass: Car Navigation. Setup for another car, instructions for an AI assistant

**For the person:** give this file and the `tools/car_profile` folder to an AI assistant that can run Python on your files (for example Claude Code). An ordinary chat is not enough, because the recordings have millions of lines. Then say: "Follow AI_CAR_SETUP.md for my car: make, model, year, engine, gearbox."

**For the assistant:** you are helping the owner of a car find four signals on its CAN bus and write them into a *car profile*, a small JSON file. Speak the owner's language and explain each step simply. Go through the steps in order. Never invent an ID, a scale or a test result; if something was not measured, say so.

> Status, 31 December 2026: the script and the profile format were tested on one car, a Honda Accord 2011. On its recordings the script finds the known signals by itself. No other car has been tried. Opening a profile needs app version 0.8.0 or newer (shown in **SETTINGS** at the bottom of the main screen; before 0.9.4, at the top).

## Rules that must not be broken

1. **Listen only.** Never send anything to the car: no OBD requests, no diagnostic commands, no "active tests", no tool in normal (transmitting) mode. If the car can only be read by sending requests, stop: this project does not support it.
2. **No recording with only the ignition on.** Record with the engine running (or the car in "ready" mode), outdoors. Ignition alone can flatten the battery in under half an hour, sooner in winter.
3. **The driver does not touch the phone or laptop while driving.** Start and stop recordings when parked. Reverse and turns are tested in an empty place.
4. **Do not cut or pierce the car's own wires.** Only the plug in the OBD-II port is used.
5. **Warn first.** Before each step in the car, name the practical risks (battery, cold, traffic) and wait for the owner's yes.
6. **Unplug the adapter** if a warning light appears or the car behaves oddly, and do not continue.
7. **A new profile is a test, not navigation**, until step 6 has passed.
8. **Recordings show where the owner drove.** Do not upload them anywhere without the owner's clear consent.

## Step 1. Can this car work?

Ask for make, model, year, market, engine and gearbox. Then look for:

- the car in [COMPATIBILITY.md](COMPATIBILITY.md);
- its CAN database in [opendbc](https://github.com/commaai/opendbc/tree/master/opendbc/dbc) or other public sources;
- whether others have read *broadcast* CAN frames at its OBD-II port.

| What you find | What it means |
|---|---|
| Broadcast frames seen on OBD-II pins 6 and 14 | Good, go on |
| CAN only on other pins, inside the car, or 125 / 250 kbit/s | Possible in principle, but see step 2 |
| A gateway: only diagnostic frames such as `18DAxxxx` or `7E8` | Stop. Rule 1 forbids asking for data |
| Older car with K-line only (many before about 2008) | Stop. There is no CAN to listen to |
| Nothing | Unknown. A short recording will show it |

Tell the owner the honest chance before they buy an adapter.

## Step 2. Connection

Usually **the same wiring fits every car that has CAN on OBD-II**, because the standard fixes the pins:

| Adapter | OBD-II pin |
|---|---|
| CAN-H | 6 |
| CAN-L | 14 |
| GND | 4 (or 5) |

- Leave pin 16 (constant 12 V) and all others unconnected and insulated.
- Pin numbers are moulded into the plug. **Drawings of the car's socket are mirrored compared with the plug.** Check each wire with a multimeter against the moulded numbers; wire colours mean nothing.
- The adapter's 120 ohm resistor must be **off**: the car's bus already has its own.
- Adapter: CANable Pro with candleLight firmware. The app opens it in listen-only mode.
- **Bit rate:** 500 kbit/s is the usual one and is what the app uses until a profile says otherwise. If the recording stays empty and the wiring is right, the car may use 250 kbit/s or keep its bus behind a gateway. To record at another rate, open a temporary profile with that `bitrate`, `"status": "experimental"` and any `speed` field; never navigate with it.
- Some makes have a second CAN on other pins (for example 3 and 11). Rewire only if a reliable source for this exact car says so.

**Quick check (app 0.9.4 or newer):** with the engine running and the adapter plugged in, open the app. The band under **CAR PROFILE** shows:

| Band | Meaning |
|---|---|
| Green, **Car data OK** | Frames arrive, so wiring and bit rate are right. It does **not** mean that the profile fits the car |
| Amber, **No car data** | The adapter works but no frames arrive: engine off, wiring, bit rate or gateway |
| Amber, **CANable needs permission** | Allow USB access on the phone |
| Amber, **CANable problem** | The adapter failed: plug it in again |
| Grey, **CANable not connected** | The phone does not see the adapter: cable, hub or USB OTG |

## Step 3. Record

The phone lies firmly in its mount, and GPS must be working normally: it is the reference. No spoofing or jamming, and **NAVIGATE WITHOUT GPS** stays off.

**Recording A, about 15 minutes:**
1. Start the engine, plug in the adapter, wait for the green **Car data OK**, tap **START MONITORING**, then **START RECORDING**.
2. Stand still for 30 seconds.
3. With the foot on the brake: P, R, N, D, five seconds each, then back to P. Manual gearbox: neutral, reverse, neutral.
4. In an empty place: drive a few metres in reverse, then two circles to the left and two to the right.
5. Drive normally for 10 minutes: at least 60 km/h once where allowed, ten or more turns, several full stops of 5 seconds or longer.
6. Park, tap **STOP RECORDING**, then switch the engine off.

**Recording B:** another drive of 10 minutes or more, with some reversing. It is only for the final check; do not look for signals in it.

Copy `gnss_can_*.log.gz` and `gnss_motion_*.csv` from `Downloads/GNSS Resilience` to the computer.

No `gnss_can` file means that no frames arrived: go back to step 2.

## Step 4. Find the signals

Needs Python 3 and numpy. The script only reads files.

```bash
python3 tools/car_profile/car_signals.py survey A_can.log.gz
python3 tools/car_profile/car_signals.py find   A_can.log.gz A_motion.csv
python3 tools/car_profile/car_signals.py states A_can.log.gz --from 25 --to 70
```

**survey** shows the IDs and whether Honda's checksum fits. Only `18DAxxxx` or `7E8`: gateway, stop.

**find** compares every possible field with GPS speed and the phone's gyroscope.

- *Speed:* correlation above 0.99, offset near 0, usual scale (0.01 km/h, 1/128 km/h, 0.01 mph = 0.01609 km/h). Several IDs often carry speed. Prefer a 16-bit field sent 50 to 100 times a second over the dash speed, which is sent rarely and reads high.
- *Wheels:* four alike fields in one ID.
- *Yaw rate:* correlation above 0.98 and the smallest error. Steering angle is **not** yaw rate, although it looks similar: it has a larger error, and it changes when the wheel is turned while standing.
- The scales in the table are measured and slightly off. Use the round number from a database if one agrees within 3%.
- The low bits of one field and the high bits of the next can look like an extra field. If a database exists, trust its bit layout.

**states** lists bytes with few values and when they changed. Find one that followed P, R, N, D in step 3 of the recording, and that has the reverse value in every later reversing and never otherwise. On a manual car look for the reverse light.

Compare everything with a public database if there is one. Where they disagree, believe the recording and say so.

## Step 5. Write the profile

Save it as `make_model_year.json`:

```json
{
  "format": 1,
  "name": "Honda Accord 2011 2.4 automatic",
  "status": "verified",
  "bitrate": 500000,
  "checksum": "honda",
  "speed":   { "id": "0x158", "start": 7, "length": 16, "order": "big", "signed": false, "scale": 0.01, "offset": 0, "unit": "km/h" },
  "yaw":     { "id": "0x097", "start": 7, "length": 16, "order": "big", "signed": false, "scale": 0.00372, "offset": -121.89696,
               "unit": "deg/s", "positive": "right", "stopBias": 0.14, "movingOffset": 0.0435 },
  "wheels":  { "id": "0x1D0", "order": "big", "stoppedValue": 0,
               "fields": [ { "start": 7, "length": 15 }, { "start": 8, "length": 15 }, { "start": 25, "length": 15 }, { "start": 42, "length": 15 } ] },
  "reverse": { "id": "0x188", "start": 31, "length": 8, "order": "big", "equals": [2] }
}
```

| Field | Meaning |
|---|---|
| `status` | `experimental` until step 6 passed, then `verified` |
| `checksum` | `honda` or `none` |
| `start`, `length` | Position in bits, as in a DBC file. `big` (`@0`): `start` is the highest bit. `little` (`@1`): `start` is the lowest bit |
| `scale`, `offset` | value = raw × scale + offset |
| `unit` | Speed: `km/h`, `mph` or `m/s`. Yaw: `deg/s` or `rad/s` |
| `positive` | Which way the car turns when the value is positive: `right` or `left` |
| `stopBias` | What the yaw sensor shows, in deg/s to the right, while the car stands. `check` measures it |
| `movingOffset` | Extra constant error while driving. Use 0 unless it was measured on two drives |
| `stoppedValue` | Raw value of a wheel that stands still |
| `equals` | Raw values that mean reverse |

Only `speed` is required. Leave out a signal that you did not find; do not guess. Then:

- no `yaw`: direction comes from the phone's gyroscope alone;
- no `wheels`: stops are taken from the speed;
- no `reverse`: reversing counts as driving forward, so warn the owner.

## Step 6. Check on the other recording

```bash
python3 tools/car_profile/car_signals.py check my_car.json B_can.log.gz B_motion.csv
```

Every line must say OK. If one fails, fix the cause and run it again on both recordings. **Do not loosen the check and do not adjust the profile until it passes by luck.** Lines with `?` were not tested on this drive; record again if they matter.

Then put the profile on the phone and open it: **CHANGE** on the **CAR PROFILE** card, then **Open a file**. Navigation and recording must be off.

The first drive with it: a known short route, a passenger watching the phone or the result checked afterwards, and GPS working normally for comparison.

## Step 7. Tell the owner

Report in a few plain sentences: which signals were found, what `check` showed, what is missing and what that means on the road. Offer to share the profile and the car's make, model, year and gearbox with the project. The profile holds no location data; the recordings do.

## If something goes wrong

| Problem | Likely cause |
|---|---|
| No `gnss_can` file, or the band stays amber | Wires mirrored or CAN-H and CAN-L swapped, other bit rate, gateway, engine off |
| Only a few IDs, `18DA...` or `7E8` | Gateway |
| `find` finds no speed | GPS was poor or spoofed, drive too slow or too short, files from different recordings |
| `find` finds no yaw rate | The phone was moving, too few turns, or the car does not send it |
| Yaw correlation is negative | Change `positive` to the other side |
| Speed ratio about 1.03 to 1.08 | That is the dash speed. Look for another ID, or correct the scale |
| Speed ratio about 1.61 or 0.62 | mph and km/h mixed up |
| "In reverse" at high speed | Wrong value in `equals`, or it is not the gear |
