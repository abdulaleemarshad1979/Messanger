// Host tests: fake radio (hearing map, listen mode, collisions, loss, airtime), fake phones, plain asserts.
#include "../core/relay.h"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <map>
#include <set>
#include <memory>
#include <random>
#include <string>
#include <sys/wait.h>
#include <unistd.h>
#include <vector>
using namespace relay;

static const uint8_t KEY[32] = {'t', 'e', 's', 't'};
constexpr uint32_t EPOCH = 1'800'000'000;
constexpr int STEP = 5;   // ms
constexpr uint32_t ADMIN_PHONE = 999;

// The real Pushkar map (ids 1..10): LoRa reach 5,5,5,9,9,9,6,6,6,6; FSK 5,5,5,7,8,9,6,6,5,4 (sim/out/pushkar.json).
static bool hears(Mode m, int a, int b) {
    if (a > b) std::swap(a, b);
    if (a <= 3 && b >= 7) return false;
    return !(m == FSK && ((a == 4 && b >= 9) || (a == 5 && b == 10)));
}

struct Sim;
struct FakeRadio : Radio {
    Sim* sim; int id; Mode mode = LORA; uint64_t since = 0, txEnd = 0;
    bool busy() override;
    void send(Mode m, const uint8_t* b, int n) override;
    void listen(Mode m) override;
};
struct Tx { int from; Mode mode; uint64_t start, end; std::vector<uint8_t> bytes; bool done = false; };
struct FakePhone {
    uint32_t id; int relay; bool admin;
    struct Part { uint64_t have = 0; uint8_t data[MAX_CLIP + FRAG_DATA]; };
    std::map<uint64_t, Part> parts;
    std::map<uint64_t, uint64_t> ackedAt;
    int confirms = 0;
};
struct FakePhones : Phones { Sim* sim; int relayId; void deliver(uint32_t to, const uint8_t* b, int n) override; };

struct Msg { uint8_t type; uint32_t from, to; uint64_t at, got = 0, ack = 0; int originRelay; std::vector<uint8_t> body; };

struct Sim {
    uint64_t now = 0;
    double loss = 0;
    std::mt19937 rng;
    FakeRadio radios[N];
    FakePhones ports[N];
    std::unique_ptr<Relay> relays[N];
    bool dead[N] = {false};
    std::vector<Tx> air;
    std::vector<std::pair<uint64_t, uint32_t>> txLog[N];   // start ms, airtime us
    std::vector<FakePhone> phones;
    std::map<uint64_t, Msg> msgs;
    std::vector<std::pair<uint64_t, std::pair<int, std::vector<uint8_t>>>> later;   // phone -> relay writes
    double duty;
    // ledger (measurement only): airtime by frame kind and relay, fate of frames at their next hop
    enum Kind { K_TEXT, K_TEXTAGAIN, K_HOPACK, K_E2E, K_SEARCH, K_HELLO, K_SOS, K_RETRY, KINDS };
    uint64_t countFrom = ~0ull, air_us[KINDS][N] = {}, frames[KINDS] = {};
    std::set<std::pair<uint64_t, uint32_t>> sentBefore;
    uint64_t rxOk = 0, rxClash = 0, rxLoss = 0, rxDeaf = 0, trace = 0;
    void ledger(int from, const uint8_t* b, int n) {
        Frame f;
        if (now < countFrom || !decode(b, n, KEY, f)) return;
        int k = f.type == TEXT ? (f.attempt ? K_RETRY : !sentBefore.insert({f.id, (uint32_t)(from << 8 | f.next)}).second ? K_TEXTAGAIN : K_TEXT)
              : f.type == ACK ? K_E2E : f.type == HELLO ? K_HELLO : f.type == PRESENCE ? K_SEARCH : f.type == SOS ? K_SOS
              : f.type == LINK && f.plen == 1 ? K_HOPACK : f.type == LINK && f.payload[0] == 5 ? K_E2E : K_RETRY;
        air_us[k][from - 1] += airtimeUs(FSK, n); frames[k]++;
    }

    Sim(uint32_t seed, double loss_, double duty_) : loss(loss_), rng(seed), duty(duty_) {
        for (int i = 0; i < N; i++) {
            radios[i].sim = this; radios[i].id = i + 1;
            ports[i].sim = this; ports[i].relayId = i + 1;
            Config c{};
            c.id = (uint8_t)(i + 1); memcpy(c.key, KEY, 32); c.duty = duty; c.seed = seed * 101 + (uint32_t)i;
            c.helloMs = duty < 0.05 ? 120000 : 15000; c.epoch = EPOCH;
            relays[i] = std::make_unique<Relay>(c, radios[i], ports[i]);
        }
    }
    int rnd(int n) { return (int)(rng() % (uint32_t)n); }
    double uni() { return (double)rng() / 4294967296.0; }
    std::map<uint32_t, size_t> at;                          // phone id -> index: a crowd makes linear search slow
    std::vector<size_t> admins;
    void addPhone(uint32_t id, int relay, bool admin = false) {
        at.emplace(id, phones.size());
        if (admin) admins.push_back(phones.size());
        phones.push_back({id, relay, admin, {}, {}, 0});
    }
    void population() {
        for (int r = 1; r <= N; r++)
            for (int k = 0; k < 3; k++) addPhone((uint32_t)(1000 + r * 10 + k), r);
        addPhone(ADMIN_PHONE, 9, true);
    }
    FakePhone* phone(uint32_t id) { auto i = at.find(id); return i == at.end() ? nullptr : &phones[i->second]; }

    std::vector<uint8_t> frame(uint8_t type, uint64_t id, uint32_t snd, uint32_t rcv, const std::vector<uint8_t>& payload, bool pos = false) {
        Frame f;
        f.type = type; f.id = id; f.snd = snd; f.rcv = rcv; f.time = EPOCH + (uint32_t)(now / 1000);
        f.payload = payload.data(); f.plen = (int)payload.size(); f.hasPos = pos; f.lat = 17003286; f.lon = 81766957;
        uint8_t out[MAX_FRAME];
        int n = encode(f, KEY, out);
        assert(n);
        return {out, out + n};
    }
    void write(int relay, const std::vector<uint8_t>& b) {
        if (!dead[relay - 1]) relays[relay - 1]->onPhone(b.data(), (int)b.size(), now);
    }
    uint64_t newId() { return (uint64_t)rng() << 32 | rng(); }

