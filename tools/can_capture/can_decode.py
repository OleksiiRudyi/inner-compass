#!/usr/bin/env python3
"""
Offline decoder for Honda Accord 2011 (8th gen) F-CAN captures.

Reads candump-format logs written by can_capture.py, checks every frame's
Honda 4-bit checksum and 2-bit counter, decodes the motion signals the GNSS
resilience work needs, and writes a 50 Hz CSV (one row per WHEEL_SPEEDS frame,
other signals carried forward at their latest value).

Signal definitions are taken from comma.ai opendbc (_honda_common.dbc,
_nidec_common.dbc, _nidec_scm_group_a.dbc, _steering_sensors_b.dbc,
acura_rdx_2018_can.dbc GEARBOX_AUTO). opendbc does not cover the 2011 Accord,
so every signal is TENTATIVE until confirmed with a driving capture.
Status per signal is in SIGNALS below.

This tool only reads log files. It never opens the CAN adapter.

Usage:
  python can_decode.py captures/can_XXXX.log            # decode -> decoded/<name>_signals.csv
  python can_decode.py captures/can_XXXX.log --survey   # per-ID byte activity (find unknown signals)
  python can_decode.py captures/can_XXXX.log --survey --ids 1AA,1B0,13F
  python can_decode.py captures/<steer>.log --diff captures/<baseline>.log   # what moved?
"""
import argparse
import csv
import gzip
import re
import sys
from collections import defaultdict
from pathlib import Path

LINE_RE = re.compile(r"\((\d+\.\d+)\)\s+\S+\s+([0-9A-Fa-f]+)#([0-9A-Fa-f]*)")


def honda_checksum(addr: int, data: bytes) -> int:
    """Honda F-CAN checksum (opendbc honda_checksum): low nibble of last byte."""
    s = 0
    a = addr
    while a:
        s += a & 0xF
        a >>= 4
    for i, b in enumerate(data):
        s += (b >> 4) if i == len(data) - 1 else (b >> 4) + (b & 0xF)
    return (8 - s) & 0xF


def honda_counter(data: bytes) -> int:
    return (data[-1] >> 4) & 0x3


