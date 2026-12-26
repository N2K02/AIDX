#!/usr/bin/env python3
"""Encode clips with many H.265 tools, decode with AIDX, compare byte for byte with FFmpeg. Usage: hevc.py aidx_cli [name]"""
import hashlib, re, subprocess, sys, tempfile
CLI = sys.argv[1]
ONLY = sys.argv[2:]
C = {  # name: (size, seconds, pixel format, x265 parameters)
 "intra": ("352x288", .3, "yuv420p", "keyint=1:no-sao=1:no-deblock=1"),
 "intra_deblock": ("352x288", .3, "yuv420p", "keyint=1:no-sao=1"),
 "intra_sao": ("352x288", .3, "yuv420p", "keyint=1"),
 "p": ("352x288", 1, "yuv420p", "bframes=0:no-weightp=1"),
 "b": ("352x288", 2, "yuv420p", "bframes=4:b-adapt=0"),
 "weighted": ("352x288", 2, "yuv420p", "bframes=3:weightp=1:weightb=1"),
 "ctu16": ("352x288", 1, "yuv420p", "ctu=16:max-tu-size=16"),
 "ctu32": ("416x240", 1, "yuv420p", "ctu=32"),
 "slow": ("640x360", 1.5, "yuv420p", "preset=slower:ref=5:bframes=6:rect=1:amp=1:tu-intra-depth=3:tu-inter-depth=3"),
 "tskip": ("352x288", 1, "yuv420p", "tskip=1:qp=18"),
 "lossless": ("176x144", .5, "yuv420p", "lossless=1"),
 "cu_lossless": ("352x288", .5, "yuv420p", "cu-lossless=1:preset=slow:qp=10:hash=1"),
 "scaling": ("352x288", 1, "yuv420p", "scaling-list=default"),
 "no_wpp": ("352x288", 1, "yuv420p", "no-wpp=1"),
 "slices": ("640x360", 1, "yuv420p", "slices=4"),
 "constrained": ("352x288", 1, "yuv420p", "constrained-intra=1"),
 "aq": ("352x288", 1, "yuv420p", "aq-mode=3:aq-strength=2:qg-size=8"),
 "qp_offsets": ("352x288", 1, "yuv420p", "cbqpoffs=-6:crqpoffs=5"),
 "deblock": ("352x288", 1, "yuv420p", "deblock=3,-3"),
 "open_gop": ("352x288", 3, "yuv420p", "keyint=20:open-gop=1:bframes=4"),
 "refresh": ("352x288", 2, "yuv420p", "intra-refresh=1:keyint=20"),
 "low_qp": ("352x288", .5, "yuv420p", "qp=2"),
 "high_qp": ("352x288", 1, "yuv420p", "qp=46"),
 "odd_size": ("358x282", 1, "yuv420p", "bframes=3"),
 "ten": ("352x288", 2, "yuv420p10le", "bframes=4"),
 "ten_slow": ("640x360", 1, "yuv420p10le", "preset=slower:amp=1:rect=1:weightb=1"),
 "ten_tskip": ("352x288", .6, "yuv420p10le", "tskip=1:qp=12"),
 "hd": ("1280x720", 1, "yuv420p", ""),
}
def checksums(file, out, w, h):
    """FFmpeg 6 smooths lossless blocks wrongly in this clip, so the encoder's own checksums decide."""
    log = subprocess.run(["ffmpeg", "-v", "debug", "-threads", "1", "-err_detect", "crccheck", "-i", file, "-f", "null", "-"], capture_output=True, text=True).stderr
    size, seen = w * h * 3 // 2, 0
    for line in log.splitlines():
        if "Verifying checksum" not in line: continue
        poc = int(re.search(r"POC (\d+)", line)[1]); p = out[poc * size:(poc + 1) * size]
        planes = [p[:w * h], p[w * h:w * h * 5 // 4], p[w * h * 5 // 4:]]
        for m in re.finditer(r"plane (\d) - (?:correct )?(\w+)(?: != (\w+))?", line):
            if hashlib.md5(planes[int(m[1])]).hexdigest() != (m[3] or m[2]): return False
            seen += 1
    return seen >= 39
bad = 0
with tempfile.TemporaryDirectory() as t:
    for name, (size, dur, pix, params) in C.items():
        if ONLY and name not in ONLY: continue
        f = f"{t}/{name}.hevc"
        src = ["-f", "lavfi", "-i", f"testsrc2=s={size}:r=25:d={dur},noise=alls=10:allf=t,rotate=0.05*t,fade=in:0:20"]
        subprocess.run(["ffmpeg", "-v", "error", "-y", *src, "-pix_fmt", pix, "-c:v", "libx265", "-x265-params", "log-level=none:pools=2" + (":" + params if params else ""), f], check=True)
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", f, "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", pix, f"{t}/ref"], check=True)
        res = {}
        for th in (1, 6, -4):
            r = subprocess.run([CLI, "hevc", f, "-o", f"{t}/out", "-t", str(abs(th)), "-vary", str(int(th < 0))], capture_output=True, text=True, timeout=120)
            a, b = open(f"{t}/ref", "rb").read(), open(f"{t}/out", "rb").read()
            if name == "cu_lossless" and checksums(f, b, 352, 288): a = b
            if r.returncode: res[th] = f"crash {r.returncode}"
            elif a == b: res[th] = "exact"
            else:
                w, h = map(int, size.split("x")); bps = 2 if "10" in pix else 1; fs = w * h * 3 // 2 * bps
                k = next((i for i in range(min(len(a), len(b))) if a[i] != b[i]), min(len(a), len(b)))
                o = k % fs // bps; res[th] = f"DIFF frame {k // fs} " + (f"row {o // w} col {o % w}" if o < w * h else f"chroma {o - w * h}") + f" frames {len(a) // fs}/{len(b) // fs}"
        ok = all(v == "exact" for v in res.values()); bad += not ok
        print(("ok   " if ok else "FAIL ") + name, "" if ok else res, r.stdout.strip(), flush=True)
print("failures:", bad)
sys.exit(bad > 0)
