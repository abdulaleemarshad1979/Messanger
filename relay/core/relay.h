// The relay: fixed-size tables, no heap, clock and random seed injected. One instance per ESP32; call from one task.
// Everything goes over FSK 100 kbit/s, one radio that always listens in FSK.
#pragma once
#include "packet.h"

namespace relay {

// Sized for about 200 KB on an ESP32-S3/C3. PHONES: the local crowd plus recently heard senders.
constexpr int N = 10, SLOTS = 128, CLIPS = 6, SEEN = 2048, PHONES = 6144, ACKQ = 8, TACKS = 128, HACKS = 24, WAYS = 16;

/** send() is only called when !busy(). listen() takes effect once the current transmission has ended. */
struct Radio {
    virtual bool busy() = 0;   // transmitting, or carrier sensed
    virtual void send(Mode m, const uint8_t* frame, int len) = 0;
    virtual void listen(Mode m) = 0;
};
/** The Bluetooth side. deliver() hands one frame to an attached phone (ADMIN: any admin phone). */
struct Phones {
    virtual void deliver(uint32_t phone, const uint8_t* frame, int len) = 0;
};

struct Config {
    uint8_t id;                  // 1..N
    uint8_t key[32];             // network key
    double duty = 0.01;          // legal share of airtime
    uint32_t helloMs = 120000;           // suited to 1 % airtime; 15000 at 10 %
    uint32_t epoch = 0;          // unix seconds at now = 0
    uint32_t seed = 1;
};

class Relay {
public:
    struct Stats { uint32_t bad = 0, stale = 0, dup = 0, evicted = 0, refused = 0, forwarded = 0, frags = 0; };
    Stats stats;

    Relay(const Config& c, Radio& r, Phones& p) : cfg(c), radio(r), phones(p), rng(c.seed * 2654435761u + c.id) {
        cap = cfg.duty * 600e6;                              // burst: 600 s worth of the duty cycle, in us
        rate = (cfg.duty * 3600e6 - cap) / 3600e3;           // us per ms, so any 1 h window stays <= duty * 1 h
        tokens = cap;
        helloAt = rnd((int)cfg.helloMs / 4 + 1);
        adminAt = cfg.helloMs + rnd((int)cfg.helloMs);
        radio.listen(FSK);
    }

    /** Sets the wall clock while running: unix seconds as of tick time [t] (ms). */
    void setEpoch(uint32_t unixNow, uint64_t t) { cfg.epoch = unixNow - (uint32_t)(t / 1000); }

    /** A Bluetooth advertisement from a phone; call at least every PHONE_MS while it is near. */
    void phoneSeen(uint32_t phone, bool admin, uint64_t t) {
        now = t;
        if (phone < 256 || phone == ADMIN) return;
        dirPut(phone, cfg.id, admin, now + PHONE_MS, true);
    }

    /** A frame written by an attached phone. True if the relay took it. */
    bool onPhone(const uint8_t* b, int len, uint64_t t) {
        now = t;
        Frame f;
        if (!check(b, len, f) || (f.type != SOS && f.type != TEXT && f.type != ACK && f.type != VOICE)) return false;
        f.via = 0; f.next = 0; f.home = cfg.id; f.hop = 6;
        if (f.type == VOICE) return fragment(f, true);
        return data(f, true);
    }

    /** What any of the Bluetooth receivers heard; repeats and copies from the other receivers are absorbed. */
    bool onAdvert(const uint8_t* b, int len, uint64_t t) {
        now = t;
        if (b && len == SOS_ADV && b[0] == ADV_SOS) return sosAdvert(b);
        if (b && len > 7 && len <= 7 + PIECE && b[0] == ADV_PIECE) return piece(b, len);
        if (b && len == PRESENCE_ADV && b[0] == ADV_PRESENCE) return presenceAdvert(b);
        if (b && len >= HEADER + TAG && len <= MAX_FRAME && b[0] >> 4 == VERSION) return advertFrame(b, len);
        return false;
    }

    void onRadio(const uint8_t* b, int len, uint64_t t) {
        now = t;
        Frame f;
        if (!check(b, len, f) || f.via < 1 || f.via > N || f.via == cfg.id) return;
        neigh[f.via - 1].last = now;
        // our next hop sending the frame onward is its hop ACK
        if (f.type == SOS || f.type == TEXT || f.type == ACK) hopAcked(f.via, f.id);
        if (f.type == SOS)
            for (auto& s : slots)
                if (s.state == PENDING && s.type == SOS && s.origin && s.tries && get(s.buf + 5, 8) == f.id) awaitE2e(s);
        if (f.home >= 1 && f.home <= N && f.home != cfg.id && f.snd >= 256 && f.type != HELLO && f.type != LINK &&
            f.type != PRESENCE && !local(f.snd))
            dirPut(f.snd, f.home, false, now + dirMs(), false);
        switch (f.type) {
            case HELLO: hello(f); break;
            case LINK:
                if (f.plen > 1 && f.payload[0] == ACKS) acks(f);
                else if (f.next == cfg.id) link(f);
                else overheard(f);
                break;
            case PRESENCE: presence(f); break;
            case VOICE: if (f.next == cfg.id && vrx.on && vrx.peer == f.via) fragment(f, false); break;
            default:
                if (f.next != 0 && f.next != cfg.id) {
                    if (f.type == ACK && f.plen == 8) release(get(f.payload, 8));
                } else {
                    data(f, false);
                }
        }
    }

    /** Call every few milliseconds: at most one transmission is started per call. */
    void tick(uint64_t t) {
        bool busy = radio.busy();
        // how full the channel has been over the last few seconds, as this relay hears it
        float w = t - now > 5000 ? 1.f : (float)(t - now) / 5000.f;
        now = t;
        if (!vrx.on && !(vtx.on && vtx.phase != OFFERED)) load += ((busy ? 1.f : 0.f) - load) * w;
        refill();
        timers();
        if (busy) {                                           // everyone waiting must not start in the same instant
            quietAt = now + 1 + (uint64_t)rnd(25);
            calmAt = now + 1 + (uint64_t)rnd(60);             // wider for bulk: fewer collisions, SOS still goes first
        }
        if (busy) return;
        bool sos = urgentWaiting();                          // SOS and its ACK go ahead of everything, voice included
        if (sendLinkReply()) return;                         // one short frame the peer is waiting for
        if (now < quietAt) return;
        if (sos && vrx.on) endRx();                          // the clip keeps what it has
        if (sos && sendDue(0)) return;
        if (vtx.on && vtx.phase != OFFERED) { burst(); return; }
        if (vrx.on) return;                                  // quiet while a clip arrives
        if (sendDue(0)) return;                              // SOS retries and local delivery
        if (now >= helloAt && sendHello()) return;
        if (now >= adminAt && announceAdmins()) return;
        if (sendAcks()) return;                              // short, and late ones cost whole texts again
        // Everything below is paced (see transmit): every relay may be within its own legal share and together they
        // would still drown the SOS in collisions.
        if (now < bulkAt || now < calmAt) return;
        if (sendDue(1)) return;
        if (sendDue(2)) return;
        if (!vtx.on) offer();
    }

