"""Crowd stage (SimPy): 10,000 app phones around every node, texts, voice notes and SOS across the node chain.
Each design is one process. Writes out/crowd.json. A failed design shows what has to change."""
import json, random, sys
from multiprocessing import Pool
from pathlib import Path
import simpy
import params as P

SECONDS = 600                      # simulated; messages of the last stretch are not judged
# DESIGN values. backhaul rate: what rf.py gives with margin at that hop length.
# rf.py: only the next pole is in reach, at 39 Mbit/s or more on 5.8 GHz and 3.3 on HaLow. 4.3 km of bank.
# The crowd is P.PHONES_PER_NODE per 250 m of bank (the pasted plan's pole spacing), whatever our spacing is.
PASTED = dict(nodes=18, spacing=250, band="halow", mbps=3.3, channels=1, ble_radios=1, per_session=1, crowd=1)
STEP3 = {**PASTED, "band": "wifi5", "mbps": 39, "ble_radios": 4}
CLOSE = {**STEP3, "nodes": 44, "spacing": 100, "per_session": 10}
DESIGNS = {
    "1. Pasted plan: HaLow, 1 Bluetooth radio, poles every 250 m": PASTED,
    "2. As 1, with 5.8 GHz between poles": {**PASTED, "band": "wifi5", "mbps": 39},
    "3. As 2, with 4 Bluetooth radios per pole": STEP3,
    "4. As 3, one phone syncs for 10": {**STEP3, "per_session": 10},
    "5. As 4, poles every 100 m for coverage": CLOSE,
    "6. As 5, 4 radio channels between poles": {**CLOSE, "channels": 4},
    "7. As 6, 2.5 times the crowd": {**CLOSE, "channels": 4, "crowd": 2.5},
    "8. As 7, with 8 radio channels": {**CLOSE, "channels": 8, "crowd": 2.5},
    "9. As 6, every phone syncs for itself": {**CLOSE, "channels": 4, "per_session": 1},
    "10. As 6, but HaLow (only 3 channels fit the Indian band)": {**CLOSE, "channels": 3, "band": "halow", "mbps": 3.3},
}
REUSE_LINKS = 20                   # the same channel can be used again this many poles away
PRIO = {"sos": 0, "text": 1, "note": 2}
SIZE = {"sos": P.TEXT_BYTES, "text": P.TEXT_BYTES, "note": P.NOTE_BYTES}


class Full(Exception): pass


