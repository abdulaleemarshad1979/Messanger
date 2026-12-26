"""Collects out/*.json and the maps into results.html (one file, opens offline)."""
import base64, io, json
from pathlib import Path
import numpy as np
import matplotlib; matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib.collections import PolyCollection
import params as P
from crowd import SECONDS as crowd_seconds

H = Path(__file__).parent; O = H / "out"
load = lambda n: json.loads((O / n).read_text())
river, town = json.loads((H / "riverfront.json").read_text()), json.loads((H / "bapatla.json").read_text())
SARASWATHI = (417.8, -1510.0)
BLUE, ORANGE, INK, MUTED = "#257de0", "#f47230", "#191919", "#666666"


def png(fig):
    f = io.BytesIO(); fig.savefig(f, format="png", dpi=110, facecolor="white", bbox_inches="tight"); plt.close(fig)
    return "data:image/png;base64," + base64.b64encode(f.getvalue()).decode()


def base(ax, buildings, box):
    x0, x1, y0, y1 = box
    ax.add_collection(PolyCollection([r for r, _ in buildings], facecolor="#a9b2b8", edgecolor="none", zorder=3))
    ax.set(xlim=(x0, x1), ylim=(y0, y1), aspect="equal", xticks=[], yticks=[])
    for s in ax.spines.values(): s.set_visible(False)
    ax.plot([x0 + 20, x0 + 120], [y0 + 20] * 2, color=INK, lw=3, zorder=9); ax.text(x0 + 20, y0 + 32, "100 m", color=INK, zorder=9)


def ghat(step):
    d = np.load(O / f"cover_{step}.npz"); fig, ax = plt.subplots(figsize=(7, 8))
    zone = np.where(d["gap"] <= 0, 0, np.where(d["gap"] <= 10, 1, np.where(d["gap"] <= 30, 2, 3))).astype(float); zone[~d["near"]] = np.nan
    ax.pcolormesh(d["x"], d["y"], zone, cmap=matplotlib.colors.ListedColormap(["#1757ac", "#519ced", "#b6d5f8", "#dc3c3d"]), vmin=-.5, vmax=3.5, shading="nearest", zorder=2)
    n = d["nodes"]; ax.plot(n[:, 0], n[:, 1], "o", ms=10, mfc="white", mec=INK, mew=2.5, zorder=8)
    c = n.mean(0); base(ax, river["buildings"], (c[0] - 330, c[0] + 330, n[:, 1].min() - 90, n[:, 1].max() + 90))
    if abs(SARASWATHI[1] - c[1]) < abs(n[:, 1].max() - c[1]) + 90:
        ax.plot(*SARASWATHI, "*", ms=18, color=INK, zorder=9); ax.text(SARASWATHI[0] + 14, SARASWATHI[1], "Saraswathi Ghat", weight="bold", zorder=9)
    return png(fig)


below = load("rf_phones.json")["drone_phone"]
reach = {r["where"]: r["reach_m"] for r in below if r["alt"] == 50 and r["antenna"] == "patch"}


def bapatla():
    fig, ax = plt.subplots(figsize=(7, 7)); base(ax, town["buildings"], (-330, 330, -330, 330))
    for r, c, t in ((reach["outdoor"], "#b6d5f8", f'phones outdoors: {reach["outdoor"]} m'), (reach["indoor"], "#1757ac", f'phones indoors: {reach["indoor"]} m')):
        ax.add_patch(plt.Circle((0, 0), r, color=c, alpha=.75, zorder=1)); ax.text(0, r + 6, t, ha="center", zorder=9, color=INK, weight="bold")
    ax.plot(0, 0, "o", ms=11, mfc="white", mec=INK, mew=2.5, zorder=9); ax.text(12, -4, "drone, 50 m up", weight="bold", zorder=9)
    return png(fig)


mark = lambda ok: '<span class="ok">&#10003; pass</span>' if ok else '<span class="no">&#10007; fail</span>'
pct = lambda v: f"{v * 100:.0f}%" if v in (0, 1) or v < .99 else f"{v * 100:.1f}%"


def table(head, rows): return "<div class=t><table><tr>" + "".join(f"<th>{h}" for h in head) + "</tr>" + "".join("<tr>" + "".join(f"<td>{c}" for c in r) + "</tr>" for r in rows) + "</table></div>"