    // --- for tests and logging
    int queued(uint8_t type) const { int n = 0; for (auto& s : slots) n += s.state && s.type == type; return n; }
    double tokensUs() const { return tokens; }
    int whereIs(uint32_t phone) const { const Dir* d = find(phone); return d ? d->relay : 0; }

    static constexpr uint32_t PHONE_MS = 60000, DIR_MS = 300000, PRESENCE_OLD = 1800;

private:
    enum State : uint8_t { FREE, PENDING, WAIT_HOP, WAIT_E2E, DELIVERING, FLOOD };
    enum Op : uint8_t { HOPACK, OFFER, READY, POLL, STATUS, ACKS };
    enum Phase : uint8_t { OFFERED, SENDING, POLLED };

    struct Slot {
        State state; bool origin; uint8_t type, len, hopTo, from, tries;
        bool urgent; uint8_t asks; uint16_t failed; uint64_t due; uint8_t buf[MAX_FRAME];
    };
    struct Clip {
        bool used, complete, origin; State state; uint8_t count, attempt, hop, from, home, hopTo, tries;
        uint16_t failed, len, lastLen; uint64_t id, have, due, touched; uint32_t snd, rcv, time;
        uint8_t data[MAX_CLIP + FRAG_DATA];
    };
    struct Seen { uint64_t id; uint32_t until; uint8_t attempt, type; };
    struct Dir { uint32_t phone, until; uint16_t asked; uint8_t relay; bool admin; };   // times in seconds: 12 bytes, not 24
    struct Neigh { bool known; uint8_t seq, window, total, load, heardMe, hears[N], path[N], pathVia[N]; uint64_t at; float penalty; uint64_t last; };
    struct Reply { bool on; uint8_t op, to; uint64_t id; bool urgent; uint64_t bits; };
    struct TAck { uint64_t id, born, due; uint8_t home, left, hop; };   // an end-to-end ACK of a text, waiting to be batched
    static constexpr uint32_t ACK_WAIT = 2000, ACK_COPIES = 2;       // sent twice instead of being hop-acknowledged

    Config cfg;
    Radio& radio;
    Phones& phones;
    uint32_t rng;
    uint64_t now = 0, helloAt = 0, adminAt = 0, refilled = 0;
    double cap = 0, rate = 0, tokens = 0;
    float load = 0;
    uint64_t bulkAt = 0, quietAt = 0, calmAt = 0;           // calmAt: the longer wait of non-SOS traffic
    uint32_t expired = 0;                                    // the second the tables were last swept
    TAck tacks[TACKS] = {};
    struct HAck { uint64_t id, due; };                       // a hop ACK of a text, held to share a frame; due 0: free
    static constexpr uint32_t HACK_WAIT = 1500;
    HAck hacks[HACKS] = {};
    uint8_t helloSeq = 0;
    Slot slots[SLOTS] = {};
    Clip clips[CLIPS] = {};
    Seen seen[SEEN] = {};
    int seenAt = 0;
    Dir dir[PHONES] = {};
    Neigh neigh[N] = {};
    Reply replies[ACKQ] = {};
    struct Asm { uint32_t key; uint16_t have; uint8_t count, lastLen; uint64_t touched; uint8_t buf[MAX_PIECES * PIECE]; };
    Asm asms[16] = {};
    struct { bool on; Phase phase; uint8_t clip, peer, rounds, polls; uint64_t missing, deadline; } vtx = {};
    struct { bool on; uint8_t clip, peer; uint64_t deadline; } vrx = {};

    // --- small things
    int rnd(int n) { rng ^= rng << 13; rng ^= rng >> 17; rng ^= rng << 5; return (int)(rng % (uint32_t)n); }
    uint32_t unix_() const { return cfg.epoch + (uint32_t)(now / 1000); }
    uint64_t rnd64() { uint64_t v = 0; for (int i = 0; i < 4; i++) v = v << 16 | (uint32_t)rnd(65536); return v; }

    bool check(const uint8_t* b, int len, Frame& f) {
        if (!decode(b, len, cfg.key, f)) { stats.bad++; return false; }
        uint32_t t = unix_();
        if (f.time > t + 120 || (uint64_t)t > (uint64_t)f.time + ttl(f.type)) { stats.stale++; return false; }
        return true;
    }

    void refill() {
        tokens += (double)(now - refilled) * rate;
        if (tokens > cap) tokens = cap;
        refilled = now;
    }
    // Share of the bucket each class must leave untouched: voice is shed first, then text; 20 % is for SOS only.
    static constexpr double FOR_SOS = 0, FOR_CONTROL = 0.2, FOR_TEXT = 0.3, FOR_VOICE = 0.4;
    bool affords(uint32_t us, double keepBack) const { return tokens >= us + cap * keepBack; }
    static double floorOf(const Slot& s) { return s.urgent ? FOR_SOS : s.type == ACK ? FOR_CONTROL : FOR_TEXT; }

    bool transmit(const uint8_t* b, int len, double keepBack) {
        uint32_t us = airtimeUs(FSK, len);
        if (!affords(us, keepBack) || radio.busy()) return false;
        tokens -= us;
        radio.send(FSK, b, len);
        // the fuller the channel, the longer the gap before our next bulk frame; no gap on a quiet channel
        if (keepBack > 0 && load > 0.1f) bulkAt = now + (uint64_t)((float)(us / 1000) * (load - 0.1f) * 100.f);
        return true;
    }

    /** Re-tags a stored frame with new link fields and sends it. */
    bool sendStored(Slot& s, uint8_t next) {
        Frame f;
        if (!decode(s.buf, s.len, cfg.key, f)) return false;
        f.via = cfg.id; f.next = next;
        uint8_t out[MAX_FRAME];
        int n = encode(f, cfg.key, out);
        return transmit(out, n, floorOf(s));
    }

    // --- replay / duplicate memory
    Seen* wasSeen(uint64_t id) {
        uint32_t t = unix_();
        for (auto& s : seen) if (s.id == id && s.until >= t) return &s;
        return nullptr;
    }
    // shortcut: a ring of SEEN ids; a replay older than the last SEEN accepted frames but inside its TTL passes again.
    void remember(uint64_t id, uint8_t attempt, uint32_t until, uint8_t type) {
        Seen* s = wasSeen(id);
        if (!s) { s = &seen[seenAt]; seenAt = (seenAt + 1) % SEEN; }
        *s = {id, until, attempt, type};
    }

