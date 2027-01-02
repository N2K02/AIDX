import os
import struct
import tempfile
import unittest
import zipfile

from performance_contract import (apk_metrics, compare_apks, compare_runs, cpu_delta, elf_load_alignments,
                                  jni_names, playback_report, proc_stat, require_verified_updater_pair, require_manual_updater_payload)


def elf(align, machine=183):
    data = bytearray(120)
    data[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<H", data, 18, machine)
    struct.pack_into("<Q", data, 32, 64)
    struct.pack_into("<HH", data, 54, 56, 1)
    struct.pack_into("<I", data, 64, 1)
    struct.pack_into("<Q", data, 64 + 48, align)
    return data


def apk(path, alignment=16384, extra=False, wrong_machine=False, licenses=True, network=False, updater=False, partial=False):
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as f:
        for abi in ("arm64-v8a", "x86_64"):
            machine = 183 if abi == "arm64-v8a" or wrong_machine else 62
            f.writestr(f"lib/{abi}/libaidx.so", elf(alignment, machine))
        if network:
            for abi in ("arm64-v8a", "x86_64"):
                f.writestr(f"lib/{abi}/libn2k02_network_jni.so", elf(alignment, 183 if abi == "arm64-v8a" else 62))
        if updater:
            for abi in (("arm64-v8a",) if partial else ("arm64-v8a", "x86_64")):
                f.writestr(f"lib/{abi}/libn2k02_updater_metadata.so", elf(alignment, 183 if abi == "arm64-v8a" else 62))
        if extra:
            f.writestr("lib/x86_64/librust.so", elf(16384, 62))
        if licenses:
            for name in ("Rust-LICENSE-APACHE.txt", "Rust-LICENSE-MIT.txt", "Rust-COPYRIGHT.txt"):
                f.writestr("assets/" + name, "synthetic license fixture")


class PerformanceTest(unittest.TestCase):
    def test_page_alignment_bounds_and_native_set(self):
        with tempfile.TemporaryDirectory() as tmp:
            base, trial = [os.path.join(tmp, name) for name in ("a.apk", "b.apk")]
            apk(base)
            apk(trial)
            self.assertEqual(240, apk_metrics(base)["native_uncompressed_bytes"])
            self.assertEqual(0, compare_apks(base, trial)["delta_bytes_candidate_minus_stable"]["apk_bytes"])
            apk(trial, network=True)
            self.assertEqual(240, compare_apks(base, trial)["delta_bytes_candidate_minus_stable"]["new_networkcore_uncompressed_bytes"])
            apk(trial, network=True, updater=True)
            self.assertEqual(240, compare_apks(base, trial)["delta_bytes_candidate_minus_stable"]["new_updater_uncompressed_bytes"])
            require_verified_updater_pair(trial)
            apk(trial, updater=True, partial=True)
            with self.assertRaisesRegex(AssertionError, "native feature or ABI"):
                compare_apks(base, trial)
            with self.assertRaisesRegex(AssertionError, "updater native metadata ABI"):
                require_verified_updater_pair(trial)
            apk(trial, alignment=4096)
            with self.assertRaisesRegex(AssertionError, "16 KiB"):
                compare_apks(base, trial)
            apk(trial, extra=True)
            with self.assertRaisesRegex(AssertionError, "native feature or ABI"):
                compare_apks(base, trial)
            apk(trial, wrong_machine=True)
            with self.assertRaisesRegex(AssertionError, "wrong ELF machine"):
                compare_apks(base, trial)
            apk(trial, licenses=False)
            with self.assertRaisesRegex(AssertionError, "license notices"):
                compare_apks(base, trial)
        self.assertEqual([16384], elf_load_alignments(elf(16384)))
        bad = elf(16384)
        struct.pack_into("<Q", bad, 64 + 16, 1)
        with self.assertRaisesRegex(AssertionError, "alignment"):
            elf_load_alignments(bad)
        with self.assertRaises(AssertionError):
            elf_load_alignments(elf(16384)[:100])
        with self.assertRaises(AssertionError):
            elf_load_alignments(b"invalid")

    def test_manual_updater_retirement_preserves_native_features(self):
        with tempfile.TemporaryDirectory() as tmp:
            base, trial = [os.path.join(tmp, name) for name in ("a.apk", "b.apk")]
            apk(base, network=True, updater=True)
            apk(trial, network=True)
            require_manual_updater_payload(trial)
            self.assertEqual(240, compare_apks(base, trial)["delta_bytes_candidate_minus_stable"]["retired_updater_uncompressed_bytes"])
            with self.assertRaisesRegex(AssertionError, "retired updater"):
                require_manual_updater_payload(base)
            apk(trial, network=True, updater=True, partial=True)
            with self.assertRaisesRegex(AssertionError, "native feature or ABI"):
                compare_apks(base, trial)
            apk(trial)
            with self.assertRaisesRegex(AssertionError, "NetworkCore ABI"):
                require_manual_updater_payload(trial)
            with self.assertRaisesRegex(AssertionError, "native feature or ABI"):
                compare_apks(base, trial)

    def test_jni_names_are_exact_dynamic_symbols(self):
        text = ("   42: 0001  272 FUNC GLOBAL DEFAULT 14 Java_com_aidx_engine_AidxNative_create\n"
                "   43: 0002  272 FUNC GLOBAL DEFAULT 14 Java_com_aidx_engine_AidxNative_destroy\n"
                "   44: 0003  272 FUNC GLOBAL DEFAULT 14 aidx_nal_next\n"
                "   45: 0000    0 FUNC GLOBAL DEFAULT UND Java_com_aidx_engine_AidxNative_missing\n"
                "   46: 0004  272 FUNC LOCAL HIDDEN 14 Java_com_aidx_engine_AidxNative_hidden")
        self.assertEqual({"Java_com_aidx_engine_AidxNative_create",
                          "Java_com_aidx_engine_AidxNative_destroy"}, jni_names(text))

    def test_cpu_ticks_and_pid_reuse(self):
        fields = ["S"] + ["0"] * 19
        fields[11], fields[12], fields[19] = "12", "8", "100"
        sample = proc_stat("42 (app process) " + " ".join(fields))
        self.assertEqual((42, 100, 20), sample)
        self.assertIsNone(proc_stat("permission denied"))
        self.assertIsNone(cpu_delta(sample, (42, 101, 30), 2, 100))
        self.assertIsNone(cpu_delta(sample, (42, 100, 19), 2, 100))
        self.assertEqual(5, cpu_delta(sample, (42, 100, 30), 2, 100)["cpu_percent_one_core"])
        self.assertIsNone(cpu_delta(sample, (42, 100, 30), 2, None)["cpu_percent_one_core"])

    def test_actual_playback_report_only(self):
        line = "video/avc 640x360 25/s, AIDX, 98 shown 2 dropped, work 4 ms, 4 threads, ease 0, stalls 1 for 42 ms"
        self.assertEqual(2.0, playback_report(line)["drop_percent"])
        self.assertEqual(42, playback_report(line)["stall_ms"])
        self.assertIsNone(playback_report("decoder AIDX"))
        newer = "0 shown 0 dropped, work 0 ms, 4 threads, stalls 0 for 0 ms"
        self.assertIsNone(playback_report(line + "\n" + newer)["drop_percent"])

    def test_comparison_keeps_missing_measurements_explicit(self):
        base = {"cold_start_ms": [900, 700, 800], "idle_pss_kib": [100, 300, 200],
                "playing_pss_kib": 500, "startup_to_playing_ms": 1000,
                "cpu": {"ticks_per_second": 100}, "playback": {"shown": 200}}
        trial = {**base, "cold_start_ms": [700, 500, 600], "cpu": None, "playback": None}
        result = compare_runs(base, trial)
        self.assertEqual({"stable_median": 800, "candidate_median": 600},
                         result["cold_start_ms"])
        self.assertEqual({"stable_median": 200, "candidate_median": 200},
                         result["idle_pss_kib"])
        self.assertIsNone(result["cpu"]["candidate"])
        self.assertIsNone(result["playback"]["candidate"])


if __name__ == "__main__":
    unittest.main()
