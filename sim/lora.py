"""Pushkar Ghat: can 10 LoRa/FSK relays on 1.123 km carry chat + SOS for 20,000 people?  Run: python lora.py  (about 20 min)
Simulation only. Writes out/lora.json.  "python lora.py map" reruns only the real-map and voice rows."""
import cmath, json, math, random, sys
from multiprocessing import Pool
import numpy as np
import simpy

# ================= ASSUMPTIONS (fixed before the first run; do not tune to pass) =================
# ---- user's requirement
RELAYS, STRETCH_M, PEOPLE, ADMIN_RELAY = 10, 1123.0, 20_000, 0
TEXT_EVERY_S, SOS_PER_S = 600, 1 / 60
SHARES = (0.05, 0.10, 0.25, 0.50, 1.00)
DEADLINE_S, SOS_OK, TEXT_OK = 3.0, 1.0, 0.99
# ---- sourced
F_HZ = 866e6
EPS_R, SIGMA = 30.0, 0.15 * 0.866 ** 1.30   # ITU-R P.2040 wet ground (same as rf.py)
# Semtech SX1261/2 data sheet: LoRa 125 kHz SF7 -124, SF12 -137 dBm; FSK 38.4k -109 dBm; +22 dBm max; payload <= 255 B
# FSK 100k, 25 kHz deviation (~150 kHz wide): -104 dBm at 1 % packet errors, BORROWED from TI CC1312R; SX1262 gives none
SX_MAX_DBM, MAX_PAYLOAD = 22, 255
# G.S.R. 853(E) 2021, 865-868 MHz. Table I: 25 mW e.r.p., 1 % duty. Table II (tracking / data acquisition,
# incl. victim detection): 500 mW e.r.p., <= 200 kHz, duty <= 10 % network access points.
# Which table a chat relay falls under is a LEGAL QUESTION. 3 MHz = at most 15 channels of 200 kHz.
REG = {"25mW_1pct": (25, 0.01), "500mW_10pct": (500, 0.10)}
# ---- ASSUMED, no source
RX_GAIN_DBI = 2                  # relay antenna; e.r.p. cap already includes the transmit antenna
FADE_MARGIN_DB = 10
SIM_HEIGHT_M, SIM_EXTRA_DB = 7, 15   # link case used to decide "one radio hop"
SF9_SENS = -129                  # interpolated between SF7 and SF12 (about -2.6 dB per SF)
TEXT_BYTES = {"json_1000B": 1000, "binary_130B": 130}
LINK_HDR = 5                     # per frame: src, dst, message id, fragment number
ACK_BYTES = 10
TURNAROUND_S = 0.002             # RX -> TX, and channel retune
FRAME_LOSS = 0.01                # random loss left after the 10 dB margin
RESENDS = 3
DUTY_WINDOW_S = 100              # duty cycle enforced as token bucket: rate d, burst d * window
STALE_S = 30                     # a message older than this is dropped (counted lost)
WARMUP_S, MEASURE_S, DRAIN_S = 60, 600, 40
VOICE_BYTES, VOICE_EVERY_S, VOICE_OK, VOICE_WITHIN_S = 7500, 3600, 0.99, 120   # deadline and pass mark as params.py
FORWARDERS = (3, 4, 5)           # relays 4, 5, 6 carry what cannot go direct on the real map (sim/pushkar.py)
SEEDS = (1, 2, 3)
BLE_LEG_S = {"new_connection": (3.0, 4.0),   # measured by the user
             "broadcast": (0.1, 1.0)}        # ASSUMED: phone advertises, relay only listens
# Not modelled: capture effect (any overlap kills both), adjacent-channel leakage, TX/RX self-interference
# inside a 2-module box (taken as zero), Bluetooth capacity of a relay. Sender knows recipient's relay.
# ================================================================================================


def lora_air(n, sf, bw=125e3):   # Semtech AN1200.13: CR 4/5, 8-symbol preamble, explicit header, CRC
    tsym = 2 ** sf / bw
    de = 1 if tsym > 0.016 else 0
    pay = 8 + max(math.ceil((8 * n - 4 * sf + 28 + 16) / (4 * (sf - 2 * de))) * 5, 0)
    return (8 + 4.25 + pay) * tsym


