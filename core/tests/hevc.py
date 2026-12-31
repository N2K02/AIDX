#!/usr/bin/env python3
"""Encode clips with many H.265 tools, decode with AIDX, compare byte for byte with FFmpeg. Usage: hevc.py aidx_cli [name]"""
import hashlib, os, re, subprocess, sys, tempfile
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
 "c422": ("352x288", 1, "yuv422p", "bframes=3:weightb=1:preset=slow:rect=1:amp=1"),
 "c444": ("352x288", 1, "yuv444p", "bframes=3:weightb=1:preset=slow:rect=1:amp=1"),
 "c422_10": ("352x288", 1, "yuv422p10le", "bframes=3:weightb=1:preset=slow:rect=1:amp=1"),
 "c444_10": ("352x288", 1, "yuv444p10le", "bframes=3:weightb=1:preset=slow:rect=1:amp=1"),
 "c444_12": ("352x288", 1, "yuv444p12le", "bframes=3:weightb=1:preset=slow:rect=1:amp=1"),
 "c420_12": ("352x288", 1, "yuv420p12le", "bframes=3:weightb=1:preset=slow:rect=1:amp=1"),
 "gray": ("352x288", 1, "gray", "bframes=3:weightb=1:preset=slow:rect=1:amp=1"),
 "gray10": ("352x288", 1, "gray10le", "bframes=3:weightb=1:preset=slow:rect=1:amp=1"),
 "c422_intra": ("352x288", .3, "yuv422p", "keyint=1:tu-intra-depth=3:preset=slower"),
 "c444_intra": ("352x288", .3, "yuv444p", "keyint=1:tu-intra-depth=3:preset=slower"),
 "c422_tskip": ("352x288", .5, "yuv422p10le", "tskip=1:qp=14:cbqpoffs=-5:crqpoffs=6"),
 "c444_tskip": ("352x288", .5, "yuv444p", "tskip=1:qp=14:cbqpoffs=-5:crqpoffs=6"),
 "c422_scaling": ("352x288", .5, "yuv422p", "scaling-list=default:deblock=3,3"),
 "c444_scaling": ("352x288", .5, "yuv444p", "scaling-list=default:deblock=3,3"),
 "c422_lossless": ("176x144", .5, "yuv422p", "lossless=1"),
 "c444_odd": ("358x282", .6, "yuv444p", "ctu=16:max-tu-size=16"),
 "c422_odd": ("358x282", .6, "yuv422p", "ctu=32"),
 # Made by Kvazaar, which can split pictures into tiles. Its path comes from the environment variable KVAZAAR.
 "tiles": ("1280x720", .6, "yuv420p", "kvz --tiles 3x3"),
 "tiles_uneven": ("1280x720", .6, "yuv420p", "kvz --tiles-width-split 320,896 --tiles-height-split 128,512 --gop 8"),
 "tiles_slices": ("1280x720", .6, "yuv420p", "kvz --tiles 2x2 --slices tiles --gop lp-g4d3t1"),
 "tiles_sharp": ("1280x720", .4, "yuv420p", "kvz --tiles 2x3 --no-deblock --no-sao -q 20"),
 "hd": ("1280x720", 1, "yuv420p", ""),
}
KVAZAAR = os.environ.get("KVAZAAR")
def shape(pix):
    """Shifts of the colour planes, and bytes per sample."""
    return (0 if "444" in pix else 1), (1 if "420" in pix or "gray" in pix else 0), (2 if "1" in pix.replace("yuv4", "") and "le" in pix else 1)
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
        if params.startswith("kvz"):
            if not KVAZAAR: print("skip", name, "(no Kvazaar)"); continue
            subprocess.run(["ffmpeg", "-v", "error", "-y", *src, "-pix_fmt", pix, "-f", "rawvideo", f"{t}/in.yuv"], check=True)
            subprocess.run([KVAZAAR, "-i", f"{t}/in.yuv", "--input-res", size, "--preset", "fast", "-o", f, *params.split()[1:]], check=True, capture_output=True)
        else: subprocess.run(["ffmpeg", "-v", "error", "-y", *src, "-pix_fmt", pix, "-c:v", "libx265", "-x265-params", "log-level=none:pools=2" + (":" + params if params else ""), f], check=True)
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", f, "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", pix, f"{t}/ref"], check=True)
        res = {}
        for th in (1, 6, -4):
            r = subprocess.run([CLI, "hevc", f, "-o", f"{t}/out", "-t", str(abs(th)), "-vary", str(int(th < 0))], capture_output=True, text=True, timeout=120)
            a, b = open(f"{t}/ref", "rb").read(), open(f"{t}/out", "rb").read()
            w, h = map(int, size.split("x")); sx, sy, bps = shape(pix); fs = (w * h + 2 * ((w + sx) >> sx) * ((h + sy) >> sy)) * bps
            if "gray" in pix: b = b"".join(b[i:i + w * h * bps] for i in range(0, len(b), fs)); fs = w * h * bps
            if name == "cu_lossless" and checksums(f, b, 352, 288): a = b
            if r.returncode: res[th] = f"crash {r.returncode}"
            elif a == b: res[th] = "exact"
            else:
                k = next((i for i in range(min(len(a), len(b))) if a[i] != b[i]), min(len(a), len(b)))
                o = k % fs // bps; res[th] = f"DIFF frame {k // fs} " + (f"row {o // w} col {o % w}" if o < w * h else f"chroma {o - w * h}") + f" frames {len(a) // fs}/{len(b) // fs}"
        ok = all(v == "exact" for v in res.values()); bad += not ok
        print(("ok   " if ok else "FAIL ") + name, "" if ok else res, r.stdout.strip(), flush=True)
print("failures:", bad)
sys.exit(bad > 0)
