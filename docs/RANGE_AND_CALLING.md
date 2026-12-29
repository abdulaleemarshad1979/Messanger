# Range, calling and routing: research and plan (27 Dec 2026)

**Read this first**

- **Nothing here was measured on a phone.** No phone was attached. Range has never been measured, so no change can yet be shown to increase it.
- Sources were fetched by research agents, mostly through a summarising reader. Three claims were rechecked by the author (marked ✔). A later pass re-fetched the sources for external claims and corrected this file. The Opus design review was stopped to save usage limit.
- **INFERENCE** = reasoning, not a source. Designs below are untested proposals; their constants are guesses.

## 1. What I ran

| Test | Result |
|---|---|
| App unit tests | 101 passed |
| Probe unit tests (incl. simulated voice link) | 17 passed |
| Relay core tests (`relay/build.sh`) | 2 groups fail, `SOS under a flood` and `crowd load`, both listed as known in `relay/README.md` |
| `sim/mesh_routing.py` (new, a model not a radio) | below |

**A third failure was a flaky test, not a bug.** The Bluetooth-pieces test waited 120 s for an ACK, but a lost ACK is only made up by the resend after 4 minutes. Over 400 random seeds the ACK came within 120 s in 377 runs on current code and 382 on the 0.15 snapshot; the text arrived in all 400 within 10 minutes on both. The test now waits 600 s; relay code is unchanged.

Routing model (100 phones, at most 4 links each, pairs about 6 hops apart):

| Method | Arrives, 0 % / 10 % links broken | Sends per packet |
|---|---|---|
| Flood (today, unknown route) | 100 / 98.7 % | 272 |
| One best path (BATMAN-like) | 100 / 49.7 % | about 5-7 |
| Best path, flood if broken | 100 / 98.7 % | 7 / 140 |

Lesson: a single best path is about 40 times cheaper but fails often when links break. Keep flooding as the fallback. The model assumes a sender knows at once that the path broke; a real phone does not, so real results will be worse.

## 2. BATMAN