    // --- directory
    const Dir* find(uint32_t phone) const {
        const Dir* set = &dir[setOf(phone)];
        for (int i = 0; i < WAYS; i++) if (set[i].phone == phone && set[i].until > secs() && set[i].relay) return &set[i];
        return nullptr;
    }
    // what a full directory gives up last: phones here and admins, then whatever expires latest
    uint32_t secs() const { return (uint32_t)(now / 1000); }
    static_assert(PHONES % WAYS == 0, "whole sets");
    uint64_t worth(const Dir& d) const { return d.until > secs() && (d.relay == cfg.id || d.admin) ? d.until + (1ull << 32) : d.until; }
    static int setOf(uint32_t phone) { return (int)((phone * 2654435761u >> 16) % (PHONES / WAYS)) * WAYS; }
    Dir* entry(uint32_t phone) {
        Dir* set = &dir[setOf(phone)];                       // a phone can only be in its set of WAYS: no full scans
        Dir* best = set;
        uint64_t low = ~0ull;
        for (int i = 0; i < WAYS; i++) {
            Dir& d = set[i];
            if (d.phone == phone) return &d;
            if (worth(d) < low) { low = worth(d); best = &d; }
        }
        *best = {phone, 0, 0, 0, false};
        return best;
    }
    // how long a learned home is believed: asking again floods the whole network, so longer when airtime is scarce
    uint64_t dirMs() const { return cfg.helloMs * 15ull > DIR_MS ? cfg.helloMs * 15ull : DIR_MS; }
    void dirPut(uint32_t phone, uint8_t relayId, bool admin, uint64_t until, bool authoritative) {
        Dir* d = entry(phone);
        if (!authoritative && d->relay == cfg.id && d->until > secs()) return;
        d->relay = relayId; d->until = (uint32_t)(until / 1000);
        if (authoritative) d->admin = admin;
    }
    bool local(uint32_t phone) const {
        if (phone == ADMIN) {
            for (auto& d : dir) if (d.admin && d.relay == cfg.id && d.until > secs()) return true;
            return false;
        }
        const Dir* d = find(phone);
        return d && d->relay == cfg.id;
    }
    /** Relay that serves [phone] (for ADMIN the best reachable one), or 0 when unknown. */
    uint8_t homeOf(uint32_t phone) {
        if (phone != ADMIN) {
            const Dir* d = find(phone);
            return d && d->relay != cfg.id ? d->relay : 0;
        }
        uint8_t best = 0; float q = 0;
        for (auto& d : dir)
            if (d.admin && d.relay && d.relay != cfg.id && d.until > secs() && pathTo(d.relay) > q) { q = pathTo(d.relay); best = d.relay; }
        return best;
    }

    // --- links and routes (BATMAN in spirit: hello counting and best-next-hop, no map)
    float heard(int n) const {                              // how well I hear relay n+1
        const Neigh& x = neigh[n];
        if (!x.known) return 0;
        int missed = (int)((now - x.at) / cfg.helloMs);
        if (missed > 0) missed--;                           // the next hello is not late yet
        if (missed >= 4) return 0;
        int span = x.total + missed > 8 ? 8 : x.total + missed;
        return (float)__builtin_popcount((uint8_t)(x.window << missed)) / (float)span;
    }
    float linkTo(int n) const { return heard(n) * ((float)neigh[n].heardMe / 255.f) * neigh[n].penalty; }
    float viaScore(int n, int dest) const {
        if (n == dest) return linkTo(n);
        if (neigh[n].pathVia[dest] == cfg.id) return 0;     // its way there is through me
        return linkTo(n) * ((float)neigh[n].path[dest] / 255.f) * 0.95f * (1.f - (float)neigh[n].load / 115.f);
    }
    float pathTo(uint8_t id, uint8_t* viaOut = nullptr) const {
        float best = 0; uint8_t via = 0;
        for (int n = 0; n < N; n++) {
            if (n + 1 == cfg.id) continue;
            float s = viaScore(n, id - 1);
            if (s > best) { best = s; via = (uint8_t)(n + 1); }
        }
        if (viaOut) *viaOut = via;
        return best;
    }
    /** Direct if the link is decent, else any of the near-best relays at random (shares load). 0: none. */
    uint8_t nextHop(uint8_t dest, uint16_t avoid) {
        float score[N] = {0}, best = 0;
        for (int n = 0; n < N; n++) {
            if (n + 1 == cfg.id || (avoid >> n & 1)) continue;
            score[n] = viaScore(n, dest - 1);
            if (score[n] > best) best = score[n];
        }
        if (best <= 0.02f) return 0;
        if (score[dest - 1] >= 0.3f) return dest;            // a relayed path costs twice the airtime
        int pick[N], k = 0;
        for (int n = 0; n < N; n++) if (score[n] >= best * 0.8f) pick[k++] = n;
        return (uint8_t)(pick[rnd(k)] + 1);
    }
    // a neighbour heard in the last 10 s is busy, not gone: demoting it under load only makes routes flap
    void demote(uint8_t id) { if (id && now - neigh[id - 1].last > 10000) neigh[id - 1].penalty *= 0.6f; }

    void hello(const Frame& f) {
        if (f.plen != 2 + 3 * N || f.snd != f.via) return;
        Neigh& x = neigh[f.via - 1];
        const uint8_t* p = f.payload;
        uint8_t gap = x.known ? (uint8_t)(p[0] - x.seq) : 1;
        if (gap == 0) return;
        if (!x.known || gap > 8) { x.window = 1; x.total = 1; x.penalty = 1; }
        else { x.window = (uint8_t)(x.window << gap | 1); x.total = (uint8_t)(x.total + gap > 8 ? 8 : x.total + gap); }
        x.known = true; x.seq = p[0]; x.at = now; x.load = p[1] > 100 ? 100 : p[1];
        x.heardMe = p[2 + cfg.id - 1];
        memcpy(x.hears, p + 2, N);
        memcpy(x.path, p + 2 + N, N);
        memcpy(x.pathVia, p + 2 + 2 * N, N);
        x.penalty += (1 - x.penalty) * 0.5f;
    }

    bool sendHello() {
        uint8_t p[2 + 3 * N] = {0};
        p[0] = helloSeq;
        int used = 0;
        for (auto& s : slots) used += s.state != FREE;
        int queue = used * 100 / SLOTS, spent = (int)(100 - tokens * 100 / cap);
        p[1] = (uint8_t)(queue > spent ? queue : spent);     // whichever is nearer its end
        for (int n = 0; n < N; n++) {
            p[2 + n] = (uint8_t)(heard(n) * 255);
            if (n + 1 == cfg.id) p[2 + N + n] = 255;
            else p[2 + N + n] = (uint8_t)(pathTo((uint8_t)(n + 1), &p[2 + 2 * N + n]) * 255);
        }
        Frame f = mine(HELLO, cfg.id, 0);
        f.payload = p; f.plen = sizeof p;
        uint8_t out[MAX_FRAME];
        if (!transmit(out, encode(f, cfg.key, out), FOR_CONTROL)) return false;
        helloSeq++;
        helloAt = now + cfg.helloMs - cfg.helloMs / 8 + (uint64_t)rnd((int)cfg.helloMs / 4 + 1);
        return true;
    }