def fsk_air(n, kbps):            # preamble 4 + sync 3 + length 1 + CRC 2 bytes
    return (n + 10) * 8 / (kbps * 1000)


assert 0.19 < lora_air(120, 7) < 0.21
# name: (airtime(bytes), sensitivity dBm, carrier-sense blind window s).
PHY = {"lora_sf7": (lambda n: lora_air(n, 7), -124, 2 * 128 / 125e3),
       "lora_sf9": (lambda n: lora_air(n, 9), SF9_SENS, 2 * 512 / 125e3),
       "fsk_38k4": (lambda n: fsk_air(n, 38.4), -109, 0.001),
       "fsk_100k": (lambda n: fsk_air(n, 100), -104, 0.001)}


def path_loss(d, h):             # two-ray, vertical polarisation
    lam = 3e8 / F_HZ
    eps = complex(EPS_R, -SIGMA / (2 * math.pi * F_HZ * 8.854e-12))
    d1, d2 = d, math.hypot(d, 2 * h)
    s, c2 = 2 * h / d2, (d / d2) ** 2
    root = cmath.sqrt(eps - c2)
    g = (eps * s - root) / (eps * s + root)
    k = 2 * math.pi / lam
    field = cmath.exp(-1j * k * d1) / d1 + g * cmath.exp(-1j * k * d2) / d2
    return -20 * math.log10(lam / (4 * math.pi) * abs(field))


def eirp(mw):
    return 10 * math.log10(mw) + 2.15


def margin(phy, reg, d, h, extra, tx=None):   # dB left after the 10 dB fade margin
    tx = eirp(REG[reg][0]) if tx is None else tx
    return tx + RX_GAIN_DBI - path_loss(d, h) - extra - PHY[phy][1] - FADE_MARGIN_DB


def one_hop(phy, reg):           # every relay pair distance, not just the longest (two-ray has dips)
    return min(margin(phy, reg, i * STRETCH_M / (RELAYS - 1), SIM_HEIGHT_M, SIM_EXTRA_DB) for i in range(1, RELAYS))


def frames(nbytes):
    per = MAX_PAYLOAD - LINK_HDR
    n = math.ceil(nbytes / per)
    return [min(per, nbytes - i * per) + LINK_HDR for i in range(n)]


def hand(phy, reg, chan, nbytes, share, voice=False):
    """Offered load / capacity. No sim: data + ACK airtime per message, spread evenly over 10 relays."""
    air = PHY[phy][0]
    lam = 0.9 * share * PEOPLE / TEXT_EVERY_S + SOS_PER_S     # 1 in 10 texts stays on the same relay
    data = sum(air(n) for n in frames(nbytes)) / (1 - FRAME_LOSS)
    ack = len(frames(nbytes)) * air(ACK_BYTES)
    channel = lam * (data + ack) / (1 if chan == "shared" else RELAYS)
    duty = lam / RELAYS * (data + ack) / REG[reg][1]
    if voice:       # add 7.5 KB clips; express all three loads as totals
        vlam = 0.9 * share * PEOPLE / VOICE_EVERY_S
        vair = sum(air(n) for n in frames(VOICE_BYTES)) / (1 - FRAME_LOSS) + len(frames(VOICE_BYTES)) * air(ACK_BYTES)
        extra = vlam * vair
        channel += extra / (1 if chan == "shared" else RELAYS)
        duty += extra / RELAYS / REG[reg][1]
    # one radio is also busy while others send to it
    radio = (lam * (data + ack) + (extra if voice else 0)) / RELAYS * (2 if chan != "two_modules" else 1)
    return {"offered_msg_per_s": round(lam, 3), "airtime_per_msg_s": round(data + ack, 4),
            "rho_channel": round(channel, 3), "rho_duty": round(duty, 3), "rho_radio": round(radio, 3),
            "rho": round(max(channel, duty, radio), 3)}


