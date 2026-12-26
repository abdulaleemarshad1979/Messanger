"""Phone -> relay, connectionless BLE at Pushkar Ghat. Writes out/ble.json."""
import json, os
import numpy as np

# ---- ASSUMPTIONS (never tuned to pass) ----  [src] or ASSUMED
PEOPLE, RELAYS = 20000, 10        # brief -> 2000 per relay, all run the app (ASSUMED)
SPACING, WIDTH = 125.0, 40.0      # relay spacing [brief]; strip width ASSUMED
TEXT_PERIOD = 600.0               # s per person [brief]
MSG_BYTES = 130                   # [brief]
INTERVAL, JITTER = 0.100, 0.010   # Android min non-strict interval [AdvertisingSetParameters doc]; advDelay [BT Core]
STARTUP = (0.02, 0.10)            # s to start advertising, ASSUMED
ACK_STOP = 0.3                    # phone stops this long after first decode, ASSUMED
LEG_PAYLOAD = 31 - 4 - 4          # legacy 31 B [BluetoothLeAdvertiser doc] - AD/UUID - frag header (ASSUMED)
T_PTR, T_LEG, T_AUX = 136e-6, 376e-6, 1360e-6  # 1M airtime, computed from BT Core packet format
PHONE_DBM = (0, 8)                # [brief]
ORD_DBM = (-8, 4)                 # other people's devices, ASSUMED
RELAY_DBI = 3.0                   # brief: 2-5
SENS, CI = -97.5, 9.0             # ESP32-S3 datasheet tables 6-12, 1M: sensitivity, co-channel C/I
BODY, CROWD = (5, 10), (10, 20)   # dB [brief]; crowd scaled by min(d/65,1) ASSUMED
FADE = 6.0                        # per-packet lognormal fading sigma dB, ASSUMED
ORD_PER_PERSON, ORD_PERIOD = 1.0, 1.0  # ordinary legacy advertisers per person, s between events, ASSUMED
WIFI_AUX_LOSS = 0.2               # secondary channel lost to Wi-Fi etc, ASSUMED
DUTY = {1: 0.75, 3: 0.90}         # scan fraction: 1 radio (also ACKs/Wi-Fi) / 3 radios one per channel, ASSUMED
LEGACY_SHARE = 0.20               # phones without extended advertising, ASSUMED (no survey found)
# Not modelled: ACK downlink loss (ACK always heard), coded PHY, neighbour relays also hearing (pessimistic).

M, K = 20000, 95                  # probe messages, events (about 10 s)

def rx_dbm(rng, n, tx, p, span=SPACING/2):
    x = rng.uniform(-span, span, n); y = rng.uniform(-WIDTH/2, WIDTH/2, n)
    d = np.maximum(np.hypot(x, y), 2)
    crowd = rng.uniform(*CROWD, n) * (np.minimum(d/65, 1) if p["scaled"] else 1)
    return rng.uniform(*tx, n) + RELAY_DBI - 40.2 - 20*np.log10(d) - rng.uniform(*BODY, n) - crowd

def interference(rng, n_people, t_sig, events, p, S=100000):
    """pool of summed interferer power (mW) overlapping a packet of length t_sig on one primary channel"""
    ord_rate = 3*n_people*p["ord"]/ORD_PERIOD          # own cell + both neighbours
    app_rate = 3*n_people/TEXT_PERIOD*events
    out = np.zeros(S)
    for rate, tx, span in ((ord_rate, ORD_DBM, 1.5*SPACING), (app_rate, PHONE_DBM, 1.5*SPACING)):
        k = rng.poisson(rate*(t_sig + T_LEG), S)
        pool = 10**((rx_dbm(rng, 100000, tx, p, span) + rng.normal(0, FADE, 100000))/10)
        out += np.bincount(np.repeat(np.arange(S), k), pool[rng.integers(0, pool.size, k.sum())], S)
    return out

def decode(rng, mean, t_sig, pool, duty, R):
    """success[msg, event, receiver]"""
    shape = (mean.size, K, R)
    s = mean[:, None, None] + rng.normal(0, FADE, shape).astype(np.float32)
    i = pool[rng.integers(0, pool.size, shape)]
    return (s >= SENS) & (10**(s/10) >= i*10**(CI/10)) & (rng.random(shape) < duty)

