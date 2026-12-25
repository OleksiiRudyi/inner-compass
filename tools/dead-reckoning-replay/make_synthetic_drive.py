#!/usr/bin/env python3
"""Generate a synthetic gnss_motion_*.csv (city drive with stops and turns) to test dr_replay.py."""
import math, random, sys

random.seed(int(sys.argv[2]) if len(sys.argv) > 2 else 1)
out = sys.argv[1] if len(sys.argv) > 1 else "gnss_motion_SYNTHETIC.csv"
HZ = 50
# (duration s, target speed km/h, total turn deg (+ = right) spread over the segment)
plan = [(20, 0, 0), (40, 40, 0), (15, 20, 90), (60, 60, 0), (20, 0, 0), (40, 30, 0), (12, 15, -90),
        (50, 50, 0), (30, 0, 0), (45, 45, 0), (12, 15, 90), (70, 60, 10), (25, 0, 0), (60, 40, -20),
        (12, 15, -90), (50, 50, 0), (35, 0, 0), (60, 55, 0), (12, 15, 90), (60, 45, 0), (20, 0, 0),
        (50, 40, 0), (12, 15, -90), (60, 50, 0), (15, 0, 0)]

def rot(rx, ry, rz):
    cx, sx, cy, sy, cz, sz = map(lambda f, a: f(a), [math.cos, math.sin] * 3, [rx, rx, ry, ry, rz, rz])
    Rx = [[1, 0, 0], [0, cx, -sx], [0, sx, cx]]
    Ry = [[cy, 0, sy], [0, 1, 0], [-sy, 0, cy]]
    Rz = [[cz, -sz, 0], [sz, cz, 0], [0, 0, 1]]
    mm = lambda A, B: [[sum(A[i][k] * B[k][j] for k in range(3)) for j in range(3)] for i in range(3)]
    return mm(Rz, mm(Ry, Rx))

R = rot(math.radians(-75), math.radians(8), math.radians(185))  # arbitrary phone mount
mv = lambda v: tuple(sum(R[i][k] * v[k] for k in range(3)) for i in range(3))
acc_bias = (0.06, -0.04, 0.05)
gyro_bias = (0.004, -0.003, 0.002)

lat0, lon0 = 50.4501, 30.5234
x = y = 0.0; v = 0.0; h = math.radians(30)
t = 1000.0; dt = 1 / HZ
rows = []
next_fix = t
for dur, vkmh, turn in plan:
    n = int(dur * HZ)
    yaw_cw = math.radians(turn) / dur  # heading rate (clockwise)
    vt = vkmh / 3.6
    for _ in range(n):
        dv = max(-2.5 * dt, min(1.8 * dt, vt - v))
        a_long = dv / dt
        v = max(0.0, v + dv)
        yr = yaw_cw if v > 0.5 else 0.0
        h += yr * dt
        x += v * math.sin(h) * dt; y += v * math.cos(h) * dt
        yaw_ccw = -yr
        lin = (a_long, v * yaw_ccw, 0.0)            # car frame: forward, left, up
        g = mv((0, 0, 9.81))
        moving = v > 0.3
        vib = 0.35 if moving else 0.03
        l = mv(lin)
        acc = tuple(g[i] + l[i] + acc_bias[i] + random.gauss(0, vib) for i in range(3))
        gyr = tuple(c + gyro_bias[i] + random.gauss(0, 0.02 if moving else 0.003) for i, c in enumerate(mv((0, 0, yaw_ccw))))
        ns = int(t * 1e9)
        rows.append(f"ACC,{ns},,{acc[0]},{acc[1]},{acc[2]},,3,,,,,,")
        rows.append(f"GYRO,{ns + 1000},,{gyr[0]},{gyr[1]},{gyr[2]},,3,,,,,,")
        rows.append(f"GRAV,{ns + 2000},,{g[0]},{g[1]},{g[2]},,3,,,,,,")
        if t >= next_fix:
            next_fix += 1.0
            nx, ny = x + random.gauss(0, 3), y + random.gauss(0, 3)
            lat = lat0 + math.degrees(ny / 6371000); lon = lon0 + math.degrees(nx / (6371000 * math.cos(math.radians(lat0))))
            sp = max(0, v + random.gauss(0, 0.2))
            br = (math.degrees(h) + random.gauss(0, 2)) % 360 if v > 1 else ""
            rows.append(f"FIX,{ns},,,,,,,{lat},{lon},4.0,{sp},{br},gps")
        t += dt
with open(out, "w") as f:
    f.write("type,elapsedRealtimeNanos,wallTime,x,y,z,w,sensorAccuracy,latitude,longitude,horizontalAccuracy,speed,bearing,provider\n")
    f.write("\n".join(rows) + "\n")
print(f"wrote {out}: {t - 1000:.0f} s")
