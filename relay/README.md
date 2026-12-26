# Relay core (first version)

Portable C++17, no Arduino/ESP-IDF, no heap (fixed tables, 203 KB per `Relay`: 128 message slots, 2048 replay ids, 6144 phones). Ten relays
pass SOS, text and voice over FSK 100 kbit/s with one radio that always listens in FSK; phones reach them by Bluetooth.
LoRa is not used. Relay pairs 4-9, 4-10 and 5-10 link only in LoRa on the simulated map and now go through another relay.

- **SOS** is shouted, not routed: every relay that hears it repeats it once. The origin relay shouts again after 0.3-1.8 s (up to
  5 times) until it hears a relay passing it on, then repeats it (2, 4, 8 ... 128 s) until the end-to-end ACK. It goes ahead of
  everything queued, and a relay drops a voice reception to send it.
- **Text** takes the best next hop (counted HELLOs; near-equal hops share load, busy relays are avoided), with a hop ACK;
  hearing the next hop send it on counts too. Neighbours heard in the last 10 s are not demoted for a missed hop ACK.
- **ACK frames**: hop ACKs of texts are held up to 1.5 s and sent many to a frame, together with the end-to-end ACKs of texts.
  An end-to-end ACK is sent twice unless the next relay is heard passing it on. The origin relay gives the phone the ACK and, if
  none comes, sends the text again after 4 min. SOS and voice ACKs travel as before.
- **Unknown phone**: the relay asks by flood, then less often each time (up to every 32 s); relays hearing the question do not ask.
- **Airtime**: a token bucket (burst 600 s worth) keeps any 1 h window within the duty limit. Each class must leave a share of the bucket
  untouched: voice 40 %, text and presence 30 %, HELLO/ACK/link replies 20 %, SOS and its ACK nothing. So voice is shed first, then text.
- **Crowded channel**: after a busy channel a relay waits 1-25 ms for SOS and 1-60 ms for the rest; the busier it hears it, the longer it pauses between non-SOS frames. Legal duty per relay is not enough:
  ten relays at 10 % each fill the channel and SOS dies in collisions.
- **Voice** resends only missing fragments; a next hop overheard offering the clip onward counts as delivered.

## Packet (little endian, `core/packet.h`)
| bytes | field |
|---|---|
| 0 | version(4) type(3) has-position(1) |
| 1 | attempt(4) unused(4): there is no hop limit, duplicate memory and expiry end a flood |
| 2-4 | sending relay, next relay, sender's relay |
| 5-12 | message id |
| 13-24 | sender, receiver (0xFFFFFFFF = any admin), time |
| 25-32 | latitude, longitude (optional) |
| then | payload, up to 214 bytes with position |
| last 8 | HMAC-SHA256 tag (network key), truncated |

60 ASCII characters with position = 101 bytes (Telugu takes about 3 bytes a character). Payload of SOS/text/voice is meant to be sealed by the
phones and is opaque to relays. Adverts: SOS 20 bytes, relay confirmation 13, presence 16, frame confirmation 15, pieces of up to 24, or a whole frame (the SOS flags byte is not sealed). See `../docs/RELAY_BLE.md`.

## Run
`./build.sh` (all groups in parallel, about 4 minutes on 8 cores, under 1 GB) or `./build.sh bluetooth` (one group). It also checks the core links no
allocator. Each group gets its own ASan/UBSan and leak check; cells forked inside a group skip the leak check, as before.

## Status on the fake network
See `out/run.log`. All groups pass except two:
- `SOS under a flood`, 10 %: the check `worst > 0.5` (the limit was really pushed) fails; all 10800 texts fit in 28 % of the limit.
  The check is left as it was. At 1 % flood only 265 of 1080 voice clips arrive.
- `crowd load` (one text per person per 10 min, 80 % to one admin, 130 bytes on air, 10 % loss, 20 min of load; rows pool 3 seeds,
  2 at 15,000, so each has 60+ SOS). Every SOS arrives in every row.

