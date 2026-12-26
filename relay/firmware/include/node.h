// Board A: the relay core joined to the radio, the adverts, the clock and the flash journal. Call from one task only.
#pragma once
#include <new>
#include "relay.h"
#include "clock.h"
#include "console.h"
#include "journal.h"
#include "sx1262.h"

namespace fw {

class Node : public relay::Radio, public relay::Phones {
public:
    enum Kind : uint8_t { K_ADVERT = 1, K_RADIO = 2 };
    Clock clock;
    AdvQueue adverts;
    Sx1262& radio;
    Settings cfg;
    relay::Relay* core = nullptr;           // null until id and key are set: nothing is ever sent
    uint32_t replayed = 0;

    Node(Sx1262& r, Journal& sosLog, Journal& textLog, const Settings& s) : radio(r), cfg(s), sos(sosLog), text(textLog) {}

    void start(void* mem, uint32_t seed) {
        sos.load(); text.load();
        if (!cfg.ready()) return;
        relay::Config c{};
        c.id = cfg.id; memcpy(c.key, cfg.key, 32); c.duty = cfg.duty / 10000.0; c.seed = seed;
        core = new (mem) relay::Relay(c, *this, *this);
    }

    /** Service data heard over Bluetooth, by this board or a scanner. */
    void advert(const uint8_t* b, int n, uint64_t t) {
        now = t;
        if (!core || n < 1 || n > MAX_ITEM || adverts.isOurs(b, n) || dedup.seen(b, n, t)) return;
        if (n == relay::PRESENCE_ADV && b[0] == relay::ADV_PRESENCE && (b[9] & 1) && relay::advTagged(cfg.key, b, 10))
            tell((uint32_t)relay::get(b + 5, 4), (uint32_t)relay::get(b + 1, 4), t);
        if (!clock.set || !core->onAdvert(b, n, t)) return;
        acked(b, n);
        if (n == relay::SOS_ADV && b[0] == relay::ADV_SOS) {
            int age = (int16_t)(uint16_t)(clock.now(t) - (uint32_t)relay::get(b + 5, 2));
            sos.add(K_ADVERT, relay::sosId(b, cfg.key), clock.now(t) - (uint32_t)age + relay::ttl(relay::SOS), b, n);
        } else {
            keep(K_ADVERT, b, n);
        }
    }

    /** Everything periodic: radio events, the core, stored messages, a dead radio. */
    void tick(uint64_t t) {
        now = t;
        if (!core) return;
        uint8_t b[255];
        int rssi = 0;
        int n = radio.service(t, b, rssi);
        if (n) heard(b, n, rssi, t);
        if (!radio.ok && t >= retryAt) { retryAt = t + 1000; radio.init(); }
        if (!clock.set) return;
        if (t >= replayAt && replayAt != DONE) replay(t);
        core->tick(t);
    }

    void heard(const uint8_t* b, int n, int rssi, uint64_t t) {
        relay::Frame f;
        if (!core || !relay::decode(b, n, cfg.key, f) || f.via < 1 || f.via > relay::N || f.via == cfg.id) return;
        if (f.type == relay::HELLO || f.type == relay::LINK) tell(f.time, f.via, t);
        if (f.type == relay::HELLO) link[f.via - 1] = {(int16_t)rssi, t, true};
        if (!clock.set) return;
        core->onRadio(b, n, t);
        acked(b, n);
        if (f.next == 0 || f.next == cfg.id) keep(K_RADIO, b, n);
    }

    void setTime(uint32_t unix, uint64_t t) {
        if (clock.force(unix, t) && core) core->setEpoch(clock.now(t), t);
    }

    /** Adaptive power: a frame for one neighbour is sent only as strong as needed, assuming its HELLOs (always full
     *  power, same setting everywhere) show the path loss. Everything else goes at the set power. */
    static constexpr int TARGET_DBM = -85;
    int powerFor(uint8_t next, uint64_t t) const {
        if (next < 1 || next > relay::N) return cfg.power;
        const Link& l = link[next - 1];
        if (!l.known || t - l.at > 600000 || l.rssi <= TARGET_DBM) return cfg.power;
        int p = cfg.power - (l.rssi - TARGET_DBM);
        return p < -9 ? -9 : p;
    }

    // relay::Radio and relay::Phones
    bool busy() override { return radio.busy(now); }
    void send(relay::Mode, const uint8_t* b, int n) override { radio.send(b, n, n > 3 ? powerFor(b[3], now) : cfg.power, now); }
    void listen(relay::Mode) override {}   // the driver returns to RX by itself
    void deliver(uint32_t, const uint8_t* b, int n) override { acked(b, n); adverts.push(b, n); }

private:
    static constexpr uint64_t DONE = ~0ull;
    struct Link { int16_t rssi; uint64_t at; bool known; };
    Journal& sos;
    Journal& text;
    Dedup dedup;
    Link link[relay::N] = {};
    uint64_t now = 0, replayAt = 0, retryAt = 0;
    int cursor = 0;

    void tell(uint32_t unix, uint32_t src, uint64_t t) {
        if (clock.observe(unix, src, t)) core->setEpoch(clock.now(t), t);
    }

    /** Journals a tagged, still valid SOS or TEXT frame. */
    void keep(uint8_t kind, const uint8_t* b, int n) {
        relay::Frame f;
        if (!relay::decode(b, n, cfg.key, f) || (f.type != relay::SOS && f.type != relay::TEXT)) return;
        uint32_t u = clock.now(now), end = f.time + relay::ttl(f.type);
        if (f.time > u + 120 || u > end) return;
        (f.type == relay::SOS ? sos : text).add(kind, f.id, end, b, n);
    }

    /** An end-to-end ACK (own frame or batched in a LINK frame) ends the need to keep its message. */
    void acked(const uint8_t* b, int n) {
        relay::Frame f;
        if (!relay::decode(b, n, cfg.key, f)) return;
        auto drop = [&](uint64_t id) { sos.done(id); text.done(id); };
        if (f.type == relay::ACK && f.plen == 8) drop(relay::get(f.payload, 8));
        if (f.type == relay::LINK && f.plen >= 2 && f.payload[0] == 5)   // [5, h, h hop ids, (next, home, id)...]
            for (int i = 2 + 8 * f.payload[1]; i + 10 <= f.plen; i += 10) drop(relay::get(f.payload + i + 2, 8));
    }

    // after a reboot: hand the core one stored message every 100 ms, SOS first
    void replay(uint64_t t) {
        replayAt = t + 100;
        for (; cursor < sos.size() + text.size(); cursor++) {
            Journal& j = cursor < sos.size() ? sos : text;
            int i = cursor < sos.size() ? cursor : cursor - sos.size();
            Record r;
            if (!j.get(i, r)) continue;
            if (clock.now(t) > r.expires) { j.drop(i); continue; }
            if (r.kind == K_RADIO) core->onRadio(r.data, r.len, t);
            else core->onAdvert(r.data, r.len, t);
            replayed++;
            cursor++;
            return;
        }
        replayAt = DONE;
    }
};

}  // namespace fw
