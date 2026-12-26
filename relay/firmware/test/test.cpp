// Host tests of everything in ../include, with a fake SX1262 on SPI and fake flash.
#include "node.h"
#include <cstdio>
#include <memory>
#include <string>
#include <vector>
using namespace fw;
using Bytes = std::vector<uint8_t>;

static int failures = 0, checks = 0;
#define EXPECT(x) do { checks++; if (!(x)) { failures++; printf("    FAIL %s:%d %s\n", __FILE__, __LINE__, #x); } } while (0)

struct FakeSpi : Spi {
    std::vector<Bytes> log;
    uint8_t reg[0x1000] = {0}, fifo[256] = {0}, rssi = 220 /* -110 dBm */;
    uint16_t irq = 0;
    int rxLen = 0, txLen = 0, resets = 0;
    bool stuck = false, dead = false, rx = false;
    void transfer(const uint8_t* t, uint8_t* r, int n) override {
        log.emplace_back(t, t + n);
        if (r) memset(r, 0, (size_t)n);
        if (dead) return;
        uint16_t a = n > 2 ? (uint16_t)(t[1] << 8 | t[2]) : 0;
        switch (t[0]) {
            case 0x0D: for (int i = 3; i < n; i++) reg[(a + i - 3) & 0xFFF] = t[i]; break;
            case 0x1D: for (int i = 4; i < n; i++) r[i] = reg[(a + i - 4) & 0xFFF]; break;
            case 0x0E: memcpy(fifo + t[1], t + 2, (size_t)(n - 2)); break;
            case 0x1E: for (int i = 3; i < n; i++) r[i] = fifo[t[1] + i - 3]; break;
            case 0x12: r[2] = (uint8_t)(irq >> 8); r[3] = (uint8_t)irq; break;
            case 0x02: irq = (uint16_t)(irq & ~(t[1] << 8 | t[2])); break;
            case 0x13: r[2] = (uint8_t)rxLen; r[3] = 0; break;
            case 0x14: r[4] = 120; break;                          // -60 dBm
            case 0x15: r[2] = rssi; break;
            case 0x8C: txLen = t[7]; break;
        }
    }
    bool busyPin() override { return stuck; }
    void delayUs(int) override {}
    void reset() override { resets++; irq = 0; }
    void rxen(bool on) override { rx = on; }
    bool sent(const Bytes& b) const { for (auto& x : log) if (x == b) return true; return false; }
    int index(uint8_t op) const { for (size_t i = 0; i < log.size(); i++) if (log[i][0] == op) return (int)i; return -1; }
    Bytes last(uint8_t op) const { for (size_t i = log.size(); i--;) if (log[i][0] == op) return log[i]; return {}; }
    void receive(const Bytes& b) { rxLen = (int)b.size(); memcpy(fifo, b.data(), b.size()); irq |= 2; }
};

struct FakeFlash : Flash {
    Bytes m;
    int erases = 0, writes = 0;
    explicit FakeFlash(int sectors) : m((size_t)sectors * 4096, 0xFF) {}
    bool read(uint32_t at, void* p, int n) override { memcpy(p, m.data() + at, (size_t)n); return true; }
    bool write(uint32_t at, const void* p, int n) override {
        writes++;
        for (int i = 0; i < n; i++) m[at + (size_t)i] &= ((const uint8_t*)p)[i];   // NOR: bits only clear
        return true;
    }
    bool erase(uint32_t at) override {
        EXPECT(at % 4096 == 0);
        erases++;
        memset(m.data() + at, 0xFF, 4096);
        return true;
    }
};

