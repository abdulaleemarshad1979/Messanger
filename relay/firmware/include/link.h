// Bytes between the air and the relay core: UART framing (boards B, C -> A), repeat filter, advert parsing and the
// queue of adverts to send. Plain C++, no heap.
#pragma once
#include <cstdint>
#include <cstddef>
#include <cstddef>
#include <cstring>

namespace fw {

constexpr int MAX_ITEM = 252;   // service data of one advert: AD length byte 255 - type - 16-bit UUID

inline uint16_t crc16(const uint8_t* b, int n, uint16_t c = 0xFFFF) {   // CCITT
    for (int i = 0; i < n; i++) {
        c ^= (uint16_t)(b[i] << 8);
        for (int k = 0; k < 8; k++) c = (uint16_t)(c & 0x8000 ? c << 1 ^ 0x1021 : c << 1);
    }
    return c;
}

// UART frame: A5 len item(len) crc16-LE over len and item.
constexpr uint8_t SYNC = 0xA5;
inline int uartEncode(const uint8_t* b, int n, uint8_t out[MAX_ITEM + 4]) {
    if (n < 1 || n > MAX_ITEM) return 0;
    out[0] = SYNC; out[1] = (uint8_t)n;
    memcpy(out + 2, b, (size_t)n);
    uint16_t c = crc16(out + 1, n + 1);
    out[n + 2] = (uint8_t)c; out[n + 3] = (uint8_t)(c >> 8);
    return n + 4;
}
struct UartRx {
    uint8_t buf[MAX_ITEM + 3];   // len item crc
    int have = -1;               // -1: looking for SYNC
    uint32_t bad = 0;
    /** Item length when this byte completes a good frame (item at buf + 1), else 0. */
    int feed(uint8_t x) {
        if (have < 0) { if (x == SYNC) have = 0; return 0; }
        if (have == 0 && (x < 1 || x > MAX_ITEM)) { have = x == SYNC ? 0 : -1; bad++; return 0; }
        buf[have++] = x;
        int n = buf[0];
        if (have < n + 3) return 0;
        have = -1;
        if (crc16(buf, n + 1) != (uint16_t)(buf[n + 1] | buf[n + 2] << 8)) { bad++; return 0; }
        return n;
    }
};

/** True if the same bytes passed less than WINDOW ago. A repeat does not restart the window, so a phone that keeps
 *  shouting still gets through twice a second (the core needs repeats: presence, confirms, "no room"). */
struct Dedup {
    static constexpr uint32_t WINDOW = 500;
    struct { uint32_t hash, at; bool used; } e[256] = {};
    bool seen(const uint8_t* b, int n, uint64_t t) {
        uint32_t h = 2166136261u;
        for (int i = 0; i < n; i++) h = (h ^ b[i]) * 16777619u;
        auto& x = e[h & 255];                                // a collision only lets a repeat through
        if (x.used && x.hash == h && (uint32_t)t - x.at < WINDOW) return true;
        x = {h, (uint32_t)t, true};
        return false;
    }
};

/** Service data of UUID 0xFFF0 inside advertising data. Length, or 0. */
inline int serviceData(const uint8_t* ad, int n, const uint8_t** out) {
    for (int i = 0; i + 1 < n && ad[i]; i += ad[i] + 1) {
        int len = ad[i];
        if (i + 1 + len > n) break;
        if (len > 3 && ad[i + 1] == 0x16 && ad[i + 2] == 0xF0 && ad[i + 3] == 0xFF) { *out = ad + i + 4; return len - 3; }
    }
    return 0;
}

/** The controller hands a long extended advert over in several reports (status 1: more follows, 0: last, 2: cut). */
struct AdvJoin {
    struct Part { uint8_t addr[6], sid; int len; bool used; uint8_t data[256]; } part[4] = {};
    int next = 0;
    int feed(const uint8_t addr[6], uint8_t sid, int status, const uint8_t* d, int n, const uint8_t** out) {
        Part* p = nullptr;
        for (auto& x : part) if (x.used && x.sid == sid && !memcmp(x.addr, addr, 6)) p = &x;
        if (!p) {
            if (status == 0) { *out = d; return n; }
            if (status != 1) return 0;
            p = &part[next]; next = (next + 1) % 4;
            memcpy(p->addr, addr, 6); p->sid = sid; p->len = 0; p->used = true;
        }
        if (status == 2 || p->len + n > (int)sizeof p->data) { p->used = false; return 0; }
        memcpy(p->data + p->len, d, (size_t)n);
        p->len += n;
        if (status != 0) return 0;
        p->used = false;
        *out = p->data;
        return p->len;
    }
};

/** Adverts waiting to go on air, most urgent first. Sent bytes are remembered so our own echoes can be ignored. */
struct AdvQueue {
    static constexpr int SIZE = 32;
    enum State : uint8_t { FREE, WAITING, ON_AIR, DONE };
    struct Item { State state; uint8_t prio, len; uint32_t seq; uint8_t data[MAX_ITEM]; } item[SIZE] = {};
    uint32_t seq = 0, dropped = 0;
    // 0: confirms and SOS, 1: ACK, 2: the rest. A frame's first byte is version(4) type(3) pos(1).
    static uint8_t prio(const uint8_t* b) {
        if (b[0] == 0x5C || b[0] == 0x5F) return 0;
        int type = (b[0] >> 1) & 7;
        return type == 1 ? 0 : type == 3 ? 1 : 2;
    }
    bool isOurs(const uint8_t* b, int n) const {
        for (auto& x : item) if (x.state != FREE && x.len == n && !memcmp(x.data, b, (size_t)n)) return true;
        return false;
    }
    void push(const uint8_t* b, int n) {
        if (n < 1 || n > MAX_ITEM) { dropped++; return; }
        for (auto& x : item)
            if ((x.state == WAITING || x.state == ON_AIR) && x.len == n && !memcmp(x.data, b, (size_t)n)) return;
        uint8_t p = prio(b);
        Item* v = nullptr;
        for (auto& x : item) {
            if (x.state == FREE) { v = &x; break; }
            if (x.state == DONE && (!v || x.seq < v->seq)) v = &x;   // oldest sent one
        }
        if (!v) {
            for (auto& x : item)
                if (x.state == WAITING && x.prio > p && (!v || x.prio > v->prio)) v = &x;
            dropped++;                                               // either the new one or the one it replaces
            if (!v) return;
        }
        v->state = WAITING; v->prio = p; v->len = (uint8_t)n; v->seq = ++seq;
        memcpy(v->data, b, (size_t)n);
    }
    Item* take() {
        Item* v = nullptr;
        for (auto& x : item)
            if (x.state == WAITING && (!v || x.prio < v->prio || (x.prio == v->prio && x.seq < v->seq))) v = &x;
        if (v) v->state = ON_AIR;
        return v;
    }
};

}  // namespace fw
