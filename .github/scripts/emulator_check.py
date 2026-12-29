#!/usr/bin/env python3
"""Uses the shrunk release build on an emulator: channel lists by every way in, and what is said when a channel is off air.

A small server on this machine plays the internet, with a real live stream made by ffmpeg, so the result does not
depend on which stations are on air today. The public list is opened as well, because its size matters.
"""
import http.server
import os
import re
import struct
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request

from emulator import (CheckFailed, adb, alive, back, install, launch, nodes, ok, run, screenshot, see, shell, tap, texts, tree, wait_for)

PACKAGE = "com.aidx.app"
BIG = "https://iptv-org.github.io/iptv/index.m3u"
PUBLIC = "https://raw.githubusercontent.com/Free-TV/IPTV/master/playlist.m3u8"
FOLDER = tempfile.mkdtemp()
PORT = 8765
AT = f"http://10.0.2.2:{PORT}"
LIST = f"""#EXTM3U x-tvg-url="{AT}/guide.xml.gz"
#EXTINF:-1 tvg-logo="{AT}/a.png" group-title="Testland",Live One
{AT}/live.m3u8
#EXTINF:-1 group-title="Testland",Gone Two
{AT}/gone.m3u8
#EXTINF:-1 group-title="Testland",Hidden Three
{AT}/stream.php?ch=3
#EXTINF:-1 group-title="Testland",Closed Four
{AT}/closed.m3u8
#EXTINF:-1 group-title="Testland",Page Five
{AT}/page
#EXTINF:-1 group-title="Testland",Tube Six
https://www.youtube.com/@example/live
#EXTINF:-1 group-title="Farland;Other" http-referrer="http://site.example/tv" http-user-agent="Testplayer/9 (a; b)",Guarded Nine
{AT}/guarded/live.m3u8
#EXTINF:-1 group-title="Farland",Dead Seven
http://10.0.2.2:9/dead.m3u8
#EXTINF:-1 group-title="Farland",Empty Eight
[NO PUBLIC STREAM]
"""


