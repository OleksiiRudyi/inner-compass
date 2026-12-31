#!/usr/bin/env python3
"""Finds and checks the CAN signals Inner Compass needs. Offline: it only reads recorded files.

  car_signals.py survey CAN.log.gz                       IDs, rates, checksum
  car_signals.py find   CAN.log.gz MOTION.csv[.gz]       candidates for speed, wheels and yaw rate
  car_signals.py states CAN.log.gz [--from S --to S]     bytes with few values (gear), with times
  car_signals.py check  PROFILE.json CAN.log.gz MOTION.csv[.gz]   test a profile on a recording

Files come from START RECORDING in the app (gnss_can_*.log.gz, gnss_motion_*.csv). Needs numpy.
Bit positions are DBC start bits: "big" = @0 (start is the highest bit), "little" = @1 (start is the lowest bit).
"""
import argparse, gzip, json, math, re, sys
from collections import defaultdict
import numpy as np

HZ = 5.0
# Usual speed scales in km/h per count; they decide between fields that fit equally well.
USUAL = [0.01, 1 / 128, 1 / 64, 1 / 256, 0.005, 0.02, 0.05, 0.05625, 0.1, 0.5, 1.0]
LINE = re.compile(r'\((\d+)\.(\d+)\) \S+ ([0-9A-Fa-f]+)#([0-9A-Fa-f]*)')


def opener(path):
    return gzip.open(path, 'rt') if path.endswith('.gz') else open(path)


def load_can(path):
    """{id: (times on the phone clock, bytes [n, len])}"""
    offset, raw = None, defaultdict(list)
    try:
        with opener(path) as f:
            for line in f:
                if line[0] == '#':
                    m = re.search(r'unixMinusElapsedNanos=(-?\d+)', line)
                    if m: offset = int(m.group(1))
                    continue
                m = LINE.match(line)
                if m and m.group(4) and len(m.group(4)) % 2 == 0:
                    t = int(m.group(1)) * 10**9 + int(m.group(2).ljust(9, '0')[:9])
                    raw[int(m.group(3), 16)].append((t, m.group(4)))
    except EOFError:
        print('note: the log is cut off at the end, using what is there')
    if not raw: sys.exit('No CAN frames in this log.')
    if offset is None:
        print('note: no unixMinusElapsedNanos header, so CAN and phone times cannot be matched')
        offset = 0
    out = {}
    for i, rows in raw.items():
        size = max(set(len(r[1]) for r in rows), key=[len(r[1]) for r in rows].count) // 2
        rows = [r for r in rows if len(r[1]) == 2 * size]
        data = np.frombuffer(bytes.fromhex(''.join(r[1] for r in rows)), np.uint8).reshape(-1, size)
        out[i] = (np.array([(r[0] - offset) / 1e9 for r in rows]), data)
    return out


def load_motion(path):
    """GPS (t, speed km/h), phone turn rate (t, deg/s, positive = right), and "up" in phone axes (t, x, y, z)."""
    gps, gyro, ups, up = [], [], [], None
    with opener(path) as f:
        next(f)
        for line in f:
            p = line.rstrip('\n').split(',')
            if p[0] == 'GRAV':
                g = [float(x) for x in p[3:6]]; n = math.sqrt(sum(x * x for x in g)) or 1; up = [x / n for x in g]; ups.append([int(p[1]) / 1e9] + up)
            elif p[0] == 'GYRO' and up:
                gyro.append((int(p[1]) / 1e9, -math.degrees(sum(float(a) * b for a, b in zip(p[3:6], up)))))
            elif p[0] == 'FIX' and p[11]:
                gps.append((int(p[1]) / 1e9, float(p[11]) * 3.6))
    if len(gps) < 60: sys.exit('Less than a minute of GPS speed in the motion file: record again where GPS works.')
    if not gyro: sys.exit('No gyroscope data in the motion file.')
    return np.array(gps), np.array(gyro), np.array(ups)


def ints(data):
    """Whole frame as unsigned integers, for big- and little-endian fields."""
    pad = np.zeros((len(data), 8), np.uint8); pad[:, :data.shape[1]] = data[:, :8]
    return pad.copy().view('>u8').ravel().astype(np.uint64), pad.view('<u8').ravel().astype(np.uint64)


