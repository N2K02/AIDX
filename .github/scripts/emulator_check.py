#!/usr/bin/env python3
"""Uses the shrunk release build on an emulator: channel lists by every way in, and what is said when a channel is off air.

A small server on this machine plays the internet, with a real live stream made by ffmpeg, so the result does not
depend on which stations are on air today. The public list is opened as well, because its size matters.
"""
import http.server
import json
import os
import re
import shlex
import struct
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request

from emulator import (OUT, CheckFailed, adb, alive, back, focused, install, launch, nodes, ok, run, screenshot, see, shell, tap, texts, tree, wait_for)
from reliability_contract import startup_ms, total_pss_kib, check_shell_layout, active_services, status_bar_contrast, bright_media_control_contrast
from playback_probe import current_sessions, check_continuity, link_field, named_toggle
from progressive_fixture import make_video, reply as progressive_reply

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
    progressive_requests = []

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
        elif path in ("/progressive.mp4", "/icy.mp4"):
            range_header=self.headers.get("Range")
            status, body, extra, interval = progressive_reply(os.path.join(FOLDER,"progressive.mp4"),range_header)
            kind="video/mp4"
            if path=="/icy.mp4":
                extra["icy-name"]="Synthetic ordinary fallback"
            Internet.progressive_requests.append((path,status,interval,self.headers.get("Icy-MetaData")=="1",bool(range_header and not range_header.endswith("-"))))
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
        for name,value in extra.items():
            self.send_header(name,value)
        self.end_headers()
        try:
            self.wfile.write(body)
        except (ConnectionResetError,BrokenPipeError):
            if path not in ("/progressive.mp4","/icy.mp4"):
                raise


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


def playback_states():
    # Ask for the current session's actual transitions, not just the single last
    # state. Android may report a resolved live-HLS buffer at exactly the old
    # three-second snapshot. Genuine pauses, stops and long stalls still fail.
    return current_sessions(shell("logcat -d -s MediaSessionService", check=False))


def plays(what, timeout=40):
    time.sleep(1.5)  # so that the channel before it no longer counts
    first = wait_for(f"{what} plays", lambda: next((e for e in playback_states()[-1:] if e.state == 3), None), timeout)
    a = pictures()
    time.sleep(3)
    def continuous():
        return check_continuity(first, playback_states())
    wait_for(f"{what} continues playing", continuous, 5, every=0.25)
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
    # Do not send keystrokes to whichever window happens to be in front. A
    # freshly booted emulator can lose the first hit while an inset changes.
    for attempt in range(3):
        if not link_field(tree()):
            tap("Link")
        try:
            field = wait_for("the Open link text field", lambda: link_field(tree()), 8, every=0.25)
        except CheckFailed:
            if "Link" not in texts() or attempt == 2:
                raise
            print("       Link tap did not open the dialog; retrying the visible Link button")
            continue
        shell(f"input tap {field[0]} {field[1]}")
        wait_for("the link field has focus", lambda: link_field(tree(), focused_only=True), 12, every=0.25)
        shell(f"input text {shlex.quote(url)}")
        time.sleep(1)
        typed = link_field(tree())
        if typed and typed[2] == url:
            return tap("Play")
        print("       a busy emulator lost letters:", typed[2] if typed else "dialog closed")
        if typed:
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
    tap("Playlists")
    tap("tv")
    tap("Show as grid")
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
    tap("Playlists")
    tap("iptv")
    wait_for("the list is still there after a restart", lambda: any(re.match(r"Search \d{4,} entries", t) for t in texts()), 30)
    tap("Videos")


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
    tap("Videos")
    tap("Playlists")
    if "IPTV 2" in texts() or texts().count("IPTV") != 1:
        raise CheckFailed(f"lists: {texts()}")
    back()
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


