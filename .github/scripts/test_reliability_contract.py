import unittest

from reliability_contract import startup_ms, total_pss_kib, check_shell_layout, active_services


class ReliabilityContractTest(unittest.TestCase):
    def test_actual_dumps_only(self):
        self.assertEqual(321, startup_ms("Status: ok\nTotalTime: 321\nWaitTime: 322"))
        self.assertEqual(12345, total_pss_kib(" TOTAL PSS: 12345 TOTAL RSS: 20001"))
        self.assertEqual(100, total_pss_kib(" TOTAL 100 25 20"))
        for parser in (startup_ms, total_pss_kib):
            with self.assertRaises(AssertionError):
                parser("unavailable")

    def test_services_are_current_records(self):
        package = "com.aidx.app"
        self.assertEqual({"PlaybackService", "MusicService"}, active_services(
            "ServiceRecord{aaa u0 com.aidx.app/.PlaybackService c:other}\n"
            "ServiceRecord{bbb u0 com.aidx.app/com.aidx.app.MusicService}\n"
            "ServiceRecord{ccc u0 com.other/.PlaybackService}", package))
        self.assertFalse(active_services("old com.aidx.app/.PlaybackService", package))

    def test_shell_geometry_checks_duplicates_order_and_alignment(self):
        points = [("Home", 100, 80), ("AIDX", 900, 82), ("Home", 200, 2000),
                  ("Settings", 500, 2000), ("Quit", 800, 2000)]
        check_shell_layout(points, 1080, 2200, "Home")
        for bad in (points + [("Home", 200, 85)], points[:-1], points[:-1] + [("Quit", 400, 2000)],
                    points[:-1] + [("Quit", 800, 1700)]):
            with self.assertRaises(AssertionError):
                check_shell_layout(bad, 1080, 2200, "Home")


if __name__ == "__main__":
    unittest.main()
