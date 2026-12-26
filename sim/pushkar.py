"""Ten relays over 1.123 km centred on Pushkar Ghat, on the real building map: positions, which relays hear each other at
866 MHz, and how much of the ghat strip is close enough for a phone. Writes out/pushkar.json, pushkar_relays.csv, pushkar_plan.png."""
import csv, json
import numpy as np
import matplotlib; matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib.collections import PolyCollection
import rf
LAT0, LON0, R = 17.0083958, 81.7669466, 111320.0            # Pushkar Ghat = 0,0
COUNT, SPAN, HEIGHT, STRIP = 10, 1123.0, 7.0, 50.0           # metres; STRIP = width of the crowded bank, ASSUMED
ERP, RX_GAIN, SENS = 13.98 + 2.15, 2, {"LoRa SF7": -124, "FSK 100k": -104}   # 25 mW e.r.p.; dBm, data sheets

b, bank = rf.riverfront("riverfront.json")
fine = rf.along(bank, 1.0); mid = int(np.argmin(np.linalg.norm(fine, axis=1)))
line = fine[max(0, mid - int(SPAN / 2)):mid + int(SPAN / 2) + 1]
spots = rf.place(line, SPAN / (COUNT - 1) - 0.2, b)
assert spots is not None and len(spots) == COUNT, "no row of relays with a clear view"
nodes = np.c_[spots, np.full(COUNT, HEIGHT)]
lo, hi = spots.min(0) - 400, spots.max(0) + 400
near = [(r, h) for r, h in b if (r.min(0) > lo).all() and (r.max(0) < hi).all()]
s = rf.scene(near, (*lo, *hi), 866e6)
rssi = np.full((COUNT, COUNT), np.nan)
for i in range(COUNT - 1):
    med, _ = rf.gains(s, nodes[i:i + 1], nodes[i + 1:])
    rssi[i, i + 1:] = rssi[i + 1:, i] = ERP + med[:, 0] + RX_GAIN
gx, gy = np.meshgrid(np.arange(lo[0], hi[0], 4), np.arange(lo[1], hi[1], 4)); c = np.stack([gx, gy], -1)
strip = np.min(np.linalg.norm(c[:, :, None] - line[None, None, ::10], axis=-1), -1) <= STRIP / 2
strip &= ~np.isin(np.arange(gx.size).reshape(gx.shape), rf.inside(c, near))
d = np.min(np.linalg.norm(c[:, :, None] - spots[None, None], axis=-1), -1)
cover = {m: round(float(np.mean(d[strip] <= m)), 3) for m in (50, 65, 75, 100)}
out = dict(relays=[dict(id=i + 1, lat=round(LAT0 + y / R, 6), lon=round(LON0 + x / (R * np.cos(np.radians(LAT0))), 6)) for i, (x, y) in enumerate(spots)],
           spacing_m=np.linalg.norm(np.diff(spots, axis=0), axis=1).round().tolist(), end_to_end_m=round(float(np.linalg.norm(spots[-1] - spots[0]))),
           strip_within=cover, moved_m=[round(float(np.min(np.linalg.norm(line - p, axis=1)))) for p in spots])
for name, sens in SENS.items():
    ok = rssi - 10 >= sens
    out[name] = dict(next_relay_worst_spare_db=round(float(min(rssi[i, i + 1] for i in range(COUNT - 1)) - sens), 1),
                     pairs_ok=int(np.nansum(ok) // 2), pairs=COUNT * (COUNT - 1) // 2, reach_each=[int(v) for v in ok.sum(1)])
json.dump(out, open("out/pushkar.json", "w"), indent=1)
with open("pushkar_relays.csv", "w", newline="") as f:
    w = csv.DictWriter(f, ["id", "lat", "lon"]); w.writeheader(); w.writerows(out["relays"])
fig, ax = plt.subplots(figsize=(7.5, 11)); ax.set_facecolor("#dcebf3")
ax.add_collection(PolyCollection([r for r, _ in near], facecolor="#a9b2b8", zorder=2))
for i, p in enumerate(spots):
    ax.add_patch(plt.Circle(p, 65, color="#257de0", alpha=.22, zorder=1)); ax.plot(*p, "o", ms=16, mfc="#191919", mec="white", zorder=5)
    ax.text(*p, str(i + 1), color="white", ha="center", va="center", weight="bold", zorder=6)
ax.plot(0, 0, "*", ms=22, color="#dc3c3d", zorder=7); ax.text(-14, 0, "Pushkar Ghat", ha="right", va="center", weight="bold", fontsize=12, zorder=7)
ax.set(xlim=(spots[:, 0].min() - 190, spots[:, 0].max() + 260), ylim=(spots[:, 1].min() - 100, spots[:, 1].max() + 100), aspect="equal", xticks=[], yticks=[])
x0, y0 = ax.get_xlim()[0] + 25, ax.get_ylim()[0] + 25; ax.plot([x0, x0 + 100], [y0, y0], color="#191919", lw=3); ax.text(x0, y0 + 8, "100 m")
fig.text(.5, .03, "Buildings © OpenStreetMap contributors. Blue: within 65 m of a relay.", ha="center", fontsize=9)
fig.savefig("pushkar_plan.png", dpi=110, bbox_inches="tight")
print(json.dumps(out, indent=1))