def check_transport_contrast():
    for _ in range(4):
        visible=list(tree().iter("node"))
        controls=[]
        for direction in ("Back ", "Forward "):
            node=next((n for n in visible if n.get("content-desc","").startswith(direction)
                       and n.get("content-desc","").endswith("seconds")),None)
            if node is not None:
                controls.append(tuple(map(int,re.findall(r"\d+",node.get("bounds")))))
        if len(controls)==2:
            raw=adb("exec-out","screencap",binary=True)
            if all(bright_media_control_contrast(raw,bounds) for bounds in controls):
                screenshot("live-transport-contrast")
                return
        # Existing safe video tap reveals transient controls, without changing play state.
        shell("input tap 540 1500")
        time.sleep(0.3)
    screenshot("live-transport-contrast-failure")
    raise CheckFailed("White secondary transport icons need accessible dark backplates on bright synthetic video")


def channels():
    """Channels: live, off air, HLS without saying so, closed, a web page, YouTube"""
    wait_for("the logo was asked for", lambda: "/a.png" in Internet.asked, 15)
    screenshot("cards")
    tap("Show as grid")
    tap("Live One")
    plays("Live One")
    screenshot("live")
    check_transport_contrast()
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
        f.write(LIST + ("\n# synthetic ignored padding" * 170) + "\n")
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
    wait_for("Rust playlist index in signed local file path", lambda: "structural index native=true" in shell("logcat -d -s AIDX-list", check=False), 20)
    screenshot("file")


def open_settings_menu():
    def on_menu():
        visible = texts()
        return (visible.count("Settings") >= 2 and "AIDX" in visible
                and any(text in ("Player", "Library & access", "App")
                        or text.startswith(("Brain", "Playback", "About & updates", "Streaming & downloads"))
                        for text in visible))
    def opened():
        if on_menu():
            return True
        tap("Settings", last=True)
        return on_menu()
    wait_for("real Settings menu opened", opened, 40)



def shared_updates_page():
    """Real shrunk About & updates page exposes installed build and channel controls."""
    open_settings_menu()
    scroll_settings("About & updates")
    tap("About & updates", exact=False)
    see("Installed")
    seen = shell(f"dumpsys package {PACKAGE} | grep 'versionCode=' | head -1")
    version = re.search(r"versionCode=(\d+)", seen)
    if not version:
        raise CheckFailed("installed versionCode unavailable")
    see(f"(build {version.group(1)})")
    def channel():
        return named_toggle(tree(), "Experimental updates")
    def is_enabled(expected):
        current = channel()
        return current is not None and current[2] == expected
    for _ in range(4):
        if channel():
            break
        shell("input swipe 540 1700 540 800 300")
        time.sleep(0.8)
    x, y, initial = wait_for("experimental channel switch rendered", channel, 20)
    try:
        shell(f"input tap {x} {y}")
        wait_for("experimental channel changed", lambda: is_enabled(not initial), 20)
        screenshot("shared-updater")
    finally:
        current = wait_for("channel switch still present", channel, 20)
        if current[2] != initial:
            shell(f"input tap {current[0]} {current[1]}")
            wait_for("original experimental channel restored", lambda: is_enabled(initial), 20)
    # Require an actual native metadata scan if the real product feed is reachable;
    # the independent signed shared library fixture exercises object+array and fallback.
    # No real APK download/install is triggered here.
    logs = shell("logcat -d -s N2K02Updater:I", check=False)
    native = "Rust metadata object scan active" in logs or "Rust metadata array scan active" in logs
    with open(os.path.join(OUT, "updater-native-metadata.json"), "w") as output:
        json.dump({"actual_native_metadata_scan": native}, output)
    print("Actual public updater native metadata scan: " + str(native), flush=True)
    back()
    tap("Home", last=True)
    see("Link")



from neutral_palette import assert_neutral_dark, verify_palette_fixture
from update_hero_contract import assert_neutral_update_hero, self_test as verify_update_hero_fixture

def check_status_bar(dark):
    wait_for("visible clock contrast in system " + ("dark" if dark else "light"),
             lambda: status_bar_contrast(adb("exec-out", "screencap", binary=True), dark), 20)


