# Nerv SOS — offline SOS prototype

A single Android app with **User** and **Admin** roles. The user presses SOS, and the admin receives it with no internet connection.
Every installed copy also relays SOS and ACK packets, so a three-phone chain works.

| Objective (spec "Final instructions") | Status |
|---|---|
| 1. Direct offline SOS | **Verified 2026-12-01**: POCO (2312FRAFDI, Android 15) → iQOO Z9 over Nearby/Bluetooth. The SOS and its ACK arrived within 1 s of connecting, about 3 s from discovery to connection. That run was not in airplane mode, so it still needs a repeat. |
| 2. Compatible multi-hop SOS (relay phone has the app) | Implemented. **Not yet tested on phones.** |
| 3. Automatic multi-hop SOS through a phone without the app | No mechanism exists on stock Android (see [docs/RESEARCH.md](docs/RESEARCH.md)). The only no-app path is the manual hotspot, which is testable with this build. |

## Update 0.2 – 0.9 (built and unit-tested, **not yet tested on phones**)

Install the same version on **every** phone: the packet format changed in 0.3, 0.8, 0.9 and again in 0.10, and builds with different formats drop each other's packets. APKs are in `releases/`.

| APK | Change | Check on phones |
|---|---|---|
| `0.2-latency` | Active packets are sent as soon as a link connects, quick LAN repeat, faster Nearby redial. | Status shows "acknowledged after N s". Compare with `0.1-original` on the same layout. |
| `0.3-location` | SOS carries the sender's position. Sent at once; a follow-up goes if no recent fix existed. | Admin card shows coordinates and "Open in map". Try outdoors and indoors, airplane mode. |
| `0.4-background-relay` | Relays without login or the app open; restarts after reboot. | Steps below. |
| `0.5-voice` | Voice message up to 10 s, user to admin. | Record, check admin alarm, silence, play. Try direct, then through a relay. |
| `0.6-voice-playback` | Playback was reported not working. Voice now plays on the alarm stream (likely cause, **unconfirmed**) and logs size and duration. | On the admin: tap "Play voice message", check sound and the log line. |
| `0.7-calls` | Live two-way call: user taps "Call admin", admin taps "Call back" on a card. Silent recordings are no longer sent. | Call both ways, direct first, then through a relay. Note delay, gaps and the packet counters. |
| `0.8-mesh` | Routing to the nearest admin, admin text replies, queued Nearby connections, backoff re-sends, shorter call buffer. | **Update every phone.** See below. |
| `0.9.1-voice-fallback` | Each call packet repeats the previous one, so single lost packets are recovered. A weak link switches the call to push-to-talk clips that are re-sent until acknowledged. SOS is re-sent before voice. | **Update every phone.** Call, then walk apart until it switches; record clips both ways; check each plays once by itself. |
| `0.10-opus` | Live calls use Opus 12 kbit/s wideband and voice messages Ogg Opus 12 kbit/s; phones below Android 10 still send AMR, and every phone plays both. | **Update every phone.** Call both ways and check sound and pitch; record a full 10 s message, note its size and delivery time; play an old history card. |

