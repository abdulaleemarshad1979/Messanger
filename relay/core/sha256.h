// SHA-256 (FIPS 180-4) and HMAC (RFC 2104), written plainly. Checked against published vectors in test/test.cpp.
#pragma once
#include <stdint.h>
#include <string.h>

namespace relay {

struct Sha256 {
    uint32_t h[8] = {0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19};
    uint8_t block[64];
    uint64_t n = 0;

    static uint32_t ror(uint32_t x, int k) { return (x >> k) | (x << (32 - k)); }
    void compress() {
        static const uint32_t K[64] = {
            0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
            0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
            0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
            0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
            0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
            0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
            0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
            0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2};
        uint32_t w[64], v[8];
        for (int i = 0; i < 16; i++)
            w[i] = (uint32_t)block[4 * i] << 24 | (uint32_t)block[4 * i + 1] << 16 | (uint32_t)block[4 * i + 2] << 8 | block[4 * i + 3];
        for (int i = 16; i < 64; i++)
            w[i] = w[i - 16] + (ror(w[i - 15], 7) ^ ror(w[i - 15], 18) ^ (w[i - 15] >> 3)) + w[i - 7] +
                   (ror(w[i - 2], 17) ^ ror(w[i - 2], 19) ^ (w[i - 2] >> 10));
        memcpy(v, h, sizeof v);
        for (int i = 0; i < 64; i++) {
            uint32_t t1 = v[7] + (ror(v[4], 6) ^ ror(v[4], 11) ^ ror(v[4], 25)) + ((v[4] & v[5]) ^ (~v[4] & v[6])) + K[i] + w[i];
            uint32_t t2 = (ror(v[0], 2) ^ ror(v[0], 13) ^ ror(v[0], 22)) + ((v[0] & v[1]) ^ (v[0] & v[2]) ^ (v[1] & v[2]));
            memmove(v + 1, v, 7 * sizeof *v);
            v[4] += t1;
            v[0] = t1 + t2;
        }
        for (int i = 0; i < 8; i++) h[i] += v[i];
    }
    void add(const uint8_t* p, size_t len) {
        for (size_t i = 0; i < len; i++) {
            block[n++ % 64] = p[i];
            if (n % 64 == 0) compress();
        }
    }
    void finish(uint8_t out[32]) {
        uint64_t bits = n * 8;
        uint8_t b = 0x80;
        add(&b, 1);
        for (b = 0; n % 64 != 56;) add(&b, 1);
        for (int i = 7; i >= 0; i--) { b = (uint8_t)(bits >> (8 * i)); add(&b, 1); }
        for (int i = 0; i < 32; i++) out[i] = (uint8_t)(h[i / 4] >> (24 - 8 * (i % 4)));
    }
};

inline void hmac_sha256(const uint8_t* key, size_t klen, const uint8_t* msg, size_t len, uint8_t out[32]) {
    uint8_t k[64] = {0}, pad[64];
    if (klen > 64) { Sha256 s; s.add(key, klen); s.finish(k); }
    else memcpy(k, key, klen);
    Sha256 in, outer;
    for (int i = 0; i < 64; i++) pad[i] = k[i] ^ 0x36;
    in.add(pad, 64); in.add(msg, len); in.finish(out);
    for (int i = 0; i < 64; i++) pad[i] = k[i] ^ 0x5c;
    outer.add(pad, 64); outer.add(out, 32); outer.finish(out);
}

}  // namespace relay