def scroll_settings(label):
    for first, last in ((1750, 650), (650, 1750)):
        for _ in range(7):
            if any(text == label or text.startswith(label + ",") or text.startswith(label + "\n")
                   for text in texts()):
                return
            shell(f"input swipe 540 {first} 540 {last} 300")
            time.sleep(.8)
    raise CheckFailed("Missing grouped Settings item: " + label)


def legacy_theme_backup():
    """A real old backup can restore other preferences but cannot re-enable its old dark override."""
    shell("cmd uimode night no")
    time.sleep(2)
    open_settings_menu()
    scroll_settings("Playback")
    tap("Playback", exact=False)
    before = wait_for("labelled grouped Play next switch", lambda: named_toggle(tree(), "Play next"), 20)
    initial = before[2]
    back()
    scroll_settings("Backup & permissions")
    tap("Backup & permissions", exact=False)
    see("Permissions")
    if any(text in ("Look", "Light", "Dark", "Like the phone") for text in texts()):
        raise CheckFailed("Retired app theme selector still visible")
    screenshot("grouped-backup-permissions")
    name = "legacy-theme-fixture.txt"
    path = os.path.join(FOLDER, name)
    with open(path, "w") as output:
        output.write("AIDX backup 1\naidx_settings\tshade\ts\tDARK\naidx_settings\tautoNext\tb\t" + str(not initial).lower() + "\n")
    adb("push", path, "/sdcard/Download/" + name)
    shell("content call --uri content://media --method scan_file --arg /sdcard/Download/" + name, check=False)
    tap("Restore", exact=False)
    if not any(name in text for text in texts()):
        tap("Show roots")
        tap("Downloads")
    tap(name, exact=False)
    see("Backup & permissions")
    check_status_bar(False)  # old DARK entry must not affect the system-light app
    back()
    open_settings_menu()
    scroll_settings("Playback")
    tap("Playback", exact=False)
    def changed():
        current = named_toggle(tree(), "Play next")
        return current if current and current[2] != initial else None
    current = wait_for("other old backup preference restored", changed, 20)
    shell(f"input tap {current[0]} {current[1]}")
    wait_for("original Play next restored via real grouped toggle",
             lambda: (control := named_toggle(tree(), "Play next")) and control[2] == initial, 20)
    screenshot("grouped-playback-toggle")
    tap("Home", last=True)


