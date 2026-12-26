# Can a phone without the app relay an SOS? (spec §6 / §18 / §19)

**Short answer: not automatically, on stock Android.**
- The only app-independent intermediary available today is **manual**: a phone running its built-in hotspot, a plain Wi-Fi access point, or a person who forwards the message by hand.
- Automatic relaying by phones that don't have the app needs software on those phones: our app, an OEM or Google system update, or a preinstall deal.

Status labels follow spec §20:
- **Background** means platform behaviour as we understand it from public Android, Bluetooth and Google documentation. These claims were **not re-checked line by line against the sources for this draft**, and none were field-tested. Confirm them before citing to authorities.
- **Proposed** means it is untested.
- **Verified** and **Failed** are reserved for our own phone experiments, and none of those have run yet.

| # | Approach | Can a no-app phone forward? | Why | Status |
|---|---|---|---|---|
| A | BLE advertising / GATT | No | Android only scans, advertises or forwards when an app asks it to. There is no system service that re-broadcasts third-party advertisements. | Background |
| B | Bluetooth Mesh | No | Phones are not Mesh nodes. Android ships no Bluetooth Mesh stack, so relaying needs a provisioned node running mesh software (on a phone, that means an app). | Background |
| — | Google Find Hub (FMDN) | No | Finder phones detect a tracker's rotating ID and upload an encrypted *location report* to Google's servers. That needs internet, carries no arbitrary payload, and is never re-broadcast to nearby phones. It is the wrong shape for SOS relay. | Background — confirm against the FMDN spec and the PoPETs 2025 paper linked in spec §5 |
| C | Wi-Fi Direct / Wi-Fi Aware | Unknown, probably no | Sessions are normally opened by apps. A Wi-Fi Direct group owner behaves like a soft AP, so whether it forwards traffic between two clients without an app is **unestablished**. Wi-Fi Aware support also depends on hardware. | Proposed — test like Exp 3 |
| D | **Built-in mobile hotspot** | **Yes, manually** | B turns on its hotspot with no SIM or data, and A and C join it. B's access point forwards frames between its clients at layer 2, so no app is involved. Our LAN transport (UDP broadcast) uses this. **Limits:** someone must turn the hotspot on; range is a single Wi-Fi cell (tens of metres); the client cap is small and varies by OEM (often around 5–10); some OEMs isolate clients from each other; and some carriers or OEMs block hotspot without SIM. It is one hop, not a mesh. | **Proposed** — run README Exp 3 per phone model |
| D' | Any Wi-Fi access point with no internet (router, government-installed AP at a ghat) | Yes, once installed and joined | Same mechanism as D, with no phone needed in the middle. The app already works on any such network. Each user must still join the SSID and accept Android's "no internet, stay connected?" prompt. The AP must also not isolate its clients. | Proposed |
| E | Authorised system services (Play Services, OEM firmware) | Only with Google or OEM cooperation | Nearby Connections lives in Play Services, but it only carries data for apps that call it. Automatic relaying would need Google or the OEM to ship a relay feature, or a preinstall or partnership. Nothing like that exists today. | Background (no such feature known) |
| F | Hybrid BT discovery + Wi-Fi transfer | Needs the app on every hop | This is what Nearby Connections already does inside our app. | Implemented (app-to-app) |
| — | Human relay via Quick Share / Bluetooth file share | Yes, with a person in the loop | A sends a text or file through the system share sheet, and B's owner accepts it and forwards it to C. No app is needed on B, but it is slow and depends on a stranger's consent. | Proposed |

Paths ruled out, which spec §18 also forbids: rooting, custom ROMs, exploiting Bluetooth or Wi-Fi stacks, or pushing code to phones without consent.

## What this means for Pushkaralu 2027

1. **Use infrastructure rather than strangers' phones.**
   - Put offline Wi-Fi access points at ghats and police posts: ordinary routers, or ESP32-class boards acting as an AP. This is row D'.
   - Or place battery relay boxes that are cheap Android phones running the app. This is row F.
   - App users within range reach officers with no internet, and neither option needs a change to the app.
