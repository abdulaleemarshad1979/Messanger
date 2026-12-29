# Live voice between phones: limits, protocol, test gates

Draft of 23 Dec 2026. **First two-phone measurement: 24 Dec 2026, close range only (section 6).** Range and sound quality are unmeasured.

Requirements set by the owner:

- **No internet and no shared Wi-Fi.** Voice travels the way Nerv SOS already works: phone to phone, then relayed.
- **Audio never travels unencrypted.** There is no fallback that does.
- **Order of work:** push-to-talk between two phones, then relay-to-relay voice, then full duplex.
- If a radio cannot carry voice, change the transport hardware. A different protocol does not create bandwidth.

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

**Since this table was written**, app 0.14 encrypts that path end to end: AES-256-GCM with a fresh ECDH key per call for live audio and in-call clips, and a voice message to an admin is encrypted to the key that admin sends in its beacons. There is no unencrypted fallback. App 0.15 adds the binary packet and jitter buffer below as hold-to-talk between two directly connected phones (first two-phone runs in section 6). Not yet in it: pairing and PING.

## 2. Link limits

| Link | Largest packet | Rate and latency | Live voice |
|---|---|---|---|
| Nearby Connections BYTES, direct | 1,047,552 B (doc) | **Unmeasured.** `NON_DISRUPTIVE` keeps it on Bluetooth (code comment). Reliable and ordered, so it stalls and then bursts | The one to test first |
| BLE advert, phone to relay | 31 B legacy, about 240 B extended (code docs) | 100 ms interval: at most 19 kbit/s if every advert is heard (computed). No connection, no delivery guarantee | No |
| FSK 100 kbit/s, relay to relay | 255 B, 222 B payload, 21.2 ms on air (code) | Half duplex, shared by all relays, duty limit 1, 2.8 or 10 % (which one applies is open) | Not as built |
| LoRa | The driver is FSK only | | No |

Shared Wi-Fi and hotspot paths are out of scope: phones on one network can already use an ordinary call app. So is Android's low-latency Wi-Fi lock, which needs a Wi-Fi with internet access ([AOSP](https://source.android.com/docs/core/connect/wifi-low-latency)).

### Why the relay does not carry live voice as built (computed, never run on a board)

- A full voice fragment carries 220 B in 21.2 ms, about 83 kbit/s of airtime.
- The airtime bucket refills at 0.83 × duty. The long-run ceiling for one voice stream is therefore **0.69 kbit/s at 1 %, 1.9 at 2.8 %, 6.9 at 10 %**, with nothing else being sent. Every hop spends airtime again on the same channel.
- The firmware keeps 40 % of the bucket back from voice, which limits bursts to 3.6, 10 or 36 s of airtime. So short talk bursts, or one 6 kbit/s stream over one hop at 10 %, would fit on paper.
- Opus 6 kbit/s needs 7 % airtime, and today's doubled 12 kbit/s needs 29 %.
- What blocks it today: no streaming frame type, an advert-only phone link, one shared half-duplex channel that SOS and text also need, and an undecided duty limit. `relay/README.md` says the firmware has never run on a board.

Relay-to-relay voice is the second thing to test, after phone to phone. It needs at least one of: a codec well under 6 kbit/s (none is in the app), a confirmed 10 % duty limit, or different radio hardware. Until it passes, relays carry **voice notes** only (store and forward), encrypted. The firmware core moves clips up to 8 KB. The phone-to-relay Bluetooth protocol does not send them yet.

## 3. Protocol

### Codec

Keep Opus 16 kHz, 12 kbit/s, 20 ms frames, with the AMR-NB fallback (live push-to-talk is Opus only: below Android 10 the 0.14 call is used). Use constant bit rate, so packet lengths do not hint at what is said. Put 3 frames (60 ms) in a packet. Use 8 frames if the probe shows Nearby cannot keep up with 60 ms.

**Since 0.19 live push-to-talk sends each frame once** (still 12 kbit/s, 3 frames of 30 B), because the direct Nearby link measured no loss (section 6). The `prev` field stays in the format and receivers still use it. The rest of this paragraph is why audio was first sent twice.

