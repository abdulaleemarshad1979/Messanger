# Audit and setup (26 Dec 2026)

Base: app 0.18 (branch `claude/nifty-easley-158f47`), the version installed on the vivo I2302. Changes are version 0.19.
Built, unit-tested and linted. Installed on the vivo, where it opens and the service starts; **messaging and voice are not tested.**

## 1. Speed and memory

The app was already lean. Routing, duplicate detection and the voice buffer use hash maps and trees; lists that are scanned
(outbox, history, messages) stay small. A scan for names used nowhere else found one unused colour (and `SosAdvert.time16`, used only by a test; kept).
Rewriting algorithms would not be noticed on a phone, so only these were changed:

| Where | Before | After |
|---|---|---|
| Log file | written on the main (screen) thread, one disk write per line | written on its own thread |
| Voice message splitting | boxed every byte of the clip (up to 33,000 objects) | copies 525-byte blocks |
| Hold-to-talk playback | read the decoder's format every 20 ms | reads it once per format change |
| Each incoming SOS, clip or relay advert | built a new list of all history | searches in place |

Removed: one unused colour. Kept on purpose: AMR code (Android 8 and 9 need it), hotspot transport, `probe/` (needed for the
range walk). `patches/` (an old 0.14 patch file, untracked) is left for you to delete.

**Grows without limit:** the admin's SOS history and voice files, until cleared by hand. Not auto-deleted: they are emergency records.

## 2. Lasting longer and reaching further

**Time:** an SOS is now re-sent for 1 hour (was 15 min). IoT relays still refuse one older than 15 min.

A second press on an unacknowledged SOS (read from the code; no test reaches this path): up to 15 min it re-sends the same one;
later it makes a new SOS with a fresh position and relay advert, as 0.18 did. The first one keeps being re-sent on the phone
mesh, so an admin can get **two cards** from one person.

**Distance:** phone to phone has no setting left to turn up; Google Nearby picks the radio and power. Options, none tried:

1. Put relays between people. There is no hop limit.
2. Bluetooth long range (LE Coded PHY) between phone and relay. Neither side uses it (firmware advertises and scans on 1M).
   It needs support on both ends, and phone support is patchy. Test one board and your three phones before building it in.
3. Relay Bluetooth power: the firmware asks for "no preference" (`tx_power = 127` in `relay/firmware/main/main.cpp`).
   Setting it higher should help relay-to-phone range. Needs a board to test.

`CONNECTION_TYPE = BALANCED` in `NearbyLink.kt` is faster but may drop other links. Compare in the field.

**Battery:** not measured. The likely costs are the permanent wake lock and the always-on search and advertising.
Measure before changing them, unplugged, after an hour of use:

```bash
adb shell dumpsys batterystats com.nervtech.sos
```

## 3. Voice and push-to-talk

Hold-to-talk now sends each frame once. Bit rate and sound are unchanged (Opus 12 kbit/s); a packet is about 125 B instead of
218 B, so a weak link has less to carry. The second copy never repaired anything on the direct link (no packet concealed in the
24 Dec runs, close range only). Check at the edge of range: the call counters "not sent" and "concealed" should stay near 0.

If you want better sound instead, 24 kbit/s fits in the old packet size (`Talk.kt`); nobody has listened to it.

Hold-to-talk works **only between two directly connected phones**. Through relay phones the app uses the older two-way call
(unchanged), which switches to recorded clips when the link is weak. IoT relays carry no voice from the app.

## 4. Which hardware

**Short answer:** for push-to-talk, the phones you have are the hardware; no relay board carries it today. For SOS and text,
use ESP32-C3 boards with an SX1262 radio module.

**No single board does everything.** Sub-GHz LoRa/FSK radios carry SOS and text far, but not live voice: at India's duty-cycle
limits one voice stream gets 0.7 to 6.9 kbit/s before anything else is sent (`docs/VOICE_PROTOCOL.md` section 2, computed).

Any board must have **an SX1262 radio and Bluetooth 5 extended advertising**. ESP32-C3 and ESP32-S3 have it; the original
ESP32 does not.

### SOS and text relay