def motorola(data: bytes, start: int, size: int, signed: bool = False) -> int:
    """Extract a DBC big-endian (@0) signal. start = DBC start bit (MSB)."""
    msb = (start // 8) * 8 + (7 - start % 8)          # MSB index counted from byte0 bit7
    total = len(data) * 8
    shift = total - msb - size
    if shift < 0:
        raise ValueError("signal outside frame")
    v = (int.from_bytes(data, "big") >> shift) & ((1 << size) - 1)
    if signed and v & (1 << (size - 1)):
        v -= 1 << size
    return v


# (can_id, column, start, size, signed, scale, offset, status)
SIGNALS = [
    (0x1D0, "wheel_fl_kph", 7, 15, False, 0.01, 0, "opendbc WHEEL_SPEEDS, confirm when driving"),
    (0x1D0, "wheel_fr_kph", 8, 15, False, 0.01, 0, "opendbc WHEEL_SPEEDS, confirm when driving"),
    (0x1D0, "wheel_rl_kph", 25, 15, False, 0.01, 0, "opendbc WHEEL_SPEEDS, confirm when driving"),
    (0x1D0, "wheel_rr_kph", 42, 15, False, 0.01, 0, "opendbc WHEEL_SPEEDS, confirm when driving"),
    (0x158, "xmission_speed_kph", 7, 16, False, 0.01, 0, "opendbc ENGINE_DATA, confirm when driving"),
    (0x158, "engine_rpm", 23, 16, False, 1, 0, "opendbc ENGINE_DATA, confirm with engine running"),
    (0x158, "odometer_10m", 55, 8, False, 10, 0, "opendbc ENGINE_DATA, rolling 0..2550 m"),
    (0x309, "car_speed_kph", 7, 16, False, 0.01, 0, "opendbc CAR_SPEED, 10 Hz, confirm when driving"),
    (0x156, "steer_angle_deg", 7, 16, True, -0.1, 0, "opendbc STEERING_SENSORS; sign to confirm"),
    (0x156, "steer_rate_dps", 23, 16, True, -1, 0, "opendbc STEERING_SENSORS; sign to confirm"),
    (0x188, "gear_shifter_raw", 27, 4, False, 1, 0, "RDX GEARBOX_AUTO layout, value map unknown"),
    (0x188, "gear_raw", 36, 5, False, 1, 0, "RDX GEARBOX_AUTO layout, value map unknown"),
    (0x17C, "pedal_gas_raw", 7, 8, False, 1, 0, "opendbc POWERTRAIN_DATA"),
    (0x17C, "brake_pressed", 53, 1, False, 1, 0, "opendbc POWERTRAIN_DATA"),
    (0x1A4, "user_brake", 7, 16, False, 0.015625, -1.609375, "opendbc VSA_STATUS"),
    (0x1B0, "wheels_moving", 12, 1, False, 1, 0, "opendbc STANDSTILL"),
    (0x1A6, "reverse_light", 18, 1, False, 1, 0, "opendbc SCM_BUTTONS"),
    (0x294, "left_blinker", 5, 1, False, 1, 0, "opendbc SCM_FEEDBACK"),
    (0x294, "right_blinker", 6, 1, False, 1, 0, "opendbc SCM_FEEDBACK"),
    # Raw candidates for yaw rate / lateral accel. No KINEMATICS (0x094) or
    # VEHICLE_DYNAMICS (0x1EA) frame exists on this bus, so these are guesses
    # (both sit at 0x7FFF, a typical "zero" for an offset sensor value).
    (0x1AA, "cand_1AA_b01_raw", 7, 16, False, 1, 0, "UNKNOWN, yaw/lat-accel candidate"),
    (0x1AA, "cand_1AA_b23_raw", 23, 16, False, 1, 0, "UNKNOWN"),
    (0x1B0, "cand_1B0_b23_raw", 23, 16, False, 1, 0, "UNKNOWN, yaw/lat-accel candidate"),
    (0x13F, "cand_13F_b1_raw", 15, 8, False, 1, 0, "UNKNOWN, varies while parked"),
]
ROW_TRIGGER = 0x1D0


def read_log(path):
    # Phone recordings (GNSS Guard) are gzip-compressed: gnss_can_<session>.log.gz
    opener = gzip.open if str(path).endswith(".gz") else open
    with opener(path, "rt") as f:
        for line in f:
            m = LINE_RE.match(line)
            if m:
                yield float(m[1]), int(m[2], 16), bytes.fromhex(m[3])


def decode(path: Path, out_dir: Path):
    sig_by_id = defaultdict(list)
    for s in SIGNALS:
        sig_by_id[s[0]].append(s)
    cols = [s[1] for s in SIGNALS]
    latest = {c: "" for c in cols}
    stats = defaultdict(lambda: {"n": 0, "bad_crc": 0, "bad_ctr": 0, "last_ctr": None, "ctrs": set()})
    t0 = None
    out_dir.mkdir(parents=True, exist_ok=True)
    stem = path.name.removesuffix(".gz").removesuffix(".log")
    out_path = out_dir / (stem + "_signals.csv")
    rows = 0
    with open(out_path, "w", newline="") as fo:
        w = csv.writer(fo)
        w.writerow(["t_unix", "t_rel_s"] + cols)
        for t, cid, data in read_log(path):
            t0 = t if t0 is None else t0
            st = stats[cid]
            st["n"] += 1
            if not data:
                continue
            if honda_checksum(cid, data) != data[-1] & 0xF:
                st["bad_crc"] += 1
                continue  # never use a corrupted frame
            ctr = honda_counter(data)
            if st["last_ctr"] is not None and ctr != (st["last_ctr"] + 1) & 3:
                st["bad_ctr"] += 1  # dropped frame(s) since the previous one
            st["last_ctr"] = ctr
            st["ctrs"].add(ctr)
            for _, col, start, size, signed, scale, off, _ in sig_by_id.get(cid, ()):
                try:
                    v = motorola(data, start, size, signed) * scale + off
                except ValueError:
                    continue
                latest[col] = round(v, 4)
            if cid == ROW_TRIGGER:
                w.writerow([f"{t:.6f}", f"{t - t0:.6f}"] + [latest[c] for c in cols])
                rows += 1

    print(f"Decoded {path.name}: {rows} rows at WHEEL_SPEEDS rate -> {out_path}")
    print(f"{'ID':>5} {'frames':>7} {'bad_crc':>7} {'ctr_gaps':>8}")
    for cid in sorted(stats):
        s = stats[cid]
        gaps = s["bad_ctr"] if len(s["ctrs"]) > 1 else "no ctr"  # e.g. 0x1D0 has no rolling counter
        print(f"  {cid:03X} {s['n']:7d} {s['bad_crc']:7d} {gaps:>8}")
    print("\nLast decoded values:")
    for s in SIGNALS:
        print(f"  {s[1]:<22} {str(latest[s[1]]):>10}   [{s[7]}]")


def survey(path: Path, ids):
    """Per-ID: rate, and for each byte the number of distinct values and min..max.
    Run on a driving capture to see which bytes move with speed/steering/yaw."""
    frames = defaultdict(list)
    for t, cid, data in read_log(path):
        if ids and cid not in ids:
            continue
        frames[cid].append((t, data))
    for cid in sorted(frames):
        fr = frames[cid]
        dur = (fr[-1][0] - fr[0][0]) or 1
        n = max(len(d) for _, d in fr)
        print(f"{cid:03X} ({cid:4d})  {len(fr)/dur:6.1f} Hz  dlc={n}")
        for b in range(n):
            vals = [d[b] for _, d in fr if len(d) > b]
            if b == n - 1:
                vals = [v & 0xC0 for v in vals]  # hide counter + checksum bits
                note = " (counter/checksum byte)"
            else:
                note = ""
            u = len(set(vals))
            flag = "  <-- changes" if u > 1 and not note else ""
            print(f"    byte{b}: distinct={u:4d}  min={min(vals):02X} max={max(vals):02X}{flag}{note}")


def byte_sets(path: Path):
    sets = defaultdict(lambda: defaultdict(set))
    for _, cid, data in read_log(path):
        for b, v in enumerate(data[:-1]):  # skip last byte (counter + checksum)
            sets[cid][b].add(v)
    return sets


def diff(baseline: Path, action: Path):
    """Show bytes that change during the action but were steady in the baseline.
    Those are the candidates for the signal the action exercised."""
    base, act = byte_sets(baseline), byte_sets(action)
    print(f"Bytes that move in {action.name} but were steady in {baseline.name}:")
    found = 0
    for cid in sorted(act):
        for b in sorted(act[cid]):
            va, vb = act[cid][b], base.get(cid, {}).get(b, set())
            if len(va) > 1 and len(vb) <= 1:
                found += 1
                print(f"  {cid:03X} byte{b}: {len(va):4d} distinct, {min(va):02X}..{max(va):02X}"
                      f"   (baseline {', '.join(f'{x:02X}' for x in sorted(vb)) or 'absent'})")
    new_ids = sorted(set(act) - set(base))
    if new_ids:
        print("IDs only in the action log:", " ".join(f"{i:03X}" for i in new_ids))
    if not found:
        print("  none")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("log", type=Path)
    ap.add_argument("--survey", action="store_true", help="print per-ID byte activity instead of decoding")
    ap.add_argument("--ids", default="", help="comma-separated hex IDs for --survey, e.g. 1AA,1B0")
    ap.add_argument("--diff", type=Path, default=None, metavar="BASELINE_LOG",
                    help="compare LOG against a baseline log and list bytes that only move in LOG")
    ap.add_argument("--out", type=Path, default=None, help="output dir (default: decoded/ next to this script)")
    a = ap.parse_args()
    if not a.log.exists():
        sys.exit(f"No such file: {a.log}")
    if a.diff:
        diff(a.diff, a.log)
    elif a.survey:
        ids = {int(x, 16) for x in a.ids.split(",") if x.strip()}
        survey(a.log, ids)
    else:
        decode(a.log, a.out or Path(__file__).resolve().parent / "decoded")


if __name__ == "__main__":
    main()
