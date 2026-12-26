"""Overpass JSON (buildings) -> riverfront.json: footprints near the river bank in metres, and the bank line.
Map data (c) OpenStreetMap contributors, ODbL. Heights are ASSUMED (almost none are mapped).
Usage: prep_map.py overpass.json riverfront.json"""
import json, sys
import numpy as np
LAT0, LON0, R = 17.0083958, 81.7669466, 111320.0        # Pushkar Ghat = 0,0; x = east, y = north
rng = np.random.default_rng(1)
rings = []
for e in json.load(open(sys.argv[1]))["elements"]:
    if "building" in e.get("tags", {}) and "geometry" in e:
        g = np.array([((p["lon"] - LON0) * R * np.cos(np.radians(LAT0)), (p["lat"] - LAT0) * R) for p in e["geometry"][:-1]])
        if len(g) >= 3:
            area = np.sum(g[:, 0] * np.roll(g[:, 1], -1) - np.roll(g[:, 0], -1) * g[:, 1])
            rings.append(g if area > 0 else g[::-1])
c = np.array([r.mean(0) for r in rings])
ys = np.arange(-1700, 2100, 100)                         # Saraswathi Ghat to north of Pushkar Ghat
west = np.array([np.sort(c[np.abs(c[:, 1] - y) < 75, 0])[2] for y in ys])   # third most westerly building = town edge
west = np.array([np.median(west[max(0, i - 2):i + 3]) for i in range(len(ys))])
bank = np.c_[west - 25, ys]
dist = np.min(np.linalg.norm(c[:, None] - bank[None], axis=-1), axis=1)
keep = [(np.round(r, 1).tolist(), round(float(rng.uniform(4, 12)), 1)) for r, d in zip(rings, dist) if d < 250]
json.dump({"buildings": keep, "bank": np.round(bank, 1).tolist()}, open(sys.argv[2], "w"))
print(len(rings), "buildings,", len(keep), "kept; bank length m", round(np.linalg.norm(np.diff(bank, axis=0), axis=1).sum()))