def field(big, little, start, length, order, signed=False):
    if order == 'big':
        shift = 64 - (start // 8 * 8 + 7 - start % 8) - length; x = big
    else:
        shift = start; x = little
    if shift < 0 or shift + length > 64: return None
    v = ((x >> np.uint64(shift)) & np.uint64((1 << length) - 1)).astype(np.float64)
    return np.where(v >= 2.0 ** (length - 1), v - 2.0 ** length, v) if signed else v


def get(can, spec, start=None, length=None):
    i = int(spec['id'], 16)
    if i not in can: return None, None
    t, d = can[i]
    v = field(*ints(d), spec.get('start') if start is None else start, length or spec.get('length'),
              spec.get('order', 'big'), spec.get('signed', False))
    if v is None: sys.exit(f"{spec['id']}: the field does not fit into the frame")
    return t, v


def honda_ok(i, d):
    s = sum(int(c, 16) for c in f'{i:X}') + (d[:, :-1] & 15).sum(1) + (d[:, :-1] >> 4).sum(1) + (d[:, -1] >> 4)
    return ((8 - s.astype(int)) & 15) == (d[:, -1] & 15)


def grid(can, gps, gyro):
    a = max(gps[0, 0], gyro[0, 0], min(t[0] for t, _ in can.values()))
    b = min(gps[-1, 0], gyro[-1, 0], max(t[-1] for t, _ in can.values()))
    if b - a < 60: sys.exit('CAN log and motion file overlap by less than a minute. Are they from the same recording?')
    g = np.arange(a, b, 1 / HZ)
    return g


def on_grid(t, v, g):
    return v[np.clip(np.searchsorted(t, g, 'right') - 1, 0, len(v) - 1)]


def average(t, v, g):
    c = np.concatenate([[0], np.cumsum(v)]); w = 0.5 / HZ
    a, b = np.searchsorted(t, g - w), np.searchsorted(t, g + w)
    return np.where(b > a, (c[b] - c[a]) / np.maximum(b - a, 1), np.interp(g, t, v))


def fit(x, y):
    """y = a*x + b; correlation and rms of the rest."""
    sx = x.std()
    if sx == 0: return 0, 0, 0, 1e9
    r = ((x - x.mean()) * (y - y.mean())).mean() / (sx * y.std())
    a = r * y.std() / sx
    return r, a, y.mean() - a * x.mean(), y.std() * math.sqrt(max(0, 1 - r * r))


def best_lag(x, y, lags):
    """Shift y by some samples: GPS speed comes later than the bus."""
    return max(lags, key=lambda k: abs(fit(x[10:-10], np.roll(y, -k)[10:-10])[0]))


def handled(ups, g):
    """True while the phone is being tilted, i.e. moved by hand: its gyroscope then says nothing about the car."""
    u = np.stack([np.interp(g, ups[:, 0], ups[:, k]) for k in (1, 2, 3)], 1)
    n = int(3 * HZ); pad = np.pad(u, ((n, n), (0, 0)), 'edge')
    c = np.cumsum(np.vstack([np.zeros(3), pad]), 0); mean = (c[2 * n:] - c[:-2 * n])[:len(u)] / (2 * n)
    tilt = (u * mean).sum(1) / np.linalg.norm(mean, axis=1) < math.cos(math.radians(8))
    return np.convolve(tilt, np.ones(2 * n + 1), 'same') > 0


def robust_fit(x, y):
    """Like fit(), but a few samples that disagree strongly (phone nudged) are left out. Last value: share left out."""
    r, a, b, rms = fit(x, y)
    keep = np.ones(len(x), bool)
    for _ in range(4):
        if rms > 1e8: break
        e = abs(y - a * x - b); keep = e <= max(6 * np.median(e), 1e-6)
        if keep.mean() < 0.9: keep = e <= np.quantile(e, 0.9)
        r, a, b, rms = fit(x[keep], y[keep])
    return r, a, b, rms, 1 - keep.mean()


def candidates(can, g, target, signed_too, lags, min_r, use=None):
    use = np.ones(len(g), bool) if use is None else use.copy(); use[:10] = use[-10:] = False
    usual = not signed_too
    out, wheels = [], []
    for i, (t, d) in can.items():
        rows = np.clip(np.searchsorted(t, g, 'right') - 1, 0, len(t) - 1)
        big, little = ints(d[rows]); bits = d.shape[1] * 8
        found = []
        for order in ('big', 'little'):
            for start in range(min(bits, 64)):
                for length in range(8, 17):
                    if order == 'big' and (start // 8 * 8 + 7 - start % 8) + length > bits: continue
                    if order == 'little' and start + length > bits: continue
                    for signed in ((False, True) if signed_too else (False,)):
                        x = field(big, little, start, length, order, signed)
                        if x is None or x.min() == x.max(): continue
                        if abs(fit(x[use], target[use])[0]) < (min_r - 0.02 if usual else 0.6): continue
                        k = best_lag(x, target, lags); y = np.roll(target, -k)
                        r, a, b, rms = fit(x[use], y[use]) if usual else robust_fit(x[use], y[use])[:4]
                        if abs(r) < min_r: continue
                        # Drop low bits that never change: they add nothing.
                        used = int(np.bitwise_or.reduce(x.astype(np.int64) ^ int(x[0])))
                        if used and used & 1 == 0: continue
                        odd = not (usual and any(abs(a / u - 1) < 0.025 for u in USUAL))
                        unaligned = start % 8 != (7 if order == 'big' else 0)
                        found.append((rms, (odd, unaligned, -length), start, length, order, signed, r, a, b, k))
        found.sort()
        if usual: wheels += four_wheels(i, found)
        taken = []
        while found:
            limit = found[0][0] * 1.15
            c = min((f for f in found if f[0] <= limit), key=lambda f: (f[1], f[0]))
            taken.append((i,) + c)
            mine = span(c[2], c[3], c[4])
            found = [f for f in found if not (mine & span(f[2], f[3], f[4]))]
        out += taken
    out.sort(key=lambda c: c[1])
    return (out, wheels) if usual else out


def four_wheels(i, found):
    """Four fields of one ID with the same length and scale that do not overlap; the longest such set."""
    best = None
    for order in ('big', 'little'):
        for length in range(16, 9, -1):
            same = [f for f in found if f[4] == order and f[3] == length and not f[5]]
            for first in same:
                pick = [first]
                for f in same:
                    if all(not span(f[2], length, order) & span(q[2], length, order) for q in pick) and abs(f[7] / first[7] - 1) < 0.05: pick.append(f)
                if len(pick) == 4:
                    err = sum(f[0] for f in pick) / 4
                    if best is None or err < best[0] * 0.9 or (length > best[1] and err < best[0] * 1.1): best = (err, length, order, sorted(f[2] for f in pick), first[7])
    return [(i,) + best] if best else []


def span(start, length, order):
    if order == 'little': return {(b // 8, b % 8) for b in range(start, start + length)}
    p = start // 8 * 8 + 7 - start % 8
    return {(q // 8, 7 - q % 8) for q in range(p, p + length)}


def show(cands, unit, n=15):
    print(f"  {'ID':>9} {'start':>5} {'len':>3} {'order':6} {'signed':6} {'corr':>7} {'scale':>10} {'offset':>10} {'error':>7}  delay")
    for i, rms, _, start, length, order, signed, r, a, b, k in cands[:n]:
        print(f"  {'0x%03X' % i:>9} {start:5} {length:3} {order:6} {str(signed).lower():6} {r:7.4f} {a:10.5f} {b:10.3f} {rms:7.2f}  {k / HZ:.1f} s")
    if not cands: print('  nothing found')
    else: print(f'  (scale, offset and error in {unit})')


def cmd_survey(a):
    can = load_can(a.can)
    t0 = min(t[0] for t, _ in can.values()); t1 = max(t[-1] for t, _ in can.values())
    print(f'{len(can)} IDs, {sum(len(t) for t, _ in can.values())} frames in {t1 - t0:.0f} s')
    if all(i > 0x7FF for i in can):
        print('Only 29-bit IDs. If they look like 18DAxxxx these are diagnostic answers: the car may hide its bus behind a gateway.')
    ok = {i: honda_ok(i, d).mean() for i, (t, d) in can.items()}
    good = sum(v > 0.99 for v in ok.values())
    print(f'Honda checksum fits {good} of {len(can)} IDs' + (' -> "checksum": "honda"' if good > 0.8 * len(can) else ' -> "checksum": "none"'))
    for i in sorted(can):
        t, d = can[i]
        print(f"  0x{i:03X}  {d.shape[1]} bytes  {len(t) / max(t[-1] - t[0], 1):6.1f}/s  bytes that change: {[int(b) for b in np.flatnonzero((d != d[0]).any(0))]}")


def cmd_find(a):
    can = load_can(a.can); gps, gyro, ups = load_motion(a.motion); g = grid(can, gps, gyro)
    v = np.interp(g, gps[:, 0], gps[:, 1]); w = average(gyro[:, 0], gyro[:, 1], g)
    print(f'{len(g) / HZ / 60:.1f} min together, GPS speed up to {v.max():.0f} km/h, turns up to {abs(w).max():.0f} deg/s')
    if v.max() < 30 or np.percentile(abs(w), 97) < 5: print('WARNING: too little speed or too few turns for a reliable answer.')
    print('\nSPEED (compared with GPS). The dash speed often reads 3 to 8% high: prefer a usual scale such as 0.01.')
    speeds, wheels = candidates(can, g, v, False, range(0, 9), 0.99)
    show(speeds, 'km/h')
    print('\nWHEELS (four alike fields in one ID; single wheels also show up above):')
    for i, err, length, order, starts, scale in sorted(wheels, key=lambda w: w[1]):
        print(f'  0x{i:03X}  {order}, length {length}, starts {starts}, scale about {scale:.5f} km/h, error {err:.2f}')
    if not wheels: print('  nothing found')
    print('\nYAW RATE (compared with the phone gyroscope, positive = right). Steering angle also shows up, with a worse error:')
    show(candidates(can, g, w, True, range(-2, 3), 0.95, (v > 3) & ~handled(ups, g)), 'deg/s')


def cmd_states(a):
    can = load_can(a.can); t0 = min(t[0] for t, _ in can.values())
    lo, hi = a.start, a.end if a.end else 1e12
    print('Bytes with 2 to 8 values. Look for one that follows P, R, N, D in the order you moved the selector.')
    for i in sorted(can):
        t, d = can[i]; keep = (t - t0 >= lo) & (t - t0 <= hi); tt, dd = t[keep] - t0, d[keep]
        if len(tt) < 2: continue
        for b in range(d.shape[1]):
            x = dd[:, b]; vals = np.unique(x)
            if not 2 <= len(vals) <= 8: continue
            at = np.flatnonzero(np.diff(x.astype(int))) + 1
            if len(at) > a.max_changes: continue
            print(f"  0x{i:03X} byte {b} (start {b * 8 + 7}, length 8): {tt[0]:.0f}s={x[0]:02X}h " + ' '.join(f'{tt[k]:.1f}s={x[k]:02X}h' for k in at))


def cmd_check(a):
    p = json.load(open(a.profile)); can = load_can(a.can); gps, gyro, ups = load_motion(a.motion); g = grid(can, gps, gyro)
    bad = []

    def say(ok, text):
        print(('  OK    ' if ok else '  FAIL  ') + text)
        if not ok: bad.append(text)
    print(p.get('name', a.profile))
    if p.get('format') != 1: sys.exit('Unknown profile format')
    if p.get('checksum') == 'honda':
        for i in {int(p[k]['id'], 16) for k in ('speed', 'yaw', 'wheels', 'reverse') if k in p}:
            if i in can: say(honda_ok(i, can[i][1]).mean() > 0.99, f'0x{i:03X} checksum')
    gv = np.interp(g, gps[:, 0], gps[:, 1])
    s = p['speed']; t, x = get(can, s)
    if t is None: sys.exit(f"FAIL: speed ID {s['id']} is not in the log")
    x = on_grid(t, x * s['scale'] + s.get('offset', 0), g)
    if s.get('unit', 'km/h') == 'm/s': x = x * 3.6
    elif s.get('unit') == 'mph': x = x * 1.609344
    k = best_lag(x, gv, range(0, 9)); y = np.roll(gv, -k); m = (y > 10) & (x > 10); m[-10:] = False
    if m.sum() < 60 * HZ: say(False, f'speed: only {m.sum() / HZ:.0f} s above 10 km/h in both, need 60')
    else:
        ratio = x[m].sum() / y[m].sum(); r = fit(x[:-10], y[:-10])[0]
        say(r > 0.99, f'speed follows GPS: correlation {r:.4f}')
        say(abs(ratio - 1) < 0.02, f'speed / GPS speed = {ratio:.4f} (1 wanted; scale to use: {s["scale"] / ratio:.6g})')
    moving = x > 1
    if 'yaw' in p:
        s = p['yaw']; t, z = get(can, s)
        if t is None: say(False, f"yaw ID {s['id']} is not in the log")
        else:
            z = z * s['scale'] + s.get('offset', 0)
            if s.get('unit') == 'rad/s': z = np.degrees(z)
            if s.get('positive', 'right') == 'left': z = -z
            z = average(t, z, g); w = average(gyro[:, 0], gyro[:, 1], g)
            free = moving & ~handled(ups, g)
            if free.sum() < 60 * HZ: sys.exit('Less than a minute of driving with the phone lying still.')
            r, f, _, rms, out = robust_fit(z[free], w[free])
            say(r > 0.95, f'yaw follows the phone gyroscope: correlation {r:.4f} (negative = wrong direction), rest {rms:.2f} deg/s, {100 * out:.0f}% left out as phone movement')
            say(abs(f - 1) < 0.05, f'gyroscope / yaw = {f:.3f} (1 wanted; scale to use: {s["scale"] * f:.6g}, rescale the offset too)')
            still = np.convolve(moving, np.ones(21), 'same') == 0
            if still.sum() > 10 * HZ:
                bias = float(np.median(z[still])); say(abs(bias - s.get('stopBias', 0)) < 0.1, f'yaw while standing {bias:+.3f} deg/s, stopBias in the profile {s.get("stopBias", 0):+.3f}')
            else: print('  ?     no stop of 4 s or longer, stopBias not checked')
    else: print('  -     no yaw: the app will use the phone gyroscope alone')
    if 'wheels' in p:
        s = p['wheels']; zero = True; found = True
        for f in s['fields']:
            t, q = get(can, s, f['start'], f['length'])
            if t is None: found = False; break
            zero = zero & (on_grid(t, q, g) == s.get('stoppedValue', 0))
        if not found: say(False, f"wheels ID {s['id']} is not in the log")
        else:
            say(zero[x > 5].mean() < 0.005, f'wheels read "stopped" for {100 * zero[x > 5].mean():.1f}% of the time above 5 km/h (0 wanted)')
            if (x < 0.1).any(): say(zero[x < 0.1].mean() > 0.9, f'wheels read "stopped" for {100 * zero[x < 0.1].mean():.0f}% of the time at zero speed')
    else: print('  -     no wheels: stops are taken from the speed')
    if 'reverse' in p:
        s = p['reverse']; t, q = get(can, s)
        if t is None: say(False, f"reverse ID {s['id']} is not in the log")
        else:
            rev = np.isin(on_grid(t, q, g), s['equals'])
            if not rev.any(): print('  ?     never in reverse on this recording')
            else:
                say(x[rev].max() < 25, f'in reverse for {rev.sum() / HZ:.0f} s, fastest {x[rev].max():.0f} km/h (above 25 it is not reverse)')
    else: print('  -     no reverse: reversing will be counted as driving forward')
    print('\nRESULT: ' + ('all checks passed' if not bad else f'{len(bad)} check(s) failed, do not use this profile yet'))
    sys.exit(1 if bad else 0)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest='cmd', required=True)
    q = sub.add_parser('survey'); q.add_argument('can'); q.set_defaults(f=cmd_survey)
    q = sub.add_parser('find'); q.add_argument('can'); q.add_argument('motion'); q.set_defaults(f=cmd_find)
    q = sub.add_parser('states'); q.add_argument('can'); q.add_argument('--from', dest='start', type=float, default=0)
    q.add_argument('--to', dest='end', type=float); q.add_argument('--max-changes', type=int, default=30); q.set_defaults(f=cmd_states)
    q = sub.add_parser('check'); q.add_argument('profile'); q.add_argument('can'); q.add_argument('motion'); q.set_defaults(f=cmd_check)
    a = ap.parse_args(); a.f(a)


if __name__ == '__main__': main()