| Choice | What | Why / catch |
|---|---|---|
| **Buy this** | ESP32-C3 board + IndieSemiC ISC-SX1262-B module, about ₹337 + tax (IndiaMART, listing about 2 years old) | The firmware is written for it: no port. The seller says it has WPC ETA; ask for the certificate. C3 board price not checked |
| Also supported | Waveshare Core1262-868M module, about ₹630 to ₹1,150 + tax | Firmware has a `WAVESHARE` build option. Several shops out of stock |
| Later, one tidy unit | LILYGO T-Beam Supreme (ESP32-S3, SX1262, GPS, 18650 holder, power chip), 868 MHz version | Needs a port: ESP32-S3 target, pins (CS 10, SCK 12, MOSI 11, MISO 13, RESET 5, BUSY 4, DIO1 1), TCXO on at 1.8 V (vendor/community pages, check the schematic). One Indian listing: ₹8,999, out of stock |

The firmware design has a radio board (A) plus two extra ESP32-C3 boards (B, C) that only listen for Bluetooth and pass what
they hear to A over wires. Start with A alone; add B and C if it misses phones (untested either way). The same applies to a
ported T-Beam.

Buy **two relays' worth and measure range before buying more.** The firmware has never run on a board.

### Longer-range live voice

Would need Wi-Fi class radios (5.8 GHz between poles, about every 100 m in the simulation, `docs/SIMULATION.md`). The app has
no code to send voice through such hardware, and you required no shared Wi-Fi. So no purchase gives that today.

### Law (India)

The band is 865 to 868 MHz (G.S.R. 853(E)). Which power and duty table applies to this FSK use is **not settled**, and each
hardware model needs WPC equipment type approval. Check both with the regulator or a test lab before any public use.

## 5. Setup

**Phones (all):** install the same build; allow every permission; location "Allow all the time"; Bluetooth, Wi-Fi and Location
on; Autostart on and battery "unrestricted" (iQOO/vivo, POCO); open once after install.

**Relay boards:** build with ESP-IDF (not installed on this PC). Over the USB console set `id`, `key`, `duty`, `power`, then
check `status`. The relay gets the time from an admin phone or another relay. Use the lower duty limit until the law question is answered.

**Before relying on it:** range walk with `probe/run.sh`; three-phone relay test; battery drain over a few hours.

## 6. Still open

- SOS text, location and messages are not encrypted (your choice for now), and relays share one key.
- Hardcoded logins remain (your choice for now).
- Call keys are kept in memory until the app process ends (`Call.clipKeys` is never emptied).
- The log is now written in the background, so the last lines can be lost if the phone kills the app.
- `relay/README.md` says there is no SX1262 or Bluetooth driver; `relay/firmware/` has them, so that line is out of date.

## Sources

- [LILYGO T-Beam Supreme wiki](https://wiki.lilygo.cc/products/t-beam-series/t-beam-supreme/)
- [LILYGO hardware notes](https://github.com/Xinyuan-LilyGO/LilyGo-LoRa-Series/blob/master/docs/en/t_beam_supreme/t_beam_supreme_hw.md)
- [Community T-Beam Supreme notes (TCXO)](https://github.com/spangap/hw-lilygo-tbeam-supreme)
- [T-Beam Indian listing](https://probots.co.in/lilygo-t-beam-supreme-esp32-s3-lora-868mhz-l76k-gps.html)
- [ISC-SX1262-B listing](https://www.indiamart.com/proddetail/lora-module-isc-sx1262-b-semtech-148dbm-long-range-indiesemic-2859141611548.html)
- [Waveshare module listing](https://hubtronics.in/core1262-868m)
- [Espressif: original ESP32 Bluetooth features](https://docs.espressif.com/projects/esp-idf/en/v5.5.5/esp32/api-guides/ble/ble-feature-support-status.html)
- [LoRa bands and ETA in India (vendor blog)](https://www.autoabode.com/blog/lora-frequency-bands-india-wpc-rules-eta-compliance)
- [Coded PHY support varies by phone (Nordic forum)](https://devzone.nordicsemi.com/f/nordic-q-a/70038/android-nrf-connect---proper-indication-of-coded-phy-support)
