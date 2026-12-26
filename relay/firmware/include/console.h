// Settings and the USB console commands. The key is never printed.
#pragma once
#include <cstdint>
#include <cstdlib>
#include <cstring>

namespace fw {

struct Settings {   // stored in NVS as one blob
    uint8_t id = 0, hasKey = 0;
    int8_t power = 14;            // dBm into the antenna
    uint16_t duty = 250;          // hundredths of a percent
    uint8_t key[32] = {};
    bool ready() const { return id >= 1 && id <= 10 && hasKey; }
};

enum class Cmd { NONE, BAD, SAVE_REBOOT, POWER, TIME, STATUS };

/** Changes [s] as asked. TIME puts the unix seconds in [when]. */
inline Cmd command(char* line, Settings& s, uint32_t& when) {
    char* save = nullptr;
    char* c = strtok_r(line, " \t\r\n", &save);
    if (!c) return Cmd::NONE;
    char* a = strtok_r(nullptr, " \t\r\n", &save);
    if (strtok_r(nullptr, " \t\r\n", &save)) return Cmd::BAD;
    if (!strcmp(c, "status") && !a) return Cmd::STATUS;
    if (!a) return Cmd::BAD;
    if (!strcmp(c, "key")) {
        uint8_t k[32];
        if (strlen(a) != 64 || strspn(a, "0123456789abcdefABCDEF") != 64) return Cmd::BAD;
        for (int i = 0; i < 32; i++) { char h[3] = {a[2 * i], a[2 * i + 1], 0}; k[i] = (uint8_t)strtoul(h, nullptr, 16); }
        memcpy(s.key, k, 32); s.hasKey = 1;
        return Cmd::SAVE_REBOOT;
    }
    char* end = nullptr;
    double v = strtod(a, &end);
    if (end == a || *end) return Cmd::BAD;
    if (!strcmp(c, "id") && v >= 1 && v <= 10 && v == (int)v) { s.id = (uint8_t)v; return Cmd::SAVE_REBOOT; }
    if (!strcmp(c, "duty") && v >= 0.1 && v <= 10) { s.duty = (uint16_t)(v * 100 + 0.5); return Cmd::SAVE_REBOOT; }
    if (!strcmp(c, "power") && v >= -9 && v <= 14 && v == (int)v) { s.power = (int8_t)v; return Cmd::POWER; }
    if (!strcmp(c, "time") && v > 0 && v < 4294967295.0) { when = (uint32_t)v; return Cmd::TIME; }
    return Cmd::BAD;
}

}  // namespace fw
