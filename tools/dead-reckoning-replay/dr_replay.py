#!/usr/bin/env python3
"""
Offline dead-reckoning replay for GNSS Resilience.

Reads a gnss_motion_<session>.csv recorded by GNSS Guard (accelerometer, gyroscope,
gravity at ~50 Hz plus every GNSS FIX), hides GNSS after an anchor point and
estimates the track from phone sensors only. The hidden GNSS track is then used
as ground truth to measure drift.

No third-party dependencies. Pure Python 3.9+.

Three estimators are run so error sources can be separated:
  imu          gyro heading + IMU speed (what the phone could do alone)
  gyro+gnssv   gyro heading + true GNSS speed (isolates heading error)
  gnssh+imuv   true GNSS bearing + IMU speed (isolates distance/speed error)

The speed estimate uses:
  * stop detection from sensor vibration (speed forced to 0 when stopped)
  * forward acceleration along a car-forward axis learned during calibration
  * bias re-estimation at every detected stop (zero-velocity update)

Usage:
  python3 dr_replay.py gnss_motion_20261207_101500.csv
  python3 dr_replay.py FILE --calib 180 --reanchor-every 120 --out results/
"""
import argparse
import bisect
import csv
import math
import os
import sys
from dataclasses import dataclass, field

EARTH_R = 6371000.0


# ----------------------------------------------------------------------------- loading

@dataclass
class Fix:
    t: float
    lat: float
    lon: float
    acc: float
    speed: float  # m/s, may be nan
    bearing: float  # deg, may be nan


@dataclass
class Data:
    acc: list = field(default_factory=list)   # (t, x, y, z)
    gyro: list = field(default_factory=list)
    grav: list = field(default_factory=list)
    fixes: list = field(default_factory=list)


def fnum(s):
    try:
        v = float(s)
        return v if math.isfinite(v) else float("nan")
    except (TypeError, ValueError):
        return float("nan")


def load(path):
    d = Data()
    with open(path, newline="") as f:
        for row in csv.DictReader(f):
            typ = row.get("type", "")
            try:
                t = int(row["elapsedRealtimeNanos"]) * 1e-9
            except (KeyError, ValueError):
                continue
            if typ in ("ACC", "GYRO", "GRAV"):
                v = (t, fnum(row["x"]), fnum(row["y"]), fnum(row["z"]))
                if any(math.isnan(x) for x in v[1:]):
                    continue
                {"ACC": d.acc, "GYRO": d.gyro, "GRAV": d.grav}[typ].append(v)
            elif typ == "FIX":
                lat, lon = fnum(row["latitude"]), fnum(row["longitude"])
                if math.isnan(lat) or math.isnan(lon):
                    continue
                d.fixes.append(Fix(t, lat, lon, fnum(row["horizontalAccuracy"]),
                                   fnum(row["speed"]), fnum(row["bearing"])))
    for lst in (d.acc, d.gyro, d.grav):
        lst.sort()
    d.fixes.sort(key=lambda x: x.t)
    return d


# ----------------------------------------------------------------------------- math helpers

def dot(a, b):
    return a[0] * b[0] + a[1] * b[1] + a[2] * b[2]


def sub(a, b):
    return (a[0] - b[0], a[1] - b[1], a[2] - b[2])


def scale(a, k):
    return (a[0] * k, a[1] * k, a[2] * k)


def norm(a):
    return math.sqrt(dot(a, a))


def unit(a):
    n = norm(a)
    return scale(a, 1.0 / n) if n > 0 else a


class LocalFrame:
    """Equirectangular east/north metres around a reference point (fine for < ~50 km)."""

    def __init__(self, lat0, lon0):
        self.lat0, self.lon0 = lat0, lon0
        self.k = math.cos(math.radians(lat0))

    def to_xy(self, lat, lon):
        return (math.radians(lon - self.lon0) * EARTH_R * self.k,
                math.radians(lat - self.lat0) * EARTH_R)

    def to_ll(self, x, y):
        return (self.lat0 + math.degrees(y / EARTH_R),
                self.lon0 + math.degrees(x / (EARTH_R * self.k)))


def wrap_pi(a):
    return (a + math.pi) % (2 * math.pi) - math.pi


def solve3(A, b):
    """Solve 3x3 linear system (Cramer). Returns None if singular."""
    def det(m):
        return (m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1])
                - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0])
                + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0]))
    D = det(A)
    if abs(D) < 1e-12:
        return None
    out = []
    for i in range(3):
        m = [row[:] for row in A]
        for r in range(3):
            m[r][i] = b[r]
        out.append(det(m) / D)
    return tuple(out)