**0.9 (unit-tested only):**
- The switch happens after two 5 s windows in a row with more than 10 % of the audio unheard, or 8 s of silence. It does not switch back: end the call and ring again.
- In 0.9 the codec was still AMR-NB, at 7.95 kbit/s and sent twice. From 0.10 it is Opus at 12 kbit/s, still sent twice (measured with libopus, that beats Opus's built-in loss recovery at the same airtime), with AMR-NB as the fallback where there is no Opus encoder (below Android 10).
- 0.9.1 fixes 0.9: clips could be deleted before they were heard, recording went on after logout or hang-up, an auto-played clip cleared the SOS alarm, and an SOS during push-to-talk made no sound. 0.9 and 0.9.1 can talk to each other.
- A push-to-talk call ends after 2 minutes without a message, so an admin does not stay "busy".

**0.8 (unit-tested only):**
- Range and delay per hop are **unverified**. Test one relay, then two, and note the distances.
- Nearby links now use `NON_DISRUPTIVE`: a phone should not drop its other links to upgrade one (the suspected cause of the range loss with two relays, unconfirmed). The price is Bluetooth speed only. To compare, set `CONNECTION_TYPE` in `NearbyLink.kt` to `BALANCED`.
- The status card lists connected phones, found but unconnected phones, and the nearest admin with its hop count. Admins announce themselves every 10 s.
- SOS, voice and calls head for the nearest admin; any admin that gets them handles them. Without an answer in 5 s they are flooded.
- An admin can answer a card with a text reply and sees "Reply delivered".
- With several admins, the others stop ringing once one answers. An admin already in a call is skipped.

**Setting up a relay phone (once):** install, open the app, allow every permission, tap "Allow all the time" for location (expected to be needed after a reboot; unverified, so also try the reboot test once without it), turn Location, Bluetooth and Wi-Fi on, apply the battery settings below, then close it. No login.
**Test:** (1) swipe the app from Recents and send an SOS through it; (2) reboot it, do not open it, repeat.

Also check: let a recording run the full 10 s and auto-stop; send an SOS while a voice message is still unacknowledged and see that it is not slowed.
If Nearby connections become flaky from 0.2 on, suspect the shorter redial delay (5 s → 1.5 s) first.

Limits:
- Calls run only while the app is on screen on both ends (speaker on). They are encrypted from 0.14. Delay and quality over Bluetooth or relays are unmeasured. An admin phone that is locked rings and notifies; open the app to answer.
- Location is read only while the user screen is visible. An SOS sent without a recent fix gets one only if it arrives before the screen goes off, and that follow-up is a second admin card and alarm.
- Android never starts an app that was not opened once after install, or that was force-stopped. Force stop is also how to turn the relay off.
- The relay uses battery all the time (wake lock, radios). Measure drain.
- Tested on iQOO I2302 (Android 16, 2026-12-03): with Autostart on, background usage allowed and "Allow all the time", the relay started by itself after a reboot. In an earlier reboot without confirming Autostart it had not started before the app was opened (~1.5 min).
- After a reboot the relay starts only once the phone has been unlocked (Android sends the boot signal then).
- A logged-in user or admin stays logged in after restart.
- **SOS text, location and text messages are not encrypted**: every relay, and anyone with the app's shared key, can read them. Voice messages and calls are encrypted.

## Update 0.19 (built and unit-tested, **not yet tested on phones**)

Wire formats are unchanged, so 0.18 and 0.19 can talk to each other.

- **Hold-to-talk packets are smaller, about 125 B instead of 218 B:** Opus 12 kbit/s as before, now sent once (the direct link measured no loss). Same sound; should hold up better on a weak link. **Check:** talk both ways, close and at the edge of range; watch "not sent" and "concealed".
- **An SOS is re-sent for 1 hour** instead of 15 min. IoT relays still stop at 15 min (`RelayWire.TTL_S`), and a press after that makes a new SOS as before.
- The log file is written off the main thread, and voice playback and voice messages make less garbage.

## Build and install

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

You need JDK 17 or later and Android SDK 35 (`local.properties` points to `~/Android/Sdk`). The app needs Android 8.0 (API 26) or later, plus Google Play Services for the Nearby transport.

Logins are prototype credentials stored locally: `user` / `user123` and `admin` / `admin123`.

## How it works

- **Packet** ([Packet.kt](app/src/main/java/com/nervtech/sos/core/Packet.kt)): spec §12 fields as JSON (version, UUID, sender, type, created, expiry, hop budget, message, path, HMAC, sender location). Voice clips travel as `VOICE` chunks ([Voice.kt](app/src/main/java/com/nervtech/sos/core/Voice.kt)) under one acknowledgment.
- **Router** ([Router.kt](app/src/main/java/com/nervtech/sos/core/Router.kt)): plain Kotlin with no Android dependencies, unit-tested.
  - It checks the signature and expiry and suppresses duplicates. There is no hop limit: duplicate detection and expiry end a flood.
  - It appends this device to the path and forwards.
  - The admin auto-ACKs every SOS. Each node stops re-sending an SOS once it has seen that SOS's ACK, and returns that ACK to anyone still sending it.
  - Routes are learned from the first copy of each packet and from admin beacons (35 s lifetime). No route means flood.
- **Transports**: each packet goes out on both. The first send follows the route; unacknowledged packets are then flooded after 5 s, with gaps of 3, 6, 12, 24 and then 60 s until they expire (an SOS after 1 hour, everything else after 15 min or less). A new link gets them at once.
  - [NearbyLink.kt](app/src/main/java/com/nervtech/sos/NearbyLink.kt): Google Nearby Connections, `P2P_CLUSTER`, over BT/BLE/Wi-Fi with no internet. It needs the app on both ends.
  - [LanLink.kt](app/src/main/java/com/nervtech/sos/LanLink.kt): UDP broadcast on port 47474 over any joined Wi-Fi, **including a hotspot with no internet**. This lets a phone without the app act as the intermediary in experiment 3.
- **MeshService**: a foreground service plus a partial wake lock, so receiving and relaying continue with the screen off.
- **Status**: "Delivery acknowledged" appears **only** after a real ACK arrives. Otherwise the app shows "unconfirmed" after 60 s, and "failed" once the SOS expires.
- **Evidence**:
  - The admin card shows the app-relay path (e.g. `A1B2C3 > D4E5F6 > admin`) and the last link (`Nearby from D4E5F6` or `LAN from 192.168.43.12`).
  - Every node writes `files/comm_log.txt`. Pull it with `adb shell run-as com.nervtech.sos cat files/comm_log.txt`.

### Deviations from the spec stack
- **Primary transport** (§11 allows changing the communication technology): Nearby Connections instead of a hand-built BLE GATT link. It is faster to make reliable in 5 days, and it uses BLE/BT/Wi-Fi underneath.
- **History**: an append-only JSONL file instead of Room. **The spec doesn't cover this; it was our choice**, because history is the only thing stored. Room can be added if required.
- **Message authentication**: one shared HMAC key in the APK. This only stops outsiders who don't have the APK. Per-officer keys are a §25 item.

## Experiment protocol (spec Phase 2)

For **all** experiments:
- Turn on airplane mode, then turn Bluetooth and Wi-Fi back on. Remove SIM or disable mobile data.
- Record each phone's model and Android version.
- Show each phone's device ID (login screen) on camera.
- Grant every permission the app asks for. Turn the **Location toggle on**: on many Android versions, Bluetooth/Wi-Fi discovery finds nothing without it. If Nearby finds no peers, check this first.
- Exempt the app from battery optimisation in system settings. OEM battery savers kill background radios.
- When joining a hotspot or AP with no internet, tap **"stay connected"** or **"keep Wi-Fi"** on Android's prompt.

### Exp 1: direct
1. A logs in as `user`, B as `admin`.
2. Press SOS on A.
3. Pass: B alarms and shows the SOS, and A shows "Delivery acknowledged".

### Exp 2: compatible relay (A → B → C, all three have the app)
1. A is `user`, B is `user` (it relays), C is `admin`.
2. Keep A and C out of direct range: separate them physically (Bluetooth: tens of metres, walls help).
3. Fallback test aid: type the other end's device ID into "ignore device IDs" on A and C. Label results obtained this way as *simulated separation*.
4. Pass: C's card shows `path A > B > C`, or at least `A > B`, with app relays ≥ 1.
5. Control: switch B off and repeat. C must receive nothing.

### Exp 3: app-independent intermediary (B has **no** app)
1. On B, turn on the mobile hotspot with mobile data off. Record B's model, Android version and hotspot settings.
2. A (`user`) and C (`admin`) join B's hotspot. They show "Local Wi-Fi/hotspot: joined".
3. Stop A and C from reaching each other directly: separate them physically, or turn Bluetooth **off** on both. Then every packet has to cross B's hotspot. Nearby may also use the hotspot's Wi-Fi, which still goes through B. **Don't use the test-aid list here**: it would block A's LAN packets as well.
4. Pass: C shows the SOS with app relays 0 and a last link of `LAN from <A's IP>` (or Nearby over the hotspot), and A shows "Delivery acknowledged".
5. Control: turn B's hotspot off. Nothing arrives.
6. Some OEM hotspots isolate clients from each other. If so, record it as a failed result for that model.

Record everything in the spec §20 table, and label each row as **verified**, **proposed** or **failed**.

## Test phones: iQOO Z9, iQOO Z10, POCO

| Experiment | POCO | iQOO Z10 | iQOO Z9 |
|---|---|---|---|
| 1 direct | user | — | admin |
| 2 app relay | user | user (relay) | admin |
| 3 no-app hotspot | user | **app uninstalled**, hotspot on | admin |

For Exp 3, remove the app from the Z10 first and show on camera that it is gone:

```bash
adb -s <Z10 serial> uninstall com.nervtech.sos
```

After Exp 3, swap the roles so a different phone runs the hotspot each time. Client isolation differs by OEM, so test each model as the hotspot.

### Installing

- **iQOO (Funtouch OS):** Settings > About phone > tap "Software version" 7 times. Then Developer options > USB debugging.
- **POCO (HyperOS/MIUI):** Settings > About phone > tap "OS version" 7 times. Then Additional settings > Developer options: turn on **USB debugging**, **Install via USB** and **USB debugging (Security settings)**. Xiaomi may require signing in to a Mi account for these.
- **Without a cable:** copy the APK to the phone and allow "install unknown apps" for your file manager.

### Keeping it alive with the screen off

These OEMs kill background apps hard. Do the following on every phone, or relaying will stop when the screen goes off.

- **iQOO:**
  - Settings > Battery > Background power consumption management > Nerv SOS > **Allow** (high background usage).
  - Settings > Apps > Autostart > Nerv SOS on.
  - Lock the app in Recents (swipe down on its card).
- **POCO:**
  - App info > Nerv SOS > **Autostart** on.
  - App info > Battery saver > **No restrictions**.
  - Lock the app in Recents.
- **All phones:** turn the Location toggle on, and allow every permission the app asks for.