    Frame mine(Type type, uint32_t snd, uint8_t next) {
        Frame f;
        f.type = type; f.via = cfg.id; f.next = next; f.snd = snd; f.rcv = next; f.time = unix_(); f.id = rnd64();
        return f;
    }

    // --- presence: admins announce themselves; other phones are asked for only when a message waits for them
    void floodPresence(uint8_t kind, uint32_t phone, bool admin) {
        uint8_t p[7] = {kind, cfg.id, (uint8_t)admin};
        put(p + 3, phone, 4);
        Frame f = mine(PRESENCE, cfg.id, 0);
        f.payload = p; f.plen = sizeof p; f.hop = 3;
        remember(f.id, 0, f.time + ttl(PRESENCE), PRESENCE);
        keep(f, FLOOD, false, 0);
    }
    bool announceAdmins() {
        adminAt = now + cfg.helloMs * 2 + (uint64_t)rnd((int)cfg.helloMs);
        int sent = 0;
        for (auto& d : dir)
            if (d.admin && d.relay == cfg.id && d.until > secs() && sent++ < 4) floodPresence(0, d.phone, true);
        return false;
    }
    void ask(uint32_t phone) {
        if (phone == ADMIN) return;
        Dir* d = entry(phone);
        if (d->asked && (uint16_t)(secs() - d->asked) < 4) return;
        d->asked = (uint16_t)secs();
        if (d->until <= secs()) { d->relay = 0; d->until = (uint32_t)((now + dirMs()) / 1000); }
        floodPresence(1, phone, false);
    }
    void presence(const Frame& f) {
        if (f.plen != 7 || wasSeen(f.id)) return;
        remember(f.id, 0, f.time + ttl(PRESENCE), PRESENCE);
        uint8_t kind = f.payload[0], origin = f.payload[1];
        uint32_t phone = (uint32_t)get(f.payload + 3, 4);
        if (origin < 1 || origin > N || origin == cfg.id || phone < 256 || phone == ADMIN) return;
        if (kind == 0) {
            if (!local(phone)) dirPut(phone, origin, f.payload[2] != 0, now + (f.payload[2] ? (uint64_t)cfg.helloMs * 8 : dirMs()), true);
            for (auto& s : slots)                            // whatever was waiting to learn this can go now
                if (s.state == PENDING && !s.tries && get(s.buf + 17, 4) == phone && s.due > now) s.due = now;
        } else if (!local(phone)) {
            Dir* d = entry(phone);                           // someone else just asked: wait for that answer too
            d->asked = (uint16_t)secs();
            if (d->until <= secs()) { d->relay = 0; d->until = (uint32_t)((now + dirMs()) / 1000); }
        } else {
            const Dir* d = find(phone);
            floodPresence(0, phone, d->admin);
            return;                                          // the answer is enough
        }
        // shortcut: plain flooding (every relay repeats once); add suppression if presence airtime matters
        if (f.hop > 1 && someoneMissed(f.via)) { Frame g = f; g.hop--; keep(g, FLOOD, false, f.via); }
    }

    /** Is there a relay in my range that probably did not hear [from]? Only then is repeating a presence frame useful. */
    bool someoneMissed(uint8_t from) const {
        for (int n = 0; n < N; n++)
            if (n + 1 != cfg.id && n + 1 != from && heard(n) > 0 && neigh[n].hears[from - 1] < 128) return true;
        return false;
    }

    // --- Bluetooth adverts
    bool sosAdvert(const uint8_t* b) {
        uint32_t phone = (uint32_t)get(b + 1, 4), t = unix_();
        if (!advTagged(cfg.key, b, 14) || phone < 256 || phone == ADMIN) { stats.bad++; return false; }
        // shortcut: 16-bit time, so a recording replayed 18.2 h later (+/- the TTL) passes; widen if adverts grow
        int age = (int16_t)(uint16_t)(t - (uint32_t)get(b + 5, 2));
        if (age > (int)ttl(SOS) || age < -120) { stats.stale++; return false; }
        const Dir* d = find(phone);
        phoneSeen(phone, d && d->relay == cfg.id && d->admin, now);
        Frame f;
        f.type = SOS; f.id = sosId(b, cfg.key); f.snd = phone; f.rcv = ADMIN; f.time = t - (uint32_t)age; f.home = cfg.id;
        f.hasPos = true;
        f.lat = (int32_t)((int64_t)(get(b + 7, 3) * 180000000ull / 0xFFFFFF) - 90000000);
        f.lon = (int32_t)((int64_t)(get(b + 10, 3) * 360000000ull / 0xFFFFFF) - 180000000);
        f.payload = b + 13; f.plen = 1;
        if (!data(f, true)) return false;                    // no room: no confirmation, the phone keeps shouting
        uint8_t c[CONFIRM] = {ADV_CONFIRM};
        memcpy(c + 1, b + 1, 6);
        advTag(cfg.key, c, 7);
        phones.deliver(phone, c, CONFIRM);
        return true;
    }

    bool presenceAdvert(const uint8_t* b) {
        uint32_t phone = (uint32_t)get(b + 1, 4), t = unix_(), at = (uint32_t)get(b + 5, 4);
        if (!advTagged(cfg.key, b, 10) || phone < 256 || phone == ADMIN) { stats.bad++; return false; }
        if (at > t + 120 || (uint64_t)t > (uint64_t)at + PRESENCE_OLD) { stats.stale++; return false; }
        phoneSeen(phone, b[9] & 1, now);
        return true;
    }

    /** A whole frame from a phone's advert. A TEXT or ACK that was taken, also a repeat, is confirmed to its sender. */
    bool advertFrame(const uint8_t* b, int len) {
        if (!onPhone(b, len, now)) return false;             // damaged, stale or no room
        uint8_t type = (b[0] >> 1) & 7;                      // the tag was checked: safe to read
        if (type == TEXT || type == ACK) {
            uint8_t c[FRAME_CONFIRM];
            encodeFrameConfirm(get(b + 5, 8), cfg.key, c);
            phones.deliver((uint32_t)get(b + 13, 4), c, FRAME_CONFIRM);
        }
        return true;
    }

    /** Pieces may come out of order, repeated or never; the frame's own tag is checked once it is whole. */
    bool piece(const uint8_t* b, int len) {
        uint32_t key = (uint32_t)get(b + 1, 4);
        int idx = b[5], count = b[6], n = len - 7;
        if (count < 1 || count > MAX_PIECES || idx >= count || (idx + 1 < count && n != PIECE)) { stats.bad++; return false; }
        Asm* a = &asms[0];
        for (auto& x : asms) {
            if (x.count == count && x.key == key) { a = &x; break; }
            if (x.touched < a->touched) a = &x;              // oldest makes room
        }
        if (a->count != count || a->key != key) *a = {key, 0, (uint8_t)count, 0, 0, {}};
        memcpy(a->buf + idx * PIECE, b + 7, (size_t)n);
        a->have |= (uint16_t)(1u << idx);
        a->touched = now;
        if (idx + 1 == count) a->lastLen = (uint8_t)n;
        if (a->have != (1u << count) - 1) return true;
        int total = (count - 1) * PIECE + a->lastLen;
        uint8_t whole[MAX_FRAME];
        memcpy(whole, a->buf, (size_t)total);
        a->have = 0;                                         // a bad or forged piece: start over with the repeats
        return advertFrame(whole, total);
    }

