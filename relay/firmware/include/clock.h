// Wall clock of a relay with no RTC and no internet. Sources: tagged presence of admin phones, tagged HELLO/LINK
// frames of other relays (both stamped with the sender's own "now"; forwarded frames keep older times, do not use them).
#pragma once
#include <cstdint>

namespace fw {

struct Clock {
    static constexpr uint32_t MIN = 1767225600u, MAX = 1924992000u;   // 2026-01-01 .. 2031-01-01
    static constexpr int STEP = 600;
    bool set = false;
    uint32_t epoch = 0;                 // unix seconds at t = 0
    uint32_t floor = 0;                 // last time saved in NVS: real time cannot be much before it
    struct { uint32_t src, epoch; uint64_t at; bool used; } odd = {};

    uint32_t now(uint64_t t) const { return epoch + (uint32_t)(t / 1000); }
    /** A trusted person typed it on the console. */
    bool force(uint32_t unix, uint64_t t) {
        if (unix < MIN || unix >= MAX) return false;
        epoch = unix - (uint32_t)(t / 1000); set = true; floor = 0; odd.used = false;
        return true;
    }
    /** [src]: relay id or phone id. True if the clock changed. */
    bool observe(uint32_t unix, uint32_t src, uint64_t t) {
        if (unix < MIN || unix >= MAX) return false;
        uint32_t c = unix - (uint32_t)(t / 1000);
        if (!set) {
            if (floor && unix + STEP < floor) return agree(c, src, t);
        } else {
            int64_t d = (int64_t)c - epoch;
            if (d <= 0) return false;                        // running clocks never step back: replays only show the past
            if (d > STEP) return agree(c, src, t);
        }
        epoch = c; set = true; odd.used = false;
        return true;
    }
private:
    // a surprising time needs a second, different source saying the same within 10 minutes
    bool agree(uint32_t c, uint32_t src, uint64_t t) {
        int64_t d = (int64_t)c - odd.epoch;
        if (odd.used && odd.src != src && d >= -300 && d <= 300 && t - odd.at < 600000) {
            epoch = d > 0 ? c : odd.epoch; set = true; odd.used = false;
            return true;
        }
        odd = {src, c, t, true};
        return false;
    }
};

}  // namespace fw