- `batman-adv` is a Linux kernel driver working at layer 2 ([kernel docs](https://docs.kernel.org/networking/batman-adv.html)). Loading a module needs a privilege apps do not have ([init_module](https://man7.org/linux/man-pages/man2/init_module.2.html)). **It cannot run on unrooted stock Android** (INFERENCE from those two). It can run on OpenWrt relay routers.
- Port the ideas into `Router.kt`, not the code:
  - **Delay as link quality.** Nearby BYTES is ordered, so loss shows as stalls ([ordering](https://developers.google.com/nearby/connections/android/exchange-data), same payload type only; INFERENCE) and loss counting (TQ) would reduce to hop count. Ping each neighbour every 2 s; cost from `max(smoothed RTT, age of oldest unanswered ping)`.
  - **Path cost carried in beacons**, each relay adding its link cost; switch route only when clearly better.
  - **First-copy ranking** as the cheap first step: prefer the neighbour that most often delivers an origin's beacon first.
- Today only a packet's first copy teaches a route, and a stalled short route can stay chosen for up to 35 s (`ROUTE_MS`; live audio may replace it after 3 s).
- Skip: network coding ([removed from batman-adv](https://lists.openwall.net/netdev/2025/09/16/248)), TTL (you want no hop limit), ExOR/MORE (need radio overhearing).

## 3. Range, phone to phone

In order of expected value:

1. **Holding and placement (free).** Body and pocket can cost 10 dB or more. iPhones in hand against in front pockets differed by over 10 dB ([arXiv 2006.15711](https://arxiv.org/pdf/2006.15711)). At 2.4 GHz a person added about 10 dB (measured), 10-20 dB close to the antenna (simulated) (Januszkiewicz 2018, via PubMed, [DOI](https://doi.org/10.3390/s18103412)). Show a tip during a call; mount relays high.
2. **Bluetooth long range (Coded PHY S=8).** Sourced gains range from 1.5-2x ([Silicon Labs](https://docs.silabs.com/bluetooth/9.0.1/bluetooth-fundamentals-connections/coded-phy)) to about 4x with S=8 against Bluetooth 4.0 ([Bluetooth SIG](https://www.bluetooth.com/blog/exploring-bluetooth-5-going-the-distance/)). ✔ With S=8, two Pixel 6 phones kept a link up to 475 m in the open and 240 m in sparse forest ([thesis, 2026](https://thesis.dial.uclouvain.be/entities/masterthesis/d5c747ee-6871-4ecb-a291-cf0307d0365a)). Your phones are not Pixels.
   - Nearby's [advertising options](https://developers.google.com/android/reference/com/google/android/gms/nearby/connection/AdvertisingOptions.Builder) have no PHY setting, so this needs our own BLE link: extended advertising for SOS, and an L2CAP channel (✔ API 29, [`createInsecureL2capChannel`](https://developer.android.com/reference/android/bluetooth/BluetoothDevice)) for voice.
   - The app's relay scan already listens on all PHYs; its adverts go out on the default 1M (`BleSos.kt`).
   - A "supported" flag does not prove a phone receives Coded ([OpenDroneID list](https://raw.githubusercontent.com/opendroneid/receiver-android/master/supported-smartphones.md) shows advertise-only phones). Test each pair both ways.
3. **Wi-Fi Aware** as a second path. Support on your phones is unknown and no measured range was found.
4. **A lower bitrate does not lengthen a link.** It only lets voice fit a slower, longer link (INFERENCE).

## 4. Calling

**Not new:** multi-hop live voice over phones is already published. ✔ Bitchat relays public voice with TTL 7, with no retransmission ([spec](https://raw.githubusercontent.com/permissionlesstech/bitchat-android/main/docs/LIVE_VOICE_V1.md)). [MeshLive](https://hackaday.io/project/207381-meshlive-voice-video-over-bluetooth-mesh) reports experimental multi-hop calls. Neither gives a delay figure. One phone VoIP figure was seen, 110 ms through one hop, from a small, weakly described test ([COMONet](https://arxiv.org/pdf/2009.05966)).

**Proposed protocol, added beside what works today** (old builds keep getting what they understand):

1. **Capability hello** per neighbour: protocol version, Coded PHY, Aware, extended advertising.
2. **Link probe** every 2 s (section 2), giving the quality metric.
3. **Relay forwarding of the existing `0xA1` voice packet:** learn stream id → next link from the call signalling, forward by stream id, drop duplicates, keep a backup next hop and switch on a stall.
4. **Deadline queue per relay:** SOS first, then fresh voice; throw away voice too old to play.
5. **Elastic talkspurt:** relays hold the current talk burst; a listener asks for missing sequence numbers and plays slightly faster to catch up to live. If the path stays broken it arrives as a voice note.
6. **Never-busy floor:** if you lose the floor, your press is recorded and sent after.
7. **Bearer ladder:** Aware or Nearby, then Coded PHY L2CAP, then stored clip, then text/SOS adverts.

**Most distinctive combination** (not found shipped in the searches done; that is not proof): steps 5 + 6 + 7 together, plus an optional on-device speech-to-text lane so a failing call still delivers the words. Catches: check patents first (Voxer on progressive storage, [US8782274](https://patents.google.com/patent/US8782274) and [US8401583](https://patents.google.com/patent/US8401583B2/en), listed expired for fees; Microsoft on text sent with call audio, [US10147415](https://patents.google.com/patent/US10147415), listed active; Google's listing, not a legal check). Offline speech recognition on your phones is unconfirmed, and the [Vosk Telugu model](https://alphacephei.com/vosk/models) has a published word error rate of 87.9 %, too high to use.

**Audio:** keep Opus. 6-9 kbit/s with [Opus 1.5 NoLACE](https://opus-codec.org/demo/opus-1.5) needs our own libopus build (INFERENCE; the app uses Android's `MediaCodec`); do it only for the slow links.

## 5. Your phones

| Phone | Chip | Spec Bluetooth | Coded PHY / Aware |
|---|---|---|---|
| iQOO Z9 5G (this is the vivo I2302) | Dimensity 7200 | 5.3 | unverified |
| iQOO Z10 | Snapdragon 7s Gen 3 | 5.2 | unverified |
| POCO X5 5G (22111317PI) | Snapdragon 695 | 5.1 | unverified |

Sources: iQOO India ([Z9](https://www.iqoo.com/in/products/param/z9_5g), [Z10](https://www.iqoo.com/in/products/param/z10)); third-party spec site for the [POCO](https://www.chooseyourmobile.com/poco-x5-5g/) and the [I2302 = Z9 match](https://www.chooseyourmobile.com/iqoo-z9-5g-i2302/).

A Bluetooth version number does not promise Coded PHY. Both makers' software is reported to kill background apps ([vivo](https://dontkillmyapp.com/vivo), which does not name iQOO; [Xiaomi](https://dontkillmyapp.com/xiaomi)). Wi-Fi Aware would also need [`CHANGE_NETWORK_STATE`](https://developer.android.com/develop/connectivity/wifi/wifi-aware) added to the manifest.

## 6. Relay boxes and Indian rules

One agent's reading of the gazette; confirm with a test lab before buying or deploying.

- The current FSK signal fits only **Table II** of [G.S.R. 853(E)](https://thc.nic.in/Central%20Governmental%20Rules/use%20of%20low%20power%20Equipment%20in%20the%20frequency%20band%20865%20to%20868%20MHz%20for%20Short%20Range%20Devices%20Exemption%20from%20Licence%20Rules,2021.pdf): 500 mW e.r.p., adaptive power control, duty 10 % for network access points, else 2.5 %. That a relay belongs in this category, or counts as an access point, is INFERENCE. The 1 % and 2.8 % figures in `VOICE_PROTOCOL.md` belong to other tables.
- The firmware sends at +14 dBm; the radio [can do +22 dBm](https://www.semtech.com/products/wireless-rf/lora-connect/sx1262), about 1.6-2.5x range (computed), subject to type approval.
- **Live voice between poles:** ordinary 5 GHz / 2.4 GHz Wi-Fi is the workable route (no duty cycle seen in non-government copies of the [2.4 GHz](https://asiaactual.com/wp-content/uploads/2020/09/Gazette-Notification-No.-G.S.R.45E-Frequency-Band-2.4-Ghz-To-2.4835-Ghz-Exemption-From-Licensing-Requirement-Rules-2005.pdf) and [5 GHz](https://www.legitquest.com/act/use-of-wireless-access-system-including-radio-local-area-network-in-5-ghz-band-exemption-from-licensing-requirement-rules-2018/9F5A) rules; the 2.4 GHz one limits antennas to 5 m above the rooftop). OpenWrt routers there can run real `batman-adv`.
- **Cheapest experiment:** ESP32 long-range mode (2.4 GHz). A [community author's test on Espressif's blog](https://developer.espressif.com/blog/esp-now-for-outdoor-applications/) (ESP32-C6, open field): near 100 % up to 450 m, 40 % by 900 m. Its legal status is unverified.
- Delayed delivery: keep today's flood-and-resend-until-ACK for SOS; DTN protocols add nothing for so small a message (INFERENCE).

## 7. Build order, each with a pass mark

| # | Step | Pass mark |
|---|---|---|
| 1 | Read each phone's real Coded PHY / Aware support: `probe/run.sh caps <phone>` (built) | a table of yes/no per phone |
| 2 | Range walk: `WALK=60 probe/run.sh <echo> <ping>` | distance where loss passes 10 %, per pair: the baseline |
| 3 | Compare 1M and Coded PHY adverts: `probe/run.sh ble <sender> <receiver>` (built, never run on a radio) | Coded reaches clearly further on at least one pair, else drop it |
| 4 | Link probe and delay-based routes in `Router.kt` | three phones in a chain: SOS survives the middle link stalling |
| 5 | Voice through one relay phone | mouth to ear p95 ≤ 1 s, loss ≤ 10 % |
| 6 | Elastic talkspurt and never-busy floor | a 10 s break loses no words |
| 7 | Three phones: a call through the middle one (built, unit-tested only) | words come through; middle phone leaving falls back to clips |

Steps 1-3 decide the rest and need the phones plugged in. For step 3, stand about 30 s at each distance, phone in hand, and note the `t=` time and what is in the way. Built since the research, unit-tested only: step 5, hold-to-talk through relay phones (`VoiceRelay.kt`, `VoicePath.kt`; see `VOICE_PROTOCOL.md` section 3). Not installed on any phone.