    // --- SOS, TEXT, ACK
    /** May spend the airtime kept back for emergencies: SOS and the ACK that stops its retries. */
    bool urgentFrame(const Frame& f) {
        if (f.type == SOS) return true;
        const Seen* x = f.type == ACK && f.plen == 8 ? wasSeen(get(f.payload, 8)) : nullptr;
        return x && x->type == SOS;
    }
    static int rank(uint8_t type) { return type == SOS ? 0 : type == ACK ? 1 : 2; }

    /** A free slot, or one taken from a lower class. SOS is never taken for anything. */
    Slot* alloc(uint8_t type) {
        Slot* victim = nullptr;
        for (auto& s : slots) {
            if (s.state == FREE) return &s;
            if (s.type != SOS && rank(s.type) > rank(type) && (!victim || rank(s.type) > rank(victim->type))) victim = &s;
        }
        if (!victim && type == SOS)                          // a waiting ACK can be re-made, the new SOS may not be
            for (auto& s : slots) if (s.type == ACK) { victim = &s; break; }
        if (victim) stats.evicted++;
        return victim;
    }

    Slot* keep(const Frame& f, State state, bool origin, uint8_t from) {
        Slot* s = alloc(f.type);
        if (!s) { stats.refused++; return nullptr; }
        uint8_t tmp[MAX_FRAME];
        int n = encode(f, cfg.key, tmp);
        if (!n) return nullptr;
        *s = {};
        memcpy(s->buf, tmp, (size_t)n);
        s->len = (uint8_t)n; s->type = f.type; s->state = state; s->origin = origin; s->from = from;
        s->urgent = urgentFrame(f);
        s->due = now + (state == FLOOD ? (uint64_t)rnd(f.type == SOS ? 300 : 800) : 0);
        return s;
    }

    void release(uint64_t acked) {
        for (auto& s : slots)
            if (s.state && s.type != ACK && s.type != PRESENCE && get(s.buf + 5, 8) == acked) s.state = FREE;
        for (int i = 0; i < CLIPS; i++)
            if (clips[i].used && clips[i].id == acked) {
                if (vtx.on && vtx.clip == i) endTx();
                if (vrx.on && vrx.clip == i) endRx();
                clips[i].used = false;
            }
    }

    void reply(uint8_t op, uint8_t to, uint64_t id, bool urgent, uint64_t bits = 0) {
        for (auto& r : replies)
            if (!r.on) { r = {true, op, to, id, urgent, bits}; return; }
    }
    bool sendLinkReply() {
        for (auto& r : replies) {
            if (!r.on) continue;
            uint8_t p[9] = {r.op};
            put(p + 1, r.bits, 8);
            Frame f = mine(LINK, cfg.id, r.to);
            f.id = r.id; f.payload = p; f.plen = r.op == HOPACK ? 1 : 9;
            uint8_t out[MAX_FRAME];
            r.on = false;                                    // lost or unaffordable: the peer asks again
            return transmit(out, encode(f, cfg.key, out), r.urgent ? FOR_SOS : FOR_CONTROL);
        }
        return false;
    }

    bool data(const Frame& f, bool fromPhone) {
        if (f.type == ACK && f.plen != 8) return false;
        bool forMeByLink = !fromPhone && f.next == cfg.id;
        Seen* old = wasSeen(f.id);
        if (old && f.attempt <= old->attempt) {
            stats.dup++;
            if (forMeByLink) hopAck(f);                      // our hop ack was lost
            return fromPhone;
        }
        uint32_t until = f.time + ttl(f.type);
        if (f.type == ACK) {
            uint64_t acked = get(f.payload, 8);
            release(acked);
            // the ACK of a text goes back batched with others; SOS and voice ACKs keep their own hop-acknowledged frame
            const Seen* x = fromPhone && !local(f.rcv) ? wasSeen(acked) : nullptr;
            uint8_t home = x && x->type == TEXT ? homeOf(f.rcv) : 0;
            if (home) { queueAck(acked, home); remember(f.id, f.attempt, until, f.type); return true; }
        }
        Slot* held = nullptr;
        for (auto& s : slots) if (s.state && s.type == f.type && get(s.buf + 5, 8) == f.id) held = &s;
        bool here = local(f.rcv);
        if (here && f.type == ACK) {
            uint8_t out[MAX_FRAME];
            phones.deliver(f.rcv, out, encode(f, cfg.key, out));
        } else if (held) {
            held->origin |= fromPhone;
        } else {
            if (!here && f.hop == 0) return false;
            Frame g = f;
            if (!fromPhone && g.hop) g.hop--;
            bool flood = !here && !fromPhone && f.next == 0;
            Slot* s = keep(g, here ? PENDING : flood ? FLOOD : PENDING, fromPhone, f.via);
            if (!s) return false;                            // no hop ack: the sender keeps it
        }
        remember(f.id, f.attempt, until, f.type);
        if (forMeByLink) hopAck(f);
        return true;
    }

    void hopAck(const Frame& f) {
        if (f.type != TEXT) { reply(HOPACK, f.via, f.id, urgentFrame(f)); return; }
        HAck* v = nullptr;
        for (auto& h : hacks) {
            if (h.due && h.id == f.id) return;
            if (!h.due && !v) v = &h;
        }
        if (v) *v = {f.id, now + HACK_WAIT};
        else reply(HOPACK, f.via, f.id, false);
    }
    void noHopAck(uint64_t id) { for (auto& h : hacks) if (h.id == id) h.due = 0; }

    static int turn(const Slot& s) { return s.urgent ? 0 : s.type == ACK ? 1 : 2; }
    bool urgentWaiting() const {
        for (auto& s : slots)
            if ((s.state == PENDING || s.state == FLOOD) && s.urgent && s.due <= now) return true;
        return false;
    }

