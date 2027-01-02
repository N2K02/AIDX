"""Compare installed release measurements and native APK bytes; no device changes."""
import hashlib
import re
import statistics
import struct
import subprocess
import tempfile
import zipfile
from pathlib import Path


def sha256(path):
    with open(path, "rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def elf_load_alignments(data):
    """Only ELF64 little-endian, the two shipped AIDX Android ABIs."""
    if len(data) < 64 or data[:6] != b"\x7fELF\x02\x01":
        raise AssertionError("native library is not little-endian ELF64")
    phoff = struct.unpack_from("<Q", data, 32)[0]
    entsize, count = struct.unpack_from("<HH", data, 54)
    if entsize < 56 or phoff + entsize * count > len(data):
        raise AssertionError("invalid ELF program header table")
    aligns = []
    for i in range(count):
        at = phoff + i * entsize
        typ = struct.unpack_from("<I", data, at)[0]
        if typ == 1:
            file_offset, vaddr = struct.unpack_from("<QQ", data, at + 8)
            file_size = struct.unpack_from("<Q", data, at + 32)[0]
            alignment = struct.unpack_from("<Q", data, at + 48)[0]
            if (alignment == 0 or alignment & (alignment - 1)
                    or file_offset % alignment != vaddr % alignment
                    or file_offset + file_size > len(data)):
                raise AssertionError("invalid ELF load segment alignment or bounds")
            aligns.append(alignment)
    if not aligns:
        raise AssertionError("no PT_LOAD segment in library")
    return aligns


def apk_metrics(path):
    with zipfile.ZipFile(path) as archive:
        libraries = {}
        for entry in archive.infolist():
            if re.fullmatch(r"lib/[^/]+/[^/]+\.so", entry.filename):
                if entry.filename in libraries:
                    raise AssertionError("duplicate native library")
                binary = archive.read(entry)
                alignments = elf_load_alignments(binary)
                abi = entry.filename.split("/")[1]
                machine = struct.unpack_from("<H", binary, 18)[0]
                if {"arm64-v8a": 183, "x86_64": 62}.get(abi) != machine:
                    raise AssertionError(f"wrong ELF machine for {entry.filename}")
                libraries[entry.filename] = {
                    "uncompressed": entry.file_size, "compressed": entry.compress_size,
                    "load_min_alignment": min(alignments),
                }
    if not all(f"lib/{abi}/libaidx.so" in libraries for abi in ("arm64-v8a", "x86_64")):
        raise AssertionError("missing shipped decoder ABI")
    return {
        "apk_bytes": Path(path).stat().st_size, "sha256": sha256(path),
        "native_uncompressed_bytes": sum(e["uncompressed"] for e in libraries.values()),
        "native_compressed_bytes": sum(e["compressed"] for e in libraries.values()),
        "libraries": libraries,
    }


def compare_apks(stable, candidate):
    a, b = apk_metrics(stable), apk_metrics(candidate)
    with zipfile.ZipFile(candidate) as archive:
        required = {"assets/Rust-LICENSE-APACHE.txt", "assets/Rust-LICENSE-MIT.txt",
                    "assets/Rust-COPYRIGHT.txt"}
        if not required.issubset(archive.namelist()):
            raise AssertionError("candidate is missing Rust binary license notices")
    # A new owner-requested shared network feature has its own pinned JNI AAR.
    # All existing decoder/codec libraries must remain exactly the same set.
    abis = ("arm64-v8a", "x86_64")
    network_libs = {f"lib/{abi}/libn2k02_network_jni.so" for abi in abis}
    updater_libs = {f"lib/{abi}/libn2k02_updater_metadata.so" for abi in abis}
    extra = set(b["libraries"]) - set(a["libraries"])
    removed = set(a["libraries"]) - set(b["libraries"])
    # The exact manual updater publication retires its complete metadata JNI pair.
    # No decoder, NetworkCore or other native library may disappear.
    if removed not in (set(), updater_libs) or extra not in (set(), network_libs, updater_libs, network_libs | updater_libs):
        raise AssertionError("native feature or ABI set differs; only verified complete NetworkCore and updater pairs may be added or the retired updater pair removed")
    retired_raw = sum(a["libraries"][name]["uncompressed"] for name in removed)
    retired_zip = sum(a["libraries"][name]["compressed"] for name in removed)
    network_extra, updater_extra = extra & network_libs, extra & updater_libs
    network_raw = sum(b["libraries"][name]["uncompressed"] for name in network_extra)
    network_zip = sum(b["libraries"][name]["compressed"] for name in network_extra)
    updater_raw = sum(b["libraries"][name]["uncompressed"] for name in updater_extra)
    updater_zip = sum(b["libraries"][name]["compressed"] for name in updater_extra)
    if network_raw > 2 * 1024 * 1024 or network_zip > 1024 * 1024:
        raise AssertionError("new NetworkCore native payload exceeds its separate size budget")
    if updater_raw > 512 * 1024 or updater_zip > 256 * 1024:
        raise AssertionError("new updater native metadata pair exceeds its separate size budget")
    if any(e["load_min_alignment"] < 16384 for e in b["libraries"].values()):
        raise AssertionError("candidate contains a native library without 16 KiB ELF alignment")
    deltas = {key: b[key] - a[key] for key in (
        "apk_bytes", "native_uncompressed_bytes", "native_compressed_bytes")}
    deltas["decoder_libraries"] = {
        name: b["libraries"][name]["uncompressed"] - a["libraries"][name]["uncompressed"]
        for name in a["libraries"] if name.endswith("/libaidx.so")}
    # Retain every ABI/codec and reject meaningful APK bloat. Small alignment,
    # version and signature overhead can change independently of native code.
    deltas["new_networkcore_uncompressed_bytes"] = network_raw
    deltas["new_networkcore_compressed_bytes"] = network_zip
    deltas["new_updater_uncompressed_bytes"] = updater_raw
    deltas["new_updater_compressed_bytes"] = updater_zip
    deltas["retired_updater_uncompressed_bytes"] = retired_raw
    deltas["retired_updater_compressed_bytes"] = retired_zip
    if deltas["native_uncompressed_bytes"] + retired_raw - network_raw - updater_raw > 64 * 1024:
        raise AssertionError(f"native payload grew by {deltas['native_uncompressed_bytes']} bytes")
    # Preserve the existing APK growth allowance excluding the separately bounded feature.
    if deltas["apk_bytes"] + retired_zip - network_zip - updater_zip > max(64 * 1024, a["apk_bytes"] // 100) + (64 * 1024 if network_extra else 0) + (32 * 1024 if updater_extra else 0):
        raise AssertionError(f"APK grew by {deltas['apk_bytes']} bytes")
    return {"stable": a, "candidate": b, "delta_bytes_candidate_minus_stable": deltas}



def jni_names(symbols):
    exported = set()
    for line in symbols.splitlines():
        fields = line.split()
        if (len(fields) >= 8 and fields[3] == "FUNC"
                and fields[4] in ("GLOBAL", "WEAK")
                and fields[5] in ("DEFAULT", "PROTECTED")
                and fields[6] != "UND"
                and re.fullmatch(r"Java_com_aidx_engine_AidxNative_[A-Za-z0-9_]+", fields[7])):
            exported.add(fields[7])
    return exported


def compare_jni_exports(stable, candidate):
    """Archive symbol stripping may not remove a single existing JNI entry."""
    def exports(archive, path):
        with tempfile.NamedTemporaryFile(suffix=".so") as temp:
            temp.write(archive.read(path))
            temp.flush()
            result = subprocess.run(["readelf", "--dyn-syms", "--wide", temp.name],
                                    check=True, text=True, capture_output=True)
            return jni_names(result.stdout)
    counts = {}
    with zipfile.ZipFile(stable) as a, zipfile.ZipFile(candidate) as b:
        for abi in ("arm64-v8a", "x86_64"):
            path = f"lib/{abi}/libaidx.so"
            before, after = exports(a, path), exports(b, path)
            if not before or before != after:
                raise AssertionError(f"{abi}: native JNI export change: missing={before - after}, new={after - before}")
            counts[abi] = len(before)
    return counts

def proc_stat(output):
    """uid-independent /proc/PID/stat: utime+stime and process start ticks."""
    match = re.fullmatch(r"(\d+) \(.*\) (.+)", output.strip())
    if not match:
        return None
    fields = match.group(2).split()
    try:
        user, system, start = map(int, [fields[11], fields[12], fields[19]])
    except (IndexError, ValueError):
        return None
    if min(user, system, start) < 0:
        return None
    return int(match.group(1)), start, user + system


def cpu_delta(before, after, elapsed, clock_hz):
    if (before is None or after is None or before[:2] != after[:2]
            or after[2] < before[2] or elapsed <= 0):
        return None
    ticks = after[2] - before[2]
    return {
        "ticks": ticks, "elapsed_ms": round(elapsed * 1000),
        "ticks_per_second": ticks / elapsed,
        "cpu_percent_one_core": 100 * ticks / elapsed / clock_hz if clock_hz else None,
    }


def playback_report(log):
    reports = re.findall(
        r"(\d+) shown (\d+) dropped, work (\d+(?:\.\d+)?) ms,.*?stalls (\d+) for (\d+) ms",
        log)
    if not reports:
        return None
    shown, dropped, work, stalls, stall_ms = reports[-1]
    shown, dropped = int(shown), int(dropped)
    return {"shown": shown, "dropped": dropped,
            "drop_percent": 100 * dropped / (shown + dropped) if shown + dropped else None,
            "work_ms_per_picture": float(work), "stalls": int(stalls), "stall_ms": int(stall_ms)}


def compare_runs(stable, candidate):
    result = {}
    for key in ("cold_start_ms", "idle_pss_kib"):
        result[key] = {"stable_median": statistics.median(stable[key]),
                       "candidate_median": statistics.median(candidate[key])}
    for key in ("playing_pss_kib", "startup_to_playing_ms"):
        result[key] = {"stable": stable[key], "candidate": candidate[key]}
    result["cpu"] = {"stable": stable["cpu"], "candidate": candidate["cpu"]}
    result["playback"] = {"stable": stable["playback"], "candidate": candidate["playback"]}
    return result

def require_verified_updater_pair(path):
    metrics = apk_metrics(path)
    expected = {f"lib/{abi}/libn2k02_updater_metadata.so" for abi in ("arm64-v8a", "x86_64")}
    entries = {name for name in metrics["libraries"] if name.endswith("/libn2k02_updater_metadata.so")}
    if entries != expected or any(metrics["libraries"][name]["load_min_alignment"] < 16384 for name in entries):
        raise AssertionError("missing or invalid updater native metadata ABI")
    if sum(metrics["libraries"][name]["uncompressed"] for name in entries) > 512 * 1024:
        raise AssertionError("updater native payload exceeds separate budget")


def require_manual_updater_payload(path):
    """Current exact manual-only updater must not contain retired JNI; verify all shipped ELF ABIs."""
    metrics = apk_metrics(path)
    if any(name.endswith("/libn2k02_updater_metadata.so") for name in metrics["libraries"]):
        raise AssertionError("retired updater native metadata ABI present")
    for abi in ("arm64-v8a", "x86_64"):
        if f"lib/{abi}/libn2k02_network_jni.so" not in metrics["libraries"]:
            raise AssertionError("missing verified NetworkCore ABI")
    if any(e["load_min_alignment"] < 16384 for e in metrics["libraries"].values()):
        raise AssertionError("candidate contains a native library without 16 KiB ELF alignment")
