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
    """Actual Android system clock contrast, allowing translucent gray glyphs."""
    import struct
    if len(raw) < 12:
        raise ValueError("missing raw screenshot")
    width, height, fmt = struct.unpack_from("<III", raw)
    header = len(raw) - width * height * 4
    if not (100 <= width <= 4096 and 100 <= height <= 4096 and fmt in (1, 2, 5) and header in (12, 16)):
        raise ValueError("unexpected raw screenshot layout")
    # Android renders system glyphs with opacity; an accessible dark-gray
    # clock is not supposed to be pure black. Measure relative luminance
    # using WCAG contrast rather than requiring fixed RGB values.
    def channel(value):
        v = value / 255
        return v / 12.92 if v <= 0.04045 else ((v + 0.055) / 1.055) ** 2.4
    lut = tuple(channel(i) for i in range(256))
    def lum(offset):
        r, g, b = raw[offset:offset+3]
        if fmt == 5:  # BGRA_8888
            r, b = b, r
        return .2126 * lut[r] + .7152 * lut[g] + .0722 * lut[b]
    levels = sorted(lum(header + (y * width + x) * 4)
                    for y in range(height // 25) for x in range(width // 5))
    background = levels[len(levels) // 2]
    if dark:
        marks = sum((v + .05) / (background + .05) >= 4.5 for v in levels)
    else:
        marks = sum((background + .05) / (v + .05) >= 4.5 for v in levels)
    return (background <= .11 if dark else background >= .37) and marks >= max(25, width * height // 80000)



def bright_media_control_contrast(raw, bounds):
    """Small white transport glyph must have a dark local backplate over video."""
    import struct
    w,h,fmt=struct.unpack_from("<III",raw)
    header=len(raw)-w*h*4
    if not (100<=w<=4096 and 100<=h<=4096 and fmt in (1,2,5) and header in (12,16)):
        raise ValueError("unexpected raw screenshot layout")
    x1,y1,x2,y2=bounds
    if not (0<=x1<x2<=w and 0<=y1<y2<=h): raise ValueError("invalid control bounds")
    # Inner half excludes rounded backplate boundary and any neighboring control.
    x1,x2=x1+(x2-x1)//4,x2-(x2-x1)//4
    y1,y2=y1+(y2-y1)//4,y2-(y2-y1)//4
    def ch(v):
        v/=255
        return v/12.92 if v<=.04045 else ((v+.055)/1.055)**2.4
    lut=tuple(ch(i) for i in range(256))
    levels=[]
    for y in range(y1,y2):
        for x in range(x1,x2):
            at=header+(y*w+x)*4
            r,g,b=raw[at:at+3]
            if fmt==5: r,b=b,r
            levels.append(.2126*lut[r]+.7152*lut[g]+.0722*lut[b])
    levels.sort()
    if not levels: return False
    background=levels[len(levels)//5]
    # At least one fifth of the actual icon's center must provide dark fill;
    # a few compression/anti-alias pixels alone do not satisfy the gate.
    ink=sum(v>=.75 and (v+.05)/(background+.05)>=4.5 for v in levels)
    return background<=.18 and ink>=max(16,len(levels)//100)