class Radio:
    def __init__(self, home):
        self.home, self.tx, self.away = home, [], []   # own transmissions; (start, end, channel) retunes
        self.hold = 0.0                                # busy (sending an ACK) until

    def heard(self, s, e, ch):
        self.tx = [x for x in self.tx if x[1] > s - 10]
        self.away = [x for x in self.away if x[1] > s - 10]
        if any(a < e and b > s for a, b in self.tx):
            return False
        if any(a < e and b > s and c != ch for a, b, c in self.away):
            return False
        return True


def simulate(phy, reg, chan, nbytes, users, seed, hear=None, voice=False):
    air, _, blind = PHY[phy]
    duty = REG[reg][1]
    rng, env = random.Random(seed), simpy.Environment()
    ch_of = (lambda r: 0) if chan == "shared" else (lambda r: r)
    rx = [Radio(ch_of(r)) for r in range(RELAYS)]
    tx = [Radio(ch_of(r)) for r in range(RELAYS)] if chan == "two_modules" else rx
    bucket = duty * DUTY_WINDOW_S
    tokens, stamp = [bucket] * RELAYS, [0.0] * RELAYS
    hear = hear if hear is not None else [[True] * RELAYS for _ in range(RELAYS)]
    fr = frames(nbytes)
    size = {0: fr, 1: fr, 2: frames(VOICE_BYTES)}   # by priority: SOS, text, voice
    drain = VOICE_WITHIN_S + 10 if voice else DRAIN_S
    stale = {0: STALE_S, 1: STALE_S, 2: VOICE_WITHIN_S}
    reserve = min(bucket / 2, sum(air(n) for n in fr))     # budget texts may not touch, kept for SOS
    onair = {c: [] for c in range(RELAYS)}                 # [start, end, dst, channel reserved until]
    queue = [[] for _ in range(RELAYS)]                    # [prio, t_gen, hop, next_frame, got_frames, t_done, dst, original]
    done = []

    def have(r):
        now = env.now
        tokens[r] = min(bucket, tokens[r] + (now - stamp[r]) * duty)
        stamp[r] = now
        return tokens[r]

    def put(radio, r, ch, dur, dst, ack=0.0):     # ack: data frames announce the ACK that follows
        now = env.now
        have(r)
        tokens[r] -= dur
        t = [now, now + dur, dst, now + dur + ack, r]
        onair[ch] = [x for x in onair[ch] if x[1] > now - 10] + [t]
        radio.tx.append((now, now + dur))
        return t

    def clean(t, ch, at):     # relay "at" only suffers from senders it can hear
        return not any(x is not t and x[0] < t[1] and x[1] > t[0] and (x[4] == at or hear[x[4]][at]) for x in onair[ch])

    def post(src, orig):      # queue at src towards the final relay, via the least loaded forwarder if unheard
        hop = dst = orig[6]
        if not hear[src][dst]:
            both = [x for x in range(RELAYS) if hear[src][x] and hear[x][dst]]
            both = [x for x in both if x in FORWARDERS] or both
            hop = min(both, key=lambda x: (len(queue[x]), -tokens[x], rng.random()))
        m = orig if orig[2] is None else [orig[0], orig[1], None, 0, 0, None, dst, orig]
        m[2] = hop
        queue[src].append(m)

    def sender(r):
        me = tx[r]
        tries = 0
        cur = None
        while True:
            queue[r][:] = [m for m in queue[r] if env.now - m[1] <= stale[m[0]]]
            if not queue[r]:
                yield env.timeout(0.02)
                continue
            m = min(queue[r], key=lambda x: (x[0], x[1]))     # SOS first
            if m is not cur:
                cur, tries = m, 0
            dst, ch = m[2], ch_of(m[2])
            fr = size[m[0]]
            dur, ackdur = air(fr[m[3]]), air(ACK_BYTES)
            floor = 0 if m[0] == 0 else reserve
            if have(r) <= floor:
                yield env.timeout(min(0.05, (floor - tokens[r]) / duty + 1e-3))
                continue
            now = env.now
            # carrier sense: cannot see anything that started inside the blind window
            busy = [x[3] for x in onair[ch] if x[0] <= now - blind and x[3] > now and hear[x[4]][r]]
            receiving = [x[1] for x in onair[me.home] if x[2] == r and x[0] <= now - blind and x[1] > now and hear[x[4]][r]] if me is rx[r] else []
            if busy or receiving or me.hold > now:
                until = max(busy + receiving + [me.hold])
                yield env.timeout(until - now + rng.uniform(0, max(ackdur * 4, dur / 2)))
                continue
            end_wait = now + dur + TURNAROUND_S + ackdur
            if ch != me.home:
                me.away.append((now, end_wait, ch))
            t = put(me, r, ch, dur, dst, TURNAROUND_S + ackdur)
            yield env.timeout(dur)
            got = hear[r][dst] and clean(t, ch, dst) and rx[dst].heard(t[0], t[1], ch) and rng.random() > FRAME_LOSS
            acked = False
            if got:
                if m[4] == m[3]:                               # first time this fragment arrives
                    m[4] += 1
                    if m[4] == len(fr):
                        orig = m[7]
                        if dst == orig[6]:
                            orig[5] = env.now
                        else:
                            post(dst, orig)
                if have(dst) > (0 if m[0] == 0 else reserve):  # ACK costs the receiver's duty budget
                    rx[dst].hold = env.now + TURNAROUND_S + ackdur
                    yield env.timeout(TURNAROUND_S)
                    a = put(rx[dst], dst, ch, ackdur, r)
                    yield env.timeout(ackdur)
                    acked = clean(a, ch, r) and me.heard(a[0], a[1], ch) and rng.random() > FRAME_LOSS
            if not acked:
                yield env.timeout(max(0, end_wait - env.now))
            if acked:
                m[3] += 1
                tries = 0
                if m[3] == len(fr):
                    queue[r].remove(m)
                yield env.timeout(TURNAROUND_S + rng.uniform(0, 0.005))
            else:
                tries += 1
                if tries > RESENDS:
                    queue[r].remove(m)
                    tries = 0
                else:
                    yield env.timeout(rng.uniform(0, dur * 2 ** tries))

    def source(rate, prio):
        while True:
            yield env.timeout(rng.expovariate(rate))
            if prio == 0:
                src, dst = rng.choice([x for x in range(RELAYS) if x != ADMIN_RELAY]), ADMIN_RELAY
            else:
                src, dst = rng.sample(range(RELAYS), 2)
            m = [prio, env.now, None, 0, 0, None, dst, None]
            m[7] = m
            post(src, m)
            if WARMUP_S <= env.now < WARMUP_S + MEASURE_S:
                done.append(m)

    for r in range(RELAYS):
        env.process(sender(r))
    env.process(source(0.9 * users / TEXT_EVERY_S, 1))
    env.process(source(SOS_PER_S, 0))
    if voice:
        env.process(source(0.9 * users / VOICE_EVERY_S, 2))
    env.run(until=WARMUP_S + MEASURE_S + drain)
    return done


