# Inner Compass: Car Navigation

[Українською](README.md) · **English**

<!-- PHOTO: put the picture at docs/photo.jpg, then uncomment:
<p align="center"><img src="docs/photo.jpg" width="720" alt="Inner Compass"></p>
-->

[![Latest release](https://img.shields.io/github/v/release/OleksiiRudyi/inner-compass?label=APK)](https://github.com/OleksiiRudyi/inner-compass/releases/latest)
[![Code: MIT license](https://img.shields.io/badge/code-MIT-blue)](LICENSE)
[![Donate](https://img.shields.io/badge/%E2%99%A5-Donate-e0475b)](https://donatello.to/oleksiir)

An Android app that keeps car navigation working when GPS is spoofed or jammed. It works out the car's position from the car's own sensors and the phone's gyroscope, and passes it to Google Maps.

Prototype, built for a Samsung Galaxy S24 and a 2011 Honda Accord.

## The problem

In Ukraine, GPS is often unusable:

- **Spoofing:** fake satellite signals make the phone believe it is somewhere else, for example in Lima, Peru.
- **Jamming:** the signal is drowned out and the phone has no position at all.

In both cases the navigation app becomes useless in the middle of a drive. The car, however, still knows how fast it is going and how it is turning. That is enough to keep track of the position from a known starting point (dead reckoning).

## How it works

1. **Check the GPS.** The app watches the real GPS and warns when it looks fake or lost. Signs of a fake: position jumps, speed that does not match the movement, a satellite date that differs from the phone's clock, a place outside the mobile network's country, or one the car could not have reached.
2. **Set the start.** The driver places the car on a map, sets its direction and taps **I'm here**.
3. **Count the way.** Distance comes from the car's speed, direction from the turn sensors of the phone and the car.
4. **Stay on the roads.** Small errors add up, so the app compares the driven path with an offline road map. It follows several hundred guesses of where the car is, and each turn rules out those that do not fit. The map covers all of Ukraine within its internationally recognised borders.
5. **Show it in Maps.** The result is sent to Google Maps as an Android mock location, once a second.

```
car speed ───────────────┐
car turn rate ───┐       ├─> dead reckoning ─> road matching ─> Google Maps
phone gyroscope ─┴─> direction
```

## Sensors used for navigation

### From the car

Read from the OBD-II port through a CANable Pro USB adapter. The adapter runs in listen-only mode: **the app never sends anything to the car.**

| Signal | CAN ID | Used for |
|---|---|---|
| Vehicle speed | `0x158` | Distance driven |
| Yaw rate (how fast the car turns) | `0x097` | Direction; corrects the slow drift of the phone's gyroscope |
| Wheel speeds | `0x1D0` | Detecting a real stop, when the sensors are recalibrated |
| Gear | `0x188` | Telling reverse from forward |

Steering angle, odometer and the speed difference between wheels were tested and left out, because they did not improve the result.

### From the phone

| Sensor | Used for |
|---|---|
| Gyroscope | Direction: more precise than the car's sensor over short periods |
| Gravity sensor | Finding "up", so the phone can sit at any angle; noticing that it was picked up |
| GPS | Only while the app trusts it: a starting position before **I'm here** is tapped |

While the phone is being moved by hand, its gyroscope is ignored and the car's turn sensor takes over. The phone's accelerometer is recorded for analysis but not used for navigation.

### Without the car connected

The app still works, but roughly: the direction comes from the phone alone, the speed has to be chosen by hand, and road matching is off.

## How to install it

You need a phone with Android 10 or newer. Data from the car also needs a CANable Pro adapter and a [compatible car](COMPATIBILITY.md#compatible-cars).

1. On the phone, open the [latest release](https://github.com/OleksiiRudyi/inner-compass/releases/latest) and download the `.apk` file.
2. Open the downloaded file. Android will ask you to allow installing from this source, because the app is not on Google Play.
3. To update, install the new file over the old one: the settings are kept.

## How to use it

One-time setup: allow location and display over other apps, then choose Inner Compass in Android's *Developer options > Select mock location app*.

1. Start the engine, connect the CANable to the car's OBD-II port and to the phone, and open the app. The band under the car profile should turn green: **Car data OK**.
2. Tap **START MONITORING**, then **NAVIGATE WITHOUT GPS**.
3. Tap the floating button, check the place and direction on the map, and tap the green **I'm here**.
4. Open Google Maps and drive.
5. Tap **BACK TO REAL GPS** when finished.

**START RECORDING** saves the drive to `Downloads/GNSS Resilience` for later analysis.

## Limits

- Version 0.9.4 has not been tried on a drive yet, only in automated tests.
- The start has to be set by hand, and a wrong direction there can lead the app onto a wrong road. Tapping **I'm here** again fixes it.
- The CAN signals are proven on the 2011 Honda Accord only. Another car needs its own profile: [which cars may work](COMPATIBILITY.md#compatible-cars) and [how to make a profile with an AI assistant](AI_CAR_SETUP.md).
- Outside the road map the app uses plain dead reckoning, which drifts over time.

## Technical details

### Why these sensors

**Speed: from the car (`0x158`).** It is within 0.5% of the true speed. The phone cannot measure speed reliably without GPS, because accelerometer errors add up quickly.

**Direction: the phone's gyroscope together with the car's yaw-rate sensor (`0x097`).** They have different weak points:

- The phone's gyroscope is more precise over short periods, but its zero point wanders, and it takes a phone moved by hand for a turning car.
- The car's sensor is stable but has a small constant offset, which the app subtracts.

So the app takes turns mostly from the phone, while the car's sensor slowly corrects its drift (10-minute time constant). If the phone is being moved, only the car's sensor is used until the phone has been still for 2 seconds.

**Stops: wheel speeds (`0x1D0`) together with the yaw-rate sensor.** While the car stands still, the app measures the sensors' zero points again and keeps the direction fixed. The wheels alone are not enough, because they also read 0 when the car is barely creeping. A stop therefore means that the wheels have been still for over 2 seconds and the yaw-rate sensor is at rest too.

**Reverse gear (`0x188`).** Speed on the CAN bus has no sign, so without the gear, reversing would look like driving forward.

**Tested and left out:**

| Signal | Why not |
|---|---|
| Steering angle | Much worse result: the car does not turn exactly as the wheel is turned |
| Speed difference between wheels | Too coarse, made the result worse |
| Odometer | Matches the distance calculated from speed, so it adds nothing |

The app reads the phone's sensors 50 times a second. The car sends about 1,500 messages a second, and navigation uses only four types of them: yaw rate is averaged to 25 values a second and speed to 10. Messages with a wrong checksum are dropped.

### Road matching

The road map is built into the app, so matching needs no internet. It is made from OpenStreetMap data and has everything a car can use, from highways to courtyard driveways, but no footpaths. The map is cut into squares of about 28 × 27 km; the app keeps only the square with the car and its eight neighbours in memory, and loads new ones on the way.

It works as a particle filter:

1. While the car stands, it stays exactly where it was put. Once it moves off, the app makes 600 guesses of its place and direction around that point. Some deliberately get a different direction, in case it was set wrong.
2. All guesses "drive" the same distance as the car and spread over the different roads at junctions.
3. Guesses whose road does not turn the way the car did lose weight and die out. Driving the wrong way along a one-way street also costs weight.
4. The app shows the place where most of the guesses have gathered. This corrects the direction error as well.

Turns therefore help the most, while on a long straight road nothing can correct the distance driven. Bridges and tunnels are not connected to the roads they cross, so the app will not "turn" off a bridge onto the road below. Some guesses may also be off the roads, which is needed for car parks and yards missing from the map.

Matching works only with speed from the car. If the car data stops or the map ends, the app carries on from the last corrected place.

### Accuracy

Recorded drives with real GPS were replayed through the app's algorithm with the GPS hidden from it. Each had one start with the correct place and direction, and speed always came from the car. The table shows the typical (median) error, with the error not exceeded 90% of the time in brackets:

| Drive | Both turn sensors | Car only | Phone only |
|---|---|---|---|
| 9.8 km | 6 m (11) | 6 m (11) | got lost |
| 1.4 km | 7 m (27) | 6 m (22) | 10 m (64) |
| 5.0 km | 8 m (24) | 8 m (21) | 7 m (20) |
| 3.9 km | 4 m (7) | 4 m (7) | 4 m (7) |

On the first drive the phone got lost because it was turned before setting off, which looked like the car turning.

With road matching, the car's sensor alone is about as accurate as both together. The phone's gyroscope matters where there is no matching: on the same 9.8 km without it, the error at the end was 226 m with both sensors and 1,158 m with the car's alone. Without the CANable it is the only turn sensor.

These are only four drives, so results on other roads may differ.

### App features

- **GPS check.** The top of the main screen shows whether GPS can be trusted right now.
- **Details.** The **DETAILS** button at the bottom of the main screen opens the technical data: coordinates, satellites, signal strength and frequencies.
- **Navigation without GPS.** Sends the calculated position to Google Maps. In "auto" mode the real GPS stays available to other apps while it is good; when it is lost or looks fake, the position is replaced for all apps.
- **I'm here map.** Opens over other apps in portrait or landscape and moves with the car while you choose the place. Tapping the compass at the top right turns the map to north, and another tap turns it back; the chosen direction of travel stays the same and is shown by the blue arrow. The map images are loaded from the internet.
- **Counting before I'm here.** With the car connected, the app counts the way from where the car was left, so the map opens near the car. This position is not sent to Maps until you confirm it.
- **Reminder.** With the car connected, the floating button is orange until the position is confirmed. If you drive like that without good GPS, the app beeps and vibrates once.
- **Settings in the map menu.** Road matching (**Keep on roads**), which apps get the position (**Position for**), a test mode with real GPS in Maps (**Maps shows**), and manual speed.
- **Car profile.** The **CAR PROFILE** card on the main screen shows whose CAN signals the app reads. Tap **CHANGE** to open a profile file for another car.
- **CANable status.** The band below the profile is green while car data arrives, amber when the adapter is plugged in but there is no data or it needs permission, and grey when it is not connected. So that you can see this before a drive, the app listens to the CANable while the main screen is open.
- **Themes.** The app is dark; the light theme can be turned on in **SETTINGS**.
- **Drive recording.** Saves GPS, raw satellite measurements, phone sensors, all CAN messages and what the navigation did, so the drive can be replayed on a computer.

## More detail

- [CAN signals and how they were decoded](tools/can_capture/DECODE_PLAN.md)
- [How the sensors are combined, with test results](tools/can_capture/FUSION_REPLAY.md)
- [Road map: source and how to rebuild it](tools/roads/README.md)

## Support

The app is free. If it helped you, you can [support its development on Donatello](https://donatello.to/oleksiir). Thank you!

## License

The code is under the [MIT license](LICENSE). The road map in the app has its own license: road data © OpenStreetMap contributors, [ODbL](https://opendatacommons.org/licenses/odbl/).