def run(item):
    name, d = item
    env, rnd = simpy.Environment(), random.Random(d.get("seed", 7))
    n = d["nodes"]
    ble = [simpy.PriorityResource(env, d["ble_radios"] * P.BLE_SESSIONS_PER_RADIO) for _ in range(n)]
    air = {}                                                            # links on one channel within REUSE_LINKS take turns
    def channel(link):
        key = (link % d["channels"], link // REUSE_LINKS)
        if key not in air: air[key] = simpy.PriorityResource(env, 1)
        return air[key]
    phones = P.PHONES_PER_NODE * d["crowd"] * d["spacing"] / 250
    duty = [simpy.PriorityResource(env, 1) for _ in range(n)]
    stored, peak, log = [0] * n, [0] * n, []
    frame = 1500
    share = 1 / d["per_session"]                                        # part of a sync session one message uses

    def session(node, prio):
        # A relay phone carries several messages in one session, so each message costs only its share of the slot.
        if prio and len(ble[node].queue) > 3000: raise Full                # an overloaded pole turns phones away
        with ble[node].request(priority=prio) as r:
            yield r
            t = rnd.uniform(*P.BLE_SESSION_S)
            yield env.timeout(t * share)
        yield env.timeout(t * (1 - share))

    def quiet(node, req, seconds):                                       # HaLow: at most 10 % of the time on air per pole
        yield env.timeout(seconds); duty[node].release(req)

    def hop(node, link, prio, size):
        ch = channel(link)
        if prio and len(ch.queue) > 3000: raise Full
        packets = max(1, size / frame)
        t = size * 8 / (d["mbps"] * 1e6) + packets * P.MAC_OVERHEAD_S[d["band"]]
        while True:
            if d["band"] == "halow":
                q = duty[node].request(priority=prio); yield q
                # poles compete as equals: else a voice note holding this pole's slot would keep an SOS waiting behind it
                with ch.request(priority=0) as r:
                    yield r; yield env.timeout(t)
                env.process(quiet(node, q, t * (1 / P.HALOW_DUTY - 1)))  # the message itself moves on at once
            else:
                with ch.request(priority=prio) as r:
                    yield r; yield env.timeout(t)
            if rnd.random() >= P.HOP_LOSS: return

    def message(kind, src):
        try: yield from deliver(kind, src)
        except Full: pass                                               # stays undelivered in the log

    def deliver(kind, src):
        born, prio, size = env.now, PRIO[kind], SIZE[kind]
        rec = [kind, born, None]; log.append(rec)
        dst = 0 if kind == "sos" else rnd.randrange(n)                  # SOS goes to the control post at node 0
        for _ in range(rnd.randint(0, 2)): yield env.timeout(rnd.uniform(*P.PHONE_HOP_S))
        yield from session(src, prio)
        at = src
        while True:
            stored[at] += size; peak[at] = max(peak[at], stored[at])
            if at == dst: break
            nxt = at + (1 if dst > at else -1)
            yield from hop(at, min(at, nxt), prio, size)
            stored[at] -= size
            at = nxt
        if kind != "sos": yield from session(dst, prio)                 # receiver hears "mail waiting" and fetches it
        stored[dst] -= size
        rec[2] = env.now - born

    def source(kind, rate, node):
        while True:
            yield env.timeout(rnd.expovariate(rate)); env.process(message(kind, node))

    for i in range(n):
        env.process(source("text", phones * P.TEXT_PER_PHONE_S, i))
        env.process(source("note", phones * P.NOTE_PER_PHONE_S, i))
        env.process(source("sos", P.SOS_PER_NODE_S, i))
    env.run(until=SECONDS)

    out = {"design": name, **d, "phones": round(phones), "peak_mb": round(max(peak) / 1e6, 2)}
    good = out["peak_mb"] <= P.NODE_QUEUE_MB
    for kind, need, limit in (("sos", P.SOS_OK, P.SOS_WITHIN_S), ("text", P.TEXT_OK, P.TEXT_WITHIN_S), ("note", P.NOTE_OK, P.NOTE_WITHIN_S)):
        judged = [r for r in log if r[0] == kind and r[1] < SECONDS - limit]
        ok = sum(r[2] is not None and r[2] <= limit for r in judged) / len(judged)
        t = sorted(r[2] for r in judged if r[2] is not None)
        out[kind] = round(ok, 4); out[kind + "_n"] = len(judged); out[kind + "_p99_s"] = round(t[int(len(t) * .99)], 1) if t else None
        good &= ok >= need
    out["ok"] = good
    return out


if __name__ == "__main__":
    # crowd.py 1 8 reruns only those designs and keeps the other rows
    path = Path(__file__).with_name("out") / "crowd.json"
    todo = [(k, v) for k, v in DESIGNS.items() if not sys.argv[1:] or k.split(".")[0] in sys.argv[1:]]
    with Pool(2) as pool: new = {r["design"]: r for r in pool.imap(run, todo)}
    old = {r["design"]: r for r in json.loads(path.read_text())} if len(new) < len(DESIGNS) else {}
    rows = [new.get(k) or old[k] for k in DESIGNS]
    path.write_text(json.dumps(rows, indent=1))
    for r in rows:
        print("PASS" if r["ok"] else "fail", r["design"], {k: r[k] for k in ("sos", "sos_n", "sos_p99_s", "text", "text_p99_s", "note", "note_p99_s", "peak_mb")})
