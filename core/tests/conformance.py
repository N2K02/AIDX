#!/usr/bin/env python3
"""Encode clips with many H.264 tools, decode with AIDX, compare byte for byte with FFmpeg."""
import hashlib, os, subprocess, sys, tempfile
CLI = sys.argv[1]
ONLY = sys.argv[2:]
SRC = ["-f", "lavfi", "-i", "testsrc2=s={s}:r=25:d={d},noise=alls=12:allf=t,rotate=0.05*t"]
C = {  # name: (size, seconds, x264 params, extra ffmpeg args)
 "intra_cavlc": ("176x144", .4, "keyint=1:cabac=0:8x8dct=0", ["-profile:v", "baseline"]),
 "intra_cabac": ("176x144", .4, "keyint=1:8x8dct=0", ["-profile:v", "main"]),
 "intra_8x8": ("176x144", .4, "keyint=1:8x8dct=1:partitions=all", []),
 "intra_8x8_cavlc": ("176x144", .4, "keyint=1:8x8dct=1:cabac=0:partitions=all", []),
 "baseline_p": ("176x144", 2, "bframes=0:ref=4:partitions=all", ["-profile:v", "baseline"]),
 "main_p": ("352x288", 2, "bframes=0:ref=3:partitions=all:8x8dct=0:weightp=0", ["-profile:v", "main"]),
 "weightp": ("352x288", 2, "bframes=0:ref=5:weightp=2", ["-vf", "fade=in:0:40"]),
 "b_spatial": ("352x288", 2, "bframes=3:direct=spatial:weightb=0:partitions=all", []),
 "b_temporal": ("352x288", 2, "bframes=3:direct=temporal:weightb=0:partitions=all", []),
 "b_weighted": ("352x288", 2, "bframes=5:b-adapt=0:direct=auto:weightb=1:ref=6:b-pyramid=normal", []),
 "b_cavlc": ("352x288", 2, "bframes=3:cabac=0:weightb=1:partitions=all", []),
 "slices": ("352x288", 2, "slices=5:bframes=2", []),
 "slice_maxsize": ("352x288", 1, "slice-max-size=600:bframes=2", []),
 "constrained_intra": ("352x288", 2, "constrained-intra=1:bframes=2", []),
 "jvt_matrix": ("352x288", 1, "cqm=jvt:bframes=2", []),
 "low_qp": ("176x144", 1, "qp=1:bframes=2", []),
 "pcm": ("176x144", .4, "qp=1:bframes=1", ["-vf", "geq=lum='random(1)*255':cb='random(1)*255':cr='random(1)*255'"]),
 "high_qp": ("352x288", 1, "qp=48:bframes=2", []),
 "chroma_offset": ("352x288", 1, "chroma-qp-offset=-8:bframes=2", []),
 "deblock_offset": ("352x288", 1, "deblock=3,-3:bframes=2", []),
 "no_deblock": ("352x288", 1, "no-deblock=1:bframes=2", []),
 "cropped": ("350x270", 1, "bframes=2", []),
 "intra_refresh": ("352x288", 2, "intra-refresh=1:keyint=20:bframes=0", []),
 "slow_everything": ("640x360", 2, "ref=16:bframes=8:me=umh:subme=10:trellis=2:partitions=all:b-pyramid=strict", ["-preset", "veryslow"]),
 # Special formats: mixed frame and field pairs, 10 bits
 "mixed_cavlc": ("352x288", 2, "interlaced=1:tff=1:cabac=0:bframes=2:partitions=all", []),
 "mixed_spatial": ("352x288", 2, "interlaced=1:tff=1:bframes=3:direct=spatial:weightb=1:ref=4:partitions=all", []),
 "mixed_temporal": ("352x288", 2, "interlaced=1:bff=1:bframes=3:direct=temporal:weightb=1:ref=4:partitions=all", []),
 "mixed_slices": ("352x288", 1, "interlaced=1:tff=1:slices=3:bframes=2:constrained-intra=1", []),
 "mixed_weighted": ("352x288", 2, "interlaced=1:tff=1:bframes=0:weightp=2:ref=3", ["-vf", "fade=in:0:40"]),
 "mixed_pcm": ("176x160", .4, "interlaced=1:tff=1:qp=1:bframes=1", ["-vf", "geq=lum='random(1)*255':cb='random(1)*255':cr='random(1)*255'"]),
 "mixed_cropped": ("350x260", 1, "interlaced=1:tff=1:bframes=2", []),
 "ten_bit": ("352x288", 2, "bframes=3:weightb=1:ref=4:partitions=all", ["-pix_fmt", "yuv420p10le"]),
 "ten_bit_cavlc": ("352x288", 1, "bframes=2:cabac=0:direct=temporal:partitions=all", ["-pix_fmt", "yuv420p10le"]),
 "ten_bit_low_qp": ("176x144", 1, "qp=1:bframes=2", ["-pix_fmt", "yuv420p10le"]),
 "ten_bit_high_qp": ("352x288", 1, "qp=50:bframes=2", ["-pix_fmt", "yuv420p10le"]),
 "ten_bit_mixed": ("352x288", 1, "interlaced=1:tff=1:bframes=3:weightb=1:ref=4", ["-pix_fmt", "yuv420p10le"]),
 "ten_bit_fade": ("352x288", 2, "bframes=2:weightp=2", ["-vf", "fade=in:0:40", "-pix_fmt", "yuv420p10le"]),
 "grey": ("352x288", 1, "bframes=2", ["-pix_fmt", "gray"]),  # these are full range
 "grey_cavlc": ("352x288", 1, "bframes=2:cabac=0", ["-pix_fmt", "gray"]),
 "grey_ten_bit": ("352x288", 1, "bframes=2", ["-pix_fmt", "gray10le"]),
 "c422": ("352x288", 1, "bframes=3:weightb=1:ref=4:partitions=all", ["-pix_fmt", "yuv422p"]),
 "c422_cavlc": ("352x288", 1, "bframes=2:cabac=0:partitions=all:direct=temporal", ["-pix_fmt", "yuv422p"]),
 "c422_intra": ("176x144", .4, "keyint=1:partitions=all:qp=18", ["-pix_fmt", "yuv422p"]),
 "c422_4x4": ("176x144", .4, "8x8dct=0:bframes=1:qp=20", ["-pix_fmt", "yuv422p"]),
 "c422_mixed": ("352x288", 1, "interlaced=1:tff=1:bframes=3:weightb=1:ref=4", ["-pix_fmt", "yuv422p"]),
 "c422_mixed_cavlc": ("352x288", .6, "interlaced=1:tff=1:bframes=1:cabac=0", ["-pix_fmt", "yuv422p"]),
 "c422_strong": ("352x288", .6, "qp=36:bframes=2:deblock=3,3:chroma-qp-offset=6", ["-pix_fmt", "yuv422p"]),
 "c444": ("352x288", 1, "bframes=3:weightb=1:ref=4:partitions=all", ["-pix_fmt", "yuv444p"]),
 "c444_cavlc": ("352x288", 1, "bframes=2:cabac=0:partitions=all:direct=temporal", ["-pix_fmt", "yuv444p"]),
 "c444_intra": ("176x144", .4, "keyint=1:partitions=all:qp=18", ["-pix_fmt", "yuv444p"]),
 "c444_4x4": ("176x144", .4, "8x8dct=0:bframes=1:qp=20", ["-pix_fmt", "yuv444p"]),
 "c444_mixed": ("352x288", 1, "interlaced=1:tff=1:bframes=3:weightb=1:ref=4", ["-pix_fmt", "yuv444p"]),
 "c444_mixed_cavlc": ("352x288", .6, "interlaced=1:tff=1:bframes=1:cabac=0", ["-pix_fmt", "yuv444p"]),
 "c444_strong": ("352x288", .6, "qp=36:bframes=2:deblock=3,3:chroma-qp-offset=6", ["-pix_fmt", "yuv444p"]),
 "c422_10": ("352x288", 1, "bframes=3:weightb=1:ref=4:partitions=all", ["-pix_fmt", "yuv422p10le"]),
 "c422_10_cavlc": ("352x288", 1, "bframes=2:cabac=0:partitions=all:direct=temporal", ["-pix_fmt", "yuv422p10le"]),
 "c422_10_intra": ("176x144", .4, "keyint=1:partitions=all:qp=18", ["-pix_fmt", "yuv422p10le"]),
 "c422_10_4x4": ("176x144", .4, "8x8dct=0:bframes=1:qp=20", ["-pix_fmt", "yuv422p10le"]),
 "c422_10_mixed": ("352x288", 1, "interlaced=1:tff=1:bframes=3:weightb=1:ref=4", ["-pix_fmt", "yuv422p10le"]),
 "c422_10_mixed_cavlc": ("352x288", .6, "interlaced=1:tff=1:bframes=1:cabac=0", ["-pix_fmt", "yuv422p10le"]),
 "c422_10_strong": ("352x288", .6, "qp=36:bframes=2:deblock=3,3:chroma-qp-offset=6", ["-pix_fmt", "yuv422p10le"]),
 "c444_10": ("352x288", 1, "bframes=3:weightb=1:ref=4:partitions=all", ["-pix_fmt", "yuv444p10le"]),
 "c444_10_cavlc": ("352x288", 1, "bframes=2:cabac=0:partitions=all:direct=temporal", ["-pix_fmt", "yuv444p10le"]),
 "c444_10_intra": ("176x144", .4, "keyint=1:partitions=all:qp=18", ["-pix_fmt", "yuv444p10le"]),
 "c444_10_4x4": ("176x144", .4, "8x8dct=0:bframes=1:qp=20", ["-pix_fmt", "yuv444p10le"]),
 "c444_10_mixed": ("352x288", 1, "interlaced=1:tff=1:bframes=3:weightb=1:ref=4", ["-pix_fmt", "yuv444p10le"]),
 "c444_10_mixed_cavlc": ("352x288", .6, "interlaced=1:tff=1:bframes=1:cabac=0", ["-pix_fmt", "yuv444p10le"]),
 "c444_10_strong": ("352x288", .6, "qp=36:bframes=2:deblock=3,3:chroma-qp-offset=6", ["-pix_fmt", "yuv444p10le"]),
 "c422_pcm": ("176x144", .4, "qp=1:bframes=1", ["-vf", "geq=lum='random(1)*255':cb='random(1)*255':cr='random(1)*255'", "-pix_fmt", "yuv422p"]),
 "c444_pcm": ("176x144", .4, "qp=1:bframes=1", ["-vf", "geq=lum='random(1)*255':cb='random(1)*255':cr='random(1)*255'", "-pix_fmt", "yuv444p"]),
 "c422_matrix": ("352x288", .6, "cqm=jvt:bframes=2", ["-pix_fmt", "yuv422p"]),
 "c444_matrix": ("352x288", .6, "cqm=jvt:bframes=2", ["-pix_fmt", "yuv444p"]),
 "c422_odd": ("350x271", .6, "bframes=2", ["-pix_fmt", "yuv422p"]),
 "c444_odd": ("351x271", .6, "bframes=2", ["-pix_fmt", "yuv444p"]),
 "c422_fade": ("352x288", 1, "bframes=2:weightp=2", ["-vf", "fade=in:0:20", "-pix_fmt", "yuv422p10le"]),
 "c444_slices": ("352x288", .6, "slices=4:constrained-intra=1:bframes=2", ["-pix_fmt", "yuv444p"]),
 "lossless_420p": ("176x144", .5, "qp=0:bframes=2:cabac=1", ["-pix_fmt", "yuv420p"]),
 "lossless_420p_cavlc": ("176x144", .5, "qp=0:bframes=2:cabac=0", ["-pix_fmt", "yuv420p"]),
 "lossless_422p": ("176x144", .5, "qp=0:bframes=2:cabac=1", ["-pix_fmt", "yuv422p"]),
 "lossless_422p_cavlc": ("176x144", .5, "qp=0:bframes=2:cabac=0", ["-pix_fmt", "yuv422p"]),
 "lossless_444p": ("176x144", .5, "qp=0:bframes=2:cabac=1", ["-pix_fmt", "yuv444p"]),
 "lossless_444p_cavlc": ("176x144", .5, "qp=0:bframes=2:cabac=0", ["-pix_fmt", "yuv444p"]),
 "lossless_444p10": ("176x144", .5, "qp=0:bframes=2:cabac=1", ["-pix_fmt", "yuv444p10le"]),
 "lossless_444p10_cavlc": ("176x144", .5, "qp=0:bframes=2:cabac=0", ["-pix_fmt", "yuv444p10le"]),
 "hd": ("1280x720", 1, "", ["-preset", "medium"]),
}
bad = 0
with tempfile.TemporaryDirectory() as t:
    for name, (size, dur, params, extra) in C.items():
        if ONLY and not any(o in name for o in ONLY): continue
        f = f"{t}/{name}.h264"
        src = [a.format(s=size, d=dur) for a in SRC]
        pix = extra[extra.index("-pix_fmt") + 1] if "-pix_fmt" in extra else "yuv420p"
        deep = "10le" in pix; fmt = ("yuv420p10le" if deep else "yuvj420p") if "gray" in pix else pix
        subprocess.run(["ffmpeg", "-v", "error", "-y", *src, "-pix_fmt", "yuv420p", "-c:v", "libx264", *extra, "-x264-params", "log=-1" + (":" + params if params else ""), f], check=True)
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", f, "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", fmt, f"{t}/ref"], check=True)
        res = {}
        for th in (1, 4, -4):
            r = subprocess.run([CLI, "h264", f, "-o", f"{t}/out", "-t", str(abs(th)), "-vary", str(int(th < 0))], capture_output=True, text=True)
            a, b = open(f"{t}/ref", "rb").read(), open(f"{t}/out", "rb").read()
            if r.returncode: res[th] = f"crash {r.returncode}"
            elif a == b: res[th] = "exact"
            else:
                w, h = map(int, size.split("x")); sx, sy = "444" not in fmt, "420" in fmt; fs = (w * h + 2 * ((w + sx) >> sx) * ((h + sy) >> sy)) * (1 + deep)
                k = next((i for i in range(min(len(a), len(b))) if a[i] != b[i]), min(len(a), len(b)))
                res[th] = f"DIFF frame {k // fs} byte {k % fs} (row {k % fs // w} col {k % fs % w}) len {len(a)//fs}/{len(b)//fs}"
        ok = all(v == "exact" for v in res.values()); bad += not ok
        print(("ok   " if ok else "FAIL ") + name, "" if ok else res, r.stdout.strip())
    # Saving work: level 1 may only change side pictures, level 2 may only leave them out.
    f = f"{t}/ease.h264"
    subprocess.run(["ffmpeg", "-v", "error", "-y", *[a.format(s="352x288", d=2) for a in SRC], "-pix_fmt", "yuv420p", "-c:v", "libx264", "-x264-params", "log=-1:bframes=3:b-adapt=0:b-pyramid=none", f], check=True)
    def pictures(level):
        subprocess.run([CLI, "h264", f, "-o", f"{t}/out", "-t", "4", "-ease", str(level)], check=True, capture_output=True)
        d = open(f"{t}/out", "rb").read(); n = 352 * 288 * 3 // 2
        return [d[i:i + n] for i in range(0, len(d), n)]
    whole, soft, few = pictures(0), pictures(1), pictures(2)
    same = sum(a == b for a, b in zip(whole, soft))
    ok = len(soft) == len(whole) and same >= len(few) and 0 < len(few) < len(whole) // 2 and all(p in whole for p in few)
    bad += not ok
    print("ok   " if ok else "FAIL ", "saving work", len(whole), same, len(few))
    # Colour information must reach the screen stage.
    for params, want in (("colormatrix=bt709:fullrange=on", "colour=2 range=1"), ("colormatrix=smpte170m", "colour=1 range=0"), ("", "colour=0 range=0")):
        f = f"{t}/colour.h264"
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=s=64x64:d=0.2", "-pix_fmt", "yuv420p", "-c:v", "libx264", "-x264-params", "log=-1" + (":" + params if params else ""), f], check=True)
        r = subprocess.run([CLI, "h264", f], capture_output=True, text=True)
        ok = want in r.stdout; bad += not ok
        print("ok   " if ok else "FAIL ", "colour", params or "unspecified", r.stdout.strip())
    # Motion JPEG: transforms may round differently, so require very high similarity instead.
    for fmt in ("yuvj420p", "yuvj422p", "yuvj444p"):
        f = f"{t}/{fmt}.mjpeg"
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=s=322x242:r=25:d=0.4", "-pix_fmt", fmt, "-c:v", "mjpeg", "-q:v", "3", f], check=True)
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", f, "-vf", "scale=out_range=tv:flags=area", "-f", "rawvideo", "-pix_fmt", "yuv420p", f"{t}/ref"], check=True)
        r = subprocess.run([CLI, "mjpeg", f, "-o", f"{t}/out"], capture_output=True, text=True)
        a, b = open(f"{t}/ref", "rb").read(), open(f"{t}/out", "rb").read()
        mean = sum(abs(x - y) for x, y in zip(a, b)) / max(1, len(a))
        ok = len(a) == len(b) and len(a) > 0 and mean < 1.0; bad += not ok
        print("ok   " if ok else "FAIL ", "mjpeg", fmt, f"mean error {mean:.3f}", r.stdout.strip(), len(a), len(b))
print("failures:", bad)
sys.exit(bad > 0)
