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