# ----------------------------------------------------------------------------- sensor stream

@dataclass
class Sample:
    t: float
    dt: float
    gyro: tuple
    up: tuple       # unit vector pointing up, device frame
    lin_h: tuple    # horizontal linear acceleration, device frame
    acc_norm: float


def build_stream(d):
    """One sample per gyro event, with latest accelerometer and gravity values."""
    out = []
    ia = ig = 0
    last_acc = last_grav = None
    prev_t = None
    for (t, gx, gy, gz) in d.gyro:
        while ia < len(d.acc) and d.acc[ia][0] <= t:
            last_acc = d.acc[ia][1:]
            ia += 1
        while ig < len(d.grav) and d.grav[ig][0] <= t:
            last_grav = d.grav[ig][1:]
            ig += 1
        if last_acc is None or last_grav is None:
            prev_t = t
            continue
        dt = 0.0 if prev_t is None else min(max(t - prev_t, 0.0), 0.2)
        prev_t = t
        up = unit(last_grav)
        lin = sub(last_acc, last_grav)
        lin_h = sub(lin, scale(up, dot(lin, up)))
        out.append(Sample(t, dt, (gx, gy, gz), up, lin_h, norm(last_acc)))
    return out


def stop_flags(stream, window_s, acc_std_thr, gyro_thr):
    """Stopped if, over a centered window, accel-magnitude std and mean gyro rate are small."""
    n = len(stream)
    flags = [False] * n
    ts = [s.t for s in stream]
    # prefix sums for O(n) windows
    pa = [0.0]; pa2 = [0.0]; pg = [0.0]
    for s in stream:
        pa.append(pa[-1] + s.acc_norm)
        pa2.append(pa2[-1] + s.acc_norm ** 2)
        pg.append(pg[-1] + norm(s.gyro))
    half = window_s / 2
    for i, s in enumerate(stream):
        lo = bisect.bisect_left(ts, s.t - half)
        hi = bisect.bisect_right(ts, s.t + half)
        m = hi - lo
        if m < 5:
            continue
        mean = (pa[hi] - pa[lo]) / m
        var = max((pa2[hi] - pa2[lo]) / m - mean * mean, 0.0)
        g = (pg[hi] - pg[lo]) / m
        flags[i] = math.sqrt(var) < acc_std_thr and g < gyro_thr
    return flags


# ----------------------------------------------------------------------------- calibration

@dataclass
class Calib:
    yaw_sign: float
    forward: tuple        # device-frame unit vector of car forward (horizontal)
    accel_gain: float
    gyro_bias: tuple
    notes: list


def interp_fix_speed(fixes, t):
    i = bisect.bisect_left([f.t for f in fixes], t)
    if i <= 0:
        return fixes[0].speed
    if i >= len(fixes):
        return fixes[-1].speed
    a, b = fixes[i - 1], fixes[i]
    if math.isnan(a.speed) or math.isnan(b.speed):
        return float("nan")
    w = (t - a.t) / (b.t - a.t) if b.t > a.t else 0
    return a.speed + w * (b.speed - a.speed)


