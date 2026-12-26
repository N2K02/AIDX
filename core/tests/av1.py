#!/usr/bin/env python3
"""Encode clips with many AV1 tools, decode with AIDX, compare byte for byte with FFmpeg (dav1d). Usage: av1.py aidx_cli [name]"""
import os, subprocess, sys, tempfile
CLI = sys.argv[1]
ONLY = sys.argv[2:]
A = ["-c:v", "libaom-av1", "-strict", "-2"]
S = ["-c:v", "libsvtav1"]
P = "yuv420p"
T = "yuv420p10le"
def aom(cpu, *o): return [*A, "-cpu-used", str(cpu), *o]
C = {  # name: (size, frames, pixel format, options)
 "intra": ("352x288", 3, P, aom(4, "-g", "1", "-crf", "30", "-enable-cdef", "0", "-enable-restoration", "0")),
 "intra_slow": ("352x288", 2, P, aom(1, "-g", "1", "-crf", "24")),
 "intra_low": ("352x288", 3, P, aom(4, "-g", "1", "-crf", "60")),
 "inter": ("352x288", 12, P, aom(5, "-crf", "32", "-lag-in-frames", "0")),
 "altref": ("352x288", 40, P, aom(4, "-crf", "40", "-lag-in-frames", "19")),
 "best": ("352x288", 14, P, aom(1, "-crf", "36", "-lag-in-frames", "12")),
 "best_high": ("352x288", 8, P, aom(1, "-crf", "12", "-lag-in-frames", "7")),
 "lossless": ("176x144", 6, P, aom(4, "-aom-params", "lossless=1")),
 "robust": ("352x288", 10, P, aom(5, "-crf", "36", "-error-resilience", "1")),
 "realtime": ("352x288", 20, P, aom(8, "-usage", "realtime", "-b:v", "300k")),
 "fixed_cdf": ("352x288", 8, P, aom(5, "-crf", "36", "-aom-params", "cdf-update-mode=0")),
 "tiles": ("640x480", 8, P, aom(5, "-crf", "40", "-tiles", "2x2", "-row-mt", "1")),
 "sb64": ("352x288", 10, P, aom(4, "-crf", "36", "-aom-params", "sb-size=64")),
 "small_tx": ("352x288", 8, P, aom(4, "-crf", "30", "-aom-params", "reduced-tx-type-set=1")),
 "matrix": ("352x288", 8, P, aom(4, "-crf", "36", "-aom-params", "enable-qm=1:qm-min=2:qm-max=9")),
 "aq": ("352x288", 12, P, aom(4, "-crf", "40", "-aq-mode", "1")),
 "aq2": ("352x288", 12, P, aom(5, "-crf", "40", "-aq-mode", "2")),
 "cyclic": ("352x288", 20, P, aom(7, "-usage", "realtime", "-b:v", "200k", "-aq-mode", "3")),
 "deltaq": ("352x288", 10, P, aom(4, "-crf", "40", "-aom-params", "deltaq-mode=1:enable-tpl-model=1:delta-lf-mode=1")),
 "odd": ("358x282", 10, P, aom(4, "-crf", "36")),
 "odd2": ("333x211", 10, P, aom(4, "-crf", "36")),
 "screen": ("352x288", 8, P, aom(3, "-crf", "30", "-aom-params", "tune-content=screen:enable-palette=1:enable-intrabc=1")),
 "screen_intra": ("352x288", 2, P, aom(3, "-g", "1", "-crf", "30", "-aom-params", "tune-content=screen:enable-palette=1:enable-intrabc=1")),
 "superres": ("352x288", 12, P, [*S, "-preset", "8", "-crf", "36", "-svtav1-params", "superres-mode=1:superres-denom=13:superres-kf-denom=11"]),
 "superres_ten": ("358x282", 8, T, [*S, "-preset", "5", "-crf", "30", "-svtav1-params", "superres-mode=1:superres-denom=9:superres-kf-denom=16"]),
 "resize": ("352x288", 24, P, [*S, "-preset", "8", "-crf", "36", "-svtav1-params", "resize-mode=2"]),
 "grain": ("352x288", 8, P, aom(5, "-crf", "36", "-aom-params", "film-grain-test=2")),
 "grain2": ("358x282", 6, P, aom(5, "-crf", "36", "-aom-params", "film-grain-test=9")),
 "mono": ("352x288", 6, "gray", aom(5, "-crf", "36")),
 "c444": ("352x288", 12, "yuv444p", aom(4, "-crf", "34")),
 "c444_intra": ("352x288", 2, "yuv444p", aom(2, "-g", "1", "-crf", "24")),
 "c444_best": ("352x288", 10, "yuv444p", aom(1, "-crf", "34", "-lag-in-frames", "9")),
 "c444_ten": ("352x288", 8, "yuv444p10le", aom(4, "-crf", "30")),
 "c444_twelve": ("352x288", 5, "yuv444p12le", aom(4, "-crf", "30")),
 "c444_grain": ("358x282", 6, "yuv444p", aom(5, "-crf", "36", "-aom-params", "film-grain-test=9")),
 "c444_grain2": ("352x288", 5, "yuv444p10le", aom(5, "-crf", "36", "-aom-params", "film-grain-test=5")),
 "c444_screen": ("352x288", 6, "yuv444p", aom(3, "-crf", "30", "-aom-params", "tune-content=screen:enable-palette=1:enable-intrabc=1")),
 "c444_lossless": ("176x144", 5, "yuv444p", aom(4, "-aom-params", "lossless=1")),
 "c444_odd": ("333x211", 8, "yuv444p", aom(4, "-crf", "36")),
 "c444_deltaq": ("352x288", 8, "yuv444p", aom(4, "-crf", "40", "-aom-params", "deltaq-mode=1:enable-tpl-model=1:delta-lf-mode=1")),
 "c422": ("352x288", 12, "yuv422p", aom(4, "-crf", "34")),
 "c422_intra": ("352x288", 2, "yuv422p", aom(2, "-g", "1", "-crf", "24")),
 "c422_best": ("352x288", 10, "yuv422p", aom(1, "-crf", "34", "-lag-in-frames", "9")),
 "c422_ten": ("352x288", 8, "yuv422p10le", aom(4, "-crf", "30")),
 "c422_twelve": ("352x288", 5, "yuv422p12le", aom(4, "-crf", "30")),
 "c422_grain": ("358x282", 6, "yuv422p", aom(5, "-crf", "36", "-aom-params", "film-grain-test=9")),
 "c422_grain2": ("352x288", 5, "yuv422p10le", aom(5, "-crf", "36", "-aom-params", "film-grain-test=5")),
 "c422_screen": ("352x288", 6, "yuv422p", aom(3, "-crf", "30", "-aom-params", "tune-content=screen:enable-palette=1:enable-intrabc=1")),
 "c422_lossless": ("176x144", 5, "yuv422p", aom(4, "-aom-params", "lossless=1")),
 "c422_odd": ("333x211", 8, "yuv422p", aom(4, "-crf", "36")),
 "c422_deltaq": ("352x288", 8, "yuv422p", aom(4, "-crf", "40", "-aom-params", "deltaq-mode=1:enable-tpl-model=1:delta-lf-mode=1")),
 "ten": ("352x288", 12, T, aom(3, "-crf", "34")),
 "ten_grain": ("352x288", 6, T, aom(5, "-crf", "36", "-aom-params", "film-grain-test=5")),
 "twelve": ("352x288", 6, "yuv420p12le", aom(4, "-crf", "30")),
 "svt": ("352x288", 40, P, [*S, "-preset", "4", "-crf", "35"]),
 "svt_ten": ("640x360", 24, T, [*S, "-preset", "6", "-crf", "30"]),
 "svt_fast": ("640x360", 40, P, [*S, "-preset", "10", "-crf", "45"]),
 "svt_grain": ("352x288", 16, T, [*S, "-preset", "6", "-crf", "35", "-svtav1-params", "film-grain=12"]),
 "rav1e": ("352x288", 16, P, ["-c:v", "librav1e", "-speed", "6", "-qp", "100"]),
}
bad = 0
with tempfile.TemporaryDirectory() as t:
    for name, (size, n, pix, opts) in C.items():
        if ONLY and not any(o in name for o in ONLY): continue
        f = f"{t}/{name}.ivf"
        src = f"testsrc2=s={size}:r=25,noise=alls=10:allf=t,rotate=0.05*t,crop={size.replace(chr(120), chr(58))}:0:0,eq=gamma=1.2"
        if name.startswith(("best", "altref", "svt")): src = f"mandelbrot=s={size}:r=25:start_scale=0.3:end_scale=0.05,rotate=0.1*t"
        if "screen" in name: src = f"testsrc=s={size}:r=5:n=2,scroll=h=0.02"
        enc = subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", src, "-frames:v", str(n), "-pix_fmt", pix, *opts, "-f", "ivf", f], capture_output=True, text=True)
        if enc.returncode: print("FAIL", name, "encoder:", enc.stderr[-300:]); bad += 1; continue
        out = "yuv420p" if pix == "gray" else pix
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-c:v", "libdav1d", "-i", f, "-fps_mode", "passthrough", "-noautoscale", "-f", "rawvideo", "-pix_fmt", pix, f"{t}/ref"], check=True)
        res = {}
        for th in (1, 6, -4):
            r = subprocess.run([CLI, os.environ.get("AV1", "av1"), f, "-o", f"{t}/out", "-t", str(abs(th)), "-vary", str(int(th < 0))], capture_output=True, text=True, timeout=300)
            a, b = open(f"{t}/ref", "rb").read(), open(f"{t}/out", "rb").read()
            w, h = map(int, size.split("x")); bps = 2 if "le" in pix else 1; ys = w * h; sx, sy = "444" not in pix, "420" in pix or pix == "gray"; cw = (w + sx) >> sx; fs = (ys + 2 * cw * ((h + sy) >> sy)) * bps
            if pix == "gray": b = b"".join(b[i:i + ys] for i in range(0, len(b), fs)); fs = ys
            if r.returncode: res[th] = f"crash {r.returncode} {r.stderr[-200:]}"
            elif a == b: res[th] = "exact"
            else:
                k = next((i for i in range(min(len(a), len(b))) if a[i] != b[i]), min(len(a), len(b)))
                o = k % fs // bps; res[th] = f"DIFF frame {k // fs} " + (f"row {o // w} col {o % w}" if o < ys else f"chroma {(o - ys) // cw} {(o - ys) % cw}") + f" frames {len(a) // fs}/{len(b) // fs}"
            if res[th] != "exact": break
        ok = len(res) == 3 and all(v == "exact" for v in res.values()); bad += not ok
        print(("ok   " if ok else "FAIL ") + name, "" if ok else res, r.stdout.strip(), flush=True)
print("failures:", bad)
sys.exit(bad > 0)
