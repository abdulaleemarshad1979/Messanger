// SX1262, GFSK only: 100 kbit/s, deviation 25 kHz (about 150 kHz occupied), RX filter 187.2 kHz, 24-bit sync word,
// variable length, 2-byte CRC, whitening. Command and register numbers: Semtech DS.SX1261-2 v1.2.
#pragma once
#include <cstdint>
#include <cstring>
#include <initializer_list>

namespace fw {

struct Spi {
    virtual void transfer(const uint8_t* tx, uint8_t* rx, int n) = 0;   // one NSS frame; rx may be null
    virtual bool busyPin() = 0;
    virtual void delayUs(int us) = 0;
    virtual void reset() = 0;            // pulse NRESET
    virtual void rxen(bool on) = 0;      // external RX switch pin (Waveshare); no-op on the ISC module
};

struct RadioSetup {
    uint32_t hz = 866000000;             // 865-867 MHz
    bool tcxo = false;                   // ISC-SX1262-B has a crystal
    uint8_t tcxoVolts = 0x01;            // 0 1.6 V, 1 1.7 V, 2 1.8 V
    int busyDbm = -90;                   // carrier sense threshold
};

class Sx1262 {
public:
    static constexpr int PREAMBLE = 4, SYNCW = 3;   // + length 1 + CRC 2 = the 10 bytes airtimeUs() counts
    static_assert(PREAMBLE + SYNCW + 1 + 2 == 10, "packet.h airtime");
    static constexpr uint16_t TXDONE = 1, RXDONE = 2, SYNCVALID = 8, CRCERR = 0x40, TIMEOUT = 0x200;
    bool ok = false, txing = false;
    uint16_t errors = 0;                 // GetDeviceErrors after init
    uint32_t faults = 0, crcBad = 0;

    Sx1262(Spi& s, const RadioSetup& r) : spi(s), setup(r) {}

    bool init() {
        ok = true; txing = false; rxStart = 0; busySince = 0;
        spi.reset();
        cmd({0x80, 0x00});                                    // standby RC
        cmd({0x07, 0x00, 0x00});                              // clear device errors
        if (setup.tcxo) {
            cmd({0x97, setup.tcxoVolts, 0x00, 0x01, 0x40});   // DIO3 powers the TCXO, 5 ms
            cmd({0x07, 0x00, 0x00});
            cmd({0x89, 0x7F});                                // recalibrate on the TCXO
        }
        cmd({0x8A, 0x00});                                    // GFSK
        uint32_t f = (uint32_t)(((uint64_t)setup.hz << 25) / 32000000);
        cmd({0x86, (uint8_t)(f >> 24), (uint8_t)(f >> 16), (uint8_t)(f >> 8), (uint8_t)f});
        cmd({0x98, 0xD7, 0xDB});                              // image calibration 863-870 MHz
        cmd({0x9D, 0x01});                                    // DIO2 drives the RF switch
        cmd({0x8F, 0x00, 0x00});
        // bit rate 32*32e6/100000 = 10240, BT 0.5, RX 187.2 kHz, deviation 25000*2^25/32e6 = 26214
        cmd({0x8B, 0x00, 0x28, 0x00, 0x09, 0x12, 0x00, 0x66, 0x66});
        cmd({0x0D, 0x06, 0xC0, 0x4E, 0x56, 0x53});            // sync word
        setBits(0x08D8, 0x1E);                                // errata 15.2: PA clamp
        setBits(0x0889, 0x04);                                // errata 15.1: modulation quality
        cmd({0x0D, 0x08, 0xAC, 0x96});                        // boosted RX gain
        cmd({0x95, 0x02, 0x02, 0x00, 0x01});                  // PA optimal for +14 dBm
        cmd({0x08, 0x02, 0x4B, 0x02, 0x43, 0, 0, 0, 0});      // IRQs; DIO1: tx/rx done, CRC error, timeout
        uint8_t e[2] = {0xFF, 0xFF}, s[3] = {0};
        readReg(0x06C0, s, 3);
        read(0x17, e, 2);
        errors = (uint16_t)(e[0] << 8 | e[1]);
        if (s[0] != 0x4E || s[1] != 0x56 || s[2] != 0x53) ok = false;   // nothing answers on SPI
        if (ok) listen();
        return ok;
    }

    void listen() {
        spi.rxen(true);
        packet(255);
        cmd({0x02, 0xFF, 0xFF});
        cmd({0x82, 0xFF, 0xFF, 0xFF});                        // continuous RX
        txing = false; rxStart = 0;
    }