static void testLink() {
    Bytes item{1, 2, 0xA5, 4};
    uint8_t w[MAX_ITEM + 4];
    int n = uartEncode(item.data(), 4, w);
    EXPECT(n == 8);
    UartRx rx;
    auto feed = [&](const uint8_t* p, int k) { int got = 0; for (int i = 0; i < k; i++) if (int m = rx.feed(p[i])) got = m; return got; };
    EXPECT(feed(w, n) == 4 && !memcmp(rx.buf + 1, item.data(), 4));
    uint8_t junk[] = {0, 0xA5, 0, 7, 0xA5, 253};
    feed(junk, sizeof junk);
    EXPECT(feed(w, n) == 4);
    for (int i = 1; i < n; i++) {                        // any damaged byte: no frame, and it recovers
        uint8_t d[8];
        memcpy(d, w, 8);
        d[i] ^= 0x10;
        rx = UartRx{};
        EXPECT(feed(d, n) == 0);
        int got = 0;
        for (int k = 0; k < 40; k++) got += feed(w, n) == 4;
        EXPECT(got > 0);
    }
    Bytes big(MAX_ITEM, 9);
    n = uartEncode(big.data(), MAX_ITEM, w);
    rx = UartRx{};
    EXPECT(feed(w, n) == MAX_ITEM);
    EXPECT(uartEncode(big.data(), 0, w) == 0 && uartEncode(big.data(), MAX_ITEM + 1, w) == 0);

    Dedup d;
    EXPECT(!d.seen(item.data(), 4, 0) && d.seen(item.data(), 4, 100) && d.seen(item.data(), 4, 499));
    EXPECT(!d.seen(item.data(), 4, 500) && !d.seen(item.data(), 3, 501));

    Bytes ad{2, 1, 6, 6, 0x16, 0xF0, 0xFF, 7, 8, 9};
    const uint8_t* p = nullptr;
    EXPECT(serviceData(ad.data(), (int)ad.size(), &p) == 3 && p[0] == 7);
    EXPECT(serviceData(ad.data(), (int)ad.size() - 1, &p) == 0);
    ad[5] = 0xF1;
    EXPECT(serviceData(ad.data(), (int)ad.size(), &p) == 0);

    AdvJoin j;
    uint8_t a[6] = {1}, b[6] = {2};
    Bytes x(200, 1), y(44, 2);
    const uint8_t* out = nullptr;
    EXPECT(j.feed(a, 0, 1, x.data(), 200, &out) == 0);
    EXPECT(j.feed(b, 0, 0, y.data(), 44, &out) == 44);
    EXPECT(j.feed(a, 0, 0, y.data(), 44, &out) == 244 && out[199] == 1 && out[200] == 2);
    EXPECT(j.feed(a, 0, 1, x.data(), 200, &out) == 0 && j.feed(a, 0, 1, x.data(), 200, &out) == 0);   // too long
    EXPECT(j.feed(a, 0, 2, x.data(), 5, &out) == 0);

    AdvQueue q;
    uint8_t text[30] = {0x14}, sos[30] = {0x12}, conf[13] = {0x5C};
    q.push(text, 30); q.push(text, 30); q.push(sos, 30); q.push(conf, 13);
    auto* i1 = q.take();
    auto* i2 = q.take();
    auto* i3 = q.take();
    EXPECT(i1 && i1->data[0] == 0x12 && i2 && i2->data[0] == 0x5C && i3 && i3->data[0] == 0x14 && !q.take());
    EXPECT(q.isOurs(text, 30) && !q.isOurs(text, 29));
    i1->state = i2->state = i3->state = AdvQueue::DONE;
    for (int i = 0; i < AdvQueue::SIZE; i++) { text[1] = (uint8_t)i; q.push(text, 30); }
    q.push(conf, 13);                                   // full of texts: the confirm still gets in
    EXPECT(q.take()->data[0] == 0x5C && q.dropped == 1);
}

static void testClock() {
    const uint32_t T = 1800000000;
    Clock c;
    EXPECT(!c.observe(1000, 500, 0) && !c.observe(Clock::MAX, 500, 0) && !c.set);
    EXPECT(c.observe(T, 500, 10000) && c.now(10000) == T);
    EXPECT(!c.observe(T - 100, 1, 10000) && !c.observe(T - 5000, 1, 10000) && !c.observe(T - 5000, 2, 10000));  // never back
    EXPECT(c.observe(T + 300, 501, 10000) && c.now(10000) == T + 300);
    EXPECT(!c.observe(T + 90000, 700, 20000) && !c.observe(T + 90000, 700, 25000));     // one phone cannot jump it
    EXPECT(c.observe(T + 90010, 2, 30000) && c.now(30000) == T + 90010);                 // two sources can
    Clock d;
    d.floor = T;
    EXPECT(!d.observe(T - 100000, 500, 0) && !d.set);                                   // replay after a reboot
    EXPECT(d.observe(T + 5, 501, 1000) && d.set);
    Clock e;
    EXPECT(e.force(T, 5000) && e.now(5000) == T && e.force(T - 9999, 5000) && !e.force(5, 0));
}

