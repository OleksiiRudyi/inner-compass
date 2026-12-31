"""Builds the road map of Ukraine for the app: app/src/main/assets/roads/<row>_<column>.bin

    pip install pyarrow shapely
    python3 tools/roads/build_ukraine.py [release, e.g. 2026-12-16.0]

Source: Overture Maps (roads from OpenStreetMap, ODbL), read straight from their public storage: no account,
some 10 minutes. The area is Ukraine within its recognised borders plus about 10 km.

Every tile holds the roads that START in it. A road is cut at junctions; a junction has the same number in every tile,
so the app can join neighbouring tiles. Format "RD02", gzip, all numbers varint (zigzag where signed):
  int magic, int edges, then column by column over all edges
  flags (1 byte): class 0..3 | 4 forward forbidden | 8 backward forbidden
  points of the edge
  first junction, as difference to the last junction of the edge before; last junction, as difference to the first
  latitudes, then longitudes, in microdegrees: difference to the point before (first point: to the point before it in
  the tile, starting from the south-west corner of the tile)
"""
from array import array
import concurrent.futures as cf, gzip, math, multiprocessing as mp, os, struct, sys, time
import numpy as np, pyarrow as pa, pyarrow.compute as pc, pyarrow.parquet as pq, shapely
from pyarrow import fs

RELEASE = sys.argv[1] if len(sys.argv) > 1 else '2026-12-16.0'
ROOT = f'overturemaps-us-west-2/release/{RELEASE}/theme='
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '../../app/src/main/assets/roads')
TILE_LAT, TILE_LON = 250_000, 375_000  # microdegrees, about 28 x 27 km; same numbers in RoadTiles.kt
WEST, SOUTH, EAST, NORTH = 22, 44.2, 40.4, 52.5
CAR = {'motorway': 0, 'trunk': 0, 'primary': 0, 'secondary': 0, 'tertiary': 0, 'residential': 1, 'living_street': 1,
       'unclassified': 1, 'unknown': 1, 'service': 2, 'track': 3}


def storage():
    proxy = os.environ.get('HTTPS_PROXY') or os.environ.get('https_proxy')
    return fs.S3FileSystem(anonymous=True, region='us-west-2', **({'proxy_options': proxy} if proxy else {}))


def groups(path):
    """(file, row group) of everything whose box touches Ukraine's."""
    s3 = storage()
    files = [f.path for f in s3.get_file_info(fs.FileSelector(ROOT + path)) if f.path.endswith('parquet')]

    def scan(f):
        md = pq.ParquetFile(f, filesystem=s3).metadata
        ix = {md.schema.column(i).path: i for i in range(md.num_columns)}
        found = []
        for g in range(md.num_row_groups):
            box = {c: md.row_group(g).column(ix['bbox.' + c]).statistics for c in ('xmin', 'xmax', 'ymin', 'ymax')}
            if (box['xmin'].min <= EAST and box['xmax'].max >= WEST and
                    box['ymin'].min <= NORTH and box['ymax'].max >= SOUTH):
                found.append((f, g))
        return found
    with cf.ThreadPoolExecutor(16) as ex:
        return [x for part in ex.map(scan, files) for x in part]


def border():
    s3, parts = storage(), []
    for f, g in groups('divisions/type=division_area/'):
        file = pq.ParquetFile(f, filesystem=s3)
        t = file.read_row_group(g, columns=['country', 'class'])
        wanted = pc.and_(pc.equal(t['country'], 'UA'), pc.equal(t['class'], 'land'))
        if pc.any(wanted).as_py():
            parts += file.read_row_group(g, columns=['geometry']).filter(wanted)['geometry'].to_pylist()
    area = shapely.union_all(shapely.from_wkb(parts))
    return area.simplify(0.005).buffer(0.1).simplify(0.01)


def denied(rules):
    """(forward, backward) forbidden for all cars at all times."""
    f = b = False
    for a in rules or []:
        w = a.get('when') or {}
        if a.get('access_type') != 'denied' or any(w.get(k) for k in ('during', 'mode', 'using', 'recognized', 'vehicle')):
            continue
        if w.get('heading') == 'forward': f = True
        elif w.get('heading') == 'backward': b = True
    return f, b


def start(area):
    global AREA
    AREA = shapely.from_wkb(area)
    shapely.prepare(AREA)


