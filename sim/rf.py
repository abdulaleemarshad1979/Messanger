"""Radio stage: ray-traced path gain for both scenarios (Sionna RT, runs on CPU). Writes out/rf.json.
Usage: rf.py poles riverfront.json halow|wifi5 | rf.py cover riverfront.json 250|200|150|100 | rf.py flood|phones bapatla.json"""
import json, math, sys, tempfile
from pathlib import Path
import numpy as np
from matplotlib.path import Path as MplPath
from scipy.ndimage import distance_transform_edt
import shapely
import mitsuba as mi, sionna.rt as rt
import params as P

HERE = Path(__file__).parent
OUT = HERE / "out"; OUT.mkdir(exist_ok=True)
RNG = np.random.default_rng(1)
# ITU-R P.2040 (a, b, c, d). At 866 MHz concrete and wet ground are used just below their 1 GHz validity limit.
ITU = {"concrete": (5.24, 0, 0.0462, 0.7822), "wet_ground": (30.0, -0.4, 0.15, 1.30)}


def ply(path, verts, faces):
    with open(path, "w") as f:
        f.write(f"ply\nformat ascii 1.0\nelement vertex {len(verts)}\nproperty float x\nproperty float y\nproperty float z\n"
                f"element face {len(faces)}\nproperty list uchar int vertex_indices\nend_header\n")
        f.writelines("%f %f %f\n" % tuple(v) for v in verts)
        f.writelines("3 %d %d %d\n" % tuple(t) for t in faces)


def scene(footprints, ground, freq):
    """footprints: [(Nx2 outline, height)], ground: (x0, y0, x1, y1)."""
    tmp = tempfile.TemporaryDirectory(); d = Path(tmp.name)            # removed when this function returns
    x0, y0, x1, y1 = ground
    ply(d / "ground.ply", [(x0, y0, 0), (x1, y0, 0), (x1, y1, 0), (x0, y1, 0)], [(0, 1, 2), (0, 2, 3)])
    V, F = [], []
    for ring, h in footprints:
        n, o = len(ring), len(V)
        V += [(x, y, 0) for x, y in ring] + [(x, y, h) for x, y in ring] + [(*np.mean(ring, axis=0), h)]
        for i in range(n):
            j = (i + 1) % n
            F += [(o + i, o + j, o + n + j), (o + i, o + n + j, o + n + i), (o + n + i, o + n + j, o + 2 * n)]
    ply(d / "bld.ply", V, F)
    def mat(name):
        a, b, c, e = ITU[name]; g = freq / 1e9
        return (f'<bsdf type="radio-material" id="sim_{name}"><float name="relative_permittivity" value="{a * g**b}"/>'
                f'<float name="conductivity" value="{c * g**e}"/><float name="thickness" value="0.2"/></bsdf>')
    def shape(f, m):
        return (f'<shape type="ply" id="mesh-{f}"><string name="filename" value="{d / f}.ply"/>'
                f'<boolean name="face_normals" value="true"/><ref id="sim_{m}" name="bsdf"/></shape>')
    s = rt.load_scene_from_string('<scene version="2.1.0">' + mat("concrete") + mat("wet_ground") +
                                  shape("ground", "wet_ground") + shape("bld", "concrete") + "</scene>")
    s.frequency = freq
    s.tx_array = s.rx_array = rt.PlanarArray(num_rows=1, num_cols=1, pattern="iso", polarization="V")
    return s