    uint64_t send(uint8_t type, uint32_t from, uint32_t to, int size = 60) {
        uint64_t id = newId();
        FakePhone* p = phone(from);
        Msg m{type, from, to, now, 0, 0, p->relay, std::vector<uint8_t>((size_t)size)};
        for (auto& b : m.body) b = (uint8_t)rng();
        if (type == VOICE) {
            int count = (size + FRAG_DATA - 1) / FRAG_DATA;
            for (int i = 0; i < count; i++) {
                std::vector<uint8_t> pl{(uint8_t)i, (uint8_t)count};
                pl.insert(pl.end(), m.body.begin() + i * FRAG_DATA, m.body.begin() + std::min(size, (i + 1) * FRAG_DATA));
                write(p->relay, frame(VOICE, id, from, to, pl));
            }
        } else {
            write(p->relay, frame(type, id, from, to, m.body, true));
        }
        msgs.emplace(id, std::move(m));
        return id;
    }

    void arrive(FakePhone& p, uint64_t id, const Frame& f, const uint8_t* body, size_t len) {
        auto it = msgs.find(id);
        assert(it != msgs.end());
        Msg& m = it->second;
        assert(m.type == f.type && m.from == f.snd);
        assert(len >= m.body.size() && memcmp(body, m.body.data(), m.body.size()) == 0);
        if (!m.got) m.got = now;
        if (p.ackedAt.count(id) && now - p.ackedAt[id] < 3000) return;
        p.ackedAt[id] = now;
        std::vector<uint8_t> pl(8);
        put(pl.data(), id, 8);
        later.push_back({now + 100, {p.relay, frame(ACK, newId(), p.id, m.from, pl)}});
    }
    void deliver(int relayId, uint32_t to, const uint8_t* b, int n) {
        if (n == FRAME_CONFIRM && b[0] == ADV_FRAME_CONFIRM) return;            // checked in testBluetoothFrames
        if (n == CONFIRM && b[0] == ADV_CONFIRM) {
            for (auto& p : phones) if (p.id == to) p.confirms++;
            return;
        }
        Frame f;
        assert(decode(b, n, KEY, f));
        std::vector<size_t> who;
        if (to == ADMIN) who = admins;
        else if (at.count(to)) who = {at[to]};
        for (size_t w : who) {
            FakePhone& p = phones[w];
            if (p.relay != relayId) continue;
            if (f.type == ACK) {
                auto it = msgs.find(get(f.payload, 8));
                if (it != msgs.end() && !it->second.ack) it->second.ack = now;
            } else if (f.type == VOICE) {
                auto& part = p.parts[f.id];
                int idx = f.payload[0], count = f.payload[1];
                memcpy(part.data + idx * FRAG_DATA, f.payload + 2, (size_t)f.plen - 2);
                part.have |= 1ull << idx;
                if (part.have == (1ull << count) - 1) { arrive(p, f.id, f, part.data, sizeof part.data); part.have = 0; }
            } else {
                arrive(p, f.id, f, f.payload, (size_t)f.plen);
            }
            return;
        }
    }

    void step() {
        now += STEP;
        for (size_t i = 0; i < air.size(); i++) {
            if (air[i].done || air[i].end > now) continue;
            air[i].done = true;
            Tx t = air[i];
            Frame tf;
            const bool known = decode(t.bytes.data(), (int)t.bytes.size(), KEY, tf);
            for (int r = 1; r <= N; r++) {
                FakeRadio& x = radios[r - 1];
                if (r == t.from || dead[r - 1] || !hears(t.mode, t.from, r)) continue;
                const bool meant = known && tf.next == r, traced = trace && known && tf.id == trace;
                if (x.mode != t.mode || x.since > t.start || x.txEnd > t.start) { rxDeaf += meant; if (traced) printf("  %llu %d->%d deaf\n", (unsigned long long)now, t.from, r); continue; }
                bool clash = false;                        // any other audible signal overlapping: both lost
                for (size_t j = 0; j < air.size() && !clash; j++)
                    clash = j != i && air[j].start < t.end && air[j].end > t.start && air[j].mode == t.mode &&
                            (air[j].from == r || hears(t.mode, air[j].from, r));
                bool lost = !clash && uni() < loss;
                if (now >= countFrom && meant) { rxClash += clash; rxLoss += lost; rxOk += !clash && !lost; }
                if (traced) printf("  %llu %d->%d next=%d %s\n", (unsigned long long)now, t.from, r, tf.next, clash ? "clash" : lost ? "lost" : "rx");
                if (clash || lost) continue;
                relays[r - 1]->onRadio(t.bytes.data(), (int)t.bytes.size(), now);
            }
        }
        if (air.size() > 64)
            air.erase(std::remove_if(air.begin(), air.end(), [&](const Tx& t) { return t.done && t.end + 2000 < now; }), air.end());
        for (size_t i = 0; i < later.size();)
            if (later[i].first <= now) { auto e = later[i].second; later.erase(later.begin() + (long)i); write(e.first, e.second); }
            else i++;
        if (now % 20000 == 0 || now == STEP)
            for (auto& p : phones) if (!dead[p.relay - 1]) relays[p.relay - 1]->phoneSeen(p.id, p.admin, now);
        for (int i = 0; i < N; i++) if (!dead[i]) relays[i]->tick(now);
    }
    void run(uint64_t ms) { for (uint64_t end = now + ms; now < end;) step(); }

    /** Largest share of the legal budget any relay used in any one-hour window. Measured on the air, not from the core. */
    double worstDuty() {
        double worst = 0;
        for (auto& log : txLog) {
            uint64_t sum = 0;
            for (size_t i = 0, j = 0; i < log.size(); i++) {
                sum += log[i].second;
                while (log[i].first - log[j].first >= 3600000) sum -= log[j++].second;
                worst = std::max(worst, (double)sum / (duty * 3600e6));
            }
        }
        return worst;
    }
};
bool FakeRadio::busy() {
    if (txEnd > sim->now) return true;
    for (auto& t : sim->air)
        if (t.start < sim->now && t.end > sim->now && t.mode == mode && hears(mode, t.from, id)) return true;
    return false;
}
void FakeRadio::send(Mode m, const uint8_t* b, int n) {
    assert(txEnd <= sim->now && n > 0 && n <= MAX_FRAME);
    uint32_t us = airtimeUs(m, n);
    txEnd = sim->now + (us + 999) / 1000;
    sim->ledger(id, b, n);
    sim->air.push_back({id, m, sim->now, txEnd, {b, b + n}});
    sim->txLog[id - 1].push_back({sim->now, us});
}
void FakeRadio::listen(Mode m) { if (m != mode) { mode = m; since = std::max(sim->now, txEnd); } }
void FakePhones::deliver(uint32_t to, const uint8_t* b, int n) { sim->deliver(relayId, to, b, n); }