2. **Grow the relay population on purpose.** Volunteers, staff and police with the app installed are automatic relays (row F, Exp 2). Promote the install before and at the event, for example with a QR code at entry points.
3. **Treat automatic relaying by phones without the app as a partnership track** with Google or the OEMs (row E), not as a 5-day engineering task.
4. **Keep 112 and the existing control rooms primary** (spec §25). Emergency voice calls get network priority even when data is congested.

## Open measurements (fill from experiments)

Per phone model, record:
- Nearby connect time
- SOS latency per hop
- Range indoor and outdoor
- Hotspot client isolation (yes/no)
- Hotspot without SIM (yes/no)
- Delivery with the screen off
- Battery drain per hour with the service running

# How established voice protocols work, against our push-to-talk (23 Dec 2026)

Checked against `probe/src/main/java/com/nervtech/probe/` as it stood after 20:32 (uncommitted). Tags: **doc** (read in the linked source, through a summarising fetch tool unless said otherwise), **code**, **computed**, **unverified**. Nothing was run on a phone.

## Sequencing and timestamps (RTP)

- RTP counts packets (sequence) and samples (timestamp) separately, both from random starts, so a receiver can tell silence from loss. The marker bit flags the first packet of a talkspurt. **doc** [RFC 3550 §5.1](https://www.rfc-editor.org/rfc/rfc3550.txt), [RFC 3551 §4.1](https://www.rfc-editor.org/rfc/rfc3551.txt)
- RTCP receiver reports send back to the talker the fraction lost, a smoothed arrival jitter, the highest sequence number heard and the timing needed for round trip. **doc** [RFC 3550 §6.4](https://www.rfc-editor.org/rfc/rfc3550.txt)
- **Keep:** `seq` plus media `time` (`VoicePacket.kt:15-24`), and START/END (same job as the marker and Mumble's terminator). The random starts are there to hamper known-plaintext attacks on the encryption; with GCM and a fresh key, what matters is that no nonce repeats.
- **Missing:** any report back. PING/PONG is designed (§3) but not in the probe, and the counters at `Talk.kt:57-61` never leave the listening phone. The receiver reads neither `seq` nor `start` (**code**).

## Encryption, nonce and replay (SRTP)

- AES-GCM SRTP builds the 12-byte IV from sender id, rollover counter and sequence, XORed with a salt; one repeat under a key breaks integrity as well as secrecy. **doc** [RFC 7714 §6, §8](https://www.rfc-editor.org/rfc/rfc7714.txt)
- Receivers keep a sliding replay window of at least 64 packet indices, updated only for authenticated packets. **doc** [RFC 3711 §3.3.2](https://www.rfc-editor.org/rfc/rfc3711.txt)
- **Keep:** nonce = stream, type, sequence (`VoicePacket.kt:46-50`) with a fresh key per direction per run (`Session.kt:41-43`), so sender-id collisions cannot reuse a nonce. Hop limit left unauthenticated. Keys and counters must stay in memory only: a key that survives a restart, with `seq` back at 0, would repeat nonces.
- **Change:** replayed audio is rejected only because the playback point moves forward (`JitterBuffer.kt:29`), and the floor rule acts before that (`Talk.kt:112-117`). An old authentic packet from the lower-id phone, replayed by someone on the path, would knock the other phone off the floor. A "newer than the highest `seq` seen" test there is enough now.
- **Missing, for relays and PING:** a 64-bit window per stream and type, which also serves as the relay's duplicate drop.

## Redundancy: repeat, Opus FEC, DTX

- RFC 2198 puts earlier audio (usually a cheaper encoding) alongside the new, with 4-byte block headers and a time offset. **doc** [RFC 2198](https://www.rfc-editor.org/rfc/rfc2198.txt)
- Opus in-band FEC re-encodes important speech from the previous frame at low rate, in its speech (SILK) layer. DTX sends a frame every 400 ms in silence. Opus goes down to 6 kbit/s. **doc** [RFC 6716 §2.1](https://www.rfc-editor.org/rfc/rfc6716.txt). Constant bit rate is the answer to packet-length leaks. **doc** [RFC 7587](https://www.rfc-editor.org/rfc/rfc7587.txt)
- Android's software Opus encoder forces DTX off and never turns FEC on; frame length is not adjustable; application is AUDIO, not VOIP. **doc** (AOSP main; other Android versions and vendor codecs **unverified**) [C2SoftOpusEnc.cpp](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/media/codec2/components/opus/C2SoftOpusEnc.cpp)
- **Keep:** the whole-packet repeat (the only redundancy `MediaCodec` can give us), CBR (`Talk.kt:69`), no DTX.
- **Change, decided by the probe:** the repeat is 93 of 218 B, 43 % (**computed**). On a direct Nearby link that loses nothing it buys nothing; drop it there and keep it for relays.
- **Not now:** Opus 1.5 DRED covers long bursts but needs our own libopus and was not yet standardised. **doc** [Opus 1.5](https://opus-codec.org/demo/opus-1.5/)

## Jitter buffer, clock drift, concealment (NetEq)

- WebRTC NetEq sets its target from a histogram of packet delays (default quantile 0.95, starting at 80 ms), stretches or squeezes audio in time to reach it, conceals by extrapolation and merges when data returns. Drift is absorbed by the same stretching. **doc** [overview](https://webrtc.googlesource.com/src/+/main/modules/audio_coding/neteq/g3doc/index.md), [delay_manager.h](https://webrtc.googlesource.com/src/+/main/modules/audio_coding/neteq/delay_manager.h)
- **Keep:** fixed 300 ms target, repeat-and-fade concealment (`Talk.kt:281-288`). Adaptive delay and time stretching belong to full duplex.
- **Fixed during this review (not by this reviewer):** an empty buffer used to move the playback point, so audio that arrived late after a stall was thrown away. It now holds position (`JitterBuffer.kt:63-79`), which suits a link that delays rather than loses. `LinkSimTest.kt` covers it.
- **Drift:** design §3 asks for drop/repeat of a frame; the code has none, and playback is paced by `System.nanoTime` (`Talk.kt:239-243`). At 100 ppm a 60 s burst drifts 6 ms (**computed**), and every burst refills. Not needed for push-to-talk.
- **Watch:** beyond 1 s buffered, the buffer jumps to the last 300 ms (`JitterBuffer.kt:52-56`), discarding delivered speech. If the probe's longest gap exceeds 1 s, raise the push-to-talk cap.

## Floor control (MCPTT, Mumble)

- Off-network MCPTT has no server: whoever is talking is the temporary arbitrator. Others send Floor Request; with no answer after retries (timer default 40 ms) the requester takes the floor. Overriding the current talker needs pre-emptive priority; otherwise the request is queued or rejected. A silence timer ends a burst whose release was lost. **doc**, text read [TS 24.380 §7.2](https://www.etsi.org/deliver/etsi_ts/124300_124399/124380/17.07.00_60/ts_124380v170700p.pdf)
- Mumble's voice format has a sequence number and an end-of-transmission bit, and describes no floor control. **doc** [voice_data.md](https://raw.githubusercontent.com/mumble-voip/mumble/master/docs/dev/network-protocol/voice_data.md)
- **Keep:** arbitration with no messages of its own, lower stream id wins a true collision, 500 ms silence ends a burst.
- **Bugs (code, traced by reading, not run):**
  1. Design §4 gives the tie-break for "both press at once"; `Talk.kt:112-117` applies it at any time. The lower-id phone can cut off an established talker; the higher-id phone never can. `press()` (`Talk.kt:97-103`) does not look at whether the other side is talking.
  2. The higher-id phone, pressing just after the other releases, is thrown off by that burst's last packets still in flight, END included.
  3. While the button is held, audio already buffered keeps playing into the open microphone (`Talk.kt:243`), against "never on together".
- A busy tone on press while the other side talks (MCPTT's reject) fixes 1 and 2.

## Nearby Connections BYTES

- Up to 1,047,552 B; payloads of one type arrive in the order sent. A successful `sendPayload` task means accepted, not sent or delivered; failures come through `onPayloadTransferUpdate`. **doc** [exchange data](https://developers.google.com/nearby/connections/android/exchange-data), [ConnectionsClient](https://developers.google.com/android/reference/com/google/android/gms/nearby/connection/ConnectionsClient)
- Lossless delivery while connected, and therefore head-of-line stalls, is **unverified**: inferred from ordering. No published stall or latency figures turned up.
- In the open-source implementation a bandwidth upgrade holds the new channel until the old one drains, to keep order, so expect a pause. **doc** (whether Play Services matches is **unverified**) [bwu_manager.cc](https://github.com/google/nearby/blob/main/connections/implementation/bwu_manager.cc)
- `NON_DISRUPTIVE` promises not to change Wi-Fi or Bluetooth status, not "Bluetooth only". **doc** [ConnectionType](https://developers.google.com/android/reference/com/google/android/gms/nearby/connection/ConnectionType). `P2P_CLUSTER` is the lower-bandwidth strategy [strategies](https://developers.google.com/nearby/connections/strategies); whether it upgrades under `BALANCED` is **unverified**, so check the probe's `nearby bandwidth` line before trusting that comparison.
- Discovery is heavy radio work that raises the odds of dropping connections. **doc** [discover devices](https://developers.google.com/nearby/connections/android/discover-devices)
- **Keep:** BYTES, and a binary packet far under the limit.
- **Missing:** no failure is ever seen (`ProbeActivity.kt:138,143,154,159`, `NearbyLink.kt:60,182`), and `sent` counts queued packets (`Talk.kt:155`; its `IOException` catch cannot fire through `ProbeActivity.kt:92`). There is no sender-side drop, so a backlog can only grow.
- **Probe is kinder than the app:** the connecting side stops advertising and discovery (`ProbeActivity.kt:150-152`); `NearbyLink.kt:156-169` keeps both running. Measure that way too.

## Codecs under 6 kbit/s (radio relay, later)

- AMR-NB goes down to 4.75 kbit/s in Android's encoder, so `CallAudio`'s fallback (`CallAudio.kt:84`) could be turned down with one number; `Amr.split` already handles every mode (`Amr.kt:5`). **doc** [C2SoftAmrNbEnc.cpp](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/media/codec2/components/amr_nb_wb/C2SoftAmrNbEnc.cpp) (vendor codecs and quality **unverified**)
- Lyra: 3.2 to 9.2 kbit/s, Apache 2.0, Android arm64, bitstream not promised stable. **doc** [Lyra](https://github.com/google/lyra). Codec 2: 700 to 3200 bit/s, LGPL 2.1, maintained but no longer actively developed. **doc** [codec2](https://github.com/drowe67/codec2). Both need native code; neither was listened to.
- Our header and tag are 32 B per packet: at 60 ms that is 4.3 kbit/s before any audio (**computed**), over the relay's 1.9 kbit/s ceiling at 2.8 % duty. A radio format needs much longer packets or a shorter header, whatever the codec.

## Changes worth making now, smallest first

1. `Talk.kt:243`: while `held`, keep popping but discard the audio, so none of it plays now or after release (bug 3).
2. `Talk.kt:116`: create one `ToneGenerator` and release it in `close()`; each lost floor now makes another.
3. Probe: log `sendPayload` failures and failed transfer updates, so the two-phone test can tell loss from never sent.
4. Probe: a flag that keeps advertising and discovery on, like the app; measure with and without.
5. `Talk.kt`: refuse `press()` with that tone while the peer is talking (a packet without END within 500 ms, or audio of theirs still to play); let only a newer `seq` take the floor (bugs 1, 2, replay).
6. After the probe numbers, not before: raise the cap, drop the repeat on direct links, pause discovery during a call in the app.

Note (23 Dec): line cites to `VoicePacket`, `JitterBuffer` and `Talk` under `probe/` refer to the files before they moved to `app/src/main/java/com/nervtech/sos/voice/` and before the fixes above.