def calibrate(stream, stops, fixes, t_end):
    notes = []
    cal = [i for i, s in enumerate(stream) if s.t <= t_end]
    # gyro bias from stopped samples in calibration window
    st = [stream[i].gyro for i in cal if stops[i]]
    if st:
        gb = tuple(sum(v[k] for v in st) / len(st) for k in range(3))
    else:
        gb = (0.0, 0.0, 0.0)
        notes.append("no stops in calibration window: gyro bias assumed 0")

    # yaw sign: compare integrated gyro yaw with GNSS bearing change between good moving fixes
    good = [f for f in fixes if f.t <= t_end and f.speed > 3 and not math.isnan(f.bearing)]
    ts = [s.t for s in stream]
    num = den = 0.0
    for a, b in zip(good, good[1:]):
        if b.t - a.t > 3:
            continue
        lo, hi = bisect.bisect_left(ts, a.t), bisect.bisect_right(ts, b.t)
        yaw = sum(dot(sub(stream[i].gyro, gb), stream[i].up) * stream[i].dt for i in range(lo, hi))
        dbear = wrap_pi(math.radians(b.bearing - a.bearing))
        num += yaw * dbear
        den += yaw * yaw
    if den > 1e-6:
        yaw_sign = -1.0 if num < 0 else 1.0
        # heading (clockwise) should equal -CCW yaw; num<0 confirms the physical convention
        notes.append(f"yaw sign check: corr={num:+.3f} -> heading_rate = {'-' if yaw_sign < 0 else '+'}gyro.up")
    else:
        yaw_sign = -1.0
        notes.append("not enough turns in calibration window: using physical convention heading_rate = -gyro.up")

    # forward axis + gain: least squares  dv/dt ≈ lin_h · f   over 1-s GNSS intervals
    gf = [f for f in fixes if f.t <= t_end and not math.isnan(f.speed)]
    rows = []
    for a, b in zip(gf, gf[1:]):
        dtf = b.t - a.t
        if not (0.5 < dtf < 3):
            continue
        lo, hi = bisect.bisect_left(ts, a.t), bisect.bisect_right(ts, b.t)
        if hi - lo < 5:
            continue
        m = hi - lo
        mean_a = tuple(sum(stream[i].lin_h[k] for i in range(lo, hi)) / m for k in range(3))
        rows.append((mean_a, (b.speed - a.speed) / dtf))
    f = None
    if len(rows) >= 10:
        A = [[sum(r[0][i] * r[0][j] for r in rows) for j in range(3)] for i in range(3)]
        bb = [sum(r[0][i] * r[1] for r in rows) for i in range(3)]
        # lin_h lies in the horizontal plane, so A is rank 2: add a tiny ridge term
        lam = 1e-4 * (A[0][0] + A[1][1] + A[2][2]) + 1e-9
        for i in range(3):
            A[i][i] += lam
        sol = solve3(A, bb)
        if sol and norm(sol) > 0:
            f = sol
    if f is None:
        notes.append("forward-axis calibration failed (need accelerating/braking with GNSS); using device +y")
        forward, gain = (0.0, 1.0, 0.0), 1.0
    else:
        forward, gain = unit(f), norm(f)
        # residual quality
        pred = [dot(r[0], f) for r in rows]
        obs = [r[1] for r in rows]
        mo = sum(obs) / len(obs)
        ss_res = sum((p - o) ** 2 for p, o in zip(pred, obs))
        ss_tot = sum((o - mo) ** 2 for o in obs) or 1e-9
        notes.append(f"forward axis (device) = ({forward[0]:+.2f},{forward[1]:+.2f},{forward[2]:+.2f}), "
                     f"gain={gain:.2f}, R^2={1 - ss_res / ss_tot:.2f} over {len(rows)} intervals")
    return Calib(yaw_sign, forward, gain, gb, notes)


# ----------------------------------------------------------------------------- dead reckoning

def run_dr(stream, stops, fixes, cal, frame, t_anchor, mode, reanchor_every):
    """Returns list of (t, x, y, v, heading_deg, stopped) after the anchor."""
    fts = [f.t for f in fixes]

    def fix_at(t):
        i = bisect.bisect_left(fts, t)
        cands = [fixes[j] for j in (i - 1, i) if 0 <= j < len(fixes)]
        return min(cands, key=lambda f: abs(f.t - t))

    a = fix_at(t_anchor)
    x, y = frame.to_xy(a.lat, a.lon)
    heading = math.radians(a.bearing if not math.isnan(a.bearing) else 0.0)
    v = a.speed if not math.isnan(a.speed) else 0.0
    gb = list(cal.gyro_bias)
    fb = 0.0            # forward-accel bias, re-estimated at stops
    stop_acc = []
    stop_gyro = []
    next_re = t_anchor + reanchor_every if reanchor_every else float("inf")
    out = []
    for i, s in enumerate(stream):
        if s.t <= t_anchor:
            continue
        if s.t >= next_re:
            r = fix_at(s.t)
            x, y = frame.to_xy(r.lat, r.lon)   # simulated manual "I'm here" tap (position only)
            next_re += reanchor_every
        # heading
        if mode == "gnssh+imuv":
            f = fix_at(s.t)
            if not math.isnan(f.bearing) and f.speed > 1:
                heading = math.radians(f.bearing)
        else:
            heading += cal.yaw_sign * dot(sub(s.gyro, tuple(gb)), s.up) * s.dt
        # speed
        stopped = stops[i]
        if mode == "gyro+gnssv":
            sp = interp_fix_speed(fixes, s.t)
            v = 0.0 if math.isnan(sp) else sp
        else:
            af = dot(s.lin_h, cal.forward) * cal.accel_gain
            if stopped:
                v = 0.0
                stop_acc.append(af)
                stop_gyro.append(s.gyro)
            else:
                if stop_acc:  # just left a stop: update biases from that stop
                    if len(stop_acc) > 25:
                        fb = sum(stop_acc) / len(stop_acc)
                        gb = [sum(g[k] for g in stop_gyro) / len(stop_gyro) for k in range(3)]
                    stop_acc, stop_gyro = [], []
                v = min(max(v + (af - fb) * s.dt, 0.0), 60.0)
        x += v * math.sin(heading) * s.dt
        y += v * math.cos(heading) * s.dt
        out.append((s.t, x, y, v, math.degrees(heading) % 360, stopped))
    return out


