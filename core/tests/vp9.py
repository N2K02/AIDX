#!/usr/bin/env python3
"""Encode clips with many VP9 tools, decode with AIDX, compare byte for byte with FFmpeg. Usage: vp9.py aidx_cli [name]"""
import subprocess, sys, tempfile
CLI = sys.argv[1]
ONLY = sys.argv[2:]
Q = ["-deadline", "good", "-cpu-used", "2"]
C = {  # name: (size, seconds, pixel format, options)
 "intra": ("352x288", .3, "yuv420p", ["-g", "1", "-b:v", "2M"]),
 "intra_low": ("352x288", .3, "yuv420p", ["-g", "1", "-crf", "55", "-b:v", "0"]),
 "inter": ("352x288", 1, "yuv420p", ["-b:v", "500k", "-auto-alt-ref", "0"]),
 "altref": ("352x288", 3, "yuv420p", ["-b:v", "500k", "-auto-alt-ref", "1", "-lag-in-frames", "16"]),
 "high": ("352x288", 1, "yuv420p", ["-crf", "4", "-b:v", "0"]),
 "lossless": ("176x144", .5, "yuv420p", ["-lossless", "1"]),
 "best": ("352x288", 1.5, "yuv420p", ["-deadline", "best", "-cpu-used", "0", "-b:v", "600k", "-lag-in-frames", "20"]),
 "realtime": ("352x288", 1, "yuv420p", ["-deadline", "realtime", "-cpu-used", "7", "-b:v", "400k"]),
 "robust": ("352x288", 1, "yuv420p", ["-error-resilient", "1", "-b:v", "500k"]),
 "parallel_off": ("352x288", 1, "yuv420p", ["-frame-parallel", "0", "-b:v", "500k"]),
 "aq": ("352x288", 2, "yuv420p", ["-aq-mode", "3", "-deadline", "realtime", "-cpu-used", "5", "-b:v", "300k"]),
 "aq2": ("352x288", 1.5, "yuv420p", ["-aq-mode", "2", "-b:v", "300k"]),
 "sharp": ("352x288", 1, "yuv420p", ["-sharpness", "5", "-b:v", "300k"]),
 "odd": ("358x282", 1, "yuv420p", ["-b:v", "500k"]),
 "odd2": ("333x211", 1, "yuv420p", ["-b:v", "400k"]),
 "tiles": ("1280x720", .5, "yuv420p", ["-tile-columns", "2", "-tile-rows", "1", "-b:v", "2M"]),
 "ten": ("352x288", 1.5, "yuv420p10le", ["-profile:v", "2", "-b:v", "600k"]),
 "ten_high": ("352x288", .6, "yuv420p10le", ["-profile:v", "2", "-crf", "5", "-b:v", "0"]),
}
bad = 0
with tempfile.TemporaryDirectory() as t:
    for name, (size, dur, pix, opts) in C.items():
        if ONLY and name not in ONLY: continue
        f = f"{t}/{name}.ivf"
        src = ["-f", "lavfi", "-i", f"testsrc2=s={size}:r=25:d={dur},noise=alls=10:allf=t,rotate=0.05*t,fade=in:0:20"]
        subprocess.run(["ffmpeg", "-v", "error", "-y", *src, "-pix_fmt", pix, "-c:v", "libvpx-vp9", *Q, *opts, "-f", "ivf", f], check=True)
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", f, "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", pix, f"{t}/ref"], check=True)
        res = {}
        for th in (1, 6, -4):
            r = subprocess.run([CLI, "vp9", f, "-o", f"{t}/out", "-t", str(abs(th)), "-vary", str(int(th < 0))], capture_output=True, text=True, timeout=120)
            a, b = open(f"{t}/ref", "rb").read(), open(f"{t}/out", "rb").read()
            if r.returncode: res[th] = f"crash {r.returncode}"
            elif a == b: res[th] = "exact"
            else:
                w, h = map(int, size.split("x")); bps = 2 if "10" in pix else 1; ys = w * h; fs = (ys + 2 * ((w + 1) // 2) * ((h + 1) // 2)) * bps
                k = next((i for i in range(min(len(a), len(b))) if a[i] != b[i]), min(len(a), len(b)))
                o = k % fs // bps; res[th] = f"DIFF frame {k // fs} " + (f"row {o // w} col {o % w}" if o < ys else f"chroma {(o - ys) // ((w + 1) // 2)} {(o - ys) % ((w + 1) // 2)}") + f" frames {len(a) // fs}/{len(b) // fs}"
        ok = all(v == "exact" for v in res.values()); bad += not ok
        print(("ok   " if ok else "FAIL ") + name, "" if ok else res, r.stdout.strip(), flush=True)
print("failures:", bad)
sys.exit(bad > 0)