Keep sending each packet's audio twice. In `sim/voice_loss.py`, 12 kbit/s sent twice scored PESQ 3.52 at 10 % loss against 3.03 for 24 kbit/s with Opus FEC. It repairs a single lost packet, not a run. Nearby BYTES is reliable and ordered, so on a direct link the repeat may repair nothing: if the probe shows no loss, drop it and save 93 B per packet.

### Packet

Binary, little endian. First byte `0xA1` cannot be mistaken for JSON (`{`).

| Bytes | Field |
|---|---|
| 0 | `0xA1`: magic and version |
| 1 | Type (bits 0–2: AUDIO 1, PING 2, PONG 3), START (bit 3), END (bit 4) |
| 2 | Unused (there is no hop limit). Not authenticated |
| 3–6 | Stream id: random, one per talker per call |
| 7–10 | Sequence, +1 per packet, one counter per type |
| 11–14 | Media time of the first frame, in 20 ms units (gaps between talk bursts show here) |
| 15 | Codec (bits 0–2) and frame count n (bits 3–6) |
| 16… | n frames as `[length][bytes]`, then the previous packet's frames the same way (encrypted) |
| last 16 | AES-GCM tag |

The code is `app/src/main/java/com/nervtech/sos/voice/`, which the probe compiles too.

At 60 ms: 16 header + 93 + 93 repeated + 16 tag = **218 B, 29 kbit/s** (computed, 30 B per Opus frame as measured). This **assumes** each phone accepts 3 × 20 ms packets.

### Encryption

- **No key, no audio.** Nothing is sent until the key exchange has finished.
- AES-256-GCM with a 128-bit tag, end to end. Every byte except the unused hop byte is authenticated. Phones that forward a packet cannot read it.
- Each call does a fresh ECDH P-256 exchange in RING and ACCEPT (`Crypto.kt` already has ECDH and HKDF), with one key per direction, so a key stolen later does not open old calls.
- Nonce = stream id, packet type, sequence. The type is in the nonce because each type counts its own sequence; without it, PING and AUDIO number 5 would reuse a nonce.
- Still visible to anyone listening: the header, and when and how often packets are sent.
- The key inside the APK does not prove who is calling: anyone holding the APK can sit in the middle of the exchange. Pairing closes that for people who know each other.

### Pairing

- Each phone makes one long-term signing key (P-256, Android Keystore) that never leaves it.
- To pair, two phones swap public keys and their owners compare them in person: scan a QR code, or read out each key's 20-character fingerprint, both ways.
- In RING and ACCEPT, each side signs its ECDH key, the call id and both device ids with its long-term key. A paired phone checks the signature.
- **Pairing is never required.** SOS alerts and calls between strangers work as before. They are only marked.

### What the screen says

| State | When | Screen |
|---|---|---|
| Verified | The peer's paired key signed the exchange | the contact's name |
| Unverified | Peer not paired | "Unverified" |
| No voice | No key exchange (old app version), or a paired contact with a different or missing key or signature | why, and what to do: update, or pair again |

There is no unencrypted state. A packet that fails to decrypt is dropped.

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
3. More than 10 % unheard in two 5 s windows, or 8 s of silence: fall back to recorded clips, encrypted with the call key. A clip that cannot be encrypted is not sent.

Live push-to-talk in 0.15 does not apply rule 3, where silence is normal. It switches to clips when the direct connection is gone (checked every second), or the microphone or speaker fails, and stays there until the call ends.

### Connection