def loss_chart(rows):
    """rows: (loss % per hop, heard % with repair, heard % without). Line chart with a hover readout."""
    X = lambda v: 50 + v / 20 * 520; Y = lambda v: 20 + (100 - v) / 60 * 240
    g = "".join(f'<line x1=50 x2=570 y1={Y(v)} y2={Y(v)} stroke="#e7e7e7"/><text x=42 y={Y(v) + 4} text-anchor=end>{v}%</text>' for v in (40, 60, 80, 100))
    g += "".join(f'<text x={X(r[0])} y=282 text-anchor=middle>{r[0]}%</text>' for r in rows)
    for k, col, name in ((1, BLUE, "0.9, with repair"), (2, ORANGE, "without repair")):
        g += f'<polyline fill=none stroke="{col}" stroke-width=2 points="{" ".join(f"{X(r[0])},{Y(r[k])}" for r in rows)}"/>'
        g += "".join(f'<circle cx={X(r[0])} cy={Y(r[k])} r=4.5 fill="{col}" stroke="#fff" stroke-width=2 />' for r in rows)
        g += f'<text x=578 y={Y(rows[-1][k]) + 4} class=e>{name}</text>'
    g += "".join(f'<rect x={X(r[0]) - 13} y=10 width=26 height=255 fill=transparent class=h data-t="{r[0]}% lost per hop: {r[1]}% heard with repair, {r[2]}% without"/>' for r in rows)
    return f'<svg viewBox="0 0 700 310" role=img aria-label="Share of call audio heard against loss per hop">{g}<text x=310 y=304 text-anchor=middle>packets lost on each of three hops</text></svg><p id=tip>Point at the chart for exact numbers.</p>'


cover = {s: load(f"rf_cover_{s}.json")["coverage"] for s in (250, 200, 150, 100)}
poles = [r for b in ("wifi5", "halow") for r in load(f"rf_poles_{b}.json")["poles"]]
crowd, flood, loss, notes = load("crowd.json"), load("rf_flood.json"), load("loss.json"), load("notes.json")
name = {"wifi5": "5.8 GHz Wi-Fi", "halow": "HaLow"}
drone = [r for r in flood["drone"] if r["alt"] == 50 and r["base_dbi"] == 15]