| duty, people | texts delivered before -> now | text p95 (admin / phone), s | SOS p50 / p95 / max, s: before -> now |
|---|---|---|---|
| 2.5 %, 1,000 pass | 100 -> 100 % | 4.5 / 8.5 | .04/2.17/2.7 -> .04/0.39/0.7 |
| 2.5 %, 2,000 pass | 100 -> 100 % | 4.6 / 10.3 | .06/0.47/2.8 -> .04/0.43/0.6 |
| 2.5 %, 3,000 **pass** | 97.4 -> 99.9 % | 8.9 / 15.2 | .07/2.68/3.1 -> .07/0.69/2.6 |
| 2.5 %, 4,000 fail | 79 -> 87 % | 150 / 298 | .10/2.27/2.8 -> .10/0.62/0.8 |
| 2.5 %, 6,600 fail | 43 -> 54 % | 311 / 760 | .04/2.73/6.4 -> .12/0.88/1.2 |
| 10 %, 3,000 **pass** | (new row) | 8.8 / 15.0 | -> .07/0.34/1.2 |
| 10 %, 6,600 fail | 45 -> 57 % | 189 / 726 | .19/7.34/30.9 -> .06/0.68/3.5 |
| 10 %, 15,000 fail | 17 -> 20 % | 348 / 727 | .07/2.60/6.8 -> .06/2.70/3.1 |

"Before" is the previous core on the same seeds. The pass mark for p95 is on both kinds of text together.
**So one network carries 3,000 people at 2.5 % and at 10 %** (at 10 %, one seed of 4,000 delivered everything but too slowly; 5,000
delivered 73 %). At 2.5 % the 3,000 is a 20-minute peak: the busiest relay uses 118 % of its legal share, living off the saved burst.
Around 2,000 is what can go on all day.

SOS p95 elsewhere (before -> now): flood 2.8 -> 0.7 s, relay failure 0.3 -> 0.3 s (max 0.4 -> 3.0 s), mesh 0.2-0.3 -> 0.1-0.3 s
(1 % airtime, 10 % loss: 0.2 -> 0.3 s). The 31 s SOS at 10 % / 6,600 was the origin's shout colliding at every neighbour five times
running, with only the doubling end-to-end timer (2, 4, 8, 16 s) to repeat it.

**Airtime, 2.5 % (one seed, share of all airtime, before -> now):**
| | first send | hop retry | end-to-end retry | hop ACK | end-to-end ACK (+ hop ACKs now) | phone search | total |
|---|---|---|---|---|---|---|---|
| 3,000 | 40 -> 48 % | 13 -> 13 % | 14 -> 12 % | 14 -> 0 % | 10 -> 15 % | 9 -> 11 % | 295 -> 230 s |
| 6,600 | 30 -> 35 % | 23 -> 28 % | 18 -> 13 % | 9 -> 0 % | 6 -> 8 % | 13 -> 14 % | 415 -> 406 s (full both times) |

HELLO and SOS are under 1 % together.

**Ceiling at 2.5 %** (arithmetic, not simulated): a text frame is 11.2 ms and takes 1.31 transmissions to reach the admin at relay 9
on average. Only relays 4, 5 and 6 can carry relays 1-3, so at best each sends 0.19 frames per text, 2.4 ms with 10 % loss. A relay
may use 20.8 ms/s all day (29.6 ms/s over a 20-minute peak from a full bucket). With **no** ACKs, searches, retries or collisions that
is 8.8 texts/s = **5,300 people sustained, 7,500 for 20 minutes**. The radio-only figure of 6,600 therefore needs the burst and
zero overhead. Shared channel: 16 ms per text, so 6,600 people need 18 % of it and 15,000 need 41 % before any overhead.
At 10 % each relay has 83 ms/s and the one channel is the limit (relays use under 62 % of their share while texts queue).
Not built or simulated: a second radio (relay-to-relay on its own channel, phones-side duties on the other) or separate channels
per area would be needed beyond this; a second channel would at best about double the figure. Admin at relay 5 instead of 9 would
need about 1.0 transmissions per text instead of 1.3.

SOS is not handed from relay to relay: until it is acknowledged, only the origin relay repeats it.

## Missing before hardware
- SX1262 driver (`Radio`: FSK only; carrier sense for `busy`), BLE driver (`Phones`, `onAdvert`, `onPhone`).
- Clock source (no RTC/GPS; frames outside their time window are dropped). Persistence over reboot (queues, replay memory).
- Keys: one shared network key, so a captured relay or phone can forge anything. Needs per-device keys, provisioning, revocation,
  and the phones' end-to-end encryption. 6-byte advert tag; adverts replayable 18 h later.
- Legal: which G.S.R. 853(E) table applies (1 % or 10 %) and whether this FSK use is allowed.
- Nothing has run on an ESP32 or SX1262. Range, capture, collisions and BLE loss are not measured.
