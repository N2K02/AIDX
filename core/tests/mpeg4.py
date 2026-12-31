#!/usr/bin/env python3
"""MPEG-4 part 2 (DivX, Xvid): clips from FFmpeg's encoder and from Xvid, compared with FFmpeg's decoder. The standard
leaves the rounding of the transform open, so pictures must agree almost, not to the last bit.
Usage: mpeg4.py aidx_cli [name]"""
import subprocess, sys, tempfile
import numpy as np
CLI, ONLY = sys.argv[1], sys.argv[2:]
F, X, I = ["-c:v", "mpeg4"], ["-c:v", "libxvid"], ["-flags", "+ilme+ildct"]
C = {  # name: (size, frames, encoder options)
 "intra": ("352x288", 5, [*F, "-g", "1", "-q:v", "4"]),
 "p": ("352x288", 25, [*F, "-g", "12", "-q:v", "5"]),
 "p_coarse": ("352x288", 25, [*F, "-g", "12", "-q:v", "22"]),
 "p_fine": ("352x288", 8, [*F, "-g", "12", "-q:v", "1", "-qmin", "1"]),
 "four": ("352x288", 25, [*F, "-g", "12", "-q:v", "5", "-flags", "+mv4"]),
 "b": ("352x288", 30, [*F, "-g", "12", "-bf", "2", "-q:v", "5"]),
 "b_four": ("352x288", 30, [*F, "-g", "12", "-bf", "2", "-q:v", "6", "-flags", "+mv4"]),
 "matrix": ("352x288", 25, [*F, "-g", "12", "-bf", "2", "-q:v", "5", "-mpeg_quant", "1"]),
 "own_matrix": ("352x288", 12, [*F, "-g", "6", "-q:v", "5", "-mpeg_quant", "1", "-intra_matrix", ",".join(str(8 + i // 2) for i in range(64)), "-inter_matrix", ",".join(str(16 + i // 4) for i in range(64))]),
 "ac": ("352x288", 25, [*F, "-g", "8", "-q:v", "6", "-flags", "+aic+mv4"]),
 "quarter": ("352x288", 25, [*F, "-g", "12", "-q:v", "5", "-flags", "+qpel"]),
 "quarter_b": ("352x288", 25, [*F, "-g", "12", "-bf", "2", "-q:v", "5", "-flags", "+qpel+mv4"]),
 "interlaced": ("352x288", 25, [*F, *I, "-g", "12", "-q:v", "5", "-top", "1"]),
 "interlaced_b": ("352x288", 25, [*F, "-flags", "+ilme+ildct+mv4", "-g", "12", "-bf", "2", "-q:v", "5", "-top", "1"]),
 "interlaced_scan": ("352x288", 25, [*F, *I, "-g", "12", "-bf", "2", "-q:v", "5", "-top", "0", "-alternate_scan", "1"]),
 "interlaced_quarter": ("352x288", 25, [*F, "-flags", "+ilme+ildct+qpel", "-g", "12", "-bf", "2", "-q:v", "5", "-top", "1"]),
 "packets": ("352x288", 25, [*F, "-g", "12", "-bf", "2", "-q:v", "5", "-ps", "300"]),
 "parts": ("352x288", 25, [*F, "-g", "12", "-q:v", "5", "-ps", "400", "-data_partitioning", "1", "-flags", "+mv4+aic"]),
 "odd": ("350x270", 12, [*F, "-g", "12", "-bf", "2", "-q:v", "5"]),
 "small": ("48x32", 25, [*F, "-g", "12", "-bf", "2", "-q:v", "3", "-flags", "+mv4+qpel"]),
 "dvd": ("720x576", 25, [*F, "-g", "50", "-bf", "2", "-b:v", "2M"]),
 "xvid": ("352x288", 30, [*X, "-g", "30", "-q:v", "4"]),
 "xvid_b": ("352x288", 30, [*X, "-g", "30", "-bf", "2", "-q:v", "4", "-flags", "+mv4+aic"]),
 "xvid_quarter": ("352x288", 30, [*X, "-g", "30", "-bf", "2", "-q:v", "4", "-flags", "+mv4+qpel"]),
 "xvid_global": ("352x288", 30, [*X, "-g", "30", "-q:v", "4", "-gmc", "1"]),
 "xvid_global_all": ("352x288", 30, [*X, "-g", "30", "-bf", "2", "-q:v", "4", "-gmc", "1", "-flags", "+mv4+qpel+aic", "-mpeg_quant", "1"]),
}
def source(name, size, n):
    if "global" in name or name == "small":  # turns and grows, so the whole picture moves
        return ["-f", "lavfi", "-i", f"mandelbrot=size={size}:rate=25:start_scale=0.4:end_scale=0.1:end_pts=60:inner=convergence,rotate=0.01*n", "-frames:v", str(n)]
    if "interlaced" in name:
        return ["-f", "lavfi", "-i", f"testsrc2=size={size}:rate=50,interlace", "-frames:v", str(n)]
    return ["-f", "lavfi", "-i", f"testsrc2=size={size}:rate=25,noise=alls=6:allf=t", "-frames:v", str(n)]

bad = 0
with tempfile.TemporaryDirectory() as d:
    for name, (size, n, opts) in C.items():
        if ONLY and not any(o in name for o in ONLY): continue
        subprocess.run(["ffmpeg", "-v", "error", "-y", *source(name, size, n), "-pix_fmt", "yuv420p", *opts, "-f", "m4v", f"{d}/a.m4v"], check=True)
        # Xvid packs a picture between two others into the piece of the later one; FFmpeg reads it unpacked.
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", f"{d}/a.m4v", "-c", "copy", *(["-bsf:v", "mpeg4_unpack_bframes"] if X[1] in opts else []), f"{d}/a.avi"], check=True, stderr=subprocess.DEVNULL)
        # One thread: FFmpeg loses the field vectors of the later picture with more.
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-threads", "1", "-flags", "+bitexact", "-idct", "simple", "-i", f"{d}/a.avi", "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", "yuv420p", f"{d}/want"], check=True)
        W, H = map(int, size.split("x")); one = W * H + 2 * ((W + 1) // 2) * ((H + 1) // 2)
        want = np.fromfile(f"{d}/want", np.uint8)
# An empty last piece makes FFmpeg show one of the latest pictures again; only an exact repeat is ignored.
        if X[1] in opts and any(np.array_equal(want[-one:], want[-k * one:(1 - k) * one]) for k in (2, 3, 4)): want = want[:-one]
        for t in ("1", "6"):
            r = subprocess.run([CLI, "mpeg4", f"{d}/a.m4v", "-o", f"{d}/got", "-t", t], capture_output=True, text=True)
            got = np.fromfile(f"{d}/got", np.uint8) if r.returncode == 0 else np.zeros(0, np.uint8)
            if got.size != want.size or not got.size:
                bad += 1; print("DIFF", name, "threads", t, f"{got.size / one} pictures instead of {want.size / one}", r.stderr[-200:]); continue
            e = np.abs(got.astype(np.int16) - want).reshape(-1, one); mean, most = e.mean(), e.max()
            ok = mean <= .35 and most <= 12
            if not ok:
                bad += 1; f = int(np.argmax(e.max(1) > 12)) if most > 12 else 0; q = e[f][:W * H].reshape(H, W); y, x = np.unravel_index(np.argmax(q > 12), q.shape)
                print("DIFF", name, "threads", t, f"mean {mean:.3f} worst {most}, picture {f} macroblock {x // 16},{y // 16}", r.stderr[-200:])
            elif t == "6": print("ok  ", name, f"mean {mean:.4f} worst {most}")
print("failures:", bad)
sys.exit(bad > 0)
