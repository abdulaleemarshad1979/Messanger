"""Ray tracer vs the textbook two-ray formula over flat wet ground. Fails if they differ by more than 3 dB (median)."""
import numpy as np, rf
def two_ray(f, h1, h2, d):
    k = 2 * np.pi * f / 299792458; g = f / 1e9
    eps = 30 * g**-0.4 - 1j * 0.15 * g**1.3 / (2 * np.pi * f * 8.854e-12)
    los, ref = np.hypot(d, h1 - h2), np.hypot(d, h1 + h2); s = (h1 + h2) / ref; c = np.sqrt(eps - (1 - s * s))
    gam = (eps * s - c) / (eps * s + c)                       # vertical polarization
    return 20 * np.log10(abs(np.exp(-1j * k * los) / los + gam * np.exp(-1j * k * ref) / ref) / (2 * k))
far = [(np.array([(-500, -500), (-490, -500), (-490, -490), (-500, -490)]), 5)]
for f in (866e6, 5.8e9):
    s = rf.scene(far, (-600, -600, 3600, 600), f)
    for h in (2, 50):
        for d in (300, 2000):
            med, _ = rf.gains(s, [(0, 0, h)], [(d, 0, 5)])
            ref = np.median([two_ray(f, h, 5 + z, d) for z in np.linspace(-.4, .4, 7)])
            print(f"{f/1e9:.3f} GHz h={h} d={d}: traced {med[0,0]:.1f} dB, two-ray {ref:.1f} dB")
            assert abs(med[0, 0] - ref) < 3
print("ok")