def gains(s, tx, rx, jitter=0.4, n=7):
    """Median and 10th-percentile path gain in dB [rx, tx] over small antenna height changes, isotropic antennas."""
    for name in [*s.transmitters, *s.receivers]: s.remove(name)
    for i, p in enumerate(tx): s.add(rt.Transmitter(f"t{i}", [float(v) for v in p]))
    dz = np.linspace(-jitter, jitter, n)
    for i, p in enumerate(rx):
        for k, z in enumerate(dz): s.add(rt.Receiver(f"r{i}_{k}", [float(p[0]), float(p[1]), float(p[2] + z)]))
    paths = rt.PathSolver()(s, max_depth=2, samples_per_src=300_000, max_num_paths_per_src=50_000, diffraction=True, refraction=False)
    re, im = (np.array(v)[:, 0, :, 0, :] for v in paths.a)
    phase = np.exp(-2j * np.pi * float(s.frequency[0]) * np.nan_to_num(np.array(paths.tau).reshape(re.shape).astype(float)))
    h = ((re + 1j * im) * phase).sum(-1).reshape(len(rx), n, len(tx))
    g = 20 * np.log10(np.abs(h) + 1e-12)
    return np.median(g, axis=1), np.percentile(g, 10, axis=1)


def best(table, rssi):
    """Fastest rate whose sensitivity is beaten by the fade margin."""
    ok = [(r, m) for m, (r, sens) in table.items() if rssi - P.FADE_MARGIN_DB >= sens]
    return max(ok) if ok else (0, None)


# ---- DESIGN values, tuned until the targets in params.py pass
PHONE_RELAY_M = (0, 10, 20, 30)      # a phone outside coverage hands over through app phones: hops x 10 m
BASE_GAIN = (6, 15)                  # dBi at the relief base: omni, or a sector antenna aimed at the drone

BANDS = {"halow": (866e6, P.HALOW_EIRP, P.HALOW), "wifi5": (5.8e9, P.WIFI5_EIRP, P.WIFI20)}


def riverfront(path):
    d = json.load(open(path))
    return [(np.array(r), h) for r, h in d["buildings"]], np.array(d["bank"])


def along(line, step):
    seg = np.linalg.norm(np.diff(line, axis=0), axis=1); at = np.concatenate([[0], np.cumsum(seg)])
    s = np.arange(0, at[-1] + 1e-6, step)
    return np.c_[np.interp(s, at, line[:, 0]), np.interp(s, at, line[:, 1])]


def place(bank, step, b):
    """Poles along the bank, each at most 60 m towards the river or 40 m towards town from the estimated bank line,
    outside houses and in view of the next pole, moved as little as possible. None if no such row exists."""
    base = along(bank, step)
    tree = shapely.STRtree([shapely.Polygon(r).buffer(2) for r, _ in b])
    shift = np.array([(dx, dy) for dx in range(-60, 41, 10) for dy in (-20, 0, 20)], float)
    move = np.linalg.norm(shift, axis=1)
    spots = base[:, None] + shift[None]
    free = np.ones(spots.shape[:2], bool)
    free.reshape(-1)[tree.query(shapely.points(spots.reshape(-1, 2)), predicate="intersects")[0]] = False
    cost, back = np.where(free[0], move, np.inf), []
    for i in range(1, len(base)):
        p, q = np.repeat(spots[i - 1], len(shift), 0), np.tile(spots[i], (len(shift), 1))
        clear = np.ones(len(p), bool)
        clear[tree.query(shapely.linestrings(np.stack([p, q], 1)), predicate="intersects")[0]] = False
        total = np.where(clear.reshape(len(shift), -1), cost[:, None], np.inf)
        back.append(total.argmin(0)); cost = total.min(0) + np.where(free[i], move, np.inf)
    if not np.isfinite(cost).any(): return None
    k = [int(cost.argmin())]
    for j in reversed(back): k.append(int(j[k[-1]]))
    return spots[np.arange(len(base)), k[::-1]]