def edges(group):
    f, g = group
    for attempt in range(4):
        try:
            t = pq.ParquetFile(f, filesystem=storage()).read_row_group(
                g, columns=['geometry', 'subtype', 'class', 'connectors', 'access_restrictions'])
            break
        except OSError:
            if attempt == 3: raise
            time.sleep(2)
    t = t.filter(pc.and_(pc.equal(t['subtype'], 'road'), pc.is_in(t['class'], value_set=pa.array(list(CAR)))))
    lines = shapely.from_wkb(t['geometry'].to_numpy(zero_copy_only=False))
    inside = shapely.intersects(AREA, lines)
    out = []
    rows = t.filter(pa.array(inside, pa.bool_())).select(['class', 'connectors', 'access_restrictions']).to_pylist()
    for line, r in zip(lines[inside], rows):
        c = shapely.get_coordinates(line).tolist()
        k = math.cos(math.radians(c[0][1]))
        along = [0.0]
        for a, b in zip(c, c[1:]): along.append(along[-1] + math.hypot((b[0] - a[0]) * k, b[1] - a[1]))
        total = along[-1]
        if total == 0: continue
        fwd, back = denied(r['access_restrictions'])
        flags = CAR[r['class']] | (4 if fwd else 0) | (8 if back else 0)

        def at(s):
            for i in range(len(along) - 1):
                if s <= along[i + 1]:
                    u = (s - along[i]) / ((along[i + 1] - along[i]) or 1)
                    return c[i][0] + u * (c[i + 1][0] - c[i][0]), c[i][1] + u * (c[i + 1][1] - c[i][1])
            return c[-1]
        cuts = sorted((q['at'], q['connector_id']) for q in r['connectors'])
        for (a0, n0), (a1, n1) in zip(cuts, cuts[1:]):
            if a1 <= a0: continue
            s0, s1 = a0 * total, a1 * total
            p = [at(s0)] + [c[i] for i in range(len(c)) if s0 + 1e-9 < along[i] < s1 - 1e-9] + [at(s1)]
            out.append((n0, n1, flags, array('i', [round(y * 1e6) for _, y in p]), array('i', [round(x * 1e6) for x, _ in p])))
    return out


def varints(values, signed):
    v = np.asarray(values, dtype=np.int64)
    if signed: v = (v << 1) ^ (v >> 63)
    out = np.zeros((len(v), 5), np.uint8)
    size = np.ones(len(v), int)
    for i in range(5):
        rest = v >> 7
        out[:, i] = (v & 127) | np.where(rest > 0, 128, 0)
        size += rest > 0
        v = rest
    return out[np.arange(5) < size[:, None]].tobytes()


def main():
    t0 = time.time()
    area = border()
    todo = groups('transportation/type=segment/')
    print('border', [round(x, 2) for x in area.bounds], len(todo), 'groups', round(time.time() - t0), 's', flush=True)
    tiles, node = {}, {}
    with mp.Pool(os.cpu_count(), start, (shapely.to_wkb(area),)) as pool:
        for part in pool.imap(edges, todo):
            for a, b, flags, lat, lon in part:
                # Compact: 6 million roads as Python lists would take over 10 GB.
                t = tiles.setdefault((lat[0] // TILE_LAT, lon[0] // TILE_LON), (array('i'), bytearray(), array('H'), array('i'), array('i')))
                t[0].extend((node.setdefault(a, len(node)), node.setdefault(b, len(node))))
                t[1].append(flags); t[2].append(len(lat)); t[3].extend(lat); t[4].extend(lon)
    print('read', sum(len(t[1]) for t in tiles.values()), 'edges', round(time.time() - t0), 's', flush=True)
    os.makedirs(OUT, exist_ok=True)
    for old in os.listdir(OUT):
        if old.endswith('.bin'): os.remove(os.path.join(OUT, old))
    # Junctions numbered in the order of the tiles compress better than in the order they were read.
    number = np.full(len(node), -1, np.int64)
    size = points = used = 0
    for (row, col), (ends, flags, count, lat, lon) in sorted(tiles.items()):
        ends = np.array(ends)
        new, at = np.unique(ends[number[ends] < 0], return_index=True)
        number[new[np.argsort(at)]] = np.arange(used, used + len(new))
        used += len(new)
        ids = number[ends]
        points += len(lat)
        # ids is from, to, from, to...: the differences are what the format wants, in turn for the two columns.
        steps = np.diff(ids, prepend=0)
        body = (struct.pack('>ii', 0x52443032, len(flags)) + bytes(flags) + varints(count, False) +
                varints(steps[0::2], True) + varints(steps[1::2], True) +
                varints(np.diff(lat, prepend=row * TILE_LAT), True) + varints(np.diff(lon, prepend=col * TILE_LON), True))
        packed = gzip.compress(body, 9, mtime=0)
        size += len(packed)
        with open(os.path.join(OUT, f'{row}_{col}.bin'), 'wb') as f: f.write(packed)
    print(len(tiles), 'tiles', round(size / 1e6, 1), 'MB', used, 'junctions', points, 'points', round(time.time() - t0), 's')


if __name__ == '__main__':
    main()
