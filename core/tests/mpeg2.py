#!/usr/bin/env python3
"""MPEG-1 and MPEG-2: encoded clips and generated field pictures, compared with FFmpeg. The standard leaves the
rounding of the transform open, so pictures must agree almost, not to the last bit. Usage: mpeg2.py aidx_cli [name]"""
import random, subprocess, sys, tempfile
import numpy as np
CLI, ONLY = sys.argv[1], sys.argv[2:]  # or: --write file seed, for other tests
I = ["-flags", "+ilme+ildct"]
C = {  # name: (size, frames, pixel format, encoder options)
 "intra": ("352x288", 5, "yuv420p", ["-g", "1", "-q:v", "4"]),
 "p": ("352x288", 25, "yuv420p", ["-g", "12", "-q:v", "5"]),
 "b": ("352x288", 30, "yuv420p", ["-g", "12", "-bf", "2", "-q:v", "5"]),
 "coarse": ("352x288", 20, "yuv420p", ["-g", "12", "-bf", "2", "-q:v", "24"]),
 "fine": ("352x288", 8, "yuv420p", ["-g", "12", "-bf", "2", "-q:v", "1", "-qmin", "1"]),
 "interlaced": ("352x288", 25, "yuv420p", [*I, "-g", "12", "-bf", "2", "-q:v", "5", "-top", "1"]),
 "interlaced_scan": ("352x288", 25, "yuv420p", [*I, "-g", "12", "-bf", "2", "-q:v", "4", "-alternate_scan", "1", "-top", "0"]),
 "second_table": ("352x288", 20, "yuv420p", ["-g", "8", "-bf", "2", "-q:v", "3", "-intra_vlc", "1"]),
 "steep": ("352x288", 20, "yuv420p", ["-g", "12", "-bf", "2", "-q:v", "9", "-qmax", "28", "-non_linear_quant", "1"]),
 "dc9": ("352x288", 12, "yuv420p", ["-g", "6", "-q:v", "3", "-dc", "9"]),
 "dc10": ("352x288", 12, "yuv420p", ["-g", "6", "-q:v", "3", "-dc", "10"]),
 "c422": ("352x288", 20, "yuv422p", ["-g", "12", "-bf", "2", "-q:v", "4"]),
 "c422_interlaced": ("352x288", 20, "yuv422p", [*I, "-g", "12", "-bf", "2", "-q:v", "4", "-intra_vlc", "1", "-qmax", "28", "-non_linear_quant", "1"]),
 "odd": ("350x270", 12, "yuv420p", ["-g", "12", "-bf", "2", "-q:v", "5"]),
 "matrix": ("352x288", 12, "yuv420p", ["-g", "6", "-q:v", "5", "-intra_matrix", ",".join(str(8 + i // 2) for i in range(64)), "-inter_matrix", ",".join(str(16 + i // 4) for i in range(64))]),
 "low_delay": ("352x288", 20, "yuv420p", ["-g", "12", "-flags", "+low_delay", "-q:v", "5"]),
 "dvd": ("720x576", 25, "yuv420p", [*I, "-g", "12", "-bf", "2", "-b:v", "6M", "-maxrate", "9M", "-bufsize", "1835k"]),
 "one": ("352x288", 25, "yuv420p", ["mpeg1", "-g", "12", "-bf", "2", "-q:v", "5"]),
 "one_fine": ("352x288", 8, "yuv420p", ["mpeg1", "-g", "12", "-bf", "2", "-q:v", "1", "-qmin", "1"]),
}

class Bits:
    def __init__(s): s.b = []
    def u(s, n, v): s.b += [v >> i & 1 for i in range(n - 1, -1, -1)]
    def t(s, text): s.b += [int(c) for c in text]
    def start(s, code): s.b += [0] * (-len(s.b) % 8); s.u(24, 1); s.u(8, code)
    def bytes(s): s.b += [0] * (-len(s.b) % 8); return bytes(int("".join(map(str, s.b[i:i + 8])), 2) for i in range(0, len(s.b), 8))
MOTION = ["1", "01", "001", "0001", "000011", "0000101", "0000100", "0000011", "000001011", "000001010", "000001001", "0000010001", "0000010000", "0000001111", "0000001110", "0000001101", "0000001100"]
def fields(seed):
    """Field pictures with every kind of prediction, which no common encoder makes, and dual prime in both kinds."""
    r = random.Random(seed); W, H = 6, 8; b = Bits()
    b.start(0xB3); b.u(12, W * 16); b.u(12, H * 16); b.u(4, 1); b.u(4, 3); b.u(18, 10000); b.u(1, 1); b.u(10, 100); b.u(3, 0)
    b.start(0xB5); b.u(4, 1); b.u(8, 0x44); b.u(1, 0); b.u(2, 1); b.u(4, 0); b.u(12, 0); b.u(1, 1); b.u(8, 0); b.u(1, 0); b.u(7, 0)
    pmv = {}
    def component(l, n, c, want, before):
        """Codes `want` as a difference to the vector before it."""
        d = (want - before + 32) % 64 - 32; m = abs(d); b.t(MOTION[(m + 1) // 2])
        if m: b.u(1, d < 0); b.u(1, (m - 1) & 1)
    def reach(at, size, whole):  # half samples that stay inside
        return max(-32, -2 * at), min(31, 2 * (whole - size - at))
    def vector(l, n, x, y, size, high, half):
        """`half`: a field vector inside a frame, whose prediction counts in frame lines."""
        want = r.randint(*reach(x * 16, 16, W * 16)); component(l, n, 0, want, pmv[l, n, 0]); pmv[l, n, 0] = want
        want = r.randint(*reach(y, size, high)); component(l, n, 1, want, pmv[l, n, 1] >> half); pmv[l, n, 1] = want << half
    def picture(kind, structure, order, dual):
        b.start(0); b.u(10, order & 1023); b.u(3, kind); b.u(16, 0xFFFF)
        for _ in range(kind - 1): b.u(1, 0); b.u(3, 7)
        b.u(1, 0)
        b.start(0xB5); b.u(4, 8)
        for l in range(2): b.u(8, 0x22 if l < kind - 1 else 0xFF)
        b.u(2, 0); b.u(2, structure); b.u(1, structure == 3); b.u(1, 0); b.u(1, 0); b.u(1, 0); b.u(1, 0); b.u(1, 0); b.u(1, 0); b.u(1, 0); b.u(1, 0); b.u(1, 0)
        for y in range(H if structure == 3 else H // 2):
            b.start(y + 1); b.u(5, 4); b.u(1, 0)
            pmv.update({(l, n, c): 0 for l in (0, 1) for n in (0, 1) for c in (0, 1)})
            for x in range(W):
                b.t("1")
                if kind == 1:
                    b.t("1")
                    if structure == 3: b.u(1, 0)
                    for i in range(6):
                        b.t("1110" if i < 4 else "11110"); b.u(5, r.randrange(32))
                        if r.random() < .5: b.t("0100"); b.u(1, r.randrange(2)); b.t("000111"); b.u(1, r.randrange(2))
                        b.t("10")
                    continue
                use = 1 if kind == 2 else r.choice((1, 2, 3))
                b.t("001" if kind == 2 else {1: "0010", 2: "010", 3: "10"}[use])
                field, high = structure != 3, H * 8 if structure != 3 else H * 16
                inner = 0 < x < W - 1 and 0 < y < (H // 2 if field else H) - 1
                how = 3 if dual and inner and r.random() < .6 else r.choice((1, 2))
                b.u(2, how)
                for l in (0, 1):
                    if not use >> l & 1: continue
                    if how == 3:
                        for c in (0, 1):
                            want = r.randint(-5, 5); component(l, 0, c, want, pmv[l, 0, c] >> (c and not field))
                            pmv[l, 0, c] = pmv[l, 1, c] = want << (c and not field)
                            b.t(r.choice(("0", "10", "11")))
                    elif field and how == 1:
                        b.u(1, r.randrange(2)); vector(l, 0, x, y * 16, 16, high, 0)
                        for c in (0, 1): pmv[l, 1, c] = pmv[l, 0, c]
                    elif field:
                        for n in (0, 1): b.u(1, r.randrange(2)); vector(l, n, x, y * 16 + n * 8, 8, high, 0)
                    elif how == 2:
                        vector(l, 0, x, y * 16, 16, high, 0)
                        for c in (0, 1): pmv[l, 1, c] = pmv[l, 0, c]
                    else:
                        for n in (0, 1): b.u(1, r.randrange(2)); vector(l, n, x, y * 8, 8, H * 8, 1)
        return
    order = 0
    def frame(kind, order, split, dual):
        if split: picture(kind, 1, order, dual); picture(2 if kind == 1 else kind, 2, order, dual)
        else: picture(kind, 3, order, dual)
    frame(1, 0, False, False); frame(1, 1, True, False)
    t = 1
    for k in range(7):
        split = r.random() < .7; dual = k % 3 == 2
        if dual: frame(2, t + 1, split, True); t += 1; continue
        frame(2, t + 3, split, False)
        for j in (1, 2): frame(3, t + j, r.random() < .7, False)
        t += 3
    b.start(0xB7)
    return b.bytes()

if CLI == "--write":  # for the damaged-file tests
    open(ONLY[0], "wb").write(fields(int(ONLY[1]))); sys.exit()

def planes(pix, w, h):
    sx, sy = pix != "yuv444p", pix == "yuv420p"; return w * h + 2 * ((w + sx) >> sx) * ((h + sy) >> sy)
bad = 0
with tempfile.TemporaryDirectory() as t:
    jobs = [(n, *v) for n, v in C.items()] + [(f"fields_{s}", "96x128", 0, "yuv420p", s) for s in range(1, 13)]
    for name, size, n, pix, opts in jobs:
        if ONLY and not any(o in name for o in ONLY): continue
        f = f"{t}/x.m2v"; w, h = map(int, size.split("x"))
        if isinstance(opts, int): open(f, "wb").write(fields(opts))
        else:
            enc = "mpeg1video" if opts[0] == "mpeg1" else "mpeg2video"
            subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", f"testsrc2=s={size}:r=25,noise=alls=10:allf=t,rotate=0.05*t", "-frames:v", str(n), "-pix_fmt", pix, "-c:v", enc, *(o for o in opts if o != "mpeg1"), "-f", "mpeg2video" if enc[4] == "2" else "mpeg1video", f], check=True)
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-threads", "1", "-idct", "int", "-i", f, "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", pix, f"{t}/ref"], check=True)
        a = np.fromfile(f"{t}/ref", np.uint8).astype(int); fs = planes(pix, w, h); res = {}
        for th in (1, 6, -4):
            r = subprocess.run([CLI, "mpeg2", f, "-o", f"{t}/out", "-t", str(abs(th)), "-vary", str(int(th < 0))], capture_output=True, text=True, timeout=120)
            b = np.fromfile(f"{t}/out", np.uint8).astype(int)
            if r.returncode: res[th] = f"crash {r.returncode}"; break
            if len(a) != len(b): res[th] = f"frames {len(a) / fs}/{len(b) / fs}"; break
            d = np.abs(a - b); worst = [int(x.max()) for x in d.reshape(-1, fs)]
            res[th] = f"mean {d.mean():.4f} worst {max(worst)}"
            if d.mean() > .1 or max(worst) > 12 or "corrupt=0" not in r.stdout:
                k = next(i for i, x in enumerate(worst) if x > 3) if max(worst) > 3 else 0; o = int(np.argmax(d[k * fs:(k + 1) * fs] > 3)); res[th] += f" DIFF frame {k} " + (f"row {o // w} col {o % w}" if o < w * h else f"chroma {o - w * h}"); break
        ok = len(res) == 3 and not any("DIFF" in v for v in res.values()); bad += not ok
        print("ok   " if ok else "FAIL ", name, res[1] if ok else res, r.stdout.strip(), flush=True)
print("failures:", bad)
sys.exit(bad > 0)
