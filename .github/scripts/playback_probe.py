"""Small test contracts for real Android session and link-dialog observations."""
from dataclasses import dataclass
import re


@dataclass(frozen=True)
class SessionState:
    record: str
    state: int
    updated_ms: int


def current_sessions(log):
    pattern = r"onSessionPlaybackStateChanged: record=(com\.aidx\.app/\S+) \(userId=\d+\).*?state=\w+\((\d+)\),.*?updated=(\d+)"
    return [SessionState(record, int(state), int(updated))
            for record, state, updated in re.findall(pattern, log)]


def check_continuity(first, events, buffer_limit_ms=1000):
    """Require the same live session to play, allowing only brief resolved buffering.

    A single BUFFERING snapshot is not playback termination. Use Android's
    timestamped transition history, so a pause/error or prolonged buffer cannot
    be hidden by a subsequent recovery. False means a buffer is still ongoing.
    The caller has a separate bounded deadline to require recovery.
    """
    relevant = [e for e in events if e.updated_ms >= first.updated_ms]
    if first not in relevant:
        raise AssertionError("initial playback transition disappeared")
    buffered_at = None
    total_buffered = 0
    for e in relevant:
        if e.record != first.record:
            raise AssertionError("playback session changed during continuity check")
        if e.state == 6:
            if buffered_at is None:
                buffered_at = e.updated_ms
            if total_buffered + e.updated_ms - buffered_at > buffer_limit_ms:
                raise AssertionError("live stream stalled")
        elif e.state == 3:
            if buffered_at is not None:
                total_buffered += e.updated_ms - buffered_at
                if total_buffered > buffer_limit_ms:
                    raise AssertionError("live stream stalled")
                buffered_at = None
        else:
            raise AssertionError(f"live stream left playing/buffering: state={e.state}")
    return buffered_at is None


def link_field(root, focused_only=False):
    """Return only a real editable field inside the observed Open link dialog."""
    nodes = list(root.iter("node"))
    if not any(n.get("text") == "Open link" for n in nodes):
        return None
    for n in nodes:
        if n.get("class") != "android.widget.EditText" or n.get("enabled") != "true":
            continue
        if focused_only and n.get("focused") != "true":
            continue
        box = [int(v) for v in re.findall(r"-?\d+", n.get("bounds", ""))]
        if len(box) == 4 and box[0] < box[2] and box[1] < box[3]:
            return ((box[0] + box[2]) // 2, (box[1] + box[3]) // 2, n.get("text", ""))
    return None


def named_toggle(root, label):
    """Locate a checkable control with its own merged or child accessibility label."""
    for node in root.iter("node"):
        if node.get("checkable") != "true" or node.get("enabled") != "true":
            continue
        names = [n.get(key, "") for n in node.iter("node") for key in ("text", "content-desc")]
        if not any(label in name.splitlines() or name.startswith(label + ",") for name in names):
            continue
        box = [int(v) for v in re.findall(r"-?\d+", node.get("bounds", ""))]
        if len(box) == 4 and box[0] < box[2] and box[1] < box[3]:
            return ((box[0] + box[2]) // 2, (box[1] + box[3]) // 2, node.get("checked") == "true")
    return None