def stats(msgs, seed):
    rng = np.random.default_rng(seed)
    out = {}
    for name, prio in (("sos", 0), ("text", 1), ("voice", 2)):
        if prio == 2 and not any(m[0] == 2 for m in msgs):
            continue
        ms = [m for m in msgs if m[0] == prio]
        d = np.array([m[5] - m[1] if m[5] is not None else np.inf for m in ms])
        n = len(d)
        got = d[np.isfinite(d)]
        s = {"n": n, "within_120s": float((d <= VOICE_WITHIN_S).mean()) if n else 1.0, "within_3s": float((d <= DEADLINE_S).mean()) if n else 1.0,
             "loss": float(1 - len(got) / n) if n else 0.0,
             "median_s": float(np.median(got)) if len(got) else None,
             "p99_s": float(np.percentile(got, 99)) if len(got) else None}
        for ble, (a, b) in BLE_LEG_S.items():     # phone -> relay + radio + relay -> phone
            tot = d + rng.uniform(a, b, n) + rng.uniform(a, b, n)
            s["total_" + ble] = {"within_3s": float((tot <= DEADLINE_S).mean()) if n else 1.0,
                                 "median_s": float(np.median(tot[np.isfinite(tot)])) if len(got) else None}
        out[name] = s
    return out


def run(phy, reg, chan, nbytes, share, seeds, **kw):
    msgs = []
    for s in seeds:
        msgs += simulate(phy, reg, chan, nbytes, share * PEOPLE, s, **kw)
    return stats(msgs, seeds[0])