def reliability():
    """Rendered layout, measured synthetic playback and explicit Quit while music is playing"""
    baseline = {
        "model": shell("getprop ro.product.model").strip(),
        "api": shell("getprop ro.build.version.sdk").strip(),
        "abi": shell("getprop ro.product.cpu.abi").strip(),
        "environment": "CI emulator; synthetic HLS test pattern and tone. Not a Pixel battery benchmark.",
        "cold_start_ms": [],
        "idle_pss_kib": [],
    }

    def measure_pss():
        return total_pss_kib(shell(f"dumpsys meminfo {PACKAGE}"))

    def frame(title, name):
        def layout():
            png = adb("exec-out", "screencap", "-p", binary=True)
            w, h = struct.unpack(">II", png[16:24])
            try:
                check_shell_layout(nodes(), w, h, title)
            except AssertionError as failure:
                raise CheckFailed(str(failure)) from failure
            return True
        wait_for(f"{title}: header and navigation", layout, 30)
        screenshot(name)

    for _ in range(3):
        shell(f"am force-stop {PACKAGE}")
        baseline["cold_start_ms"].append(startup_ms(shell(f"am start -W -n {PACKAGE}/.MainActivity")))
        see("Link")
        baseline["idle_pss_kib"].append(measure_pss())
    frame("Home", "reliability-home")
    tap("Settings", last=True)
    frame("Settings", "reliability-settings")
    tap("Playback", exact=False)
    frame("Playback", "reliability-playback-settings")
    back()
    legacy_theme_backup()
    # CI has a disposable fresh device; restore its settings after the layout check.
    font = shell("settings get system font_scale").strip()
    try:
        shell("cmd uimode night yes; settings put system font_scale 1.3")
        time.sleep(3)
        tap("Home", last=True)
        frame("Home", "reliability-home-dark-large")
        check_status_bar(True)
        tap("Settings", last=True)
        frame("Settings", "reliability-settings-dark-large")
        check_status_bar(True)
        verify_palette_fixture()
        assert_neutral_dark(adb("exec-out", "screencap", binary=True))
        verify_update_hero_fixture()
        scroll_settings("About & updates")
        tap("About & updates", exact=False)
        see("Installed")
        wait_for("update status hero painted", lambda: any(n.get("text") in (
            "Check for updates", "Checking for updates", "You're up to date",
            "New update available", "Update needs attention") for n in tree().iter("node")), 20)
        time.sleep(2)
        assert_neutral_update_hero(adb("exec-out", "screencap", binary=True), list(tree().iter("node")))
        screenshot("shared-updater-dark-large")
        back()
        tap("Playback", exact=False)
        frame("Playback", "reliability-playback-dark-large")
        shell("cmd uimode night no")
        time.sleep(3)
        check_status_bar(False)
        frame("Playback", "reliability-playback-light-large")
    finally:
        if re.fullmatch(r"[0-9.]+", font):
            shell(f"settings put system font_scale {font}")
        else:
            shell("settings delete system font_scale")
        shell("cmd uimode night auto")
    tap("Home", last=True)
    began = time.monotonic()
    shell(f"am start -W -a android.intent.action.VIEW -d {AT}/live.m3u8 -n {PACKAGE}/.PlayerActivity")
    wait_for("synthetic stream is playing", lambda: session()[0] == 3, 40, every=0.3)
    baseline["observed_start_to_playing_ms"] = round((time.monotonic() - began) * 1000)
    wait_for("video decoder used", pictures, 30)
    plays("synthetic video")
    wait_for("actual Rust learner parity on the minified release",
             lambda: all(marker in shell("logcat -d -s AIDX-AI", check=False) for marker in ("RUST_LEARNER_PARITY_OK", "RUST_INTRO_MATCH_PARITY_OK", "RUST_SUBTITLE_UTF8_PARITY_OK", "RUST_PLAYLIST_INDEX_PARITY_OK", "RUST_SCENE_ANALYSIS_PARITY_OK", "RUST_LOCAL_MEDIA_DOMAIN_OK")), 30)
    baseline["decoder_log"] = pictures()
    baseline["playing_pss_kib"] = measure_pss()
    screenshot("reliability-player")
    with open(os.path.join(OUT, "performance-baseline.json"), "w") as output:
        json.dump(baseline, output, indent=2)
    print(json.dumps(baseline, indent=2), flush=True)
    back()
    wait_for("player service removed", lambda: "PlaybackService" not in active_services(shell(f"dumpsys activity services {PACKAGE}"), PACKAGE), 30)

    # The player's actual public intent handles soundOnly, then Back keeps the owner on
    # its Now Playing bar. Do not force-stop the app during this exercise.
    # Do not accept a stale PLAYING event from the previous video.
    requests = len(Internet.asked)
    shell(f"am start -W -a android.intent.action.VIEW -d {AT}/live.m3u8 --ez soundOnly true -n {PACKAGE}/.PlayerActivity")
    wait_for("new HLS requests for sound-only", lambda: len(Internet.asked) > requests, 30)
    plays("sound-only stream")
    back()
    see("Stop the music")
    wait_for("real playback service present", lambda: "PlaybackService" in active_services(shell(f"dumpsys activity services {PACKAGE}"), PACKAGE), 30)
    tap("Quit", last=True)
    wait_for("Quit leaves app", lambda: not focused(PACKAGE), 30)
    def stopped():
        return not focused(PACKAGE) and not active_services(shell(f"dumpsys activity services {PACKAGE}"), PACKAGE)
    wait_for("playback and music services removed", stopped, 30)
    time.sleep(1)  # permit cancellation of the last in-flight HTTP request
    requests = len(Internet.asked)
    for _ in range(6):
        time.sleep(1)
        if len(Internet.asked) != requests:
            raise CheckFailed("Quit left a synthetic stream request running")
        if not stopped():
            raise CheckFailed("Quit restarted the app or a playback service")
    launch(PACKAGE, ".MainActivity")  # explicit new user action only
    see("Link")
    if "Stop the music" in texts() or active_services(shell(f"dumpsys activity services {PACKAGE}"), PACKAGE):
        raise CheckFailed("Quit left playback alive after a deliberate reopen")