- Signalling stays in the existing `CALL` packets, which are re-sent until they arrive. RING and ACCEPT carry an ECDH public key and, since 0.15, a voice protocol version; the callee chooses and ACCEPT says which. A peer without a key gets no voice call. A peer without the version, not directly connected, or below Android 10 gets the 0.14 call. Long-term key, signature and codec come with pairing.
- Audio goes over the Nearby connection the app already holds. No network, address or port is involved.
- PING every second while nobody talks: keepalive and on-screen round-trip time. Nothing for 3 s: reconnect and keep the same keys and sequence. **Built only for relayed calls** (every second, 8 s of nothing ends live talk). Reconnecting is **not built**: a dropped connection ends live talk (see Loss), and one `Talk` serves one call, so a sequence number never restarts under a key.
- Relaying through phones (not yet tried on phones; no hop limit):
  - RING offers voice version 2: live voice, also through relays. A direct callee still answers 1, so direct calls and older apps behave as before.
  - The two stream ids come from the call id (even = caller, odd = callee), so a relay works them out from the RING passing through, and remembers the Nearby link it came on. The link toward the callee is learned from the first packet coming back. It forwards by stream id to that one link, drops duplicates (bounded memory), never floods, and holds no key (`VoiceRelay.kt`).
  - Before answering, a callee that is not directly connected sends its key in a `probe` `CALL` signal, then PINGs every 500 ms. A PONG within 3 s proves the path both ways: ACCEPT says 2. Otherwise (an older app on the way, or the ring did not come over Nearby) ACCEPT says 0 and the call is the 0.14 one (`VoicePath.kt`). Older relays drop both the `probe` action and the binary packet, so through them the answer is up to 3 s later.
  - In a relayed call both ends PING every second. 8 s without a packet from the peer: clips, as for a lost direct link.

## 4. Push-to-talk first

This is live half duplex: the listener hears you while you hold the button. It is not today's recorded clip.

- Hold: microphone on, first packet flagged START. Release: last packet flagged END. 500 ms without packets also ends the burst.
- While the other side talks (a packet without END in the last 500 ms, or their audio still queued), a press is refused with a tone.
- Both press at once: the lower stream id keeps the floor, the other phone beeps and stops. Only a packet newer than any heard, and not an END, can take the floor. Audio arriving while you talk is dropped.
- The microphone and speaker are never on together, so there is no echo to cancel, and a 300 ms buffer rides out Bluetooth bursts.

### Try it

The probe app has this as a test build: the app's `Talk.kt`, packet, jitter buffer and floor rule, with its own key exchange (`Session.kt`). It compiles and has unit tests. **It has never run between two phones.**

On one phone (vivo I2302, Android 16), `--es role loop` sends the microphone through encode, encryption, jitter buffer and decode back to the same phone, with no radio:

| Measured | Result |
|---|---|
| Lost or concealed packets | none |
| Opus frame at 12 kbit/s, constant bit rate | 30 B every time |
| Press to first packet | 354–377 ms when the encoder and microphone were opened on each press; 217–303 ms reusing them (four runs) |
| Press to first decoded audio | 547–648 ms (includes the 300 ms jitter target) |

Times are from the app clock, so speaker and microphone hardware delay is not included. Nobody listened for sound quality. Nearby advertising and discovery both start on this phone; nothing has connected.

```bash
probe/run.sh talk <serial-a> <serial-b>
```

Both screens show the same two fingerprints, swapped. If they do not match, someone is in the middle. It differs from the design in three ways: no pairing, no PING, and no fallback path.

## 5. Full duplex

**Assessment: unknown on the direct radio link, not available through the radio relays as built.** It comes after push-to-talk and relay-to-relay voice. Old AMR builds did carry two-way audio between real phones, but the logs record no latency, link type or sound quality, so that proves nothing about quality.

| Gate (measure on each phone pair and link) | Push-to-talk | Full duplex |
|---|---|---|
| Probe round trip, p95 | ≤ 1000 ms | ≤ 300 ms |
| Probe loss | ≤ 10 % | ≤ 5 % |
| Probe longest gap | ≤ 1 s | ≤ 250 ms |
| Mouth to ear, p95 | ≤ 1 s | ≤ 400 ms (ITU-T G.114 upper bound) |
| Echo on speakerphone | not needed | no audible echo |

These gates are proposals. Tune them after listening. Relay-to-relay voice uses the push-to-talk column.

The probe measures the link only. For mouth to ear, record both phones with a laptop microphone, clap next to the sender, and read the time between the clap and its playback. Also run `AudioDeviceTest` on each phone to confirm the Opus encoder works there. I found no record of it having run.

## Simulated (23 Dec 2026)

`probe/src/test/java/com/nervtech/probe/LinkSimTest.kt` runs the real packet, encryption and jitter buffer on a virtual clock. Link delays, loss and stalls are **assumptions**; no radio, codec or audio hardware.

