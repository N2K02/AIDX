import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

import emulator_check as check
from emulator import CheckFailed
from playback_probe import SessionState, current_sessions, check_continuity, link_field, named_toggle


class PlaybackProbeTest(unittest.TestCase):
    def state(self, state, ms, record="com.aidx.app/androidx.media3.session.id./2"):
        return SessionState(record, state, ms)

    def test_observed_short_buffer_recovered(self):
        logs = "\n".join(
            f"MediaSessionService: onSessionPlaybackStateChanged: record=com.aidx.app/androidx.media3.session.id./2 (userId=0) playbackState=PlaybackState {{state={name}({state}), position=-1, updated={stamp}, actions=1}}"
            for name, state, stamp in [
                ("PLAYING", 3, 140971), ("PLAYING", 3, 144459), ("BUFFERING", 6, 144544),
                ("BUFFERING", 6, 144555), ("PLAYING", 3, 144805), ("PLAYING", 3, 144809)])
        events = current_sessions(logs)
        self.assertEqual(6, len(events))
        self.assertFalse(check_continuity(events[0], events[:-2]))
        self.assertTrue(check_continuity(events[0], events))

    def test_stopped_paused_error_and_prolonged_or_repeated_buffers_fail(self):
        first = self.state(3, 10)
        for trace in (
            [self.state(1, 11)], [self.state(2, 11)], [self.state(7, 11)],
            [self.state(6, 11), self.state(3, 1012)],
            [self.state(6, 11), self.state(6, 1012)],
            [self.state(6, 11), self.state(3, 611), self.state(6, 612), self.state(3, 1013)],
            [self.state(3, 11, "com.aidx.app/new/3")],
        ):
            with self.subTest(trace=trace), self.assertRaises(AssertionError):
                check_continuity(first, [first] + trace)
        self.assertFalse(check_continuity(first, [first, self.state(6, 11)]))
        with self.assertRaises(AssertionError):
            check_continuity(first, [self.state(3, 11)])

    def test_link_only_real_visible_enabled_field(self):
        home = ET.fromstring('<hierarchy><node text="Link"/><node class="android.widget.EditText" enabled="true" focused="true" bounds="[0,0][20,20]"/></hierarchy>')
        self.assertIsNone(link_field(home))
        dialog = ET.fromstring('<hierarchy><node text="Open link"/><node class="android.widget.EditText" enabled="true" focused="false" bounds="[10,20][90,80]" text="https://example.invalid"/></hierarchy>')
        self.assertEqual((50, 50, "https://example.invalid"), link_field(dialog))
        self.assertIsNone(link_field(dialog, focused_only=True))
        dialog[1].set("focused", "true")
        self.assertEqual((50, 50, "https://example.invalid"), link_field(dialog, focused_only=True))
        dialog[1].set("enabled", "false")
        self.assertIsNone(link_field(dialog))

    def test_named_toggle_supports_merged_and_child_semantics(self):
        for label in ('text="Experimental updates&#10;Include signed preview builds."', 'content-desc="Experimental updates, Include signed preview builds."'):
            root = ET.fromstring(f'<hierarchy><node {label} checkable="true" enabled="true" checked="true" bounds="[10,20][90,80]"/></hierarchy>')
            self.assertEqual((50, 50, True), named_toggle(root, "Experimental updates"))
        child = ET.fromstring('<hierarchy><node checkable="true" enabled="true" checked="false" bounds="[10,20][90,80]"><node text="Experimental updates"/></node></hierarchy>')
        self.assertEqual((50, 50, False), named_toggle(child, "Experimental updates"))
        self.assertIsNone(named_toggle(child, "Different updates"))
        child[0].set("enabled", "false")
        self.assertIsNone(named_toggle(child, "Experimental updates"))

    def test_open_link_retries_missed_tap_and_types_only_into_focused_field(self):
        state = {"taps": 0, "dialog": False, "focused": False, "text": ""}
        url = "https://example.invalid/list.m3u8"
        taps = []
        commands = []
        def tree():
            if not state["dialog"]:
                return ET.fromstring('<hierarchy><node text="Link"/></hierarchy>')
            return ET.fromstring('<hierarchy><node text="Open link"/><node class="android.widget.EditText" enabled="true" focused="' +
                str(state["focused"]).lower() + '" bounds="[10,20][90,80]" text="' + state["text"] + '"/></hierarchy>')
        def tap(label):
            taps.append(label)
            if label == "Link":
                state["taps"] += 1
                state["dialog"] = state["taps"] == 2
            elif label == "Play":
                self.assertEqual(url, state["text"])
        def shell(command):
            commands.append(command)
            if command.startswith("input tap"):
                self.assertTrue(state["dialog"])
                state["focused"] = True
            elif command.startswith("input text"):
                self.assertTrue(state["focused"])
                state["text"] = url
        def wait_for(what, probe, timeout=30, every=1):
            result = probe()
            if not result:
                raise CheckFailed(what)
            return result
        with patch.multiple(check, tree=tree, tap=tap, shell=shell, texts=lambda: ["Link"], wait_for=wait_for), patch.object(check.time, "sleep"):
            check.open_link(url)
        self.assertEqual(["Link", "Link", "Play"], taps)
        self.assertEqual(["input tap 50 50", f"input text {url}"], commands)



if __name__ == "__main__":
    unittest.main()
