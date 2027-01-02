#!/usr/bin/env python3
"""Same-emulator test of exact signed stable vs minified candidate builds."""
import json
import os
import re
import sys
import time

from emulator import OUT, CheckFailed, adb, become_root, install, launch, problems, screenshot, see, shell, wait_for
from emulator_check import AT, PACKAGE, broadcast, pictures, plays, session, start
from performance_contract import require_manual_updater_payload, compare_apks, compare_jni_exports, compare_runs, cpu_delta, playback_report, proc_stat
from reliability_contract import startup_ms, total_pss_kib


def process_sample():
    pid = shell(f"pidof {PACKAGE}", check=False).strip()
    if not re.fullmatch(r"\d+", pid):
        return None
    return proc_stat(shell(f"cat /proc/{pid}/stat", check=False))


def probe(apk, label):
    install(apk, PACKAGE)
    start()
    metrics = {"cold_start_ms": [], "idle_pss_kib": []}
    for _ in range(3):
        shell(f"am force-stop {PACKAGE}")  # only the disposable emulator
        metrics["cold_start_ms"].append(startup_ms(shell(f"am start -W -n {PACKAGE}/.MainActivity")))
        see("Link")
        metrics["idle_pss_kib"].append(total_pss_kib(shell(f"dumpsys meminfo {PACKAGE}")))
    before = time.monotonic()
    shell(f"am start -W -a android.intent.action.VIEW -d {AT}/live.m3u8 -n {PACKAGE}/.PlayerActivity")
    wait_for("synthetic stream playing", lambda: session()[0] == 3, 40, every=0.3)
    metrics["startup_to_playing_ms"] = round((time.monotonic() - before) * 1000)
    wait_for("native video decoder active", lambda: re.search(r"video decoder AIDX\b", pictures()), 30)
    plays("synthetic video")
    hz = shell("getconf CLK_TCK", check=False).strip()
    hz = int(hz) if hz.isdigit() and int(hz) > 0 else None
    sample_start = process_sample()
    timed = time.monotonic()
    for _ in range(25):
        time.sleep(1)
        if session()[0] != 3:
            raise CheckFailed("synthetic playback interrupted during comparative sample")
        if "video decoder AIDX" not in pictures():
            raise CheckFailed("candidate changed decoder during comparative sample")
    elapsed = time.monotonic() - timed
    metrics["cpu"] = cpu_delta(sample_start, process_sample(), elapsed, hz)
    metrics["playing_pss_kib"] = total_pss_kib(shell(f"dumpsys meminfo {PACKAGE}"))
    # Reopening the home activity emits the app's own saved playback counters.
    shell("input keyevent KEYCODE_BACK")
    time.sleep(2)
    shell(f"am force-stop {PACKAGE}")
    launch(PACKAGE, ".MainActivity")
    see("Link")
    metrics["playback"] = playback_report(shell("logcat -d -s AIDX-lastplay", check=False))
    # Each install clears Logcat, so Save and check this build before the next.
    bad = problems(PACKAGE)
    os.rename(os.path.join(OUT, "logcat.txt"), os.path.join(OUT, f"{label}-logcat.txt"))
    if bad:
        raise CheckFailed(f"{label} crashed or ANRed during the comparison")
    if metrics["cpu"] is None:
        print("CPU sample unavailable (proc access, changed PID, or missing fields); no CPU improvement inference.")
    if metrics["playback"] is None:
        print("Playback counters unavailable; no drop/stall improvement inference.")
    return metrics


if __name__ == "__main__":
    stable, candidate = sys.argv[1:]
    require_manual_updater_payload(candidate)
    result = {"apk": compare_apks(stable, candidate),
              "preserved_jni_exports": compare_jni_exports(stable, candidate), "environment":
              "same CI emulator, same synthetic HLS pattern and tone; not real battery or NPU"}
    # Root is attempted only on the disposable Google APIs userdebug image and
    # only to read /proc CPU counters; denial remains an unavailable metric.
    become_root()
    broadcast()
    try:
        result["stable"] = probe(stable, "stable")
        result["candidate"] = probe(candidate, "candidate")
        result["comparison"] = compare_runs(result["stable"], result["candidate"])
    finally:
        with open(os.path.join(OUT, "performance-comparison.json"), "w") as f:
            json.dump(result, f, indent=2)
        print(json.dumps(result, indent=2), flush=True)
        with open(os.path.join(OUT, "logcat.txt"), "w") as f:
            f.write(adb("logcat", "-d", check=False))
        screenshot("comparison-final")
