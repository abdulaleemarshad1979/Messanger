// Undelivered SOS and texts in flash, to survive a power cut. A ring of 512-byte records; a sector is erased only when
// the ring enters it, and "done" just clears one byte (NOR flash can clear bits without an erase).
#pragma once
#include "link.h"

namespace fw {

struct Flash {   // offsets inside one region
    virtual bool read(uint32_t at, void* p, int n) = 0;
    virtual bool write(uint32_t at, const void* p, int n) = 0;
    virtual bool erase(uint32_t at) = 0;   // one 4096-byte sector
};

struct Record {
    uint32_t magic, seq;
    uint64_t id;
    uint32_t expires;                // unix seconds
    uint8_t kind, len, live, pad;    // live: 0xFF until done, not covered by the CRC
    uint16_t crc, pad2;
    uint8_t data[MAX_ITEM + 4];
};
static_assert(sizeof(Record) <= 512, "record slot");

class Journal {
public:
    static constexpr int SLOT = 512, PER_SECTOR = 4096 / SLOT, MAX_SLOTS = 384;
    static constexpr uint32_t MAGIC = 0x314A5652;
    uint32_t failed = 0;

    Journal(Flash& f, int sectors) : flash(f), slots(sectors * PER_SECTOR > MAX_SLOTS ? MAX_SLOTS : sectors * PER_SECTOR) {}

    void load() {
        uint32_t top = 0;
        head = 0;
        for (int i = 0; i < slots; i++) {
            Record r;
            used[i] = live[i] = false;
            if (!read(i, r)) continue;
            used[i] = true; live[i] = r.live == 0xFF; ids[i] = r.id;
            if (r.seq >= top) { top = r.seq; head = (i + 1) % slots; }
        }
        seq = top;
    }
    bool has(uint64_t id) const { for (int i = 0; i < slots; i++) if (used[i] && ids[i] == id) return true; return false; }
    int liveCount() const { int n = 0; for (int i = 0; i < slots; i++) n += live[i]; return n; }
    int size() const { return slots; }

    /** Once per id: repeats of one message cost no flash. */
    void add(uint8_t kind, uint64_t id, uint32_t expires, const uint8_t* b, int len) {
        if (len < 1 || len > 255 || has(id)) return;
        for (int tries = 0; tries <= PER_SECTOR; tries++, head = (head + 1) % slots) {
            if (head % PER_SECTOR == 0) {
                if (!flash.erase((uint32_t)head * SLOT)) { failed++; return; }
                for (int i = head; i < head + PER_SECTOR; i++) used[i] = live[i] = false;
            } else if (!blank(head)) continue;                       // torn by a power cut
            Record r;
            memset(&r, 0xFF, sizeof r);
            r.magic = MAGIC; r.seq = ++seq; r.id = id; r.expires = expires; r.kind = kind; r.len = (uint8_t)len;
            memcpy(r.data, b, (size_t)len);
            r.crc = sum(r);
            if (!flash.write((uint32_t)head * SLOT, &r, sizeof r)) { failed++; return; }
            used[head] = live[head] = true; ids[head] = id;
            head = (head + 1) % slots;
            return;
        }
    }
    void done(uint64_t id) { for (int i = 0; i < slots; i++) if (live[i] && ids[i] == id) drop(i); }
    void drop(int i) {
        uint8_t zero = 0;
        if (!flash.write((uint32_t)i * SLOT + offsetof(Record, live), &zero, 1)) failed++;
        live[i] = false;
    }
    /** The live record in slot [i], if any. */
    bool get(int i, Record& r) { return live[i] && read(i, r); }

private:
    Flash& flash;
    int slots, head = 0;
    uint32_t seq = 0;
    uint64_t ids[MAX_SLOTS] = {};
    bool used[MAX_SLOTS] = {}, live[MAX_SLOTS] = {};

    static uint16_t sum(const Record& r) {
        uint16_t c = crc16((const uint8_t*)&r.seq, (int)(offsetof(Record, live) - offsetof(Record, seq)));
        return crc16(r.data, r.len, c);
    }
    bool read(int i, Record& r) {
        return flash.read((uint32_t)i * SLOT, &r, sizeof r) && r.magic == MAGIC && r.len && r.crc == sum(r);
    }
    bool blank(int i) {
        uint8_t b[sizeof(Record)];
        if (!flash.read((uint32_t)i * SLOT, b, sizeof b)) return false;
        for (uint8_t x : b) if (x != 0xFF) return false;
        return true;
    }
};

}  // namespace fw
