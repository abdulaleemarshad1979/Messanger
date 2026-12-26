// Wire format. All integers little endian, written byte by byte.
//  0 ver(4) type(3) hasPos(1) | 1 attempt(4) unused(4), was a hop limit | 2 via | 3 next | 4 home | 5 id(8) | 13 sender(4)
//  17 receiver(4) | 21 time(4) | 25 [lat(4) lon(4)] | payload | tag(8)
// The tag is HMAC-SHA256 (network key) over every byte before it, cut to 8 bytes; each relay re-tags what it sends.
// Payload of SOS/TEXT/VOICE is sealed by the phones and is opaque to relays.
#pragma once
#include "sha256.h"

namespace relay {

constexpr int VERSION = 1, MAX_FRAME = 255, HEADER = 25, TAG = 8, POS = 8;
constexpr int MAX_PAYLOAD = MAX_FRAME - HEADER - TAG;
constexpr int FRAG_DATA = MAX_PAYLOAD - 2;   // VOICE payload: index, count, data
constexpr int MAX_CLIP = 8192;
constexpr int MAX_FRAGS = (MAX_CLIP + FRAG_DATA - 1) / FRAG_DATA;
constexpr uint32_t ADMIN = 0xFFFFFFFF;       // receiver "any admin". Relay ids are 1..N, phone ids >= 256.

enum Type : uint8_t { SOS = 1, TEXT, ACK, VOICE, HELLO, PRESENCE, LINK };  // LINK: relay-to-relay control
enum Mode : uint8_t { LORA, FSK };

struct Frame {
    uint8_t type = 0, attempt = 0, hop = 6, via = 0, next = 0, home = 0;
    uint64_t id = 0;
    uint32_t snd = 0, rcv = 0, time = 0;
    bool hasPos = false;
    int32_t lat = 0, lon = 0;                // degrees * 1e6
    const uint8_t* payload = nullptr;        // points into the decoded buffer
    int plen = 0;
};

inline void put(uint8_t* p, uint64_t v, int n) { for (int i = 0; i < n; i++) p[i] = (uint8_t)(v >> (8 * i)); }
inline uint64_t get(const uint8_t* p, int n) { uint64_t v = 0; for (int i = 0; i < n; i++) v |= (uint64_t)p[i] << (8 * i); return v; }

inline void tagOf(const uint8_t* key, const uint8_t* b, int n, uint8_t out[TAG]) {
    uint8_t mac[32];
    hmac_sha256(key, 32, b, (size_t)n, mac);
    memcpy(out, mac, TAG);
}

/** Frame length, or 0 if it does not fit. */
inline int encode(const Frame& f, const uint8_t key[32], uint8_t out[MAX_FRAME]) {
    int o = HEADER + (f.hasPos ? POS : 0);
    if (f.plen < 0 || o + f.plen + TAG > MAX_FRAME) return 0;
    out[0] = (uint8_t)(VERSION << 4 | (f.type & 7) << 1 | (f.hasPos ? 1 : 0));
    out[1] = (uint8_t)((f.attempt & 15) << 4 | (f.hop & 15));
    out[2] = f.via; out[3] = f.next; out[4] = f.home;
    put(out + 5, f.id, 8); put(out + 13, f.snd, 4); put(out + 17, f.rcv, 4); put(out + 21, f.time, 4);
    if (f.hasPos) { put(out + 25, (uint32_t)f.lat, 4); put(out + 29, (uint32_t)f.lon, 4); }
    if (f.plen) memmove(out + o, f.payload, (size_t)f.plen);
    tagOf(key, out, o + f.plen, out + o + f.plen);
    return o + f.plen + TAG;
}

/** False for anything malformed or not tagged with the key. */
inline bool decode(const uint8_t* b, int len, const uint8_t key[32], Frame& f) {
    if (!b || len < HEADER + TAG || len > MAX_FRAME || b[0] >> 4 != VERSION) return false;
    f.type = (b[0] >> 1) & 7;
    f.hasPos = b[0] & 1;
    int o = HEADER + (f.hasPos ? POS : 0);
    if (f.type < SOS || len < o + TAG) return false;
    uint8_t t[TAG], diff = 0;
    tagOf(key, b, len - TAG, t);
    for (int i = 0; i < TAG; i++) diff |= t[i] ^ b[len - TAG + i];
    if (diff) return false;
    f.attempt = b[1] >> 4; f.hop = b[1] & 15; f.via = b[2]; f.next = b[3]; f.home = b[4];
    f.id = get(b + 5, 8); f.snd = (uint32_t)get(b + 13, 4); f.rcv = (uint32_t)get(b + 17, 4); f.time = (uint32_t)get(b + 21, 4);
    f.lat = f.hasPos ? (int32_t)get(b + 25, 4) : 0;
    f.lon = f.hasPos ? (int32_t)get(b + 29, 4) : 0;
    f.payload = b + o;
    f.plen = len - o - TAG;
    return true;
}

/** Seconds a frame stays valid after its time field. */
inline uint32_t ttl(uint8_t type) {
    return type == SOS || type == TEXT || type == ACK ? 900 : type == VOICE ? 600 : type == LINK ? 30 : 120;
}

/** Time on air in microseconds. LoRa SF7/125 kHz CR 4/5 (Semtech AN1200.13); FSK 100 kbit/s + 10 bytes of framing. */
inline uint32_t airtimeUs(Mode m, int bytes) {
    if (m == FSK) return (uint32_t)(bytes + 10) * 80;
    int num = 8 * bytes - 28 + 28 + 16;                        // 8n - 4*SF + 28 + 16
    int sym = 8 + (num > 0 ? (num + 27) / 28 * 5 : 0);
    return (uint32_t)((12.25 + sym) * 1024);
}

// ---- Bluetooth adverts (legacy: 31 bytes, 24 usable for data). First bytes differ from a frame's 0x1_.
// SOS:      0x5B phone(4) time&0xFFFF(2) lat(3) lon(3) flags(1) tag(6) = 20 bytes; the phone repeats it unchanged.
// confirm:  0x5C phone(4) time(2) tag(6), relay to phone.
// fragment: 0x5D key(4) index count data(<=17): one frame in pieces, for phones without extended advertising.
// presence: 0x5E phone(4) time(4) flags(1, bit 0 = admin) tag(6), phone to relay.
// frame confirm: 0x5F frame id(8) tag(6), relay to phone.
constexpr int SOS_ADV = 20, CONFIRM = 13, PRESENCE_ADV = 16, FRAME_CONFIRM = 15, ADV_TAG = 6, PIECE = 17, MAX_PIECES = MAX_FRAME / PIECE;
constexpr uint8_t ADV_SOS = 0x5B, ADV_CONFIRM = 0x5C, ADV_PIECE = 0x5D, ADV_PRESENCE = 0x5E, ADV_FRAME_CONFIRM = 0x5F;

/** Writes the advert tag over b[0..n) at b + n. */
inline void advTag(const uint8_t* key, uint8_t* b, int n) {
    uint8_t mac[32];
    hmac_sha256(key, 32, b, (size_t)n, mac);
    memcpy(b + n, mac, ADV_TAG);
}
inline bool advTagged(const uint8_t* key, const uint8_t* b, int n) {
    uint8_t mac[32], diff = 0;
    hmac_sha256(key, 32, b, (size_t)n, mac);
    for (int i = 0; i < ADV_TAG; i++) diff |= mac[i] ^ b[n + i];
    return !diff;
}
/** The id of a 20-byte SOS, so its sender recognises the admin's ACK: bytes 8..15 of the HMAC of its first 14. */
inline uint64_t sosId(const uint8_t* adv, const uint8_t* key) {
    uint8_t mac[32];
    hmac_sha256(key, 32, adv, 14, mac);
    return get(mac + 8, 8);
}
inline void encodePresence(uint32_t phone, uint32_t time, uint8_t flags, const uint8_t key[32], uint8_t out[PRESENCE_ADV]) {
    out[0] = ADV_PRESENCE;
    put(out + 1, phone, 4); put(out + 5, time, 4);
    out[9] = flags;
    advTag(key, out, 10);
}
inline void encodeFrameConfirm(uint64_t id, const uint8_t key[32], uint8_t out[FRAME_CONFIRM]) {
    out[0] = ADV_FRAME_CONFIRM;
    put(out + 1, id, 8);
    advTag(key, out, 9);
}

inline void encodeSos(uint32_t phone, uint32_t time, int32_t lat, int32_t lon, uint8_t flags, const uint8_t key[32], uint8_t out[SOS_ADV]) {
    out[0] = ADV_SOS;
    put(out + 1, phone, 4); put(out + 5, time & 0xFFFF, 2);
    put(out + 7, (uint64_t)(lat + 90000000LL) * 0xFFFFFF / 180000000, 3);
    put(out + 10, (uint64_t)(lon + 180000000LL) * 0xFFFFFF / 360000000, 3);
    out[13] = flags;
    advTag(key, out, 14);
}

}  // namespace relay
