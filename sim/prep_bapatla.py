"""Overpass JSON -> bapatla.json: mapped buildings of Bapatla in metres, 0,0 = the densest spot (drone position).
Map data (c) OpenStreetMap contributors, ODbL. The town is only partly mapped; heights are ASSUMED.
Usage: prep_bapatla.py overpass.json bapatla.json"""
import json, sys
import numpy as np
R = 111320.0; rng = np.random.default_rng(1)
raw = [np.array([(p["lon"], p["lat"]) for p in e["geometry"][:-1]]) for e in json.load(open(sys.argv[1]))["elements"]
       if "building" in e.get("tags", {}) and "geometry" in e]
raw = [g for g in raw if len(g) >= 3]
c = np.array([g.mean(0) for g in raw]); k = np.array([R * np.cos(np.radians(15.9)), R]); m = c * k
o = c[np.argmax((np.linalg.norm(m[:, None] - m[None], axis=-1) < 300).sum(1))]
out = []
for g in raw:
    q = (g - o) * k
    if np.linalg.norm(q.mean(0)) > 3300: continue
    if np.sum(q[:, 0] * np.roll(q[:, 1], -1) - np.roll(q[:, 0], -1) * q[:, 1]) < 0: q = q[::-1]
    out.append((np.round(q, 1).tolist(), round(float(rng.uniform(3, 8)), 1)))
json.dump({"lat": round(float(o[1]), 6), "lon": round(float(o[0]), 6), "buildings": out}, open(sys.argv[2], "w"))
d = np.array([np.linalg.norm(np.mean(r, axis=0)) for r, _ in out])
print(len(out), "buildings;", "drone at", o[::-1], "; within 100/200/300 m:", [(d < x).sum().item() for x in (100, 200, 300)])