static void testJournal() {
    FakeFlash f(4);                                      // 32 slots
    Journal j(f, 4);
    j.load();
    uint8_t data[200] = {42};
    j.add(1, 100, 9, data, 200);
    j.add(1, 100, 9, data, 200);                          // a repeat costs nothing
    EXPECT(f.writes == 1 && f.erases == 1 && j.liveCount() == 1 && j.has(100));
    j.add(2, 101, 9, data, 3);
    j.done(100);
    Journal k(f, 4);
    k.load();                                            // power cut
    Record r;
    EXPECT(k.liveCount() == 1 && k.has(100) && k.get(1, r) && r.id == 101 && r.len == 3 && r.kind == 2 && r.expires == 9);
    for (uint64_t id = 200; id < 200 + 320; id++) k.add(1, id, 9, data, 200);
    EXPECT(f.erases <= 42 && k.liveCount() >= 24 && k.liveCount() <= 32 && k.has(519));   // one erase per 8 records
    // torn write: the record is ignored, and the ring goes on past it
    FakeFlash g(2);
    Journal a(g, 2);
    a.load();
    a.add(1, 1, 9, data, 200);
    a.add(1, 2, 9, data, 200);
    g.m[512 + 40] ^= 1;
    Journal b(g, 2);
    b.load();
    EXPECT(b.liveCount() == 1 && !b.has(2));
    b.add(1, 3, 9, data, 200);
    EXPECT(b.has(3) && b.get(2, r) && r.id == 3);
    b.add(1, 4, 9, data, 0);
    EXPECT(!b.has(4));
}

static void testConsole() {
    Settings s;
    uint32_t w = 0;
    auto run = [&](std::string l) { return command(l.data(), s, w); };
    EXPECT(!s.ready() && run("") == Cmd::NONE && run("status") == Cmd::STATUS && run("nonsense 1") == Cmd::BAD);
    EXPECT(run("id 0") == Cmd::BAD && run("id 11") == Cmd::BAD && run("id 2.5") == Cmd::BAD && run("id x") == Cmd::BAD);
    EXPECT(run("id 3") == Cmd::SAVE_REBOOT && s.id == 3 && !s.ready());
    EXPECT(run("key 12") == Cmd::BAD && run("key " + std::string(64, 'g')) == Cmd::BAD && !s.hasKey);
    EXPECT(run("key 0A" + std::string(62, '1')) == Cmd::SAVE_REBOOT && s.key[0] == 10 && s.key[31] == 0x11 && s.ready());
    EXPECT(s.duty == 250 && run("duty 1.5") == Cmd::SAVE_REBOOT && s.duty == 150 && run("duty 50") == Cmd::BAD);
    EXPECT(run("power 10\r") == Cmd::POWER && s.power == 10 && run("power 22") == Cmd::BAD);
    EXPECT(run("time 1800000000") == Cmd::TIME && w == 1800000000 && run("id 3 4") == Cmd::BAD);
}

