"""How well speech survives packet loss: real libopus with its built-in FEC, versus repeating the previous packet.
Speech: the ALSA test voice (short English phrases). Scores: PESQ wideband (1-4.6) and STOI (0-1), against the clean
original. Writes out/voice_loss.json."""
import ctypes as C, glob, json, wave
from multiprocessing import Pool
from pathlib import Path
import numpy as np
from pesq import pesq
from pystoi import stoi
from scipy.signal import resample_poly
o = C.CDLL("libopus.so.0"); o.opus_get_version_string.restype = C.c_char_p
o.opus_encoder_create.restype = o.opus_decoder_create.restype = C.c_void_p
FS = 16000; N = 960                                         # samples per packet: 60 ms, or 20 ms where FEC is on
SET = dict(bitrate=4002, vbr=4006, complexity=4010, fec=4012, loss=4014, signal=4024)


def speech():
    out = []
    for f in sorted(glob.glob("/usr/share/sounds/alsa/*_*.wav")):
        w = wave.open(f); x = np.frombuffer(w.readframes(w.getnframes()), np.int16).astype(float)
        out += [resample_poly(x, FS, w.getframerate()), np.zeros(FS // 5)]
    x = np.concatenate(out); x *= 20000 / np.abs(x).max(); return np.pad(x, (0, -len(x) % 960)).astype(np.int16)


def encode(x, rate, fec, loss):
    e = C.c_void_p(o.opus_encoder_create(FS, 1, 2048, C.byref(C.c_int())))
    for k, v in dict(bitrate=rate, vbr=0, complexity=9, fec=fec, loss=loss, signal=3001).items():
        assert o.opus_encoder_ctl(e, SET[k], C.c_int(v)) == 0
    buf, pk = C.create_string_buffer(1500), []
    for i in range(0, len(x), N):
        n = o.opus_encode(e, x[i:i + N].ctypes.data_as(C.c_void_p), N, buf, 1500); assert n > 0; pk.append(buf.raw[:n])
    return pk


def decode(pk, got, mode):
    """mode 'fec': a gap is filled from the next packet's built-in copy; 'repeat': the next packet carries this one whole."""
    d = C.c_void_p(o.opus_decoder_create(FS, 1, C.byref(C.c_int()))); out = []
    for i, p in enumerate(pk):
        b = np.zeros(N, np.int16); ptr = b.ctypes.data_as(C.c_void_p); nxt = i + 1 < len(pk) and got[i + 1]
        if got[i] or (mode == "repeat" and nxt): o.opus_decode(d, p, len(p), ptr, N, 0)
        elif mode == "fec" and nxt: o.opus_decode(d, pk[i + 1], len(pk[i + 1]), ptr, N, 1)
        else: o.opus_decode(d, None, 0, ptr, N, 0)
        out.append(b)
    return np.concatenate(out)


def case(a):
    global N
    name, rate, mode, ms = a; x = speech(); N = FS * ms // 1000; rows = []
    for loss in (0, 5, 10, 20):
        pk = encode(x, rate, int(mode == "fec"), 10); sc = []     # told to expect 10 %: below 6 % Opus never adds FEC
        for seed in range(5 if loss else 1):
            y = decode(pk, np.random.default_rng(seed).random(len(pk)) >= loss / 100, mode)
            a, b = x[:-104], y[104:]; sc.append((pesq(FS, a, b, "wb"), stoi(a, b, FS)))   # 104 samples: encoder look-ahead
        air = sum(map(len, pk)) * 8 / (len(x) / FS) * (2 if mode == "repeat" else 1)
        rows.append(dict(name=name, packet_ms=ms, on_air_kbps=round(air / 1000, 1), loss=loss, pesq=round(float(np.mean([s[0] for s in sc])), 2), stoi=round(float(np.mean([s[1] for s in sc])), 3)))
    return rows


if __name__ == "__main__":
    # 60 ms packets with FEC at 24 kbit/s sound bad even without loss in libopus 1.6.1, so that case uses 20 ms.
    CASES = [("Opus 6k + built-in FEC", 6000, "fec", 60), ("Opus 12k + built-in FEC", 12000, "fec", 60), ("Opus 24k + built-in FEC", 24000, "fec", 20),
             ("Opus 6k sent twice", 6000, "repeat", 60), ("Opus 8k sent twice", 8000, "repeat", 60), ("Opus 12k sent twice", 12000, "repeat", 60)]
    x = speech(); used = {str(k): encode(x, k, 1, 20) != encode(x, k, 0, 20) for k in (6000, 8000, 12000, 16000, 20000, 24000)}
    with Pool(2) as p: rows = sum(p.map(case, CASES, chunksize=1), [])
    lib = o.opus_get_version_string().decode()
    Path(__file__).with_name("out").joinpath("voice_loss.json").write_text(json.dumps(dict(library=lib, fec_used=used, rows=rows), indent=1))
    print(lib, "FEC switched on (20 % loss expected):", used)
    for c in CASES:
        r = [q for q in rows if q["name"] == c[0]]; print(f"{c[0]:24} {r[0]['on_air_kbps']:5} kbit/s  PESQ", [q["pesq"] for q in r], " STOI", [q["stoi"] for q in r])