def crowd_scenario(part, osm, only, res):
    b, bank = riverfront(osm)
    pts = np.concatenate([r for r, _ in b] + [bank]); lo, hi = pts.min(0) - 300, pts.max(0) + 300
    res["map"] = {"buildings": len(b)}
    for band, (f, eirp, table) in BANDS.items() if part == "poles" else ():
        if band != only: continue
        s = scene(b, (*lo, *hi), f)
        for spacing in (500, 300, 250, 150, 100):
            spots = place(bank, spacing, b)
            if spots is None:
                res["poles"].append(dict(band=band, spacing=spacing, skip=1, ok=False, why="no line of sight along the bank")); continue
            nodes = np.c_[spots, np.full(len(spots), 7.0)]
            # one pole at a time towards the next three: all pairs at once need over 3 GB
            med = [gains(s, nodes[i:i + 1], nodes[i + 1:i + 4])[0][:, 0] for i in range(len(nodes) - 1)]
            for skip in (1, 2, 3):                                         # to the next pole, or past one or two of them
                g = min(m[skip - 1] for m in med if len(m) >= skip)
                rssi = eirp + g + P.NODE_RX_GAIN[band]; r, m = best(table, rssi)
                res["poles"].append(dict(band=band, spacing=spacing, skip=skip, nodes=len(nodes), worst_rssi=round(float(rssi), 1), mbps=r, mcs=m, ok=bool(m)))
    if part == "poles": return
    s = scene(b, (*lo, *hi), 2.437e9)
    for spacing in (int(only),):
        nodes = place(bank, spacing, b)
        if nodes is None:
            res["coverage"].append(dict(spacing=spacing, relay_m=0, covered=0.0, ok=False, why="no line of sight along the bank")); continue
        nodes = nodes[2:8]                                   # a stretch is enough for coverage
        for name in [*s.transmitters, *s.receivers]: s.remove(name)
        for i, p in enumerate(nodes): s.add(rt.Transmitter(f"t{i}", [float(p[0]), float(p[1]), 7.0]))
        mid = nodes.mean(0); ext = nodes.max(0) - nodes.min(0) + 120
        rm = rt.RadioMapSolver()(s, center=mi.Point3f(float(mid[0]), float(mid[1]), 1.5), orientation=mi.Point3f(0, 0, 0),
                                 size=mi.Point2f(float(ext[0]), float(ext[1])), cell_size=mi.Point2f(4, 4),
                                 samples_per_tx=2_000_000, max_depth=2, refraction=False)
        g = np.array(rm.path_gain).max(0); c = np.array(rm.cell_centers)[..., :2]
        a, e = nodes[0], nodes[-1]; u = (e - a) / np.linalg.norm(e - a)
        fine = along(nodes, 4)
        blocked = np.isin(np.arange(c[..., 0].size).reshape(c.shape[:2]), inside(c, b))
        near = np.min(np.linalg.norm(c[:, :, None] - fine[None, None], axis=-1), axis=-1) <= 25   # 50 m wide strip
        near &= ~blocked
        up = P.PHONE_EIRP_24 - P.BODY_LOSS - P.CROWD_LOSS + 10 * np.log10(g + 1e-20) + P.NODE_RX_GAIN["wifi24"]
        good = up - P.FADE_MARGIN_DB >= P.WIFI20["0"][1]
        gap = distance_transform_edt(~good, sampling=4)                    # metres to the nearest covered cell
        np.savez_compressed(OUT / f"cover_{spacing}.npz", x=c[..., 0], y=c[..., 1], gap=gap, near=near, nodes=nodes)
        for relay in PHONE_RELAY_M:
            cov = float(np.mean(gap[near] <= relay))
            res["coverage"].append(dict(spacing=spacing, relay_m=relay, covered=round(cov, 3), ok=cov >= P.COVERAGE))


def inside(c, b):
    """Flat indices of map cells that lie in a building."""
    flat = c.reshape(-1, 2); hit = np.zeros(len(flat), bool)
    for ring, _ in b: hit |= MplPath(ring).contains_points(flat)
    return np.flatnonzero(hit)