static void testRadio() {
    FakeSpi spi;
    RadioSetup rs;
    Sx1262 r(spi, rs);
    EXPECT(r.init() && r.ok && !r.txing && spi.resets == 1);
    EXPECT(spi.sent({0x8A, 0x00}) && spi.sent({0x9D, 0x01}) && spi.index(0x97) < 0);       // crystal: no TCXO command
    EXPECT(spi.index(0x8A) < spi.index(0x86) && spi.sent({0x86, 0x36, 0x20, 0x00, 0x00}));  // 866 MHz
    EXPECT(spi.sent({0x98, 0xD7, 0xDB}) && spi.sent({0x95, 0x02, 0x02, 0x00, 0x01}));
    EXPECT(spi.sent({0x8B, 0x00, 0x28, 0x00, 0x09, 0x12, 0x00, 0x66, 0x66}));
    EXPECT((spi.reg[0x8D8] & 0x1E) == 0x1E && (spi.reg[0x889] & 4));
    EXPECT(spi.last(0x82) == Bytes({0x82, 0xFF, 0xFF, 0xFF}) && spi.last(0x8C)[7] == 255 && spi.rx);

    Bytes msg(40, 7);
    spi.log.clear();
    EXPECT(!r.busy(1000) && r.send(msg.data(), 40, 14, 1000) && r.txing && !spi.rx && spi.txLen == 40);
    EXPECT(spi.sent({0x8E, 22, 0x04}) && spi.index(0x0E) < spi.index(0x83) && spi.fifo[39] == 7);
    EXPECT(r.busy(1001) && !r.send(msg.data(), 40, 14, 1001));
    uint8_t out[255];
    int rssi = 0;
    spi.irq = Sx1262::TXDONE;
    EXPECT(r.service(1010, out, rssi) == 0 && !r.txing && spi.rx && spi.last(0x8C)[7] == 255);
    r.send(msg.data(), 40, -20, 1100);
    EXPECT(spi.last(0x8E)[1] == 0xFF);                    // -9 dBm -> register -1
    EXPECT(r.service(1400, out, rssi) == 0 && !r.ok && r.faults == 1);                     // TX done never came
    EXPECT(r.init());

    spi.irq = Sx1262::SYNCVALID;
    r.service(2000, out, rssi);
    EXPECT(r.busy(2010) && !r.busy(2030));
    spi.receive(msg);
    EXPECT(r.service(2040, out, rssi) == 40 && rssi == -60 && out[39] == 7);
    spi.receive(msg);
    spi.irq |= Sx1262::CRCERR;
    EXPECT(r.service(2050, out, rssi) == 0 && r.crcBad == 1);
    spi.rssi = 100;                                       // -50 dBm: busy, but never for ever
    EXPECT(r.busy(3000) && r.busy(4999) && !r.busy(5000));

    spi.stuck = true;
    EXPECT(!r.init() && r.faults == 2);
    spi.stuck = false; spi.dead = true;
    EXPECT(!r.init());
    FakeSpi w;
    RadioSetup t;
    t.tcxo = true;
    Sx1262 q(w, t);
    EXPECT(q.init() && w.sent({0x97, 0x01, 0x00, 0x01, 0x40}) && w.index(0x97) < w.index(0x89) && w.index(0x89) < w.index(0x8A));
}

// The real core behind the fake radio: provisioning, clock, SOS, journal across a reboot, ACK.
static const uint32_t T = 1800000000, PHONE = 700;
struct Box {
    FakeSpi spi;
    Sx1262 radio;
    Journal sos, text;
    Node node;
    std::unique_ptr<uint8_t[]> mem{new uint8_t[sizeof(relay::Relay) + 16]};
    uint64_t t = 1000;
    Box(FakeFlash& a, FakeFlash& b, const Settings& s) : radio(spi, {}), sos(a, 4), text(b, 4), node(radio, sos, text, s) {
        radio.init();
        node.start(mem.get(), 1);
    }
    ~Box() { if (node.core) node.core->~Relay(); }
    int run(int ms) {                                     // frames sent
        int sent = 0;
        for (int i = 0; i < ms; i += 5) {
            node.tick(t += 5);
            if (radio.txing) { sent++; spi.irq |= Sx1262::TXDONE; }
        }
        return sent;
    }
    void advert(const uint8_t* b, int n) { node.advert(b, n, t += 600); }
    int queued(uint8_t p) {
        int k = 0;
        while (auto* i = node.adverts.take()) { k += i->data[0] == p; i->state = AdvQueue::DONE; }
        return k;
    }
};

