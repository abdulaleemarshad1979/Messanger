# Live voice between phones: limits, protocol, test gates

Draft of 23 Dec 2026. **No link in this document has had its bandwidth or latency measured yet.** No phone or radio board was connected.

Baseline: the uncommitted code in the main checkout (packet v5, Opus calls, ESP32 relay), not the initial commit.

Each number is marked **code** (read from the source), **computed**, **doc** (vendor documentation) or **unmeasured**.

## 1. What exists today

Phones already make live calls. The new work is a lighter packet, a jitter buffer, live push-to-talk and encryption.

| Part | Today (code) |
|---|---|
| Codec | Opus 16 kHz, 12 kbit/s, 20 ms frames. AMR-NB 7.95 kbit/s below Android 10 (`CallAudio.kt`) |
| Packet | 8 frames = 160 ms, plus the previous 160 ms repeated, as base64 inside signed JSON |
| Size | About 930 B per 160 ms = 47 kbit/s for 24 kbit/s of audio (computed from the `toJson` fields, not captured) |
| Transport | Nearby BYTES and UDP **broadcast** |
| Playback | Queue of up to 3 packets, plays on arrival, drops anything out of order |
| Delay floor | 160 ms packet + 160 ms playback buffer, before codec and link (computed). Queued packets add up to 480 ms |
| Weak link | Switches to recorded clips (called "push-to-talk" in the app) |
| Encryption | None |

## 2. Link limits

| Link | Largest packet | Rate and latency | Live voice |
|---|---|---|---|
| UDP on Wi-Fi or hotspot | 1472 B without fragmenting (computed) | Rate far above need. Latency **unmeasured** | Best candidate |
| Nearby Connections BYTES | 1,047,552 B (doc) | **Unmeasured.** `NON_DISRUPTIVE` keeps it on Bluetooth (code comment). Reliable and ordered, so it stalls and then bursts | Candidate, must test |
| BLE advert, phone to relay | 31 B legacy, about 240 B extended (code docs) | 100 ms interval: at most 19 kbit/s if every advert is heard (computed). No connection, no delivery guarantee | No |
| FSK 100 kbit/s, relay to relay | 255 B, 222 B payload, 21.2 ms on air (code) | Half duplex, shared by all relays, duty limit 1, 2.8 or 10 % (which one applies is open) | No |
| LoRa | The driver is FSK only | | No |

Two Wi-Fi traps to test, not assume:

- **Broadcast is slow to arrive.** An access point holds broadcast frames while any client is in power save. Send voice by unicast.
- **The low-latency lock may never switch on.** It needs the app in front, the screen on, and, per [AOSP](https://source.android.com/docs/core/connect/wifi-low-latency), a Wi-Fi with internet access. Our offline hotspot has none. The probe runs with and without the lock and saves `dumpsys wifi`.

### Why the relay does not carry live voice as built (computed, never run on a board)

- A full voice fragment carries 220 B in 21.2 ms, about 83 kbit/s of airtime.
- The airtime bucket refills at 0.83 × duty. The long-run ceiling for one voice stream is therefore **0.69 kbit/s at 1 %, 1.9 at 2.8 %, 6.9 at 10 %**, with nothing else being sent. Every hop spends airtime again on the same channel.
- The firmware keeps 40 % of the bucket back from voice, which limits bursts to 3.6, 10 or 36 s of airtime. So short talk bursts, or one 6 kbit/s stream over one hop at 10 %, would fit on paper.
- Opus 6 kbit/s needs 7 % airtime, and today's doubled 12 kbit/s needs 29 %.
- What blocks it today: no streaming frame type, an advert-only phone link, one shared half-duplex channel that SOS and text also need, and an undecided duty limit. `relay/README.md` says the firmware has never run on a board.

So plan relays for **voice notes** only (store and forward). The firmware core moves clips up to 8 KB. The phone-to-relay Bluetooth protocol does not send them yet.

## 3. Protocol

### Codec

Keep Opus 16 kHz, 12 kbit/s, 20 ms frames, with the AMR-NB fallback. Put 3 frames (60 ms) in a packet. Use 8 frames if the probe shows Nearby cannot keep up with 60 ms.

Keep sending each packet's audio twice. In `sim/voice_loss.py`, 12 kbit/s sent twice scored PESQ 3.52 at 10 % loss against 3.03 for 24 kbit/s with Opus FEC. It repairs a single lost packet, not a run.

### Packet

Binary, little endian. First byte `0xA1` cannot be mistaken for JSON (`{`).

| Bytes | Field |
|---|---|
| 0 | `0xA1`: magic and version |
| 1 | Type (bits 0–2: AUDIO, PING, PONG), START (bit 3), END (bit 4) |
| 2 | Hop limit. Relays change it, so it is not authenticated |
| 3–6 | Stream id: random, one per talker per call |
| 7–10 | Sequence, +1 per packet, one counter per type |
| 11–14 | Media time of the first frame, in 20 ms units (gaps between talk bursts show here) |
| 15 | Codec (bits 0–2) and frame count n (bits 3–6) |
| 16… | n frames as `[length][bytes]`, then the previous packet's frames the same way (encrypted) |
| last 12 | AES-GCM tag |

The code is `probe/src/main/java/com/nervtech/probe/VoicePacket.kt`.

At 60 ms: 16 header + 93 + 93 repeated + 12 tag = **214 B, 29 kbit/s** (computed). This **assumes** 30 B Opus frames and that each phone accepts 3 × 20 ms packets; `AudioDeviceTest` checks the frame sizes and has no recorded run.

### Encryption

- AES-128-GCM with a 96-bit tag. Every byte except the hop limit is authenticated.
- Each call does a fresh ECDH P-256 exchange in RING and ACCEPT (`Crypto.kt` already has ECDH and HKDF), with one key per direction.
- Nonce = stream id, packet type, sequence. The type is in the nonce because each type counts its own sequence; without it, PING and AUDIO number 5 would reuse a nonce.
- The key inside the APK does not prove who is calling: anyone holding the APK can sit in the middle of the exchange. Pairing closes that for people who know each other.

### Pairing

- Each phone makes one long-term signing key (P-256, Android Keystore) that never leaves it.
- To pair, two phones swap public keys and their owners compare them in person: scan a QR code, or read out each key's 20-character fingerprint, both ways.
- In RING and ACCEPT, each side signs its ECDH key, the call id and both device ids with its long-term key. A paired phone checks the signature.
- **Pairing is never required.** SOS alerts and calls between strangers work as before. They are only marked.

### What the screen says

A call may fall back, but never silently. The label stays up for as long as it applies, and the call connects without a prompt.

| State | When | Label |
|---|---|---|
| Verified | Encrypted, and the peer's paired key signed the exchange | the contact's name |
| Unverified | Encrypted, peer not paired | "Unverified" |
| Not private | Audio goes unencrypted: old app version, recorded clips, or multi-hop on the current path | "Not private" |

A paired contact who arrives with a different key, no signature or no ECDH key gets a warning that says so, on top of the label. Someone removing those fields from RING looks the same as an old app. A packet that fails to decrypt is dropped; it never causes a fallback.

### Sequencing and buffering

- Order by media time (32 bits, so no wraparound in any call). Accept reordering. Drop only what is older than the playback point.
- One jitter buffer per stream, one 20 ms frame pulled per AudioTrack write.
- Target delay: 300 ms for push-to-talk. For full duplex start at 120 ms, add 40 ms on an underrun, take 20 ms off after 5 s without one.
- Cap 400 ms (1 s for push-to-talk) of **buffered audio**. Beyond it, skip forward. Silence between bursts does not count.
- Clock drift: drop or repeat one frame when depth stays off target.
- Shrink the AudioTrack buffer from 160 ms to the device minimum.

### Loss

1. Take the missing frames from the next packet's repeat.
2. Otherwise repeat the last decoded audio, fading to silence over 60 ms. MediaCodec has no call to request Opus concealment.
3. More than 10 % unheard in two 5 s windows, or 8 s of silence: fall back to recorded clips, as today. Clips are not encrypted yet, so this shows "Not private".

### Connection

- Signalling stays in the existing `CALL` packets, which are re-sent until they arrive. RING and ACCEPT gain: protocol version, ECDH public key, long-term public key and signature, codec, UDP address and port. A peer without them gets the old JSON audio, shown as "Not private".
- After ACCEPT, send PING by UDP unicast. PONG within 500 ms means use UDP, otherwise use Nearby.
- PING every second while nobody talks: keepalive and on-screen round-trip time.
- Nothing for 3 s: try the other path with the same keys and sequence.
- Relaying through phones: a relay learns stream id → link from the `CALL` packets passing through it, forwards by stream id, lowers the hop limit and drops duplicates. Build this after direct calls pass; until then multi-hop keeps the current path.

## 4. Push-to-talk first

This is live half duplex: the listener hears you while you hold the button. It is not today's recorded clip.

- Hold: microphone on, first packet flagged START. Release: last packet flagged END. 500 ms without packets also ends the burst.
- Both press at once: the lower stream id keeps the floor, the other phone beeps and stops.
- The microphone and speaker are never on together, so there is no echo to cancel, and a 300 ms buffer rides out Bluetooth bursts.

### Try it

The probe app has this as a test build (`Talk.kt`, the packet and the jitter buffer above). It compiles and the packet and buffer have unit tests. **It has never run between two phones.**

On one phone (vivo I2302, Android 16), `--es role loop` sends the microphone through encode, encryption, jitter buffer and decode back to the same phone, with no radio:

| Measured | Result |
|---|---|
| Lost or concealed packets | none |
| Opus frame size at 12 kbit/s | 7–48 B (the 30 B above is a fair middle) |
| Press to first packet | 354–377 ms when the encoder and microphone were opened on each press; 251–271 ms reusing them |
| Press to first decoded audio | 547–572 ms (includes the 300 ms jitter target) |

Two runs per row, times from the app clock, so speaker and microphone hardware delay is not included. Nobody listened for sound quality.

```bash
probe/run.sh talk <serial-a> <serial-b>
```

Add `nearby` as a fourth word to talk without a shared Wi-Fi. It differs from the design in three ways: one fixed test key instead of ECDH and pairing (so no labels either), no PING, and no fallback path.

## 5. Full duplex

**Assessment: plausible on direct Wi-Fi, unknown on Bluetooth, not available through the radio relays as built.** Old AMR builds did carry two-way audio between real phones, but the logs record no latency, link type or sound quality, so that proves nothing about quality.

| Gate (measure on each phone pair and link) | Push-to-talk | Full duplex |
|---|---|---|
| Probe round trip, p95 | ≤ 1000 ms | ≤ 300 ms |
| Probe loss | ≤ 10 % | ≤ 5 % |
| Probe longest gap | ≤ 1 s | ≤ 250 ms |
| Mouth to ear, p95 | ≤ 1 s | ≤ 400 ms (ITU-T G.114 upper bound) |
| Echo on speakerphone | not needed | no audible echo |

These gates are proposals. Tune them after listening.

The probe measures the link only. For mouth to ear, record both phones with a laptop microphone, clap next to the sender, and read the time between the clap and its playback. Also run `AudioDeviceTest` on each phone to confirm the Opus encoder works there. I found no record of it having run.

## 6. Measure first

```bash
adb devices
```

```bash
probe/run.sh <echo-serial> <ping-serial>
```

The probe (`probe/`, its own app, leaves Nerv SOS installed) echoes 214 B / 60 ms and 934 B / 160 ms traffic over UDP unicast and broadcast (with and without the lock) and over Nearby. In the broadcast runs only the outbound leg is broadcast; the echo returns by unicast. It has been built and its statistics unit-tested, **never run on a phone**.

Repeat at 1 m, at 20 m with a wall, and at the edge of range. For the far ones, start with the cable in, then walk:

```bash
WALK=60 LINKS=udp LOCK=false probe/run.sh <echo-serial> <ping-serial>
```

```bash
probe/run.sh collect <ping-serial>
```

Record "Lock active" as yes, no or **unknown**: the `dumpsys` text differs between phone makers, and no match proves nothing. Run `CONN=balanced LINKS=nearby` to compare Nearby's faster radios.

| Phones | Link | Lock held / active | RTT p50 / p95 ms | Loss % | Longest gap ms |
|---|---|---|---|---|---|
| | UDP unicast | off | | | |
| | UDP unicast | on | | | |
| | UDP broadcast | off | | | |
| | Nearby | n/a | | | |

## 7. Build order

1. Probe numbers on the real phones, then try the probe push-to-talk.
2. Move the packet and jitter buffer into the app, with ECDH and the "Unverified" and "Not private" labels, as live push-to-talk on direct Wi-Fi.
3. Pairing and the "Verified" state.
4. The same over Nearby, if it passes its gates.
5. Full duplex, if the gates pass.
6. Forwarding through relay phones.

Reuse `CallAudio`, `AudioFrames`, the `CALL` signalling in `Router` and `Crypto`. `AudioIn`'s weak-link rule moves into the jitter buffer.
