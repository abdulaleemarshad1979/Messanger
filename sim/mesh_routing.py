"""Cost and survival of ways to carry one packet across a phone mesh. Stdlib only: python3 mesh_routing.py

A model, not a radio: phones are random points, two are linked if within 1 range unit, each phone keeps at most
MAX_LINKS links (ASSUMPTION: Nearby/Bluetooth limit, unmeasured), and "churn" breaks that share of links after
routes were learned. Counts sends per packet and how often it still arrives.
"""
import random
from collections import deque

MAX_LINKS = 4
SIDE = 5.0          # field is SIDE x SIDE ranges
TRIALS = 300


def mesh(n, rng):
    pts = [(rng.random() * SIDE, rng.random() * SIDE) for _ in range(n)]
    pairs = [(a, b) for a in range(n) for b in range(a + 1, n)
             if (pts[a][0] - pts[b][0]) ** 2 + (pts[a][1] - pts[b][1]) ** 2 <= 1]
    rng.shuffle(pairs)
    g = [set() for _ in range(n)]
    for a, b in pairs:
        if len(g[a]) < MAX_LINKS and len(g[b]) < MAX_LINKS:
            g[a].add(b)
            g[b].add(a)
    return g


def path(g, s, d, banned=()):
    prev = {s: None}
    q = deque([s])
    while q:
        u = q.popleft()
        if u == d:
            out = []
            while u is not None:
                out.append(u)
                u = prev[u]
            return out[::-1]
        for v in g[u]:
            if v not in prev and (v == d or v not in banned):
                prev[v] = u
                q.append(v)
    return None


def flood(g, s, d, dead, relays=None):
    """Every phone (or every phone in relays) repeats once on each link but the one it came in on."""
    heard, q, sends = {s}, deque([(s, None)]), 0
    while q:
        u, came = q.popleft()
        if u == d or (relays is not None and u != s and u not in relays):
            continue
        for v in g[u]:
            if v == came:
                continue
            sends += 1
            if frozenset((u, v)) not in dead and v not in heard:
                heard.add(v)
                q.append((v, u))
    return d in heard, sends


def along(p, dead):
    sends = 0
    for u, v in zip(p, p[1:]):
        sends += 1
        if frozenset((u, v)) in dead:
            return False, sends
    return True, sends


def backbone(g):
    """Greedy OLSR-style multipoint relays: each phone picks neighbours that cover all its two-hop neighbours."""
    chosen = set()
    for u in range(len(g)):
        left = set().union(*(g[v] for v in g[u])) - g[u] - {u} if g[u] else set()
        while left:
            best = max(sorted(g[u]), key=lambda v: len(g[v] & left))
            chosen.add(best)
            left -= g[best]
    return chosen


def run(n, churn, rng):
    names = ["flood (today, unknown route)", "relay subset (OLSR-like)", "one best path (BATMAN-like)",
             "two separate paths", "best path, flood if broken"]
    ok, sends, done, hops = dict.fromkeys(names, 0), dict.fromkeys(names, 0), 0, 0
    while done < TRIALS:
        g = mesh(n, rng)
        s, d = rng.sample(range(n), 2)
        p = path(g, s, d)
        if not p or len(p) < 4:          # only pairs at least 3 hops apart
            continue
        done += 1
        hops += len(p) - 1
        links = sorted((a, b) for a in range(n) for b in g[a] if a < b)
        dead = {frozenset(e) for e in links if rng.random() < churn}
        second = path(g, s, d, banned=set(p[1:-1]))
        one = along(p, dead)
        two = along(second, dead) if second else (False, 0)
        fall = one if one[0] else flood(g, s, d, dead)
        res = [flood(g, s, d, dead), flood(g, s, d, dead, backbone(g)), one,
               (one[0] or two[0], one[1] + two[1]),
               (fall[0], one[1] + (0 if one[0] else fall[1]))]
        for name, (arrived, cost) in zip(names, res):
            ok[name] += arrived
            sends[name] += cost
    print(f"\n{n} phones, {churn:.0%} of links broken, mean {hops / done:.1f} hops")
    for name in names:
        print(f"  {name:30} arrives {ok[name] / done:6.1%}   sends/packet {sends[name] / done:6.1f}")


if __name__ == "__main__":
    line = [{1}, {0, 2}, {1, 3}, {2}]
    assert path(line, 0, 3) == [0, 1, 2, 3] and flood(line, 0, 3, set()) == (True, 3)
    assert flood(line, 0, 3, {frozenset((1, 2))})[0] is False
    for n in (50, 100, 200):
        for churn in (0.0, 0.1, 0.3):
            run(n, churn, random.Random(n * 100 + int(churn * 10)))