    /** Sends (or delivers) the most overdue slot of turn [r]. True if the radio was used. */
    bool sendDue(int r) {
        Slot* s = nullptr;
        for (auto& x : slots)
            if (x.state && turn(x) == r && x.due <= now && (!s || x.due < s->due)) s = &x;
        if (!s) return false;
        // no airtime: wait without decoding (and without using up retries), unless it only goes to a local phone
        if (!affords(airtimeUs(FSK, s->len), floorOf(*s)) && (s->state == FLOOD || !local((uint32_t)get(s->buf + 17, 4)))) {
            s->due = now + 1000 + (uint64_t)rnd(1000);
            return false;
        }
        Frame f;
        if (!decode(s->buf, s->len, cfg.key, f)) { s->state = FREE; return false; }
        if (s->state == FLOOD) {
            if (!sendStored(*s, 0)) return defer(*s);
            flooded(*s);
            return true;
        }
        if (local(f.rcv)) {
            uint8_t out[MAX_FRAME];
            phones.deliver(f.rcv, out, encode(f, cfg.key, out));
            if (s->type == ACK) s->state = FREE;
            else { s->state = DELIVERING; s->due = now + 5000; }
            return false;
        }
        if (s->state == WAIT_E2E) {                          // no end-to-end ACK: try again as a new attempt
            if (f.attempt < 15) f.attempt++;
            s->len = (uint8_t)encode(f, cfg.key, s->buf);
            remember(f.id, f.attempt, f.time + ttl(f.type), f.type);
            s->tries = 0; s->failed = 0;
        } else if (s->state == WAIT_HOP && s->tries >= 3) {
            demote(s->hopTo);
            if (s->hopTo) s->failed |= (uint16_t)(1u << (s->hopTo - 1));
            s->tries = 0;
        }
        s->state = PENDING;
        // SOS is always shouted: every relay that hears it repeats it once, so it takes all paths and waits for no hop ACK
        uint8_t dest = s->type == SOS ? 0 : homeOf(f.rcv);
        uint8_t hop = dest ? nextHop(dest, (uint16_t)(s->failed | (s->from && s->from != dest ? 1u << (s->from - 1) : 0))) : 0;
        if (!hop) {
            if (s->urgent) {                                 // SOS, or no known way for its ACK: shout
                if (!sendStored(*s, 0)) return defer(*s);
                s->failed = 0;
                flooded(*s);
                return true;
            }
            if (!dest) ask(f.rcv);
            s->failed = 0;
            // asking is a flood: less often each time nobody answers (an answer wakes the slot at once)
            s->due = now + ((dest ? 5000ull : 4000ull << (s->asks < 3 ? s->asks++ : 3))) + (uint64_t)rnd(2000);
            return false;
        }
        if (s->tries && s->hopTo != hop) s->tries = 0;
        if (!sendStored(*s, hop)) return defer(*s);
        stats.forwarded++;
        if (s->type == TEXT) noHopAck(f.id);
        s->hopTo = hop; s->tries++; s->state = WAIT_HOP;
        // the ack must get its turn: our airtime, theirs, and a random slice so hidden relays stop colliding.
        // A text waits longer: a next hop busy sending answers late, and a needless repeat costs more than the wait.
        s->due = now + 2 * airtimeUs(FSK, s->len) / 1000 + (s->type == TEXT ? 4000 : 300) + (uint64_t)rnd(400 * s->tries);
        return true;
    }
    bool defer(Slot& s) { s.due = now + 20 + (uint64_t)rnd(200); return false; }   // channel busy or no airtime
    void flooded(Slot& s) {
        if (!s.origin) s.state = FREE;
        else if (s.type == SOS && ++s.tries <= SOS_SHOUTS) { s.state = PENDING; s.due = now + 300 + (uint64_t)rnd(300 * s.tries); }
        else awaitE2e(s);
    }
    void awaitE2e(Slot& s) { s.state = WAIT_E2E; s.due = now + e2eWait(s.type, s.buf[1] >> 4); }
    static constexpr int SOS_SHOUTS = 5;
    // doubles every attempt; scaled with the hello interval, which follows the airtime budget
    uint64_t e2eWait(uint8_t type, uint8_t attempt) {
        // SOS: quick at first; capped late, so that the 15 attempts still span the whole TTL
        if (type == SOS) return (2000ull << (attempt > 6 ? 6 : attempt)) + (uint32_t)rnd(800);
        // a text at least 4 min: sooner, the relays on the way often still hold it and the repeat only adds load
        uint64_t base = type == TEXT && cfg.helloMs < 240000 ? 240000 : cfg.helloMs;
        return (base << (attempt > 3 ? 3 : attempt)) + (uint32_t)rnd(5000);
    }

    void hopAcked(uint8_t from, uint64_t id) {
        for (auto& s : slots) {
            if (!(s.state == WAIT_HOP || (s.state == PENDING && s.tries)) || s.hopTo != from || get(s.buf + 5, 8) != id) continue;
            neigh[from - 1].penalty += (1 - neigh[from - 1].penalty) * 0.5f;
            if (s.origin && s.type != ACK) {
                s.state = WAIT_E2E;
                s.due = now + e2eWait(s.type, s.buf[1] >> 4);
            } else {
                s.state = FREE;
            }
        }
    }

    // --- end-to-end ACKs of texts: one frame carries many (next hop, home relay, id); everyone who hears it lets go
    void queueAck(uint64_t id, uint8_t home) {
        TAck* v = &tacks[0];
        for (auto& a : tacks) {
            if (a.id == id && a.born) { if (now - a.born < 30000) return; v = &a; break; }   // the second copy
            if ((a.left != 0) < (v->left != 0) || ((a.left != 0) == (v->left != 0) && a.born < v->born)) v = &a;
        }
        *v = {id, now, now + HACK_WAIT, home, ACK_COPIES, 0};
    }
    /** One frame: [ACKS, k, k hop-ACKed ids, then (next hop, home relay, id) end-to-end ACKs]. */
    bool sendAcks() {
        bool due = false;
        for (auto& a : tacks) due = due || (a.left && a.due <= now);
        for (auto& h : hacks) due = due || (h.due && h.due <= now);
        if (!due) return false;
        uint8_t p[MAX_PAYLOAD] = {ACKS};
        TAck* in[MAX_PAYLOAD / 10];
        HAck* hin[HACKS];
        int n = 2, k = 0, h = 0;
        for (auto& a : hacks) {
            if (!a.due) continue;
            bool e2e = false;                                 // an end-to-end ACK of the same text says it too
            for (auto& t : tacks) e2e = e2e || (t.left && t.id == a.id);
            if (e2e) { a.due = 0; continue; }
            if (n + 8 > MAX_PAYLOAD) break;
            put(p + n, a.id, 8);
            n += 8; hin[h++] = &a;
        }
        p[1] = (uint8_t)h;
        for (auto& a : tacks) {
            if (!a.left || (a.left < ACK_COPIES && a.due > now + ACK_WAIT / 4) || n + 10 > MAX_PAYLOAD) continue;
            if (now - a.born > 900000) { a.left = 0; continue; }
            uint8_t hop = nextHop(a.home, 0);
            if (!hop) { a.due = now + 2000; continue; }
            p[n] = hop; p[n + 1] = a.home; put(p + n + 2, a.id, 8);
            n += 10; in[k++] = &a;
        }
        if (!k && !h) return false;
        Frame f = mine(LINK, cfg.id, 0);
        f.payload = p; f.plen = n;
        uint8_t out[MAX_FRAME];
        if (!transmit(out, encode(f, cfg.key, out), FOR_CONTROL)) return false;
        for (int i = 0; i < k; i++) { in[i]->hop = p[2 + 8 * h + 10 * i]; in[i]->left--; in[i]->due = now + ACK_WAIT; }
        for (int i = 0; i < h; i++) hin[i]->due = 0;
        return true;
    }
    void acks(const Frame& f) {
        if (f.snd != f.via || f.plen < 2) return;
        const int h = f.payload[1];
        if (2 + 8 * h > f.plen || (f.plen - 2 - 8 * h) % 10) return;
        for (int i = 0; i < h; i++) hopAcked(f.via, get(f.payload + 2 + 8 * i, 8));
        for (const uint8_t* p = f.payload + 2 + 8 * h; p < f.payload + f.plen; p += 10) {
            uint8_t next = p[0], home = p[1];
            uint64_t id = get(p + 2, 8);
            if (home < 1 || home > N) continue;
            if (home == cfg.id)
                for (auto& s : slots) {
                    Frame t, a;
                    if (!s.state || s.type != TEXT || !s.origin || get(s.buf + 5, 8) != id || !decode(s.buf, s.len, cfg.key, t)) continue;
                    uint8_t pl[8], out[MAX_FRAME];
                    put(pl, id, 8);
                    a.type = ACK; a.id = rnd64(); a.snd = t.rcv; a.rcv = t.snd; a.time = unix_(); a.payload = pl; a.plen = 8;
                    if (local(a.rcv)) phones.deliver(a.rcv, out, encode(a, cfg.key, out));
                }
            release(id);
            if (next != cfg.id)                              // the relay we gave it to is passing it on
                for (auto& a : tacks)
                    if (a.id == id && a.hop == f.via) a.left = 0;
            if (next == cfg.id && home != cfg.id) queueAck(id, home);
        }
    }