def passes(st):
    return st["sos"]["within_3s"] >= SOS_OK and st["text"]["within_3s"] >= TEXT_OK and st.get("voice", {"within_120s": 1})["within_120s"] >= VOICE_OK


def design(phy, reg, chan, msg):
    nbytes = TEXT_BYTES[msg]
    cache = {}
    row = {"design": f"{phy} {chan} {msg} {reg}", "phy": phy, "channels": chan, "message": msg, "regulation": reg,
           "one_hop_margin_db": round(one_hop(phy, reg), 1)}
    if one_hop(phy, reg) < 0:
        row.update(invalid="not one radio hop in the link case; not simulated", max_share_10min=0.0, max_share_2min=0.0)
        return row

    def at(share):                      # share of 20,000 at one text / 10 min; only share/interval matters
        share = round(share, 6)
        if share not in cache:
            h = hand(phy, reg, chan, nbytes, share)
            if h["rho"] > 1.5:
                cache[share] = {"simulated": False, "why": "fails by hand check", "hand": h}
            else:
                cache[share] = {"simulated": True, "hand": h, **run(phy, reg, chan, nbytes, share, SEEDS[:1])}
        return cache[share]

    def ok(share):                      # all seeds together (more SOS samples)
        r = at(share)
        return r["simulated"] and passes(r) and passes(run(phy, reg, chan, nbytes, share, SEEDS))

    row["sweep_1_per_10min"] = {f"{int(s * 100)}%": at(s) for s in SHARES}
    row["sweep_1_per_2min"] = {f"{int(s * 100)}%": at(s * 5) for s in SHARES}
    h1 = hand(phy, reg, chan, nbytes, 1.0)
    base = hand(phy, reg, chan, nbytes, 0.0)["rho"]
    row["hand_max_share_at_full_load"] = round(max(0.0, (1 - base) / (h1["rho"] - base)), 4)
    floor = 0.001
    best = 0.0
    if ok(floor):
        best, hi = floor, min(1.0, row["hand_max_share_at_full_load"] * 1.2)
        if ok(hi):
            best = hi
        else:
            while hi - best > max(0.002, best * 0.08):
                mid = (best + hi) / 2
                if ok(mid):
                    best = mid
                else:
                    hi = mid
    best = min(best, row["hand_max_share_at_full_load"])   # bucket starts full: a short run can beat the long-run limit
    row["max_share_10min"] = round(best, 4)
    row["max_users_10min"] = int(best * PEOPLE)
    row["max_share_2min"] = round(best / 5, 4)
    row["at_max"] = run(phy, reg, chan, nbytes, max(best, floor), SEEDS)
    row["at_max"]["share"] = max(best, floor)
    return row


# received power between the real relay spots, dBm at 25 mW e.r.p.: sim/pushkar.py's ray trace (buildings, no crowd)
# at 866 MHz. -222 = no path at all. Relay 1 first.
PUSHKAR_RSSI = [
    [   0,  -52,  -64,  -85,  -91,  -81, -222, -222, -222, -222],
    [ -52,    0,  -59,  -84,  -74,  -62, -222, -222, -222, -222],
    [ -64,  -59,    0,  -54,  -80,  -74, -222, -222, -222, -222],
    [ -85,  -84,  -54,    0,  -54,  -66,  -71,  -89,  -97,  -99],
    [ -91,  -74,  -80,  -54,    0,  -61,  -78,  -91,  -93,  -96],
    [ -81,  -62,  -74,  -66,  -61,    0,  -52,  -57,  -55,  -60],
    [-222, -222, -222,  -71,  -78,  -52,    0,  -54,  -64,  -54],
    [-222, -222, -222,  -89,  -91,  -57,  -54,    0,  -54,  -63],
    [-222, -222, -222,  -97,  -93,  -55,  -64,  -54,    0,  -54],
    [-222, -222, -222,  -99,  -96,  -60,  -54,  -63,  -54,    0],
]