tabs = "".join(f'<button class=s data-s={s}>{s} m</button>' for s in cover)
figs = "".join(f'<figure id=f{s} hidden><img alt="Coverage with poles every {s} m" src="{ghat(s)}"></figure>' for s in cover)
html = f"""<!DOCTYPE html><html lang=en><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1"><title>Nerv SOS simulation results</title><style>
:root{{color-scheme:light}}body{{margin:0;background:#f9f9f9;color:{INK};font:16px/1.5 system-ui,sans-serif}}main{{max-width:960px;margin:auto;padding:24px 16px 60px}}h1{{margin:0 0 4px;font-size:30px}}h2{{margin:44px 0 6px;font-size:22px}}p{{max-width:70ch}}
.t{{overflow-x:auto;background:#fff;border:1px solid #e7e7e7;border-radius:8px;margin:12px 0}}table{{border-collapse:collapse;width:100%;font-variant-numeric:tabular-nums}}th,td{{text-align:left;padding:8px 12px;border-bottom:1px solid #e7e7e7;vertical-align:top}}th{{color:{MUTED};font-weight:500}}tr:last-child td{{border:0}}
.ok{{color:#006c10;font-weight:600;white-space:nowrap}}.no{{color:#b32224;font-weight:600;white-space:nowrap}}figure{{margin:12px 0;background:#fff;border:1px solid #e7e7e7;border-radius:8px;padding:8px;text-align:center}}img{{max-width:100%;max-height:760px}}
button.s{{font:inherit;padding:8px 16px;margin:0 6px 6px 0;border:1px solid #c2c2c2;border-radius:6px;background:#fff;cursor:pointer}}button.s[aria-pressed=true]{{background:{INK};color:#fff}}
.k span{{display:inline-block;width:14px;height:14px;border-radius:3px;margin:0 6px -2px 14px}}.k span:first-child{{margin-left:0}}svg{{width:100%;background:#fff;border:1px solid #e7e7e7;border-radius:8px}}svg text{{font:13px system-ui;fill:{MUTED}}}svg .e{{fill:{INK};font-weight:600}}#tip{{min-height:1.5em;margin:4px 0}}small,.m{{color:{MUTED}}}li{{max-width:70ch}}</style><main>
<h1>Nerv SOS simulation results</h1><p class=m>Computer simulation only. Nothing here has been measured in the field.</p>
<ul>{"".join(f"<li>{n}</li>" for n in notes["summary"])}</ul>
<h2>Pushkaralu: how far apart can the poles be?</h2><p>A stretch near Saraswathi Ghat, real buildings, a packed crowd, 7 m poles (white dots). Pick a spacing:</p>{tabs}
<p class=k><span style="background:#1757ac"></span>phone reaches a pole<span style="background:#519ced"></span>through one phone nearby<span style="background:#b6d5f8"></span>through two or three<span style="background:#dc3c3d"></span>no contact</p>{figs}
{table(["Pole spacing", "Direct", "One phone hop", "Three phone hops", "Target " + pct(P.COVERAGE) + " with one hop"], [[f"{s} m", pct(r[0]["covered"]), pct(r[1]["covered"]), pct(r[3]["covered"]), mark(r[1]["ok"])] for s, r in cover.items()])}
<h2>Links between poles</h2>{table(["Radio", "Spacing", "Reaches", "Weakest signal", "Speed", ""], [[name[r["band"]], f'{r["spacing"]} m', ["", "next pole", "2nd pole", "3rd pole"][r["skip"]], r.get("why") or ("blocked by houses" if r["worst_rssi"] < -150 else f'{r["worst_rssi"]} dBm'), f'{r["mbps"]} Mbit/s' if r.get("mbps") else "none", mark(r["ok"])] for r in poles if r["skip"] < 3])}
<h2>Crowd: can the messages get through?</h2><p>{P.PHONES_PER_NODE:,} app phones per 250 m of riverbank unless stated, for {crowd_seconds // 60} simulated minutes.</p>{table(["Design", "Phones per pole", "SOS in " + str(P.SOS_WITHIN_S) + " s", "Texts in 1 min", "Voice notes in 2 min", ""], [[r["design"], f'{r["phones"]:,}', f'{pct(r["sos"])} of {r["sos_n"]}', pct(r["text"]), pct(r["note"]), mark(r["ok"])] for r in crowd])}
<h2>Cyclone: drone over Bapatla</h2><p>{len(town["buildings"])} mapped buildings; the real town has many more, so real coverage will be worse. Drone at {town["lat"]:.4f}, {town["lon"]:.4f}.</p><figure><img alt="Drone coverage over Bapatla" src="{bapatla()}"></figure>
{table(["Drone height", "Drone antenna", "Phones outdoors", "Phones indoors"], [[f'{o["alt"]} m', {"patch": "patch facing down", "whip": "whip"}[o["antenna"]], *(f'within {x["reach_m"]} m' if x["reach_m"] else "not reliable" for x in (o, i))] for o, i in zip(below[::2], below[1::2])])}
{table(["Radio, drone 50 m up", "Distance to base", "Weakest of 8 directions", "Speed", ""], [[name[r["band"]], f'{r["dist"] / 1000:g} km', f'{r["rssi"]} dBm', f'{r["mbps"]} Mbit/s' if r["mbps"] else "none", mark(r["ok"])] for r in drone])}
<h2>Calls: how much audio is heard</h2><p>The app's own code, user to admin through two relay phones.</p>{loss_chart(loss)}
<h2>What this does not show</h2><ul>{"".join(f"<li>{n}</li>" for n in notes["limits"])}</ul><p><small>Buildings © OpenStreetMap contributors (ODbL); building heights are assumed. Limits: G.S.R. 853(E) 2021, G.S.R. 1048(E) 2018. HaLow sensitivity: Morse Micro MM6108 data sheet.</small></p></main>
<script>const B=[...document.querySelectorAll('button.s')];function pick(s){{B.forEach(b=>b.setAttribute('aria-pressed',b.dataset.s==s));document.querySelectorAll('figure[id]').forEach(f=>f.hidden=f.id!='f'+s)}}B.forEach(b=>b.onclick=()=>pick(b.dataset.s));pick(250);
document.querySelectorAll('.h').forEach(r=>r.onpointerenter=()=>tip.textContent=r.dataset.t)</script></html>"""
(H / "results.html").write_text(html); print(len(html) // 1024, "KB")
