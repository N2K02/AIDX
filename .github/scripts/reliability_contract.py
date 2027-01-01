"""Strict parsers and screen geometry checks used by the emulator reliability run."""
import re


def startup_ms(output):
    found = re.search(r"^TotalTime:\s+(\d+)\s*$", output, re.M)
    if not found:
        raise AssertionError("am start -W did not report TotalTime")
    return int(found.group(1))


def total_pss_kib(output):
    found = re.search(r"^\s*TOTAL PSS:\s*(\d+)", output, re.M)
    if not found:
        found = re.search(r"^\s*TOTAL\s+(\d+)", output, re.M)
    if not found:
        raise AssertionError("dumpsys meminfo did not report total PSS")
    return int(found.group(1))


def active_services(output, package):
    # Only actual ServiceRecord headers, not historical references or client names.
    return set(re.findall(r"ServiceRecord\{[^}\n]*" + re.escape(package) + r"/(?:com\.aidx\.app)?\.(PlaybackService|MusicService)(?:\s|})", output))


def check_shell_layout(points, width, height, title):
    def point(text, upper):
        matches = [(x, y) for label, x, y in points if label == text
                   and (y < height / 4 if upper else y > height * 0.72)]
        if len(matches) != 1:
            raise AssertionError(f"expected one {'header' if upper else 'nav'} {text!r}, got {matches}")
        x, y = matches[0]
        if not 0 < x < width or not 0 < y < height:
            raise AssertionError(f"{text!r} is outside the screen")
        return x, y

    left, right = point(title, True), point("AIDX", True)
    if not left[0] < right[0] or abs(left[1] - right[1]) > height * 0.035:
        raise AssertionError("page and app header must align left and right")
    home, settings, quit = (point(label, False) for label in ("Home", "Settings", "Quit"))
    if not home[0] < settings[0] < quit[0] or max(home[1], settings[1], quit[1]) - min(home[1], settings[1], quit[1]) > height * 0.035:
        raise AssertionError("bottom navigation must align Home, Settings, Quit")


def status_bar_contrast(raw, dark):
    """Raw Android screencap pixels: real upper-left status clock, not player content."""
    import struct
    if len(raw) < 12:
        raise ValueError("missing raw screenshot")
    width, height, fmt = struct.unpack_from("<III", raw)
    header = len(raw) - width * height * 4
    if not (100 <= width <= 4096 and 100 <= height <= 4096 and fmt in (1, 2, 5) and header in (12, 16)):
        raise ValueError("unexpected raw screenshot layout")
    # Status-bar height on the emulator scales with density; this upper-left
    # crop excludes the navigation/mini-player and nearly all app app-bar text.
    levels = sorted(sum(raw[header + (y * width + x) * 4:header + (y * width + x) * 4 + 3]) // 3
                    for y in range(height // 25) for x in range(width // 5))
    background = levels[len(levels) // 2]
    marks = sum(value >= 195 for value in levels) if dark else sum(value <= 65 for value in levels)
    return (background <= 90 if dark else background >= 165) and marks >= max(25, width * height // 80000)