def progressive_rust_route():
    """Real minified app UI and ordinary progressive HTTP range path, native ARNE self-check."""
    open_settings_menu()
    for _ in range(5):
        if any("Streaming & downloads" in label for label in texts()):
            break
        shell("input swipe 540 1750 540 650 300")
        time.sleep(0.8)
    tap("Streaming & downloads", exact=False)
    see("Playback network")
    see("Wi-Fi + mobile boost")
    see("while the player is visible")
    screenshot("shared-route-policy")
    back()
    tap("Home", last=True)
    make_video(os.path.join(FOLDER,"progressive.mp4"))
    before=len(Internet.progressive_requests)
    shell(f"am start -W -a android.intent.action.VIEW -d {AT}/progressive.mp4 -n {PACKAGE}/.PlayerActivity")
    wait_for("actual finite 206 requests beyond probe preserving Media3 Icy-MetaData negotiation",
             lambda: any(path=="/progressive.mp4" and status==206 and interval and interval[1]-interval[0]+1>=32768 and icy and bounded
                         for path,status,interval,icy,bounded in Internet.progressive_requests[before:]),30)
    wait_for("native shared adaptive selector safe-default decision in R8 app",
             lambda: "event=SELECTOR_SELF_CHECK purpose=PLAYBACK reason=NONE value=1" in shell("logcat -d -s AIDX-ARNE",check=False),30)
    plays("synthetic progressive video")
    # Loopback HTTP must stay ordinary DEFAULT; it is not proof of real Wi-Fi/cellular traffic.
    log=shell("logcat -d -s AIDX-ARNE",check=False)
    if "event=sample route=DEFAULT purpose=PLAYBACK" not in log:
        raise CheckFailed("ordinary progressive route not reported")
    if re.search(r"route=(?:WIFI|MOBILE) purpose=PLAYBACK",log):
        raise CheckFailed("synthetic local HTTP unexpectedly entered alternate route")
    screenshot("shared-route-progressive")
    previous_session = playback_states()[-1].record
    # Regression: no fixed sleep for old Activity destruction. A new intent
    # must acquire a new unique MediaSession even while the old screen exits.
    shell("input keyevent KEYCODE_BACK")
    # In a finite-looking 206 response even a single ICY field means the
    # optimizer cannot assume byte representation. Preserve ordinary playback.
    before=len(Internet.progressive_requests)
    shell(f"am start -W -a android.intent.action.VIEW -d {AT}/icy.mp4 -n {PACKAGE}/.PlayerActivity")
    def icy_requests():
        return [row for row in Internet.progressive_requests[before:] if row[0]=="/icy.mp4"]
    wait_for("ICY response probe plus ordinary playback request",
             lambda: any(status==206 and interval==(0,1) and icy for _,status,interval,icy,_ in icy_requests()) and
                     any(status==200 or interval and not bounded for _,status,interval,_,bounded in icy_requests()),30)
    plays("synthetic ICY response ordinary fallback")
    if playback_states()[-1].record == previous_session:
        raise CheckFailed("Rapid reopen reused the old playback session")
    ok("rapid local progressive-to-ICY reopen owns a new playback session")
    if any(interval and interval[1]-interval[0]+1>2 and bounded for _,_,interval,_,bounded in icy_requests()):
        raise CheckFailed("ICY response entered optimized finite ranges")
    screenshot("shared-route-icy-fallback")
    back()


PARTS = {
    "reliability": [start, shared_updates_page, reliability, progressive_rust_route],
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