def map_hearing(phy, reg):
    """Who hears whom among the real relay spots: from the ray trace below."""
    g = np.array(PUSHKAR_RSSI)
    ok = g + eirp(REG[reg][0]) - eirp(25) - FADE_MARGIN_DB >= PHY[phy][1]
    return [[bool(i == j or ok[i, j]) for j in range(RELAYS)] for i in range(RELAYS)]


def largest(phy, reg, chan, nbytes, **kw):
    """Bisect the largest share of 20,000 that passes on all seeds."""
    voice = kw.get("voice", False)

    def ok(share):
        if hand(phy, reg, chan, nbytes, share, voice)["rho"] > 1.5:
            return False
        return all(passes(run(phy, reg, chan, nbytes, share, seeds, **kw)) for seeds in (SEEDS[:1], SEEDS))

    lo, hi = 0.001, 1.0
    if not ok(lo):
        return 0.0
    if ok(hi):
        return hi
    while hi - lo > max(0.002, lo * 0.08):
        mid = round((lo + hi) / 2, 4)     # test exactly the share that gets reported
        lo, hi = (mid, hi) if ok(mid) else (lo, mid)
    return lo


def hand_cap(phy, reg, voice, hear=None, chan="two_modules"):
    """Long-run duty / airtime limit on the share; with the real map the forwarding relays carry extra."""
    r0, r1 = (hand(phy, reg, chan, 130, x, voice)["rho"] for x in (0.0, 1.0))
    unheard = sum(not x for row in hear for x in row) if hear else 0              # ordered pairs
    hot = 1 + RELAYS * unheard / (RELAYS * (RELAYS - 1)) / len(FORWARDERS)        # busiest forwarder's load
    return min(1.0, max(0.0, (1 / hot - r0) / (r1 - r0)))


def map_job(job):
    phy, reg, hearing, voice = job
    kw = {"voice": voice}
    if hearing == "real_map":
        kw["hear"] = map_hearing(phy, reg)
    cap = hand_cap(phy, reg, voice, kw.get("hear"))
    share = round(min(largest(phy, reg, "two_modules", 130, **kw), cap), 4)
    row = {"design": f"{phy} two_modules binary_130B {reg}" + (" +voice_7500B" if voice else ""), "hearing": hearing,
           "unheard_pairs": sum(not x for r in kw["hear"] for x in r) // 2 if "hear" in kw else 0,
           "max_share_10min": share, "max_users_10min": int(share * PEOPLE), "hand_cap_share": round(cap, 4),
           "at_max": run(phy, reg, "two_modules", 130, max(share, 0.001), SEEDS, **kw),
           "at_100pct": None if hand(phy, reg, "two_modules", 130, 1.0, voice)["rho"] > 1.5
                        else run(phy, reg, "two_modules", 130, 1.0, SEEDS, **kw),
           "hand_at_100pct_all_hear": hand(phy, reg, "two_modules", 130, 1.0, voice)}
    print(row["design"], hearing, share, flush=True)
    return row


def real_map():
    """Best LoRa and best FSK designs, all-hear-all beside the real hearing map, then voice clips. Adds to lora.json."""
    jobs = [(p, r, h, False) for p in ("lora_sf7", "fsk_38k4", "fsk_100k") for r in REG for h in ("all_hear", "real_map")]
    jobs += [(p, r, h, True) for p in ("fsk_38k4", "fsk_100k") for r in REG for h in ("all_hear", "real_map")]
    with Pool(2) as pool:
        rows = pool.map(map_job, jobs, chunksize=1)
    with open("out/lora.json") as f:
        out = json.load(f)
    out["real_map"] = rows
    out["link_budget"] = link_budget()
    for row in out["rows"]:
        row["one_hop_margin_db"] = round(one_hop(row["phy"], row["regulation"]), 1)
    with open("out/lora.json", "w") as f:
        json.dump(out, f, indent=1)


