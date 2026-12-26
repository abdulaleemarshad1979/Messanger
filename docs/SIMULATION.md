# Simulation results (22 Dec 2026)

Simulated only, no field measurements. Visual version: open `sim/results.html`.

## What passes

| Scenario | Design | Result |
|---|---|---|
| Pushkaralu | Pole every 100 m (44 for 4.3 km), 7 m high, 5.8 GHz between poles on 4 channels, 4 Bluetooth radios per pole, one phone syncs for 10 | All 470 SOS within 10 s, 100% of texts within 1 min, 100% of voice notes within 2 min |
| Pushkaralu, 2.5 times the crowd | Same with 8 channels (needs 5.15-5.25 GHz too: only 7 fit in 5.725-5.875 GHz) | All 440 SOS, 100% of texts and voice notes in time |
| Cyclone (Bapatla) | Drone 50 m up, 5.8 GHz, 6 dBi on the drone, 15 dBi directional antenna on a 5 m mast at the base | Link holds at 2 km, 1.3 dB above the 10 dB margin (short dips to about 8.5 dB at some nearer distances). With a patch antenna facing down, phones reach it within about 100 m outdoors, 25 m indoors: fly passes over people |

"The crowd" = 10,000 app phones per 250 m of bank, each sending one text per 10 min and one 5 s voice note per hour.

## What fails, and why

- **HaLow between poles.** India's licence-free rules for 865-868 MHz (G.S.R. 853(E), 2021, Table III) allow 25 mW e.r.p., 1 MHz and 10% duty cycle for access points. SOS still passes; 4% of texts do. HaLow is not the only limit of the pasted plan: with 5.8 GHz instead it still delivers 0.1% of texts until phones sync for each other. As an SOS-only drone link its signal reaches 3 km.
- **Poles 250 m apart.** Only 36% of the crowd strip reaches a pole directly, 44% with one phone hop. At 100 m: 83% and 97%.
- **Poles 300 m or more apart.** No row with a clear view between 7 m poles was found within 60 m of the estimated bank line.
- **Every phone syncing for itself.** 10% of texts in time. **The app does not have "one phone syncs for many" yet.**

## Call audio (the app's own code, three hops)

| Lost per hop | Heard in 0.9 | Without repair |
|---|---|---|
| 2% | 99.6% | 94.4% |
| 5% | 98.0% | 86.0% |
| 10% | 92.7% | 73.1% |
| 20% | 75.7%, always switches to push-to-talk | 50.7% |

## Weak points

- Phone power, body, crowd and indoor losses, building heights and message rates are assumptions (`sim/params.py`). They set the pole spacing more than the buildings do. **Measure phone-to-pole range in a real crowd before buying hardware.**
- The crowd stage treats every phone as covered and every pole as working. Each pole needs two 5.8 GHz radios.
- Drone antenna shapes are textbook ones, and the drone-to-phone range is for Wi-Fi, not Bluetooth.
- No trees, rain, terrain or outside interference. Bapatla has only 348 mapped buildings. Traffic over the drone link was not simulated.
- Hardware must be type-approved in India. Mounting and drone permissions were not looked into.

## Run it again

Needs Python 3.12 with `sionna-rt simpy scipy shapely matplotlib`. No GPU. One at a time each stays under 0.5 GB of RAM (coverage was not measured). From `sim/`:

```bash
python check_rf.py
python rf.py poles riverfront.json wifi5      # and halow
python rf.py cover riverfront.json 100        # and 150, 200, 250
python rf.py flood bapatla.json
python rf.py phones bapatla.json
python crowd.py                               # about 20 min; "crowd.py 6 8" reruns only those designs
python report.py
```

Buildings (c) OpenStreetMap contributors, ODbL.
