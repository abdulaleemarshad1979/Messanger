// Built without exceptions/RTTI and searched for allocator symbols: the core must not use the heap.
#include "../core/relay.h"
struct R : relay::Radio { bool busy() override { return false; } void send(relay::Mode, const uint8_t*, int) override {} void listen(relay::Mode) override {} };
struct P : relay::Phones { void deliver(uint32_t, const uint8_t*, int) override {} };
void drive(relay::Relay& r, const uint8_t* b, int n, uint64_t t) { r.phoneSeen(300, true, t); r.onPhone(b, n, t); r.onRadio(b, n, t); r.tick(t); }
relay::Relay* make() { static R radio; static P phones; static relay::Relay r({1, {0}}, radio, phones); return &r; }