def fixed_job(job):
    phy, reg, share, voice, seeds = job
    st = run(phy, reg, "two_modules", 130, share, seeds, voice=voice, hear=map_hearing(phy, reg))
    for name, m in st.items():
        m["delivered_count"] = round(m["n"] * (1 - m["loss"]))
    return {"design": f"{phy} two_modules binary_130B {reg}" + (" +voice_7500B" if voice else ""), "hearing": "real_map",
            "share": share, "seeds": len(seeds), **st}


def fixed():
    """Real map at fixed shares: voice delivery (too few clips to bisect) and more SOS samples for the main row."""
    jobs = [("fsk_100k", "500mW_10pct", x, True, SEEDS) for x in (0.025, 0.05, 0.10)]
    jobs.append(("fsk_100k", "500mW_10pct", 1.0, False, tuple(range(1, 14))))
    with Pool(2) as pool:
        rows = pool.map(fixed_job, jobs, chunksize=1)
    with open("out/lora.json") as f:
        out = json.load(f)
    out["real_map_fixed_share"] = rows
    with open("out/lora.json", "w") as f:
        json.dump(out, f, indent=1)
    return rows


# (power, duty, radios) for "python lora.py extra"; "home" = one radio that retunes, "two_modules" = two
EXTRA = [("500mW_2.5pct", 0.025, "two_modules"), ("500mW_2.5pct", 0.025, "home"), ("500mW_10pct", 0.10, "home")]


def extra_job(job):
    reg, duty, chan = job
    REG[reg] = (500, duty)
    hear = map_hearing("fsk_100k", reg)
    cap = hand_cap("fsk_100k", reg, False, hear, chan)
    share = round(min(largest("fsk_100k", reg, chan, 130, hear=hear), cap), 4)
    st = run("fsk_100k", reg, chan, 130, max(share, 0.001), SEEDS, hear=hear)
    print(reg, chan, share, int(share * PEOPLE), flush=True)
    return {"design": f"fsk_100k {chan} binary_130B {reg}", "hearing": "real_map", "max_share_10min": share,
            "max_users_10min": int(share * PEOPLE), "hand_cap_share": round(cap, 4), "at_max": st}


def extra():
    """Extra real-map rows; adds "extra_rows" to lora.json and leaves everything else alone."""
    with Pool(2) as pool:
        rows = pool.map(extra_job, EXTRA, chunksize=1)
    with open("out/lora.json") as f:
        out = json.load(f)
    out["extra_rows"] = rows
    with open("out/lora.json", "w") as f:
        json.dump(out, f, indent=1)


def link_budget():
    budget = []
    for phy in PHY:
        for reg in REG:
            for d in (125, STRETCH_M, 2000):
                for h in (3, 7):
                    for extra in (0, 15, 25):
                        budget.append({"phy": phy, "reg": reg, "d_m": d, "h_m": h, "extra_db": extra,
                                       "path_loss_db": round(path_loss(d, h), 1),
                                       "margin_db": round(margin(phy, reg, d, h, extra), 1),
                                       "margin_db_bare_sx1262": round(margin(
                                           phy, reg, d, h, extra, min(eirp(REG[reg][0]), SX_MAX_DBM + 2)), 1)})
    return budget


def main():
    rows = []
    for msg in TEXT_BYTES:
        for reg in REG:
            for phy in PHY:
                for chan in ("shared", "home", "two_modules"):
                    r = design(phy, reg, chan, msg)
                    rows.append(r)
                    print(f"{r['design']:48s} max {r['max_share_10min']:.3f} hand {r.get('hand_max_share_at_full_load')}", flush=True)
    notes = ["500 mW e.r.p. needs an external PA: SX1262 alone gives +22 dBm (about 150 mW e.r.p. with 2 dBi).",
             "Table I wording on hopping / <=50 kHz may not allow 125 kHz LoRa or fixed-channel FSK at all.",
             "Which G.S.R. 853(E) table a chat relay falls under is a legal question."]
    with open("out/lora.json", "w") as f:
        json.dump({"notes": notes, "rows": rows, "link_budget": link_budget()}, f, indent=1)


if __name__ == "__main__":
    if "extra" in sys.argv:
        sys.exit(extra())
    if "map" not in sys.argv:
        main()
    real_map()
    fixed()