    /** dbm -9..14 with the +14 dBm PA setting. */
    bool send(const uint8_t* b, int len, int dbm, uint64_t t) {
        if (!ok || txing || len < 1 || len > 255) return false;
        if (dbm > 14) dbm = 14;
        if (dbm < -9) dbm = -9;
        cmd({0x80, 0x00});
        spi.rxen(false);
        cmd({0x8E, (uint8_t)(int8_t)(dbm + 8), 0x04});        // ramp 200 us
        packet(len);
        uint8_t w[257] = {0x0E, 0x00};
        memcpy(w + 2, b, (size_t)len);
        xfer(w, nullptr, len + 2);
        cmd({0x02, 0xFF, 0xFF});
        cmd({0x83, 0x00, 0x19, 0x00});                        // 100 ms chip timeout
        txing = true; txAt = t; busySince = 0;
        return true;
    }

    /** Call every few ms and after DIO1. Returns the length of a received frame, or 0. */
    int service(uint64_t t, uint8_t out[255], int& rssi) {
        if (!ok) return 0;
        uint8_t i[2] = {0, 0};
        read(0x12, i, 2);
        uint16_t irq = (uint16_t)(i[0] << 8 | i[1]);
        if (irq) cmd({0x02, i[0], i[1]});
        if (txing) {
            if (irq & (TXDONE | TIMEOUT)) listen();
            else if (t - txAt > 200) { faults++; ok = false; }          // lost: the caller re-inits
            return 0;
        }
        if (irq & SYNCVALID) rxStart = t ? t : 1;
        if (!(irq & RXDONE)) return 0;
        rxStart = 0;
        if (irq & CRCERR) { crcBad++; return 0; }
        uint8_t st[2] = {0, 0}, ps[3] = {0, 0, 0};
        read(0x13, st, 2);                                     // length, start
        read(0x14, ps, 3);                                     // status, RSSI at sync, RSSI average
        rssi = -ps[2] / 2;
        if (!st[0]) return 0;
        uint8_t tx[258] = {0x1E, st[1], 0}, rx[258];
        xfer(tx, rx, st[0] + 3);
        memcpy(out, rx + 3, st[0]);
        return st[0];
    }

    /** Radio::busy(): transmitting, receiving, or energy on the channel. */
    bool busy(uint64_t t) {
        if (!ok || txing) return true;
        if (rxStart && t - rxStart < 25) return true;          // longest frame is 21 ms
        uint8_t r = 0xFF;
        read(0x15, &r, 1);
        if (-r / 2 <= setup.busyDbm) { busySince = 0; return false; }
        if (!busySince) busySince = t ? t : 1;
        // shortcut: after 2 s of solid noise transmit anyway, so a jammer or a bad threshold cannot mute SOS
        return t - busySince < 2000;
    }

private:
    Spi& spi;
    RadioSetup setup;
    uint64_t txAt = 0, rxStart = 0, busySince = 0;

    void xfer(const uint8_t* tx, uint8_t* rx, int n) {
        for (int i = 0; spi.busyPin(); i++) {
            if (i >= 10000) { if (ok) faults++; ok = false; return; }   // BUSY stuck for 100 ms
            spi.delayUs(10);
        }
        spi.transfer(tx, rx, n);
    }
    void cmd(std::initializer_list<uint8_t> l) { xfer(l.begin(), nullptr, (int)l.size()); }
    void read(uint8_t op, uint8_t* out, int n) {               // opcode, status byte, data
        uint8_t tx[8] = {op}, rx[8] = {0};
        xfer(tx, rx, n + 2);
        if (ok) memcpy(out, rx + 2, (size_t)n);
    }
    void readReg(uint16_t a, uint8_t* out, int n) {
        uint8_t tx[8] = {0x1D, (uint8_t)(a >> 8), (uint8_t)a}, rx[8] = {0};
        xfer(tx, rx, n + 4);
        if (ok) memcpy(out, rx + 4, (size_t)n);
    }
    void setBits(uint16_t a, uint8_t bits) {
        uint8_t v = 0;
        readReg(a, &v, 1);
        cmd({0x0D, (uint8_t)(a >> 8), (uint8_t)a, (uint8_t)(v | bits)});
    }
    void packet(int len) {
        cmd({0x8C, 0x00, PREAMBLE * 8, 0x05 /* detect 16 bits */, SYNCW * 8, 0x00, 0x01 /* variable */,
             (uint8_t)len, 0x06 /* CRC 2 bytes inverted, CCITT by default */, 0x01 /* whitening */});
    }
};

}  // namespace fw
