import unittest

from reliability_contract import startup_ms, total_pss_kib, check_shell_layout, active_services, status_bar_contrast, bright_media_control_contrast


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

    def test_status_bar_actual_foreground_and_background(self):
        import struct
        def pixels(bg, fg):
            width, height = 200, 500
            data = bytearray([bg, bg, bg, 255] * width * height)
            for y in range(5, 12):
                for x in range(10, 25):
                    at = 4 * (y * width + x)
                    data[at:at+3] = bytes([fg] * 3)
            return struct.pack("<III", width, height, 1) + b"\0"*4 + data
        self.assertTrue(status_bar_contrast(pixels(20, 240), True))
        self.assertTrue(status_bar_contrast(pixels(235, 10), False))
        self.assertTrue(status_bar_contrast(pixels(249, 100), False))
        self.assertFalse(status_bar_contrast(pixels(249, 160), False))
        self.assertFalse(status_bar_contrast(pixels(20, 0), True))
        self.assertFalse(status_bar_contrast(pixels(235, 255), False))
        with self.assertRaises(ValueError):
            status_bar_contrast(b"invalid", True)



class MediaControlContrastTest(unittest.TestCase):
    def test_bright_art_requires_dark_local_backplate(self):
        import struct
        w,h=300,500
        def fixture(bg):
            rgba=bytearray(bytes((*bg,255))*(w*h))
            for y in range(230,260):
                for x in range(142,151):
                    at=(y*w+x)*4
                    rgba[at:at+4]=bytes((255,255,255,255))
            return struct.pack("<IIII",w,h,1,0)+rgba
        assert bright_media_control_contrast(fixture((0,90,0)),(110,200,190,280))
        assert not bright_media_control_contrast(fixture((0,255,0)),(110,200,190,280))


if __name__ == "__main__":
    unittest.main()