// ---------------------------------------------------------------- statistics
struct Result { int sent = 0, got = 0, acked = 0; double p50 = 0, p95 = 0, max = 0; };
template <class Keep> static Result result(Sim& s, uint8_t type, Keep keep) {
    Result r;
    std::vector<double> d;
    for (auto& [id, m] : s.msgs) {
        if (m.type != type || !keep(m)) continue;
        r.sent++; r.got += m.got != 0; r.acked += m.ack != 0;
        if (m.got) d.push_back((double)(m.got - m.at) / 1000);
    }
    std::sort(d.begin(), d.end());
    if (!d.empty()) { r.p50 = d[d.size() / 2]; r.p95 = d[std::min(d.size() - 1, d.size() * 95 / 100)]; r.max = d.back(); }
    return r;
}
static bool all(const Msg&) { return true; }
static int failures = 0;
#define EXPECT(c) do { if (!(c)) { printf("    FAIL line %d: %s\n", __LINE__, #c); failures++; } } while (0)

struct Acc { std::vector<double> delay; int sent = 0, got = 0, acked = 0; };
static void collect(Sim& s, Acc a[3]) {
    for (auto& [id, m] : s.msgs) {
        Acc& x = a[m.type == SOS ? 0 : m.type == TEXT ? 1 : 2];
        x.sent++; x.got += m.got != 0; x.acked += m.ack != 0;
        if (m.got) x.delay.push_back((double)(m.got - m.at) / 1000);
    }
}
static double pct(std::vector<double>& d, int p) {
    std::sort(d.begin(), d.end());
    return d.empty() ? 1e9 : d[std::min(d.size() - 1, d.size() * (size_t)p / 100)];
}

/** Runs body(0..n-1) in forked processes, width at a time (under 1 GB together), and prints their output in order. */
template <class Body> static void parallel(int n, Body body, int width = 4) {
    std::vector<FILE*> out;
    std::vector<pid_t> pid;
    fflush(stdout);
    auto reap = [&](int i) {
        int status = 0;
        waitpid(pid[(size_t)i], &status, 0);
        if (!WIFEXITED(status) || WEXITSTATUS(status)) failures++;
    };
    for (int i = 0; i < n; i++) {
        if (i >= width) reap(i - width);
        out.push_back(tmpfile());
        pid.push_back(fork());
        assert(pid.back() >= 0);
        if (pid.back() == 0) {
            dup2(fileno(out.back()), 1);
            failures = 0;
            body(i);
            fflush(stdout);
            _exit(failures != 0);                            // skips the leak check, which the other groups still run
        }
    }
    for (int i = n < width ? 0 : n - width; i < n; i++) reap(i);
    for (FILE* f : out) {
        rewind(f);
        for (int c; (c = fgetc(f)) != EOF;) putchar(c);
        fclose(f);
    }
}

/** Mixed traffic between random phones. */
static void traffic(Sim& s, uint64_t ms, uint64_t sosEvery, uint64_t textEvery, uint64_t voiceEvery) {
    auto any = [&] { return s.phones[(size_t)s.rnd((int)s.phones.size() - 1)].id; };   // not the admin
    for (uint64_t end = s.now + ms, t = 0; s.now < end; t += STEP) {
        if (t % sosEvery == 1000) s.send(SOS, any(), ADMIN);
        if (t % textEvery == 2000 % textEvery) { uint32_t a = any(), b = any(); while (s.phone(a)->relay == s.phone(b)->relay) b = any(); s.send(TEXT, a, b); }
        if (t % voiceEvery == 3000) { uint32_t a = any(); s.send(VOICE, a, t / voiceEvery % 2 ? any() : ADMIN_PHONE, 7500); }
        s.step();
    }
}