def run(n_people, R, legacy, p, seed=1):
    rng = np.random.default_rng(seed)
    nfrag = int(np.ceil(MSG_BYTES/LEG_PAYLOAD)) if legacy else 1
    t = rng.uniform(*STARTUP, M)[:, None] + np.cumsum(INTERVAL + rng.uniform(0, JITTER, (M, K)), 1) - INTERVAL
    mean = rx_dbm(rng, M, PHONE_DBM, p).astype(np.float32)
    events = 30
    for _ in range(2):                                  # own traffic depends on how soon phones stop
        pool = interference(rng, n_people, T_LEG if legacy else T_PTR, events, p)
        ok = decode(rng, mean, None, pool, p["duty"][R], R)
        if not legacy:  # ADV_EXT_IND then the single AUX_ADV_IND on a secondary channel
            aux = mean[:, None, None] + rng.normal(0, FADE, ok.shape).astype(np.float32)
            ok &= (aux >= SENS) & (rng.random((M, K, 1)) >= WIFI_AUX_LOSS)
        ok = ok.any(2)
        done = np.full(M, -np.inf)
        for f in range(nfrag):
            o = ok[:, f::nfrag]; tf = t[:, f::nfrag]
            done = np.maximum(done, np.where(o.any(1), tf[np.arange(M), o.argmax(1)], np.inf))
        events = float((t < np.minimum(done + ACK_STOP, 3.0)[:, None]).sum(1).mean())
    return done + (T_LEG if legacy else T_AUX)

def stats(lat):
    q = lambda v: None if not np.isfinite(v) else round(float(v), 2)
    s = np.sort(lat)
    return {"within_3s_pct": round(100*float((lat <= 3).mean()), 2), "missed_3s_of_20000": int((lat > 3).sum()),
            "median_s": q(s[len(s)//2]), "p95_s": q(s[int(.95*len(s))])}

BASE = {"scaled": True, "ord": ORD_PER_PERSON, "duty": DUTY}

def cell(n, R, p=BASE):
    e, l = run(n, R, False, p, 1), run(n, R, True, p, 2)
    k = int(LEGACY_SHARE*M)
    return {"extended": stats(e), "legacy": stats(l), "mixed_fleet": stats(np.concatenate([e[:M-k], l[:k]]))}

def mem_ok():
    for line in open("/proc/meminfo"):
        if line.startswith("MemAvailable"):
            if int(line.split()[1]) < 2_000_000: raise SystemExit("free memory below 2 GB, stopping")

# link check: median phone at 62.5 m must be above sensitivity
assert abs(rx_dbm(np.random.default_rng(0), 100000, PHONE_DBM, BASE).mean() - (-84)) < 8

out = {"criteria": "text >=99% within 3 s; SOS 100% (no miss in 20000) within 3 s", "cells": [], "sensitivity": {}}
print("people R  ext%  leg%  mix%  | ext med/p95 | leg med/p95")
for R in (1, 3):
    for n in (500, 2000, 4000, 8000, 16000, 32000):
        mem_ok(); c = cell(n, R); out["cells"].append({"people_per_relay": n, "receivers": R, **c})
        e, l, m = c["extended"], c["legacy"], c["mixed_fleet"]
        print(f'{n:6} {R} {e["within_3s_pct"]:5} {l["within_3s_pct"]:5} {m["within_3s_pct"]:5} | {e["median_s"]}/{e["p95_s"]} | {l["median_s"]}/{l["p95_s"]}', flush=True)
for name, ch in {"crowd loss not scaled by distance": {"scaled": False}, "no ordinary devices": {"ord": 0},
                 "3 ordinary devices/person": {"ord": 3}, "scan duty halved": {"duty": {k: v/2 for k, v in DUTY.items()}}}.items():
    for R in (1, 3):
        mem_ok(); c = cell(2000, R, {**BASE, **ch}); out["sensitivity"][f"{name}, R={R}"] = c
        print(f'{name:34} R={R} ext {c["extended"]["within_3s_pct"]} leg {c["legacy"]["within_3s_pct"]}', flush=True)
for R in (1, 3):
    for kind in ("extended", "legacy", "mixed_fleet"):
        good = [c["people_per_relay"] for c in out["cells"] if c["receivers"] == R and c[kind]["within_3s_pct"] >= 99]
        sos = [c["people_per_relay"] for c in out["cells"] if c["receivers"] == R and c[kind]["missed_3s_of_20000"] == 0]
        out.setdefault("max_people_per_relay", {})[f"{kind}, R={R}"] = {"text99": max(good, default=0), "sos100": max(sos, default=0)}
print(out["max_people_per_relay"])
MSG_BYTES = 20  # a short SOS fits one legacy advert
for R in (1, 3):
    for n in (500, 2000, 4000):
        mem_ok(); out.setdefault("legacy_20B_sos_single_advert", {})[f"people={n}, R={R}"] = stats(run(n, R, True, BASE, 3))
json.dump(out, open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "out", "ble.json"), "w"), indent=1)
