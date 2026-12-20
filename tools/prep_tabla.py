"""Prepare the tabla stroke samples shipped in the app.

Source: the recorded strokes in Naad by Oormi Creations (MIT License),
https://github.com/oormicreations/naad (folder Bol/). Usage:

    python tools/prep_tabla.py <path to naad/Bol> app/src/main/assets/tabla

Each chosen take is trimmed (onset to -50 dB tail, at most 1.6 s, 40 ms fade),
peak-normalised and written as 16-bit mono 44.1 kHz WAV. index.txt lists
"INST file sa gain": sa is the take's measured tuning (0 = bayan, not retuned).
"""
import sys, os, wave
import numpy as np

# inst -> takes (Naad file, measured Sa in Hz, 0 for bayan strokes), gain
TAKES = {
    "NA":      ([("Na/Na01", 263.0), ("Na/Na05", 309.5), ("Na/Na03", 222.5)], 0.80),
    "TIN":     ([("Tin/Tin01", 263.0), ("Tin/Tin03", 288.0), ("Tin/Tin04", 309.5), ("Tin/Tin02", 221.0)], 0.75),
    "TUN":     ([("Tun/Tun01", 285.5), ("Tun/Tun06", 279.0), ("Tun/Tun05", 228.0), ("Tun/Tun08", 361.5)], 0.80),
    "TE":      ([("Ti/Ti08", 208.0), ("Ti/Ti03", 219.5), ("Ti/Ti02", 222.0)], 0.70),
    "RE":      ([("Ta/Ta09", 218.0), ("Ta/Ta08", 191.5), ("Ta/Ta06", 191.5)], 0.55),
    "GE":      ([("Ge/Ge01", 0), ("Ge/Ge02", 0), ("Ge/Ge03", 0)], 0.90),
    "GE_BEND": ([("Ga/Ga01", 0), ("Ga/Ga02", 0), ("Ga/Ga03", 0)], 0.95),
    "KE":      ([("Ke/Ke01", 0), ("Ke/Ke09", 0), ("Ke/Ke11", 0)], 0.60),
    "DHA":     ([("Dha/Dha01", 263.0), ("Dha/Dha02", 263.0), ("Dha/Dha05", 209.5), ("Dha/Dha04", 209.5)], 1.00),
    "DHIN":    ([("Dhin/Dhin01", 263.0), ("Dhin/Dhin02", 262.0), ("Dhin/Dhin06", 209.0), ("Dhin/Dhin04", 206.0)], 0.95),
}
SR = 44100


def load(p):
    w = wave.open(p)
    assert w.getframerate() == SR and w.getsampwidth() == 2
    x = np.frombuffer(w.readframes(w.getnframes()), dtype=np.int16).astype(np.float64) / 32768
    if w.getnchannels() == 2:
        x = x.reshape(-1, 2).mean(1)
    return x


def trim(x):
    pk = np.abs(x).max()
    on = max(0, int(np.argmax(np.abs(x) > pk * 0.05)) - int(0.001 * SR))
    x = x[on:]
    win = int(0.05 * SR)
    rms = np.sqrt(np.convolve(x * x, np.ones(win) / win, mode="same"))
    loud = np.where(rms > pk * 10 ** (-50 / 20))[0]
    end = min(len(x), int(1.6 * SR), (loud[-1] if len(loud) else len(x)) + win)
    x = x[:end].copy()
    f = min(int(0.04 * SR), len(x) // 4)
    x[-f:] *= np.linspace(1, 0, f) ** 2
    x[: int(0.0005 * SR)] *= np.linspace(0, 1, int(0.0005 * SR))
    return x / np.abs(x).max() * 0.9


def main(src, dst):
    os.makedirs(dst, exist_ok=True)
    lines = []
    for inst, (takes, gain) in TAKES.items():
        for name, sa in takes:
            y = trim(load(os.path.join(src, name + ".wav")))
            fn = os.path.basename(name).lower() + ".wav"
            with wave.open(os.path.join(dst, fn), "wb") as w:
                w.setnchannels(1); w.setsampwidth(2); w.setframerate(SR)
                w.writeframes((y * 32767).astype(np.int16).tobytes())
            lines.append(f"{inst} {fn} {sa} {gain}")
            print(f"{inst:8s} {fn:12s} {len(y) / SR:.2f}s Sa {sa}")
    with open(os.path.join(dst, "index.txt"), "w") as f:
        f.write("\n".join(lines) + "\n")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
