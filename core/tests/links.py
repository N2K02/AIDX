#!/usr/bin/env python3
"""Load the public clips of the app's speed test, compare AIDX byte for byte with FFmpeg and measure the speed.
Fails when a picture differs or decoding is slower than MARGIN times the video. Rented machines differ a lot in speed, so
a clip that misses the mark is timed against BASELINE, an earlier build that reached it, on the same machine. Usage: links.py aidx_cli [threads]"""
import os, re, subprocess, sys, tempfile, urllib.request
CLI, THREADS = sys.argv[1], int(sys.argv[2]) if len(sys.argv) > 2 else os.cpu_count()
MARGIN, PICTURES = 1.3, 240
here = os.path.dirname(os.path.abspath(__file__))
kt = open(f"{here}/../../engine/src/main/java/com/aidx/engine/SpeedClips.kt").read()
base = dict(re.findall(r'const val (\w+) = "([^"]+)"', kt))
clips = [(n, re.sub(r"\$(\w+)", lambda m: base[m[1]], u)) for n, u in re.findall(r'Clip\("([^"]+)", "([^"]+)"\)', kt)]
assert len(clips) >= 8, "the clip list could not be read"
KIND = {"h264": ("h264", "h264", ["-bsf:v", "h264_mp4toannexb"]), "hevc": ("hevc", "hevc", ["-bsf:v", "hevc_mp4toannexb"]), "vp9": ("vp9", "ivf", []), "av1": ("av1", "ivf", [])}

def fps_of(cli, kind, f): return float(re.search(r"fps=([\d.]+)", run(cli, kind, f, "-t", str(THREADS)))[1])
def keeps_up(kind, f):
    """Slow machine or slow code? Times AIDX and the reference build by turns; more than a tenth slower counts."""
    old = os.environ.get("BASELINE")
    if not old: return False
    pairs = [(fps_of(CLI, kind, f), fps_of(old, kind, f)) for _ in range(5)]
    now, before = (max(x) for x in zip(*pairs))
    print(f"     slow machine? now {now:.1f}, reference build {before:.1f} a second")
    return now >= before * .9

def run(*a, **k): return subprocess.run(a, check=True, capture_output=True, text=True, **k).stdout
bad = loaded = 0
with tempfile.TemporaryDirectory() as t:
    for name, url in clips:
        src = url
        if "test-videos" in url or "10s" in url:  # short ones are loaded whole, long ones only as far as needed
            src = f"{t}/src"
            try:
                q = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 (AIDX decoder checks)"})
                open(src, "wb").write(urllib.request.urlopen(q, timeout=120).read())
            except Exception as e: print(f"::warning::{name}: not loaded, {e}"); continue
        try:
            codec, w, h, fps = run("ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries", "stream=codec_name,width,height,avg_frame_rate", "-of", "csv=p=0", src, timeout=120).strip().split(",")[:4]
            a, b = map(int, fps.split("/")); fps = a / b
            cli, ext, extra = KIND[codec]; f = f"{t}/x.{ext}"
            run("ffmpeg", "-v", "error", "-y", "-i", src, "-map", "0:v:0", "-frames:v", str(PICTURES), "-c", "copy", *extra, f, timeout=300)
        except (subprocess.SubprocessError, ValueError) as e: print(f"::warning::{name}: not loaded, {str(getattr(e, 'stderr', '') or e)[:200]}"); continue
        loaded += 1
        run("ffmpeg", "-v", "error", "-y", *(["-c:v", "libdav1d"] if codec == "av1" else []), "-i", f, "-fps_mode", "passthrough", "-pix_fmt", "yuv420p", "-f", "framemd5", f"{t}/ref")
        want = [l.split(",")[-1].strip() for l in open(f"{t}/ref") if l[0] != "#"]
        size = int(w) * int(h) * 3 // 2
        p = subprocess.Popen(["ffmpeg", "-v", "error", "-y", "-f", "rawvideo", "-pix_fmt", "yuv420p", "-s", f"{w}x{h}", "-i", "pipe:0", "-f", "framemd5", f"{t}/got"], stdin=subprocess.PIPE)
        r = subprocess.run([CLI, cli, f, "-o", f"/dev/fd/{p.stdin.fileno()}", "-t", str(THREADS)], pass_fds=[p.stdin.fileno()], capture_output=True, text=True)
        p.stdin.close(); p.wait()
        got = [l.split(",")[-1].strip() for l in open(f"{t}/got") if l[0] != "#"]
        speed = max(float(re.search(r"fps=([\d.]+)", run(CLI, cli, f, "-t", str(THREADS)))[1]) for _ in range(3))
        exact = got == want and len(got) > 0 and "corrupt=0" in r.stdout
        ok = exact and (speed >= fps * MARGIN or keeps_up(cli, f)); bad += not ok
        print(f"{'ok  ' if ok else 'FAIL'} {name}: {w}x{h}, {len(got)} of {len(want)} pictures {'exact' if exact else 'DIFFERENT'}, {speed:.0f} a second with {THREADS} threads, needs {fps:.0f}", flush=True)
print(f"{loaded} of {len(clips)} clips loaded, failures: {bad}")
if not loaded: print("::warning::No clip could be loaded, nothing was proven")
sys.exit(bad > 0)
