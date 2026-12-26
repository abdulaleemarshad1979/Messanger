// The real relay core on a PC, one relay, no radio neighbours. relay_ble.py is its Bluetooth side.
// in:  one advert per line, hex.   out: "<phone id hex> <frame hex>" for each delivery.
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <ctime>
#include <memory>
#include <poll.h>
#include <string>
#include <unistd.h>
#include "../core/relay.h"
using namespace relay;
struct NoRadio : Radio {
    bool busy() override { return false; }
    void send(Mode, const uint8_t*, int) override {}
    void listen(Mode) override {}
};
struct Out : Phones {
    void deliver(uint32_t phone, const uint8_t* b, int n) override {
        printf("%08X ", phone);
        for (int i = 0; i < n; i++) printf("%02x", b[i]);
        puts(""); fflush(stdout);
    }
};
int main(int argc, char** argv) {   // argv[1]: network key, 64 hex digits
    if (argc < 2 || std::string(argv[1]).size() != 64) return fprintf(stderr, "usage: bridge <key hex>\n"), 2;
    Config c{};
    c.id = 5; c.duty = 0.025; c.epoch = (uint32_t)time(nullptr);
    for (int i = 0; i < 32; i++) c.key[i] = (uint8_t)strtoul(std::string(argv[1] + 2 * i, 2).c_str(), nullptr, 16);
    NoRadio radio; Out out;
    auto r = std::make_unique<Relay>(c, radio, out);
    auto t0 = std::chrono::steady_clock::now();
    auto ms = [&] { return (uint64_t)std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count(); };
    std::string buf;
    for (pollfd p{0, POLLIN, 0};;) {
        if (poll(&p, 1, 5) > 0) {
            char b[4096]; ssize_t n = read(0, b, sizeof b);
            if (n <= 0) return 0;
            buf.append(b, (size_t)n);
        }
        for (size_t e; (e = buf.find('\n')) != std::string::npos; buf.erase(0, e + 1)) {
            uint8_t a[MAX_FRAME]; int n = 0;
            for (size_t i = 0; i + 1 < e && n < MAX_FRAME; i += 2) a[n++] = (uint8_t)strtoul(buf.substr(i, 2).c_str(), nullptr, 16);
            r->onAdvert(a, n, ms());
        }
        r->tick(ms());
    }
}