def flood_scenario(path, res):
    houses = [(np.array(r), h) for r, h in json.load(open(path))["buildings"]]
    area = (-3500, -3500, 3500, 3500); ways = np.linspace(0, 2 * np.pi, 8, endpoint=False)
    res["map"] = {"buildings": len(houses)}
    for band, (f, eirp, table) in BANDS.items():
        s = scene(houses, area, f)
        dist = (500, 1000, 1500, 2000, 3000)
        for alt in (30, 50, 70):
            spots = {x: np.array([(x * math.cos(w), x * math.sin(w)) for w in ways]) for x in dist}
            spots = {x: np.delete(p, inside(p, houses), axis=0) for x, p in spots.items()}
            rx = [(*q, 5) for x in dist for q in spots[x]]
            med, _ = gains(s, [(0, 0, alt)], rx, n=5)
            at = np.concatenate([[x] * len(spots[x]) for x in dist])
            for x in dist:
                g = med[at == x, 0].min()                                  # worst of 8 directions
                for base in BASE_GAIN:
                    # weaker direction decides; the base transmitter is turned down to stay inside the e.i.r.p. limit
                    top = P.HALOW_EIRP if band == "halow" else min(27 + base, P.WIFI5_EIRP_MAX)
                    rssi = g + min(eirp + base, top + P.NODE_RX_GAIN[band]); r, m = best(table, rssi)
                    res["drone"].append(dict(band=band, alt=alt, dist=x, base_dbi=base, rssi=round(float(rssi), 1), mbps=r, mcs=m, ok=bool(m)))


def drone_antenna(kind, down):
    """Gain in dBi at [down] degrees away from straight down. Shapes are ASSUMED textbook ones."""
    if kind == "whip":                                                     # half-wave dipole, weak straight below
        t = np.radians(np.maximum(down, 1)); return 2.15 + 20 * np.log10(np.abs(np.cos(np.pi / 2 * np.cos(t)) / np.sin(t)))
    return 6 - np.minimum(12 * (down / 90) ** 2, 20)                       # patch facing down, 90 degree beam


def phones_scenario(path, res):
    """How far from the point below the drone a phone's signal still reaches it."""
    houses = [(np.array(r), h) for r, h in json.load(open(path))["buildings"]]
    s = scene(houses, (-600, -600, 600, 600), 2.437e9)
    ang = np.linspace(0, 2 * np.pi, 48, endpoint=False); rings = range(25, 251, 25)
    spots = np.array([(d * math.cos(a), d * math.sin(a)) for d in rings for a in ang]); ring = np.repeat(rings, len(ang))
    keep = np.setdiff1d(np.arange(len(spots)), inside(spots, houses)); spots, ring = spots[keep], ring[keep]
    for alt in (30, 50, 70):
        g = np.concatenate([gains(s, [(0, 0, alt)], [(x, y, 1.5) for x, y in part], jitter=0.5, n=15)[0][:, 0] for part in np.array_split(spots, 10)])
        for kind in ("patch", "whip"):
            for where, loss in (("outdoor", 0), ("indoor", P.INDOOR_LOSS)):
                up = P.PHONE_EIRP_24 - P.BODY_LOSS - loss + g + drone_antenna(kind, np.degrees(np.arctan2(ring, alt - 1.5)))
                spare = up - P.FADE_MARGIN_DB - P.WIFI20["0"][1]
                cov = [float(np.mean(spare[ring == d] >= 0)) for d in rings]
                reach = 0
                for d, c in zip(rings, cov):                               # every ring inside the radius must pass too
                    if c < P.COVERAGE: break
                    reach = d
                res["drone_phone"].append(dict(alt=alt, antenna=kind, where=where, reach_m=reach, covered=dict(zip(map(str, rings), np.round(cov, 2).tolist()))))


if __name__ == "__main__":
    part, osm = sys.argv[1:3]
    res = {k: [] for k in ("poles", "coverage", "drone", "drone_phone")}
    flood_scenario(osm, res) if part == "flood" else phones_scenario(osm, res) if part == "phones" else crowd_scenario(part, osm, sys.argv[3], res)
    (OUT / f"rf_{'_'.join([part, *sys.argv[3:]])}.json").write_text(json.dumps(res, indent=1))
    for k, rows in res.items():
        if isinstance(rows, dict): print(k, rows)
        else:
            for r in rows: print(k, r)
