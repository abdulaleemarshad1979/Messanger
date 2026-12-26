"""Same message by Bluetooth and Wi-Fi: is Wi-Fi in the relay worth it? Reuses the model of ble.py. Prints a table."""
import os
import numpy as np
src = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "ble.py")).read().split("# link check")[0]
g = {}; exec(src, g)
g["LEG_PAYLOAD"] = 17                       # the relay software's real piece size: 8 pieces for 130 bytes
JOINED = 10                                 # phones one ESP32-C3 hotspot holds (Espressif default limit), who joined by hand
WIFI_OK, WIFI_S = 0.95, (0.02, 0.3)         # ASSUMED: joined phone's Wi-Fi link is up; delay in seconds
SETUPS = {                                  # Bluetooth receivers, share of time each listens, loss on data channels
    "3 boards, all Bluetooth (now)": (3, .90, .20, False),
    "3 boards, each does both": (3, .45, .30, True),      # one radio per chip: time is shared. 0.30 ASSUMED: own Wi-Fi in the air
    "2 Bluetooth + 1 Wi-Fi": (2, .90, .30, True),
    "4 boards: 3 Bluetooth + 1 Wi-Fi": (3, .90, .30, True),
}
print(f'{"setup":34}{"phones":>7} | all phones, both ways: in 3 s, median | not on Wi-Fi | on Wi-Fi')
for n in (250, 500, 2000):
    for name, (R, duty, loss, wifi) in SETUPS.items():
        g["mem_ok"](); g["WIFI_AUX_LOSS"] = loss
        p = {**g["BASE"], "duty": {R: duty}}
        new, old = g["run"](n, R, False, p, 1), g["run"](n, R, True, p, 2)
        k = int(g["LEGACY_SHARE"] * g["M"]); ble = np.concatenate([new[:-k], old[:k]])
        rng = np.random.default_rng(5)
        w = np.where(rng.random(ble.size) < WIFI_OK, rng.uniform(*WIFI_S, ble.size), np.inf) if wifi else np.full(ble.size, np.inf)
        both = np.minimum(ble, w); share = min(JOINED / n, 1) if wifi else 0
        ok = lambda x: 100 * float((x <= 3).mean())
        total = share * ok(both) + (1 - share) * ok(ble)
        print(f"{name:34}{n:7} | {total:6.2f} %  {np.median(ble):.2f} s | {ok(ble):6.2f} % | " + (f"{ok(both):6.2f} %" if wifi else "-"), flush=True)