    // --- voice: whole clips move one hop at a time (custody): offer, ready, fragments, poll, status
    static uint64_t full(uint8_t count) { return count >= 64 ? ~0ull : (1ull << count) - 1; }
    static_assert(MAX_FRAGS <= 64, "the missing-piece bitmap is 64 bits");

    Clip* clipFor(uint64_t id) {
        for (auto& c : clips) if (c.used && c.id == id) return &c;
        return nullptr;
    }
    Clip* newClip(uint64_t id) {
        Clip* v = nullptr;
        for (int i = 0; i < CLIPS; i++) {
            Clip& c = clips[i];
            if (!c.used) { v = &c; break; }
            // only abandoned half-clips and already delivered ones make room
            bool idle = (!c.complete && now - c.touched > 30000) || c.state == DELIVERING;
            if (idle && !(vtx.on && vtx.clip == i) && !(vrx.on && vrx.clip == i)) v = &c;
        }
        if (!v) { stats.refused++; return nullptr; }
        *v = {};
        v->used = true; v->id = id; v->touched = now; v->state = PENDING;
        return v;
    }

    bool fragment(const Frame& f, bool fromPhone) {
        if (f.plen < 3) return false;
        uint8_t idx = f.payload[0], count = f.payload[1];
        int n = f.plen - 2;
        if (count == 0 || count > MAX_FRAGS || idx >= count || n > FRAG_DATA || (idx + 1 < count && n != FRAG_DATA) ||
            idx * FRAG_DATA + n > MAX_CLIP) { stats.bad++; return false; }
        Seen* old = wasSeen(f.id);
        if (old && f.attempt <= old->attempt) { stats.dup++; return fromPhone; }
        Clip* c = fromPhone ? clipFor(f.id) : &clips[vrx.clip];
        if (!c) { c = newClip(f.id); if (!c) return false; }
        if (c->id != f.id || c->complete) return false;
        if (c->count == 0) {
            c->count = count; c->snd = f.snd; c->rcv = f.rcv; c->time = f.time; c->attempt = f.attempt;
            c->hop = f.hop; c->home = f.home;
        }
        if (c->count != count || c->snd != f.snd || c->rcv != f.rcv) return false;
        memcpy(c->data + idx * FRAG_DATA, f.payload + 2, (size_t)n);
        c->have |= 1ull << idx;
        c->touched = now;
        if (idx + 1 == count) c->lastLen = (uint16_t)n;
        if (!fromPhone) vrx.deadline = now + 400;
        if (c->have == full(count)) {
            c->complete = true; c->origin = fromPhone; c->from = fromPhone ? 0 : f.via;
            c->len = (uint16_t)((count - 1) * FRAG_DATA + c->lastLen);
            c->due = now; c->state = PENDING;
            remember(c->id, c->attempt, c->time + ttl(VOICE), VOICE);
        }
        return true;
    }

    int fragFrame(const Clip& c, int i, uint8_t next, uint8_t out[MAX_FRAME]) {
        uint8_t p[MAX_PAYLOAD];
        int n = i + 1 == c.count ? c.len - i * FRAG_DATA : FRAG_DATA;
        p[0] = (uint8_t)i; p[1] = c.count;
        memcpy(p + 2, c.data + i * FRAG_DATA, (size_t)n);
        Frame f;
        f.type = VOICE; f.attempt = c.attempt; f.hop = c.hop; f.via = cfg.id; f.next = next; f.home = c.home;
        f.id = c.id; f.snd = c.snd; f.rcv = c.rcv; f.time = c.time; f.payload = p; f.plen = n + 2;
        return encode(f, cfg.key, out);
    }

    void deliverClip(Clip& c) {
        uint8_t out[MAX_FRAME];
        for (int i = 0; i < c.count; i++) phones.deliver(c.rcv, out, fragFrame(c, i, 0, out));
        c.state = DELIVERING;
        c.due = now + 10000;
    }

    /** Picks a waiting clip and announces it to the next hop. */
    void offer() {
        for (int i = 0; i < CLIPS; i++) {
            Clip& c = clips[i];
            if (!c.used || !c.complete || c.due > now) continue;
            if (local(c.rcv)) { deliverClip(c); continue; }
            if (c.state == WAIT_E2E) {
                if (c.attempt < 15) c.attempt++;
                remember(c.id, c.attempt, c.time + ttl(VOICE), VOICE);
                c.state = PENDING; c.tries = 0; c.failed = 0;
            }
            c.state = PENDING;
            uint8_t dest = homeOf(c.rcv);
            uint8_t hop = dest ? nextHop(dest, (uint16_t)(c.failed | (c.from && c.from != dest ? 1u << (c.from - 1) : 0))) : 0;
            if (hop && c.hopTo && c.hopTo != hop && !(c.failed >> (c.hopTo - 1) & 1) && viaScore(c.hopTo - 1, dest - 1) > 0.1f) hop = c.hopTo;
            if (!hop || c.hop == 0) {
                if (!dest) ask(c.rcv);
                c.failed = 0; c.due = now + 5000 + (uint64_t)rnd(2000);
                continue;
            }
            // start only with airtime for a useful piece of the burst
            uint32_t part = airtimeUs(FSK, MAX_FRAME) * (uint32_t)(c.count < 8 ? c.count : 8);      // the rest may follow in a later burst
            uint8_t p[9] = {OFFER};
            put(p + 1, (uint64_t)c.count | (uint64_t)c.attempt << 8, 8);
            Frame f = mine(LINK, cfg.id, hop);
            f.id = c.id; f.payload = p; f.plen = 9;
            uint8_t out[MAX_FRAME];
            int n = encode(f, cfg.key, out);
            if (!affords(part + airtimeUs(FSK, n), FOR_VOICE) || !transmit(out, n, FOR_VOICE)) { c.due = now + 500 + (uint64_t)rnd(1000); continue; }
            c.hopTo = hop;
            vtx = {true, OFFERED, (uint8_t)i, hop, 0, 0, full(c.count), now + 700 + (uint64_t)rnd(400)};
            return;
        }
    }