static void testNode() {
    FakeFlash a(4), b(4);
    Settings s;
    uint8_t adv[relay::SOS_ADV], pres[relay::PRESENCE_ADV];
    {
        Box x(a, b, s);                                   // nothing set
        s.id = 3;
        x.node.setTime(T, x.t);
        EXPECT(!x.node.core && x.run(200000) == 0);
    }
    s.hasKey = 1;
    memset(s.key, 5, 32);
    relay::encodeSos(PHONE, T, 17000000, 81000000, 1, s.key, adv);
    relay::encodePresence(999, T, 1, s.key, pres);
    {
        Box x(a, b, s);
        x.advert(adv, sizeof adv);
        EXPECT(x.run(200000) == 0 && x.queued(0x5C) == 0);   // no clock: no confirm, the phone goes on shouting
        uint8_t user[relay::PRESENCE_ADV];
        relay::encodePresence(998, T, 0, s.key, user);
        x.advert(user, sizeof user);
        EXPECT(!x.node.clock.set);                           // only admins and relays give the time
        x.advert(pres, sizeof pres);
        EXPECT(x.node.clock.set && x.node.clock.now(x.t) == T);
        x.advert(adv, sizeof adv);
        EXPECT(x.node.core->queued(relay::SOS) == 1 && x.queued(0x5C) == 1 && x.sos.liveCount() == 1);
        EXPECT(x.run(3000) > 0);                             // shouted on the radio
        int writes = a.writes;
        x.advert(adv, sizeof adv);
        EXPECT(a.writes == writes);
    }
    Box x(a, b, s);                                          // power cut
    EXPECT(x.sos.liveCount() == 1 && x.node.core->queued(relay::SOS) == 0);
    relay::encodePresence(999, T + 100, 1, s.key, pres);
    x.advert(pres, sizeof pres);
    x.run(3000);                                             // the admin is here: the stored SOS is delivered
    EXPECT(x.node.core->queued(relay::SOS) == 1 && x.node.replayed == 1 && x.queued(0x13) == 1);

    // a neighbour's HELLO teaches the signal strength; frames for it get less power
    relay::Frame h;
    uint8_t hello[2 + 3 * relay::N] = {0}, w[255];
    h.type = relay::HELLO; h.via = 4; h.snd = 4; h.time = x.node.clock.now(x.t); h.id = 55; h.payload = hello; h.plen = sizeof hello;
    int n = relay::encode(h, s.key, w);
    x.node.heard(w, n, -60, x.t);
    EXPECT(x.node.powerFor(4, x.t) == -9 && x.node.powerFor(0, x.t) == 14 && x.node.powerFor(5, x.t) == 14);
    x.node.heard(w, n, -80, x.t);
    EXPECT(x.node.powerFor(4, x.t) == 9 && x.node.powerFor(4, x.t + 700000) == 14);

    // the admin's ACK, batched in a LINK frame, ends the storage
    uint8_t ack[2 + 10] = {5, 0, 3, 3};
    relay::put(ack + 4, relay::sosId(adv, s.key), 8);
    relay::Frame l;
    l.type = relay::LINK; l.via = 4; l.snd = 4; l.time = x.node.clock.now(x.t); l.id = 56; l.payload = ack; l.plen = sizeof ack;
    x.node.heard(w, relay::encode(l, s.key, w), -60, x.t);
    EXPECT(x.sos.liveCount() == 0);

    // a text from another relay is stored; an expired one is not replayed
    uint8_t body[3] = {1, 'a', 'b'};
    relay::Frame m;
    m.type = relay::TEXT; m.via = 4; m.next = 3; m.home = 4; m.snd = 800; m.rcv = 801; m.time = x.node.clock.now(x.t);
    m.id = 77; m.payload = body; m.plen = 3;
    x.node.heard(w, relay::encode(m, s.key, w), -60, x.t);
    EXPECT(x.text.liveCount() == 1);
    Box y(a, b, s);
    y.node.setTime(T + 5000, y.t);
    y.run(3000);
    EXPECT(y.text.liveCount() == 0 && y.node.replayed == 0);
}

int main() {
    struct { const char* name; void (*fn)(); } tests[] = {{"uart, de-duplication, advert parsing and queue", testLink},
        {"clock rules", testClock}, {"journal", testJournal}, {"console", testConsole}, {"SX1262 on a fake SPI", testRadio},
        {"node with the real core", testNode}};
    int bad = 0;
    for (auto& t : tests) {
        int before = failures;
        t.fn();
        printf("%s  %s\n", failures == before ? "PASS" : "FAIL", t.name);
        bad += failures != before;
    }
    printf("core object with firmware tables: %zu bytes\n", sizeof(relay::Relay));
    printf("%zu groups, %d failed; %d checks, %d failed\n", sizeof tests / sizeof *tests, bad, checks, failures);
    return bad != 0;
}