// ---------------------------------------------------------------- tests
static std::string hex(const uint8_t* p, int n) {
    static const char* d = "0123456789abcdef";
    std::string s;
    for (int i = 0; i < n; i++) { s += d[p[i] >> 4]; s += d[p[i] & 15]; }
    return s;
}
static void testPrimitives() {
    uint8_t out[32];
    Sha256 a; a.add((const uint8_t*)"abc", 3); a.finish(out);
    EXPECT(hex(out, 32) == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    uint8_t k1[20]; memset(k1, 0x0b, 20);
    hmac_sha256(k1, 20, (const uint8_t*)"Hi There", 8, out);                                  // RFC 4231 case 1
    EXPECT(hex(out, 32) == "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7");
    hmac_sha256((const uint8_t*)"Jefe", 4, (const uint8_t*)"what do ya want for nothing?", 28, out);   // case 2
    EXPECT(hex(out, 32) == "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843");
    uint8_t k6[131]; memset(k6, 0xaa, 131);
    const char* m6 = "Test Using Larger Than Block-Size Key - Hash Key First";
    hmac_sha256(k6, 131, (const uint8_t*)m6, strlen(m6), out);                                // case 6
    EXPECT(hex(out, 32) == "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54");
    EXPECT(airtimeUs(LORA, 120) > 190000 && airtimeUs(LORA, 120) < 210000);                   // same vector as sim/lora.py
    EXPECT(airtimeUs(FSK, 255) == 21200);
    int lora[] = {5, 5, 5, 9, 9, 9, 6, 6, 6, 6}, fsk[] = {5, 5, 5, 7, 8, 9, 6, 6, 5, 4};
    for (int a1 = 1; a1 <= N; a1++) {
        int l = 0, f = 0;
        for (int b = 1; b <= N; b++) if (a1 != b) { l += hears(LORA, a1, b); f += hears(FSK, a1, b); }
        EXPECT(l == lora[a1 - 1] && f == fsk[a1 - 1]);
    }
}
static void testSizes() {
    Sim s(1, 0, 0.1);
    std::vector<uint8_t> text(60, 'x');
    auto b = s.frame(TEXT, 1, 300, 301, text, true);
    printf("    60-byte text with position: %zu bytes on air; max payload %d; voice data per frame %d\n",
           b.size(), MAX_PAYLOAD - POS, FRAG_DATA);
    EXPECT(b.size() <= 150);
    Frame f;
    EXPECT(decode(b.data(), (int)b.size(), KEY, f) && f.type == TEXT && f.snd == 300 && f.rcv == 301 && f.plen == 60 &&
           f.hasPos && f.lat == 17003286 && f.lon == 81766957 && f.id == 1);
    printf("    RAM of one Relay object: %zu bytes\n", sizeof(Relay));
}
static void testHostile() {
    Sim s(7, 0, 0.1);
    s.addPhone(300, 1); s.addPhone(301, 1); s.addPhone(ADMIN_PHONE, 1, true);
    s.run(5000);
    Relay& r = *s.relays[0];
    auto feed = [&](const std::vector<uint8_t>& b) { return r.onPhone(b.data(), (int)b.size(), s.now); };
    std::vector<uint8_t> pl(20, 7);
    auto good = s.frame(TEXT, 42, 300, 301, pl);
    for (size_t n = 0; n < good.size(); n++) {                                  // every truncation
        std::vector<uint8_t> t(good.begin(), good.begin() + (long)n);           // exact-size heap copy: ASan sees overreads
        EXPECT(!r.onPhone(t.data(), (int)n, s.now));
        r.onRadio(t.data(), (int)n, s.now);
    }
    for (size_t i = 0; i < good.size(); i++) {                                  // every single bit flipped
        for (int bit = 0; bit < 8; bit++) {
            auto t = good; t[i] ^= (uint8_t)(1 << bit);
            EXPECT(!feed(t));
        }
    }
    std::vector<uint8_t> big(300, 1);
    EXPECT(!feed(big));
    r.onPhone(nullptr, 40, s.now); r.onRadio(good.data(), -1, s.now);
    for (int i = 0; i < 100000; i++) {                                          // random junk
        std::vector<uint8_t> j((size_t)s.rnd(261));
        for (auto& c : j) c = (uint8_t)s.rng();
        if (!j.empty() && i % 2) j[0] = (uint8_t)(0x10 | s.rnd(16));
        r.onRadio(j.data(), (int)j.size(), s.now);
        EXPECT(!feed(j));
    }
    // correctly tagged but nonsense: what a captured relay or a buggy phone could send
    for (int i = 0; i < 100000; i++) {
        Frame f;
        std::vector<uint8_t> p((size_t)s.rnd(MAX_PAYLOAD + 1));
        for (auto& c : p) c = (uint8_t)s.rng();
        if (p.size() > 2 && i % 2) { p[0] = (uint8_t)s.rnd(70); p[1] = (uint8_t)s.rnd(70); }
        f.type = (uint8_t)(1 + s.rnd(7)); f.via = (uint8_t)s.rnd(13); f.next = (uint8_t)s.rnd(13); f.home = (uint8_t)s.rnd(13);
        f.hop = (uint8_t)s.rnd(16); f.attempt = (uint8_t)s.rnd(16); f.id = (uint64_t)s.rnd(50); f.snd = (uint32_t)s.rnd(12);
        f.rcv = (uint32_t)(250 + s.rnd(100)); f.time = EPOCH + (uint32_t)(s.now / 1000);
        f.payload = p.data(); f.plen = (int)p.size();
        if (f.type == HELLO || f.type == LINK) f.snd = f.via;
        uint8_t out[MAX_FRAME];
        int n = encode(f, KEY, out);
        if (!n) continue;
        std::vector<uint8_t> exact(out, out + n);
        r.onRadio(exact.data(), n, s.now);
        r.onPhone(exact.data(), n, s.now);
        if (i % 100 == 0) r.tick(s.now += STEP);
    }
    for (auto& [id, m] : s.msgs) (void)id, (void)m;
}
static void testReplayDuplicateExpiry() {
    Sim s(3, 0, 0.1);
    s.addPhone(300, 1); s.addPhone(301, 2);
    s.run(120000);
    uint64_t id = s.send(TEXT, 300, 301);
    std::vector<uint8_t> copy = s.frame(TEXT, id, 300, 301, s.msgs.at(id).body, true);
    s.run(30000);
    EXPECT(s.msgs.at(id).got && s.msgs.at(id).ack);
    // replay and duplicates: accepted by no table, never delivered or forwarded again
    Relay& r = *s.relays[0];
    uint32_t fwd = r.stats.forwarded, dup = r.stats.dup;
    for (int i = 0; i < 20; i++) r.onPhone(copy.data(), (int)copy.size(), s.now);
    s.run(10000);
    EXPECT(r.stats.dup == dup + 20 && r.stats.forwarded == fwd && r.queued(TEXT) == 0);
    s.run(900000);                                                             // past the TTL: time check rejects it
    uint32_t stale = r.stats.stale;
    EXPECT(!r.onPhone(copy.data(), (int)copy.size(), s.now));
    EXPECT(r.stats.stale == stale + 1);
    Frame f;
    f.type = TEXT; f.id = 5; f.snd = 300; f.rcv = 301; f.time = EPOCH + (uint32_t)(s.now / 1000) + 3600;   // from the future
    uint8_t out[MAX_FRAME];
    int n = encode(f, KEY, out);
    EXPECT(!r.onPhone(out, n, s.now));
    f.time = EPOCH + (uint32_t)(s.now / 1000); f.hop = 0; f.via = 2; f.next = 1; f.rcv = 301;   // no hop limit: taken
    n = encode(f, KEY, out);
    r.onRadio(out, n, s.now);
    EXPECT(r.queued(TEXT) == 1);
    uint8_t other[32] = {9};
    f.hop = 6; f.id = 6;
    n = encode(f, other, out);                                                  // wrong key
    EXPECT(!r.onPhone(out, n, s.now));
}
static void testStoreAndForward() {
    Sim s(5, 0.1, 0.1);
    s.addPhone(300, 1); s.addPhone(ADMIN_PHONE, 9, true);
    s.run(180000);
    uint64_t t = s.send(TEXT, 300, 500), v = 0;                                 // 500 is nowhere yet
    s.run(60000);
    EXPECT(!s.msgs.at(t).got);
    s.addPhone(500, 10);
    s.run(120000);
    EXPECT(s.msgs.at(t).got && s.msgs.at(t).ack);
    s.phone(500)->relay = 7;                                                    // walks to another relay
    s.run(70000);
    t = s.send(TEXT, 300, 500);
    v = s.send(VOICE, 300, 500, 3000);
    s.run(600000);
    EXPECT(s.msgs.at(t).got && s.msgs.at(v).got && s.msgs.at(v).ack);
}
static void testVoiceLoss() {
    for (double loss : {0.1, 0.3, 0.4}) {
        int total = 0, got = 0;
        uint32_t frags = 0, needed = 0;
        for (int seed = 1; seed <= 10; seed++) {
            Sim s((uint32_t)seed, loss, 0.1);
            s.addPhone(300, 4); s.addPhone(301, 6);
            s.run(150000);
            uint64_t v = s.send(VOICE, 300, 301, seed == 1 ? MAX_CLIP : seed == 2 ? 1 : 7500);
            s.run(300000);
            total++; got += s.msgs.at(v).got != 0;                             // arrive() checks every byte
            needed += (uint32_t)((s.msgs.at(v).body.size() + FRAG_DATA - 1) / FRAG_DATA);
            for (int i = 0; i < N; i++) frags += s.relays[i]->stats.frags;
        }
        printf("    loss %2.0f%%: %d/%d clips whole; %u fragments sent for %u needed (one hop minimum)\n", loss * 100, got, total, frags, needed);
        EXPECT(got == total);
        EXPECT(frags < needed * 2.6);                                           // only missing pieces are repeated
    }
}
static void testSosNeverEvicted() {
    Sim s(9, 0, 0.1);
    s.addPhone(300, 1);
    Relay& r = *s.relays[0];
    r.phoneSeen(300, false, s.now);
    std::vector<uint8_t> pl(40, 1);
    auto put_ = [&](uint8_t type, uint64_t id) { auto b = s.frame(type, id, 300, type == SOS ? ADMIN : 4000, pl); return r.onPhone(b.data(), (int)b.size(), s.now); };
    for (int i = 0; i < 200; i++) put_(TEXT, (uint64_t)(100 + i));
    EXPECT(r.queued(TEXT) == SLOTS);
    for (int i = 0; i < SLOTS; i++) EXPECT(put_(SOS, (uint64_t)(1000 + i)));
    EXPECT(r.queued(SOS) == SLOTS && r.queued(TEXT) == 0);
    for (int i = 0; i < 50; i++) { EXPECT(!put_(TEXT, (uint64_t)(2000 + i))); EXPECT(!put_(SOS, (uint64_t)(3000 + i))); }
    EXPECT(r.queued(SOS) == SLOTS);
}

/** Records what the relay hands to phones; no Sim, so nothing refreshes presence or writes through onPhone. */
struct Tap : Radio, Phones {
    std::vector<std::pair<uint32_t, std::vector<uint8_t>>> got;
    bool busy() override { return false; }
    void send(Mode, const uint8_t*, int) override {}
    void listen(Mode) override {}
    void deliver(uint32_t to, const uint8_t* b, int n) override { got.push_back({to, {b, b + n}}); }
    int confirms(uint32_t to, uint64_t id) const {
        uint8_t c[FRAME_CONFIRM];
        encodeFrameConfirm(id, KEY, c);
        int n = 0;
        for (auto& g : got) n += g.first == to && g.second == std::vector<uint8_t>(c, c + FRAME_CONFIRM);
        return n;
    }
    bool frame(uint32_t to, uint8_t type, uint32_t snd, std::vector<uint8_t>& payload) const {
        for (auto& g : got) {
            Frame f;
            if (g.first == to && decode(g.second.data(), (int)g.second.size(), KEY, f) && f.type == type && f.snd == snd) {
                payload.assign(f.payload, f.payload + f.plen);
                return true;
            }
        }
        return false;
    }
};

/** Presence, whole frames and frame confirms, all through onAdvert. */
static void testBluetoothFrames() {
    Sim s(12, 0, 0.1);                                                          // only for s.frame and s.rnd
    Tap tap;
    Config c{};
    c.id = 1; memcpy(c.key, KEY, 32); c.duty = 0.1; c.epoch = EPOCH;
    auto rp = std::make_unique<Relay>(c, tap, tap);
    Relay& r = *rp;
    uint64_t now = 3600000;
    const uint32_t t = EPOCH + 3600, A = 700, B = 800;
    s.now = now;
    auto advert = [&](const std::vector<uint8_t>& b) { return r.onAdvert(b.data(), (int)b.size(), now); };
    auto presence = [&](uint32_t phone, uint32_t at, uint8_t flags) {
        std::vector<uint8_t> p(PRESENCE_ADV);
        encodePresence(phone, at, flags, KEY, p.data());
        return p;
    };
    auto run = [&](uint64_t ms) { for (uint64_t end = now + ms; now < end;) r.tick(now += STEP); };

    auto bad = presence(A, t, 0);
    for (int i = 0; i < PRESENCE_ADV; i++) { auto d = bad; d[(size_t)i] ^= 1; EXPECT(!advert(d)); }
    EXPECT(!advert({bad.begin(), bad.end() - 1}));
    EXPECT(!advert(presence(A, t - 1801, 0)) && !advert(presence(A, t + 121, 0)) && !advert(presence(255, t, 0)));
    EXPECT(r.whereIs(A) == 0);
    EXPECT(advert(presence(A, t - 1800, 0)) && r.whereIs(A) == 1);
    EXPECT(advert(presence(B, t, 1)) && r.whereIs(B) == 1);

    // text A -> any admin, confirmed, delivered to B; B's ACK goes back to A
    std::vector<uint8_t> text{1, 'a', 'h', 'i'}, got;
    auto msg = s.frame(TEXT, 77, A, ADMIN, text);
    EXPECT(advert(msg) && tap.confirms(A, 77) == 1 && r.queued(TEXT) == 1);
    EXPECT(advert(msg) && tap.confirms(A, 77) == 2 && r.queued(TEXT) == 1);      // a repeat is confirmed again
    run(1000);
    EXPECT(tap.frame(ADMIN, TEXT, A, got) && got == text);
    std::vector<uint8_t> id(8);
    put(id.data(), 77, 8);
    auto ack = s.frame(ACK, 78, B, A, id);
    EXPECT(advert(ack) && tap.confirms(B, 78) == 1 && r.queued(TEXT) == 0);
    EXPECT(tap.frame(A, ACK, B, got) && got == id);
    EXPECT(advert(ack) && tap.confirms(B, 78) == 2);

    // no room: no confirm, and the same frame is taken once there is room
    for (int i = 0; i < SLOTS; i++) {
        auto sos = s.frame(SOS, (uint64_t)(1000 + i), A, ADMIN, {0});
        r.onPhone(sos.data(), (int)sos.size(), now);
    }
    auto late = s.frame(TEXT, 79, A, B, text);
    EXPECT(!advert(late) && tap.confirms(A, 79) == 0);
    auto done = s.frame(ACK, 80, B, A, {0xE8, 3, 0, 0, 0, 0, 0, 0});            // releases SOS 1000
    EXPECT(advert(done));
    run(2000);                                                                   // the ACK's own slot is delivered and freed
    EXPECT(advert(late) && tap.confirms(A, 79) == 1);

    for (int i = 0; i < 30000; i++) {                                            // exact-size junk
        std::vector<uint8_t> j((size_t)(i % 3 == 0 ? PRESENCE_ADV : i % 3 == 1 ? FRAME_CONFIRM : HEADER + TAG + s.rnd(8)));
        for (auto& x : j) x = (uint8_t)s.rng();
        j[0] = (uint8_t)(i % 3 == 0 ? ADV_PRESENCE : i % 3 == 1 ? ADV_FRAME_CONFIRM : 0x10 | s.rnd(16));
        EXPECT(!advert(j));
    }
}

static void testSetEpoch() {
    Sim s(13, 0, 0.1);                                                          // only for s.frame
    Tap tap;
    Config c{};
    c.id = 1; memcpy(c.key, KEY, 32); c.duty = 0.1;                             // epoch 0: clock unknown
    auto rp = std::make_unique<Relay>(c, tap, tap);
    uint64_t now = 50000;
    s.now = now;                                                                // s.frame stamps EPOCH + 50
    auto text = s.frame(TEXT, 5, 700, 800, {1, 'a'});
    EXPECT(!rp->onPhone(text.data(), (int)text.size(), now));
    rp->setEpoch(EPOCH + 50, now);
    EXPECT(rp->onPhone(text.data(), (int)text.size(), now) && rp->queued(TEXT) == 1);
    rp->tick(now + 901000);                                                     // lifetimes follow the new clock
    EXPECT(rp->queued(TEXT) == 0);
}

static void testBluetooth() {
    Sim s(11, 0.1, 0.1);
    s.addPhone(300, 1); s.addPhone(ADMIN_PHONE, 9, true);
    s.run(180000);
    Relay& r = *s.relays[0];
    auto advert = [&](const std::vector<uint8_t>& b) { return r.onAdvert(b.data(), (int)b.size(), s.now); };
    uint8_t a[SOS_ADV], mac[32];
    encodeSos(300, EPOCH + (uint32_t)(s.now / 1000), 17003286, 81766957, 3, KEY, a);
    std::vector<uint8_t> sos(a, a + SOS_ADV), forged = sos;
    EXPECT(SOS_ADV <= 31 - 3 - 4);                                              // AD flags + manufacturer data header
    forged[7] ^= 1;
    EXPECT(!advert(forged) && !advert({sos.begin(), sos.end() - 1}));
    hmac_sha256(KEY, 32, a, 14, mac);
    uint64_t id = get(mac + 8, 8);
    s.msgs.emplace(id, Msg{SOS, 300, ADMIN, s.now, 0, 0, 1, {3}});
    for (int i = 0; i < 10; i++) {                                              // ten repeats, each heard by three receivers
        for (int rx = 0; rx < 3; rx++) EXPECT(advert(sos));
        s.run(200);
    }
    EXPECT(s.phone(300)->confirms == 30);
    s.run(60000);
    EXPECT(s.msgs.at(id).got && s.msgs.at(id).ack);
    EXPECT(s.msgs.size() == 1 && r.queued(SOS) == 0);
    encodeSos(300, EPOCH, 0, 0, 0, KEY, a);                                     // too old by the time field
    s.run(900000);
    EXPECT(!advert({a, a + SOS_ADV}));

    // a text in 24-byte pieces: shuffled, repeated, one missing at first
    uint64_t t = s.newId();
    std::vector<uint8_t> body(96, 0);
    for (auto& c : body) c = (uint8_t)s.rng();
    auto whole = s.frame(TEXT, t, 300, ADMIN_PHONE, body);
    printf("    SOS advert %d bytes; %zu-byte text frame in %zu pieces\n", SOS_ADV, whole.size(), (whole.size() + PIECE - 1) / PIECE);
    s.msgs.emplace(t, Msg{TEXT, 300, ADMIN_PHONE, s.now, 0, 0, 1, body});
    std::vector<std::vector<uint8_t>> pieces;
    int count = (int)(whole.size() + PIECE - 1) / PIECE;
    for (int i = 0; i < count; i++) {
        std::vector<uint8_t> p(7);
        p[0] = ADV_PIECE; put(p.data() + 1, t, 4); p[5] = (uint8_t)i; p[6] = (uint8_t)count;
        p.insert(p.end(), whole.begin() + i * PIECE, whole.begin() + std::min((int)whole.size(), (i + 1) * PIECE));
        EXPECT(p.size() <= 24);
        pieces.push_back(p);
    }
    for (int round = 0; round < 3; round++) {
        std::shuffle(pieces.begin(), pieces.end(), s.rng);
        for (auto& p : pieces) if (p[5] != 2) { advert(p); advert(p); }
    }
    s.run(30000);
    EXPECT(!s.msgs.at(t).got && r.queued(TEXT) == 0);                           // incomplete: nothing is sent
    for (auto& p : pieces) advert(p);
    s.run(600000);                                                              // a lost ACK is only made up by the resend after 4 min
    EXPECT(s.msgs.at(t).got && s.msgs.at(t).ack);
    for (int i = 0; i < 100000; i++) {                                          // junk pieces
        std::vector<uint8_t> j((size_t)s.rnd(30));
        for (auto& c : j) c = (uint8_t)s.rng();
        if (!j.empty()) j[0] = i % 2 ? ADV_PIECE : ADV_SOS;
        if (j.size() > 6 && i % 4 == 1) { j[6] = (uint8_t)(1 + s.rnd(15)); j[5] = (uint8_t)s.rnd(j[6]); j[1] &= 3; j[2] = j[3] = j[4] = 0; }
        advert(j);
    }
    testBluetoothFrames();
}

/** "--duty2.5": the normal and relay-failure scenarios again at this duty, as extra rows. 0 = the usual 10 % and 1 %. */
static double extraDuty = 0;

/** The acceptance numbers, fixed before the first run. */
static void testMesh() {
    printf("    duty loss | type  delivered   e2e-ack   delay p50 / p95 / max (s)   worst airtime, %% of legal\n");
    parallel(extraDuty > 0 ? 3 : 6, [](int cell) {
            double duty = extraDuty > 0 ? extraDuty : cell < 3 ? 0.10 : 0.01, loss = 0.1 * (cell % 3);
            Acc a[3];
            double worst = 0;
            int shareMin[3] = {0, 0, 0};
            for (uint32_t seed = 1; seed <= 3; seed++) {
                Sim s(seed, loss, duty);
                s.population();
                s.run(600000);                                                  // hellos settle
                traffic(s, 1500000, 60000, 30000, duty > 0.015 ? 90000 : 300000);
                s.run(900000);                                                  // drain: everything is within its TTL
                collect(s, a);
                worst = std::max(worst, s.worstDuty());
                for (int k = 0; k < 3; k++) shareMin[k] += (int)s.relays[3 + k]->stats.forwarded;
            }
            const char* name[3] = {"SOS", "text", "voice"};
            for (int k = 0; k < 3; k++)
                printf("    %3g%% %3.0f%%  | %-5s %4d/%-4d  %4d/%-4d  %6.1f / %6.1f / %6.1f      %5.1f\n", duty * 100, loss * 100,
                       name[k], a[k].got, a[k].sent, a[k].acked, a[k].sent, pct(a[k].delay, 50), pct(a[k].delay, 95), pct(a[k].delay, 100), worst * 100);
            printf("    forwards by relays 4/5/6: %d/%d/%d\n", shareMin[0], shareMin[1], shareMin[2]);
            fflush(stdout);
            bool wide = duty > 0.015;                                 // 2.5 % is held to the 10 % marks
            EXPECT(a[0].got == a[0].sent);
            EXPECT(a[1].got >= a[1].sent * (wide ? 0.99 : 0.97));
            EXPECT(a[2].got >= a[2].sent * (wide ? 0.95 : 0.90));
            EXPECT(pct(a[0].delay, 95) <= (wide ? 10 : 30));
            EXPECT(worst <= 1.0);
            int sum = shareMin[0] + shareMin[1] + shareMin[2];
            for (int k = 0; k < 3; k++) EXPECT(shareMin[k] > sum / 8);          // 4, 5 and 6 share the load
    });
}
static void testRelayFailure() {
    parallel(extraDuty > 0 ? 1 : 2, [](int cell) {
        double duty = extraDuty > 0 ? extraDuty : cell ? 0.01 : 0.10;
        Acc a[3];
        int lostWithDead = 0, heldAtKill = 0;
        for (uint32_t seed = 1; seed <= 4; seed++) {
            Sim s(seed, 0.1, duty);
            s.population();
            s.run(600000);
            uint64_t every = duty > 0.015 ? 90000 : 300000;
            traffic(s, 600000, 60000, 30000, every);
            int dead = 4 + (int)(seed % 3);                                     // one of the middle relays
            for (int i = 0; i < 6; i++) s.send(TEXT, (uint32_t)(1010 + i % 3), (uint32_t)(1100 + i % 3));
            for (uint64_t end = s.now + 30000; s.now < end && s.relays[dead - 1]->queued(TEXT) == 0;) s.step();
            heldAtKill += s.relays[dead - 1]->queued(TEXT) + s.relays[dead - 1]->queued(ACK);
            s.dead[dead - 1] = true;
            for (auto& p : s.phones) if (p.relay == dead) p.relay = dead - 1;   // its phones find the neighbour
            traffic(s, 900000, 60000, 30000, every);
            s.run(900000);
            for (auto it = s.msgs.begin(); it != s.msgs.end();)                 // messages a dead relay alone was holding
                if (!it->second.got && it->second.originRelay == dead) { lostWithDead++; it = s.msgs.erase(it); } else ++it;
            collect(s, a);
            EXPECT(s.worstDuty() <= 1.0);
        }
        printf("    duty %2g%%: SOS %d/%d, text %d/%d, voice %d/%d; SOS p50 %.1f p95 %.1f max %.1f s; frames held by the killed relay %d; "
               "lost with it (accepted there, never left) %d\n", duty * 100, a[0].got, a[0].sent, a[1].got, a[1].sent, a[2].got,
               a[2].sent, pct(a[0].delay, 50), pct(a[0].delay, 95), pct(a[0].delay, 100), heldAtKill, lostWithDead);
        EXPECT(a[0].got == a[0].sent);
        EXPECT(a[1].got >= a[1].sent * 0.98);
        EXPECT(a[2].got >= a[2].sent * 0.90);
    });
}
static void testSosUnderFlood() {
    parallel(2, [](int cell) {
        double duty = cell ? 0.01 : 0.10;
        std::vector<double> d;
        int sent = 0, got = 0, textSent = 0, textGot = 0, voiceSent = 0, voiceGot = 0;
        double worst = 0;
        for (uint32_t seed = 1; seed <= 3; seed++) {
            Sim s(seed, 0.1, duty);
            s.population();
            s.run(600000);
            traffic(s, 3600000, 60000, 1000, 10000);                            // far beyond what the air can carry
            s.run(900000);
            auto r = result(s, SOS, all), t = result(s, TEXT, all), v = result(s, VOICE, all);
            sent += r.sent; got += r.got; textSent += t.sent; textGot += t.got; voiceSent += v.sent; voiceGot += v.got;
            for (auto& [id, m] : s.msgs) if (m.type == SOS && m.got) d.push_back((double)(m.got - m.at) / 1000);
            worst = std::max(worst, s.worstDuty());
        }
        printf("    duty %2.0f%%: SOS %d/%d p50 %.1f p95 %.1f max %.1f s | text %d/%d voice %d/%d | worst airtime %.1f %% of legal\n",
               duty * 100, got, sent, pct(d, 50), pct(d, 95), pct(d, 100), textGot, textSent, voiceGot, voiceSent, worst * 100);
        EXPECT(got == sent);
        EXPECT(pct(d, 95) <= (duty > 0.05 ? 15 : 60));
        EXPECT(worst <= 1.0 && worst > 0.5);                                    // the limit was really pushed
    });
}

struct Crowd { std::vector<double> d[3]; int sent[3] = {0}, got[3] = {0}; double busiest = 0, left = 1, worstDuty = 0; int who = 0; };
constexpr uint64_t LOAD = 1200000;
/** One seed of the crowd. ledger: also print where the airtime went, and follow the slowest SOS on a second run. */
static void crowdRun(double duty, int people, uint32_t seed, Crowd& c, bool ledger = false, uint64_t trace = 0) {
    constexpr int TEXT_PAYLOAD = 130 - HEADER - POS - TAG;
    Sim s(seed, 0.1, duty);
    s.trace = trace;
    for (int i = 0; i < people; i++) s.addPhone((uint32_t)(10000 + i), 1 + i % N);
    s.addPhone(ADMIN_PHONE, 9, true);
    s.run(600000);                                                          // hellos settle
    auto anyone = [&] { return (uint32_t)(10000 + s.rnd(people)); };
    auto gap = [&](double perSecond) { return -1000 * log(1 - s.uni()) / perSecond; };   // ms, random arrivals
    const double texts = people / 600.0, sos = std::max(1 / 60.0, 143.0 / 3600 * people / 20000);
    uint64_t start = s.now;
    s.countFrom = start;
    double nextText = (double)start + gap(texts), nextSos = (double)start + 1000;
    while (s.now < start + LOAD) {
        for (; nextSos <= (double)s.now; nextSos += 1000 / sos) s.send(SOS, anyone(), ADMIN);
        for (; nextText <= (double)s.now; nextText += gap(texts)) {
            uint32_t a = anyone(), b = ADMIN_PHONE;
            if (s.rnd(5) == 0) do b = anyone(); while ((b - a) % N == 0);
            s.send(TEXT, a, b, TEXT_PAYLOAD);
        }
        s.step();
    }
    double busiest = 0;                                                     // while loaded, share of the legal limit
    for (int i = 0; i < N; i++) {
        double us = 0;
        for (auto& [at, len] : s.txLog[i]) if (at >= start) us += len;
        if (us / (duty * LOAD * 1000) > busiest) { busiest = us / (duty * LOAD * 1000); if (busiest > c.busiest) { c.busiest = busiest; c.who = i + 1; } }
    }
    for (auto& r : s.relays) c.left = std::min(c.left, r->tokensUs() / (duty * 600e6));   // emptiest airtime bucket
    s.run(600000);                                                          // drain
    c.worstDuty = std::max(c.worstDuty, s.worstDuty());
    uint64_t slowId = 0; double slow = -1;
    for (auto& [id, m] : s.msgs) {
        int k = m.type == SOS ? 0 : m.to == ADMIN_PHONE ? 1 : 2;
        c.sent[k]++;
        if (m.got) { c.got[k]++; c.d[k].push_back((double)(m.got - m.at) / 1000); }
        double took = m.got ? (double)(m.got - m.at) / 1000 : 1e9;
        if (k == 0 && took > slow) { slow = took; slowId = id; }
    }
    if (!ledger) return;
    const char* kind[] = {"text", "text again", "hop ack", "e2e ack", "search", "hello", "sos", "e2e retry"};
    double all_ = 0;
    for (int k = 0; k < Sim::KINDS; k++) for (int i = 0; i < N; i++) all_ += (double)s.air_us[k][i];
    printf("  airtime while loaded+drain, %% of all (%.0f s):", all_ / 1e6);
    for (int k = 0; k < Sim::KINDS; k++) {
        double sum = 0;
        for (int i = 0; i < N; i++) sum += (double)s.air_us[k][i];
        printf(" %s %.1f (%llu)", kind[k], 100 * sum / all_, (unsigned long long)s.frames[k]);
    }
    printf("\n  per relay, %% of legal over %llu s:", (unsigned long long)(LOAD / 1000 + 600));
    for (int i = 0; i < N; i++) {
        double us = 0, ack = 0;
        for (int k = 0; k < Sim::KINDS; k++) { us += (double)s.air_us[k][i]; if (k == Sim::K_HOPACK || k == Sim::K_E2E) ack += (double)s.air_us[k][i]; }
        printf(" %d:%.0f(ack %.0f)", i + 1, us / (duty * (LOAD + 600000) * 10), ack / (duty * (LOAD + 600000) * 10));
    }
    uint32_t refused = 0, evicted = 0, dup = 0;
    for (auto& r : s.relays) { refused += r->stats.refused; evicted += r->stats.evicted; dup += r->stats.dup; }
    printf("\n  duplicates received %u", dup);
    printf("\n  at next hop: ok %llu clash %llu lost %llu deaf %llu | refused %u evicted %u | slowest SOS %.1f s id %llx\n",
           (unsigned long long)s.rxOk, (unsigned long long)s.rxClash, (unsigned long long)s.rxLoss, (unsigned long long)s.rxDeaf,
           refused, evicted, slow, (unsigned long long)slowId);
    if (!trace && getenv("TRACE")) {
        printf("  slowest SOS sent %llu by relay %d\n", (unsigned long long)s.msgs[slowId].at, s.msgs[slowId].originRelay);
        Crowd again; crowdRun(duty, people, seed, again, false, slowId);
    }
}

static void crowdPrint(double duty, int people, int seeds, Crowd& c) {
    printf("    duty %4.1f%%, %5d people, %d seeds: busiest relay %d used %3.0f %% of its legal airtime under load (83 %% can be"
           " sustained), bucket left %3.0f %%\n", duty * 100, people, seeds, c.who, c.busiest * 100, c.left * 100);
    const char* name[3] = {"SOS", "text to admin", "text to phone"};
    for (int k = 0; k < 3; k++)
        printf("      %-13s %5d/%-5d %6.2f %%  p50 %6.2f  p95 %6.2f  max %6.1f s\n", name[k], c.got[k], c.sent[k],
               100.0 * c.got[k] / c.sent[k], pct(c.d[k], 50), pct(c.d[k], 95), pct(c.d[k], 100));
}

/** A crowd on one network. Numbers and pass marks fixed before the first run. Every person is a phone, a tenth of them
 *  near each relay; one text each per 10 min, 80 % to the admin, the rest to a phone elsewhere; SOS 143 an hour per
 *  20,000 people, at least one a minute; 10 % of frames lost; 130 bytes on air per text. Seeds are pooled per row. */
static void testCrowd() {
    parallel(8, [](int cell) {
        const double duty = cell < 5 ? 0.025 : 0.10;
        const int people = (int[]){1000, 2000, 3000, 4000, 6600, 3000, 6600, 15000}[cell];
        const int seeds = people > 8400 ? 2 : 3;                                // at least 60 SOS a row
        Crowd c;
        for (int seed = 1; seed <= seeds; seed++) crowdRun(duty, people, (uint32_t)seed, c);
        crowdPrint(duty, people, seeds, c);
        std::vector<double> t = c.d[1];
        t.insert(t.end(), c.d[2].begin(), c.d[2].end());
        EXPECT(c.got[0] == c.sent[0]);
        EXPECT(pct(c.d[0], 95) <= 3);
        EXPECT(c.got[1] + c.got[2] >= (c.sent[1] + c.sent[2]) * 0.99);
        EXPECT(pct(t, 95) <= 10);
        EXPECT(c.worstDuty <= 1.0);
    }, 8);
}

int main(int argc, char** argv) {
    struct { const char* name; void (*fn)(); } tests[] = {
        {"hash/HMAC vectors, airtime, hearing map", testPrimitives}, {"packet sizes", testSizes},
        {"malformed and hostile input", testHostile}, {"replay, duplicates, expiry, wrong key", testReplayDuplicateExpiry},
        {"SOS never evicted", testSosNeverEvicted}, {"clock set at run time", testSetEpoch}, {"store and forward, phone moves", testStoreAndForward},
        {"voice with lost fragments", testVoiceLoss}, {"bluetooth: 20-byte SOS, three receivers, pieces", testBluetooth}, {"10 relays, real map, 0/10/20 % loss", testMesh},
        {"one middle relay fails", testRelayFailure}, {"SOS under a flood", testSosUnderFlood},
        {"crowd load", testCrowd}};
    if (argc > 1 && !strcmp(argv[1], "--list")) {                               // build.sh runs one process per group
        for (auto& t : tests) puts(t.name);
        return 0;
    }
    if (argc > 4 && !strcmp(argv[1], "--crowd")) {                              // one row, one seed, with the ledger
        Crowd c;
        const int people = atoi(argv[2]); const double duty = atof(argv[3]) / 100;
        crowdRun(duty, people, (uint32_t)atoi(argv[4]), c, true);
        crowdPrint(duty, people, 1, c);
        return 0;
    }
    if (argc > 1 && !strcmp(argv[1], "--duty2.5")) {                            // extra rows only, nothing else runs
        extraDuty = 0.025;
        printf("10 relays, real map, 2.5 %% airtime\n"); testMesh();
        printf("one middle relay fails, 2.5 %% airtime\n"); testRelayFailure();
        return failures != 0;
    }
    int bad = 0;
    for (auto& t : tests) {
        if (argc > 1 && !strstr(t.name, argv[1])) continue;
        printf("%s\n", t.name);
        fflush(stdout);
        int before = failures;
        t.fn();
        printf("  %s\n", failures == before ? "PASS" : "FAIL");
        bad += failures != before;
    }
    printf("%d test group(s) failed\n", bad);
    return bad != 0;
}