| Link | Result against the push-to-talk gates |
|---|---|
| 1-3 hops, up to 10 % total random loss | pass |
| 3 hops, 10 % loss each | pass, 7.4 % unheard |
| Reordering 0-250 ms, 5 % duplicates | pass |
| Nothing lost, 500 ms stall every 5 s | pass, 0 % unheard (4.1 % before the jitter buffer held position during a stall) |
| Nothing lost, 1 s or 2 s stall every 5 s | fail: 10 % and 32 % unheard, audio beyond the 1 s cap is skipped |
| 5 % or 10 % loss in runs of about 3 packets | fail: the simulated link loses up to 1.32 s in a row and the repeat brings back one packet of it |

Multi-hop rows test the buffer only. Forwarding is tested in `app/src/test/java/com/nervtech/sos/core/VoiceRelayTest.kt`, with no radio.

## 6. Measure first

```bash
adb devices
```

```bash
probe/run.sh <echo-serial> <ping-serial>
```

The probe (`probe/`, its own app, leaves Nerv SOS installed) echoes 218 B / 60 ms and 934 B / 160 ms traffic over Nearby. It has been built and its statistics unit-tested; **no run has connected two phones**.

Repeat at 1 m, at 20 m with a wall, and at the edge of range. For the far ones, connect close, then walk:

```bash
WALK=60 probe/run.sh <echo-serial> <ping-serial>
```

```bash
probe/run.sh collect <ping-serial>
```

Run `CONN=balanced` to compare Nearby's faster radios, which it sets up between the two phones itself.

Measured 24 Dec 2026, vivo I2302 (Android 16) pinging POCO 22111317PI (Android 14), phones close together, 30 s per profile:

| Path Nearby used | Nearby setting | Profile | RTT p50 / p95 ms | Loss % | Longest gap ms |
|---|---|---|---|---|---|
| Bluetooth, vivo Wi-Fi off | non-disruptive (the app's) | 218 B / 60 ms | 73 / 131 | 0 (500/500) | 231 |
| Bluetooth, vivo Wi-Fi off | non-disruptive | 934 B / 160 ms | 104 / 159 | 0 (187/187) | 277 |
| Shared Wi-Fi (not our case) | non-disruptive | 218 B / 60 ms | 35 / 51 | 0 (500/500) | 281 |
| | balanced | | | | |

One earlier run disconnected about 12 s in (203 of 500 back); it did not recur in the two runs after it. Its radio was not checked.

Push-to-talk in the probe over Bluetooth: vivo to POCO 278/278 packets, POCO to vivo 195/195, none concealed; a hands-off 6 s hold sent 100 and stopped on release. The receiver's buffer held 0.6-0.8 s during the first burst of the session and 0.2-0.4 s in the next one. Nobody has reported how it sounded.

Nerv SOS 0.15 call, same two phones, 24 Dec: both chose hold-to-talk and showed the same code. One phone sent 265 packets and the other 401; every one arrived, none concealed, late or skipped. **Nearby carried it over the shared Wi-Fi (`WIFI_LAN`), so this checks the app, not the radio.** The call ended when the app left the screen, as calls did before. 

App call over Bluetooth, same day (Nearby on `ENCRYPTED_BLUETOOTH`, vivo on no Wi-Fi network, phones close together): hold-to-talk on both; a 6 s hold each way delivered 101 of 101 and 98 of 98 packets, none concealed, late or skipped. The owner listened and reported the voice as clear. Delay and range are still unmeasured.

## 7. Build order

1. Probe numbers on two phones, then the probe push-to-talk.
2. Move the packet and jitter buffer into the app, with ECDH and the "Unverified" state, as live push-to-talk over Nearby.
3. Pairing and the "Verified" state.
4. Forwarding through relay phones (built; not yet run on three phones).
5. Relay-to-relay voice on the radio boards.
6. Full duplex, only after that, if its gates pass.

Reuse `CallAudio`, `AudioFrames`, the `CALL` signalling in `Router` and `Crypto`. `AudioIn`'s weak-link rule moves into the jitter buffer.