# ----------------------------------------------------------------------------- evaluation / output

def evaluate(track, fixes, frame, t_anchor):
    good = [f for f in fixes if f.t > t_anchor and (math.isnan(f.acc) or f.acc < 25)]
    tts = [p[0] for p in track]
    errs = []
    dist = 0.0
    prev = None
    for f in good:
        i = bisect.bisect_left(tts, f.t)
        if i >= len(track):
            break
        tx, ty = frame.to_xy(f.lat, f.lon)
        if prev:
            dist += math.hypot(tx - prev[0], ty - prev[1])
        prev = (tx, ty)
        p = track[i]
        errs.append((f.t - t_anchor, math.hypot(p[1] - tx, p[2] - ty), dist, tx, ty, p[1], p[2]))
    return errs


def err_at(errs, sec):
    for e in errs:
        if e[0] >= sec:
            return e
    return None


def svg_plot(path, truth, tracks, title):
    pts = list(truth) + [(p[1], p[2]) for tr in tracks.values() for p in tr[::10]]
    if not pts:
        return
    xs = [p[0] for p in pts]; ys = [p[1] for p in pts]
    minx, maxx, miny, maxy = min(xs), max(xs), min(ys), max(ys)
    span = max(maxx - minx, maxy - miny, 1.0)
    W = 800; pad = 30
    k = (W - 2 * pad) / span
    def P(x, y):
        return f"{pad + (x - minx) * k:.1f},{W - pad - (y - miny) * k:.1f}"
    colors = {"truth": "#222", "imu": "#d62728", "gyro+gnssv": "#1f77b4", "gnssh+imuv": "#2ca02c"}
    lines = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{W + 60}" font-family="sans-serif" font-size="13">',
             f'<rect width="100%" height="100%" fill="white"/><text x="{pad}" y="20">{title}</text>']
    lines.append(f'<polyline fill="none" stroke="{colors["truth"]}" stroke-width="3" opacity="0.5" points="{" ".join(P(*p) for p in truth)}"/>')
    for name, tr in tracks.items():
        lines.append(f'<polyline fill="none" stroke="{colors.get(name, "#999")}" stroke-width="1.5" points="{" ".join(P(p[1], p[2]) for p in tr[::5])}"/>')
    y = W + 15
    for i, (name, c) in enumerate(colors.items()):
        lines.append(f'<rect x="{pad + i * 180}" y="{y}" width="14" height="4" fill="{c}"/><text x="{pad + i * 180 + 20}" y="{y + 6}">{"GNSS truth" if name == "truth" else name}</text>')
    lines.append(f'<text x="{pad}" y="{y + 30}">scale: {span:.0f} m across</text></svg>')
    with open(path, "w") as f:
        f.write("\n".join(lines))


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("motion_csv")
    ap.add_argument("--calib", type=float, default=180, help="seconds of GNSS-aided calibration before anchor (default 180)")
    ap.add_argument("--anchor", type=float, default=None, help="anchor time, seconds after first fix (default = --calib)")
    ap.add_argument("--reanchor-every", type=float, default=0, help="simulate a manual position tap every N seconds (0 = never)")
    ap.add_argument("--stop-window", type=float, default=1.0)
    ap.add_argument("--stop-acc-std", type=float, default=0.12, help="m/s^2, accel magnitude std threshold for 'stopped'")
    ap.add_argument("--stop-gyro", type=float, default=0.03, help="rad/s, mean gyro rate threshold for 'stopped'")
    ap.add_argument("--out", default=None, help="output directory (default: <csv dir>/dr_output)")
    a = ap.parse_args()

    d = load(a.motion_csv)
    print(f"loaded: {len(d.acc)} acc, {len(d.gyro)} gyro, {len(d.grav)} gravity, {len(d.fixes)} fixes")
    if len(d.fixes) < 30 or len(d.gyro) < 1000 or not d.grav:
        sys.exit("not enough data (need GRAV, GYRO, ACC and >=30 GNSS fixes)")
    if d.gyro and d.fixes and abs(d.gyro[0][0] - d.fixes[0].t) > 600:
        print("WARNING: sensor and fix timestamps differ by >10 min; clock domains may not match")

    stream = build_stream(d)
    stops = stop_flags(stream, a.stop_window, a.stop_acc_std, a.stop_gyro)
    t0 = d.fixes[0].t
    t_anchor = t0 + (a.anchor if a.anchor is not None else a.calib)
    cal = calibrate(stream, stops, d.fixes, t_anchor)

    # stop-detector quality vs GNSS speed
    tp = fp = fn = tn = 0
    sts = [s.t for s in stream]
    for f in d.fixes:
        if math.isnan(f.speed):
            continue
        i = min(bisect.bisect_left(sts, f.t), len(stream) - 1)
        truth_stop = f.speed < 0.5
        if stops[i] and truth_stop: tp += 1
        elif stops[i]: fp += 1
        elif truth_stop: fn += 1
        else: tn += 1

    a0 = min(d.fixes, key=lambda f: abs(f.t - t_anchor))
    frame = LocalFrame(a0.lat, a0.lon)
    truth = [frame.to_xy(f.lat, f.lon) for f in d.fixes if f.t >= t_anchor]

    out_dir = a.out or os.path.join(os.path.dirname(os.path.abspath(a.motion_csv)), "dr_output")
    os.makedirs(out_dir, exist_ok=True)
    base = os.path.splitext(os.path.basename(a.motion_csv))[0]

    report = [f"# Dead-reckoning replay: {base}", "",
              f"- anchor: {t_anchor - t0:.0f} s after first fix; replay length {d.fixes[-1].t - t_anchor:.0f} s",
              f"- manual re-anchor every: {a.reanchor_every or 'never'} s",
              f"- stop detector vs GNSS (speed<0.5 m/s): stopped&stopped {tp}, false-stop {fp}, missed-stop {fn}, moving&moving {tn}",
              ] + [f"- calibration: {n}" for n in cal.notes] + ["",
              "| estimator | 30 s | 60 s | 120 s | 300 s | end | end error % of distance |",
              "|---|---|---|---|---|---|---|"]
    tracks = {}
    for mode in ("imu", "gyro+gnssv", "gnssh+imuv"):
        tr = run_dr(stream, stops, d.fixes, cal, frame, t_anchor, mode, a.reanchor_every)
        tracks[mode] = tr
        errs = evaluate(tr, d.fixes, frame, t_anchor)
        cells = []
        for sec in (30, 60, 120, 300):
            e = err_at(errs, sec)
            cells.append(f"{e[1]:.0f} m" if e else "-")
        if errs:
            end = errs[-1]
            cells.append(f"{end[1]:.0f} m")
            cells.append(f"{100 * end[1] / end[2]:.1f}% of {end[2]:.0f} m" if end[2] > 0 else "-")
        else:
            cells += ["-", "-"]
        report.append(f"| {mode} | " + " | ".join(cells) + " |")
        with open(os.path.join(out_dir, f"{base}_{mode.replace('+', '_')}.csv"), "w", newline="") as f:
            w = csv.writer(f)
            w.writerow(["secondsSinceAnchor", "errorM", "gnssDistanceM", "truthX", "truthY", "drX", "drY"])
            for e in errs:
                w.writerow([f"{e[0]:.2f}", f"{e[1]:.1f}", f"{e[2]:.1f}", f"{e[3]:.1f}", f"{e[4]:.1f}", f"{e[5]:.1f}", f"{e[6]:.1f}"])
    report += ["", "Errors are horizontal distance between the estimate and the hidden GNSS fix.",
               "`gyro+gnssv` shows heading error alone; `gnssh+imuv` shows speed/distance error alone."]
    svg_plot(os.path.join(out_dir, f"{base}_tracks.svg"), truth, tracks, base)
    with open(os.path.join(out_dir, f"{base}_summary.md"), "w") as f:
        f.write("\n".join(report) + "\n")
    print("\n".join(report))
    print(f"\noutputs in {out_dir}")


if __name__ == "__main__":
    main()
