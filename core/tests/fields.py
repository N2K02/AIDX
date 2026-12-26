#!/usr/bin/env python3
"""Write H.264 field pictures, which no common encoder makes, decode with AIDX and compare with FFmpeg.
Usage: fields.py aidx_cli, or fields.py --write file [seed] [temporal]"""
import random, subprocess, sys, tempfile
W, H = 6, 6  # macroblocks

class Bits:
    def __init__(s): s.b = []
    def u(s, n, v): s.b += [v >> i & 1 for i in range(n - 1, -1, -1)]
    def ue(s, v): n = (v + 1).bit_length(); s.u(2 * n - 1, v + 1)
    def se(s, v): s.ue(2 * v - 1 if v > 0 else -2 * v)
    def align(s): s.b += [0] * (-len(s.b) % 8)
    def nal(s, head):
        s.b.append(1); s.align()
        raw = bytes(int("".join(map(str, s.b[i:i + 8])), 2) for i in range(0, len(s.b), 8)); out = bytearray(); zeros = 0
        for x in raw:
            if zeros > 1 and x < 4: out.append(3); zeros = 0
            out.append(x); zeros = 0 if x else zeros + 1
        return b"\0\0\0\1" + bytes([head]) + bytes(out)

def stream(seed, temporal):
    r = random.Random(seed); out = b""
    b = Bits(); b.u(8, 77); b.u(8, 0); b.u(8, 30); b.ue(0); b.ue(0); b.ue(0); b.ue(4); b.ue(4); b.u(1, 0); b.ue(W - 1); b.ue(H // 2 - 1)
    b.u(1, 0); b.u(1, 0); b.u(1, 1); b.u(1, 0); b.u(1, 0); out += b.nal(0x67)  # interlaced, no mixed pairs
    b = Bits(); b.ue(0); b.ue(0); b.u(1, 0); b.u(1, 0); b.ue(0); b.ue(3); b.ue(1); b.u(1, 0); b.u(2, 2 if seed & 1 else 0); b.se(4); b.se(0); b.se(0); b.u(3, 0); out += b.nal(0x68)

    def field(kind, low, num, poc, ref):
        idr = kind == "I" and num == 0 and poc == 0
        b = Bits(); b.ue(0); b.ue({"P": 5, "B": 6, "I": 7}[kind]); b.ue(0); b.u(4, num); b.u(1, 1); b.u(1, low)
        if idr: b.ue(0)
        b.u(8, poc & 255)
        if kind == "B": b.u(1, not temporal)
        if kind != "I": b.u(1, 0); b.u(1, 0)
        if kind == "B": b.u(1, 0)
        if ref: b.u(2 if idr else 1, 0)
        b.se(0)
        run = 0
        for _ in range(W * H // 2):
            if kind == "I":
                b.ue(25); b.align(); base = r.randrange(30, 200)
                for i in range(384): b.u(8, base + r.randrange(40))
                continue
            if r.random() < .4: run += 1; continue
            b.ue(run); run = 0
            use = 1 if kind == "P" else r.choice((1, 2, 3))
            b.ue(0 if kind == "P" else use)
            for l in (0, 1):  # reference numbers: four for list 0, two for list 1
                if use >> l & 1: b.ue(r.randrange(refs)) if l == 0 else b.u(1, r.randrange(2))
            for l in (0, 1):
                if use >> l & 1: b.se(r.randrange(-40, 41)); b.se(r.randrange(-40, 41))
            b.ue(0)
        if run: b.ue(run)
        return b.nal((0x65 if idr else 0x61) if ref else 0x01)

    refs = 4
    out += field("I", 0, 0, 0, True) + field("I", 1, 0, 1, True).replace(b"\1\x65", b"\1\x61")
    out += field("I", 0, 1, 12, True) + field("I", 1, 1, 13, True)
    num, poc = 2, 12
    for _ in range(9):
        out += field("P", 0, num & 15, poc + 12, True) + field("P", 1, num & 15, poc + 13, True)
        num += 1
        for k in (4, 8): out += field("B", 0, num & 15, poc + k, False) + field("B", 1, num & 15, poc + k + 1, False)
        poc += 12
    return out

if sys.argv[1] == "--write":
    open(sys.argv[2], "wb").write(stream(int(sys.argv[3]) if len(sys.argv) > 3 else 1, len(sys.argv) > 4)); sys.exit()
bad = 0
with tempfile.TemporaryDirectory() as t:
    for seed in range(1, 9):
        for temporal in (False, True):
            f = f"{t}/x.h264"; open(f, "wb").write(stream(seed, temporal))
            e = subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", f, "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", "yuv420p", f"{t}/ref"], capture_output=True, text=True).stderr
            a = open(f"{t}/ref", "rb").read(); size = W * H * 384; res = []
            for th in (1, 6):
                r = subprocess.run([sys.argv[1], "h264", f, "-o", f"{t}/out", "-t", str(th), "-vary", str(int(th > 1))], capture_output=True, text=True)
                b = open(f"{t}/out", "rb").read()
                res.append("exact" if a == b and len(a) == 29 * size and "corrupt=0" in r.stdout else f"DIFF at {next((i // size for i in range(0, min(len(a), len(b)), size) if a[i:i + size] != b[i:i + size]), -1)} of {len(a) / size}/{len(b) / size}")
            ok = res == ["exact"] * 2 and not e; bad += not ok
            print("ok   " if ok else "FAIL ", "fields", seed, "temporal" if temporal else "spatial", "" if ok else (res, e[:300]))
print("failures:", bad)
sys.exit(bad > 0)