    void endTx() { vtx.on = false; }
    void endRx() { vrx.on = false; }

    /** The next hop has the whole clip: it is theirs now (the origin waits for the end-to-end ACK). */
    void handedOver(Clip& c) {
        if (c.origin) { c.state = WAIT_E2E; c.due = now + e2eWait(VOICE, c.attempt) + 100000; }
        else c.used = false;
    }
    void clipPassed() {
        handedOver(clips[vtx.clip]);
        endTx();
    }
    /** Our next hop offering the clip onward proves it got all of it, even if every STATUS to us was lost. */
    void overheard(const Frame& f) {
        if (f.plen != 9 || f.snd != f.via || f.payload[0] != OFFER) return;
        Clip* c = clipFor(f.id);
        if (!c || !c->complete || c->state != PENDING || c->hopTo != f.via) return;
        if (vtx.on && &clips[vtx.clip] == c) clipPassed();
        else handedOver(*c);
    }
    void clipFailed(uint64_t wait) {
        Clip& c = clips[vtx.clip];
        if (++c.tries >= 8) { c.failed |= (uint16_t)(1u << (vtx.peer - 1)); c.tries = 0; }
        c.due = now + wait + (uint64_t)rnd(1500);
        endTx();
    }

    void burst() {
        Clip& c = clips[vtx.clip];
        if (vtx.phase != SENDING) return;
        for (auto& s : slots)                                // an SOS does not wait for a voice clip
            if (s.state && s.type == SOS && s.state != WAIT_E2E && s.state != DELIVERING && s.due <= now) {
                c.due = now + 1000; endTx(); return;
            }
        uint8_t out[MAX_FRAME];
        if (vtx.missing && !affords(airtimeUs(FSK, MAX_FRAME), FOR_VOICE)) { vtx.missing = 0; vtx.rounds = 7; }   // poll and stop
        if (vtx.missing) {
            int i = __builtin_ctzll(vtx.missing);
            if (!transmit(out, fragFrame(c, i, vtx.peer, out), FOR_VOICE)) { c.due = now + 2000; endTx(); return; }   // receiver keeps what it has
            vtx.missing &= vtx.missing - 1;
            stats.frags++;
            return;
        }
        uint8_t p[9] = {POLL};
        Frame f = mine(LINK, cfg.id, vtx.peer);
        f.id = c.id; f.payload = p; f.plen = 9;
        if (!transmit(out, encode(f, cfg.key, out), FOR_CONTROL)) { c.due = now + 2000; endTx(); return; }
        vtx.phase = POLLED;
        vtx.deadline = now + 150;
    }

    void link(const Frame& f) {
        if (f.plen < 1 || f.snd != f.via) return;
        uint8_t op = f.payload[0];
        if (op == HOPACK) { hopAcked(f.via, f.id); return; }
        if (f.plen != 9) return;
        uint64_t bits = get(f.payload + 1, 8);
        bool ours = vtx.on && vtx.peer == f.via && clips[vtx.clip].id == f.id;
        if (op == OFFER) {
            uint8_t count = (uint8_t)bits, attempt = (uint8_t)(bits >> 8);
            if (vtx.on && vtx.phase != OFFERED) return;
            if (count == 0 || count > MAX_FRAGS) return;
            Clip* c = clipFor(f.id);
            Seen* old = wasSeen(f.id);
            if ((old && attempt <= old->attempt) || (c && c->complete && attempt <= c->attempt)) {
                reply(STATUS, f.via, f.id, false, full(count));                 // already have it
                return;
            }
            if (vtx.on) { clips[vtx.clip].due = now + 500 + (uint64_t)rnd(1000); vtx.on = false; }   // two offers crossed
            if (vrx.on && !(vrx.peer == f.via && clips[vrx.clip].id == f.id)) return;
            if (c && c->complete) { c->used = false; c = nullptr; }
            if (!c) c = newClip(f.id);
            if (!c) return;
            reply(READY, f.via, f.id, false, c->have);
            vrx = {true, (uint8_t)(c - clips), f.via, now + 900};
        } else if (op == POLL) {
            if (!vrx.on || vrx.peer != f.via || clips[vrx.clip].id != f.id) return;
            Clip& c = clips[vrx.clip];
            reply(STATUS, f.via, f.id, false, c.have);
            vrx.deadline = now + (c.complete ? 200 : 600);
        } else if (op == READY && ours && vtx.phase == OFFERED) {
            vtx.phase = SENDING;
            vtx.missing = full(clips[vtx.clip].count) & ~bits;
        } else if (op == STATUS && ours) {
            vtx.missing = full(clips[vtx.clip].count) & ~bits;
            if (!vtx.missing) { clipPassed(); return; }
            vtx.polls = 0;
            if (vtx.rounds > 6) { clips[vtx.clip].due = now + 3000 + (uint64_t)rnd(3000); endTx(); return; }   // later, same hop
            vtx.rounds++;
            vtx.phase = SENDING;
        }
    }

    // --- timeouts and expiry
    void timers() {
        uint32_t t = unix_();
        if (vrx.on && now > vrx.deadline) endRx();
        if (vtx.on && now > vtx.deadline && vtx.phase == OFFERED) { if (clips[vtx.clip].tries >= 4) demote(vtx.peer); clipFailed(500); }   // a few lost offers are just loss
        if (vtx.on && vtx.phase == POLLED && now > vtx.deadline) {
            if (++vtx.polls < 6) vtx.phase = SENDING;        // missing is empty: polls again
            else clipFailed(1000);
        }
        if (t == expired) return;                            // lifetimes are whole seconds: one sweep a second is enough
        expired = t;
        for (auto& s : slots)
            if (s.state && (uint64_t)t > get(s.buf + 21, 4) + ttl(s.type)) s.state = FREE;
        for (int i = 0; i < CLIPS; i++) {
            Clip& c = clips[i];
            if (c.used && !c.complete && now - c.touched > 600000 && !(vrx.on && vrx.clip == i)) c.used = false;
            if (c.used && c.count && (uint64_t)t > (uint64_t)c.time + ttl(VOICE)) {
                if (vtx.on && vtx.clip == i) endTx();
                if (vrx.on && vrx.clip == i) endRx();
                c.used = false;
            }
        }
    }
};
static_assert(sizeof(Relay) <= 215 * 1024, "the tables must fit an ESP32-S3/C3");

}  // namespace relay