class Internet(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    asked = []

    def log_message(self, *args):
        pass

    def do_GET(self):
        path = self.path.split("?")[0]
        Internet.asked.append(path)
        status, kind, body, extra = 404, "text/plain", b"not here", {}
        if path in ("/tv.m3u8", "/shared.m3u8", "/viewed.m3u8"):
            status, kind, body = 200, "text/plain; charset=utf-8", LIST.encode()
        elif path == "/slow.m3u8":
            time.sleep(12)  # a busy emulator takes long to show anything
            status, body = 200, LIST.encode()
        elif path == "/a.png":
            status, kind = 200, "image/png"
            with open(os.path.join(FOLDER, "a.png"), "rb") as f:
                body = f.read()
        elif path == "/closed.m3u8":
            status, body = 403, b"no"
        elif path == "/page":
            status, kind, body = 200, "text/html", b"<!DOCTYPE html><html><body>watch us</body></html>"
        else:
            name = "live.m3u8" if path == "/stream.php" else os.path.basename(path)
            file = os.path.join(FOLDER, name)
            asked_well = self.headers.get("Referer") == "http://site.example/tv" and self.headers.get("User-Agent") == "Testplayer/9 (a; b)"
            if path.startswith("/guarded/") and not asked_well:
                status, body = 403, b"wrong player"
            elif name.startswith("live") and os.path.isfile(file):
                status, kind = 200, "application/vnd.apple.mpegurl" if name.endswith("m3u8") else "video/mp2t"
                with open(file, "rb") as f:
                    body = f.read()
                if path.startswith("/late/") and name.endswith("m3u8") and Internet.asked.count(path) == 2:
                    time.sleep(6)
        self.send_response(status)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def broadcast():
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=s=400x200", "-frames:v", "1", os.path.join(FOLDER, "a.png")], check=True)
    threading.Thread(target=http.server.ThreadingHTTPServer(("0.0.0.0", PORT), Internet).serve_forever, daemon=True).start()
    subprocess.Popen(["ffmpeg", "-v", "error", "-re", "-f", "lavfi", "-i", "testsrc2=s=640x360:r=25", "-f", "lavfi", "-i", "sine=f=440:r=48000",
                      "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-g", "50", "-c:a", "aac", "-f", "hls", "-hls_time", "2", "-hls_list_size", "6",
                      "-hls_flags", "delete_segments", os.path.join(FOLDER, "live.m3u8")], stdin=subprocess.DEVNULL)
    wait_for("the test station is on air", lambda: os.path.isfile(os.path.join(FOLDER, "live.m3u8")), 40)


def session():
    """What AIDX last told Android about its playback: 3 plays, 6 loads, 7 failed."""
    said = shell("logcat -d -s MediaSessionService | grep 'onSessionPlaybackStateChanged: record=com.aidx.app' | tail -1", check=False)
    m = re.search(r"state=\w*\(?(\d+)\)?, position=(-?\d+)", said)
    return (int(m.group(1)), int(m.group(2))) if m else (0, 0)


def plays(what, timeout=40):
    time.sleep(1.5)  # so that the channel before it no longer counts
    wait_for(f"{what} plays", lambda: session()[0] == 3, timeout)
    a = pictures()
    time.sleep(3)
    if session()[0] != 3:
        raise CheckFailed(f"{what} stopped again")
    print("       video decoder:", a)


def pictures():
    return shell("logcat -d -s AIDX-player | grep 'video decoder' | tail -1", check=False).strip()


def pick(name):
    """Taps an entry of the list, scrolling to it when it is further down."""
    for _ in range(6):
        for text, x, y in nodes():
            if text == name and 900 < y < 2050:
                shell(f"input tap {x} {y}")
                ok(f"picked {name}")
                return time.sleep(1.2)
        shell("input swipe 540 1700 540 1100 400")
        time.sleep(0.8)
    raise CheckFailed(f"{name} is not in the list: {texts()}")


def to_top():
    for _ in range(3):
        shell("input swipe 540 1100 540 1900 100")
    time.sleep(1)


def open_link(url):
    tap("Link")
    for _ in range(3):
        shell(f"input text '{url}'")
        time.sleep(1)
        typed = [t for t in texts() if t.startswith("http") or url.endswith(t[-8:])]
        if url in typed:
            return tap("Play")
        print("       a busy emulator lost letters:", typed)
        shell("input keycombination 113 29; input keyevent 67")  # select all, delete
    raise CheckFailed("the address could not be typed")


def start():
    """The first page, without access to the phone's videos"""
    for name in ("POST_NOTIFICATIONS", "ACCESS_LOCAL_NETWORK"):  # the test station stands for the internet, but has a home address
        shell(f"pm grant {PACKAGE} android.permission.{name}", check=False)
    launch(PACKAGE, ".MainActivity")
    see("Link", 60)


def public_list():
    """The public list by its link"""
    began = time.time()
    open_link(PUBLIC)
    see("Kanali 7", 60)
    print(f"       shown after {time.time() - began:.1f} s")
    see("Albania")
    time.sleep(6)
    screenshot("public-cards")
    count = wait_for("the number of entries", lambda: [t for t in texts() if re.match(r"Search \d+ entries", t)], 20)[0]
    if int(count.split()[1]) < 1500:
        raise CheckFailed(count)
    print("      ", count, "in", [t for t in texts() if re.search(r"  \d+$", t)][:4])
    shell(f"dumpsys gfxinfo {PACKAGE} reset", check=False)
    for _ in range(12):
        shell("input swipe 540 1700 540 500 120")
    frames = shell(f"dumpsys gfxinfo {PACKAGE} | grep -E 'Total frames|Janky frames:|90th'", check=False)
    print("       scrolling:", " ".join(frames.split()))


def rotation_lock():
    """The screen turns with the phone although Android's rotation is locked"""
    shell("settings put system accelerometer_rotation 0; settings put system user_rotation 0")
    def wide():
        w, h = struct.unpack(">II", adb("exec-out", "screencap", "-p", binary=True)[16:24])
        return w > h
    for place in ("the lists", "the player"):
        if place == "the player":
            tap("Live One")
            plays("Live One")
        adb("emu", "sensor", "set", "acceleration", "9.81:0:0")
        wait_for(f"{place} turned sideways", wide, 20)
        screenshot("wide-" + place.split()[1])
        adb("emu", "sensor", "set", "acceleration", "0:9.81:0")
        wait_for(f"{place} turned back", lambda: not wide(), 20)
    back()


def switch(label):
    """Where the switch beside a text is, and whether it is on."""
    found = [(n.get("text"), n.get("checkable"), n.get("checked") == "true", [int(x) for x in re.findall(r"-?\d+", n.get("bounds"))]) for n in tree().iter("node")]
    text = [b for t, _, _, b in found if t == label]
    if not text:
        raise CheckFailed(f"no {label!r}: {[f[0] for f in found if f[0]]}")
    near = min((f for f in found if f[1] == "true"), key=lambda f: abs(f[3][1] + f[3][3] - text[0][1] - text[0][3]))
    return (near[3][0] + near[3][2]) // 2, (near[3][1] + near[3][3]) // 2, near[2]


def choices_stay():
    """A switch for the picture stays on for the next video, also after AIDX was closed"""
    def picture():
        shell("cmd media_session dispatch pause")
        time.sleep(1)
        for _ in range(5):  # the buttons hide after a few seconds
            button = next((n for n in nodes() if n[0] == "All options"), None)
            shell(f"input tap {button[1]} {button[2]}" if button else "input tap 540 1500")
            if button:
                break
        time.sleep(1.2)
        tap("Picture")
        return wait_for("the picture menu", lambda: switch("Repair faded colours"), 15)
    tap("Live One")
    plays("Live One")
    x, y, on = picture()
    if on:
        raise CheckFailed("it was on before anyone touched it")
    shell(f"input tap {x} {y}")
    time.sleep(1)
    back()
    back()
    pick("Guarded Nine")
    plays("the next channel")
    if not picture()[2]:
        raise CheckFailed("the next video forgot it")
    ok("still on for the next video")
    screenshot("kept")
    shell(f"am force-stop {PACKAGE}")
    launch(PACKAGE, ".MainActivity")
    tap("tv")
    tap("Show large")
    tap("Live One")
    plays("Live One after a restart")
    x, y, on = picture()
    if not on:
        raise CheckFailed("forgotten after a restart")
    shell(f"input tap {x} {y}")
    back()
    back()


def big_list():
    """A list with more than ten thousand channels"""
    began = time.time()
    open_link(BIG)
    count = wait_for("the number of entries", lambda: [t for t in texts() if re.match(r"Search \d{4,} entries", t)], 90)[0]
    print(f"       {count} after {time.time() - began:.1f} s")
    print("      ", [t for t in texts() if re.search(r"  \d+$", t)][:6])
    screenshot("big")
    shell(f"am force-stop {PACKAGE}")
    print("      ", " ".join(shell(f"am start -W -n {PACKAGE}/.MainActivity | grep -E 'TotalTime|LaunchState'").split()))
    tap("iptv")
    wait_for("the list is still there after a restart", lambda: any(re.match(r"Search \d{4,} entries", t) for t in texts()), 30)
    tap("iptv")


def search_and_groups():
    """Search, and one group"""
    for _ in range(14):
        shell("input swipe 540 500 540 1900 80")
    tap("Search", exact=False)
    shell("input text 'finland yle'")
    time.sleep(2)
    see("Yle")
    if any("Kanali 7" in t for t in texts()):
        raise CheckFailed("the search shows everything")
    tap("Clear search")
    back()
    tap("Albania  ", exact=False)
    time.sleep(1)
    if not any(re.match(r"Search \d\d entries", t) for t in texts()):
        raise CheckFailed(f"one group is not shown alone: {texts()[:12]}")


def same_link_again():
    """The same link again renews the list instead of adding a second one"""
    open_link(PUBLIC)
    time.sleep(8)
    if "IPTV 2" in texts():
        raise CheckFailed("a second list")
    tap("IPTV")
    if texts().count("IPTV") != 1:
        raise CheckFailed(f"lists: {texts()}")
    ok("one list called IPTV")


def loading_and_errors():
    """A slow list shows that it loads, a missing one says why"""
    open_link(f"{AT}/slow.m3u8")
    see("Opening the list", 11)
    see("Live One", 20)
    open_link(f"{AT}/tv.m3u8")
    see("tv")
    open_link(f"{AT}/nothing.m3u8")
    see("Nothing is at this address any more (404)")
    tap("Close")


def channels():
    """Channels: live, off air, HLS without saying so, closed, a web page, YouTube"""
    wait_for("the logo was asked for", lambda: "/a.png" in Internet.asked, 15)
    screenshot("cards")
    tap("Show large")
    tap("Live One")
    plays("Live One")
    screenshot("live")
    shell("cmd media_session dispatch next")
    see("Off air", 20)
    screenshot("offair")
    tap("Next")
    plays("Hidden Three")
    shell("cmd media_session dispatch next")
    see("some countries only", 20)
    tap("Next")
    see("may be a web page", 25)
    back()
    pick("Tube Six")
    see("This entry is a YouTube page")
    screenshot("tube")
    tap("Close")
    pick("Guarded Nine")
    plays("a channel that wants to know who asks")
    back()
    pick("Dead Seven")
    see("Nothing answers", 40)
    back()
    see("Did not play last time")
    to_top()


def pause_for_long():
    """Paused for longer than the server remembers"""
    tap("Live One")
    plays("Live One")
    shell("cmd media_session dispatch pause")
    time.sleep(25)
    shell("cmd media_session dispatch play")
    plays("Live One after the pause")
    back()


def leave_while_it_loads():
    """Left while it still loads, it goes on and plays"""
    shell(f"am force-stop {PACKAGE}")
    shell(f"am start -W -a android.intent.action.VIEW -t application/x-mpegurl -d {AT}/late/live.m3u8 -p {PACKAGE}")
    wait_for("it loads", lambda: session()[0] == 6, 15, every=0.3)
    shell("input keyevent KEYCODE_HOME")
    wait_for("it plays although it was left", lambda: session()[0] == 3, 60)
    time.sleep(4)
    if session()[0] not in (3, 6):
        raise CheckFailed("it stopped in the background")
    alive(PACKAGE)
    screenshot("left")


def from_other_apps():
    """Shared by another app, and opened by another app"""
    shell(f"am force-stop {PACKAGE}")
    shell(f"am start -W -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT 'Look: {AT}/shared.m3u8' -n {PACKAGE}/.PlayerActivity")
    see("Live One", 25)
    see("shared")
    shell(f"am force-stop {PACKAGE}")
    shell(f"am start -W -a android.intent.action.VIEW -t application/x-mpegurl -d {AT}/viewed.m3u8 -p {PACKAGE}")
    see("Live One", 25)
    see("viewed")
    shell(f"am start -W -a android.intent.action.VIEW -t application/x-mpegurl -d {AT}/live.m3u8 -p {PACKAGE}")
    plays("a single stream from another app")
    back()


def from_a_file():
    """A list saved on the phone"""
    path = os.path.join(FOLDER, "saved.m3u8")
    with open(path, "w") as f:
        f.write(LIST)
    adb("push", path, "/sdcard/Download/saved.m3u8")
    shell("content call --uri content://media --method scan_file --arg /sdcard/Download/saved.m3u8", check=False)
    shell(f"am force-stop {PACKAGE}")
    launch(PACKAGE, ".MainActivity")
    tap("File")
    time.sleep(3)
    if not any("saved.m3u8" in t for t in texts()):
        tap("Show roots")
        tap("Downloads")  # the folder; further down is the app of the same name
    tap("saved.m3u8", exact=False)
    if "Open with" in texts():  # this was Android's Files app, which asks
        tap("AIDX")
        if "Just once" in texts():
            tap("Just once")
    see("Live One", 20)
    screenshot("file")


PARTS = {
    "player": [start, loading_and_errors, channels, pause_for_long],
    "choices": [start, loading_and_errors, rotation_lock, choices_stay, from_other_apps, from_a_file, leave_while_it_loads],
    "public": [start, public_list, search_and_groups, same_link_again, big_list],
}

if __name__ == "__main__":
    part = PARTS[sys.argv[2]]
    if part is PARTS["public"]:
        for address in (PUBLIC, BIG):
            try:
                urllib.request.urlopen(address, timeout=30).read(1000)
            except OSError as error:  # says nothing about the app
                print(f"{address} cannot be reached from here ({error}), so this part is left out")
                raise SystemExit(0)
    install(sys.argv[1], PACKAGE)
    adb("logcat", "-G", "16M", check=False)
    broadcast()
    run(PACKAGE, part)
