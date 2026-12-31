"""Finite synthetic colour-bar video; exact HTTP ranges, no outside media."""
import os
import re
import struct
import subprocess

ETAG = '"aidx-synthetic-progressive-v1"'
TARGET_BYTES = 6 * 1024 * 1024


def make_video(path):
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=s=640x360:r=25",
                    "-t", "12", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                    "-movflags", "+faststart", path], check=True, timeout=60)
    # Valid MP4 free atom after the actual synthetic frames makes the resource large
    # enough for the production progressive multi-range path without high decoder cost.
    padding = TARGET_BYTES - os.path.getsize(path)
    if padding > 0:
        padding = max(padding, 8)
        with open(path, "ab") as output:
            output.write(struct.pack(">I4s", padding, b"free"))
            output.write(b"\0" * (padding - 8))
    assert os.path.getsize(path) >= TARGET_BYTES


def reply(path, range_header):
    total = os.path.getsize(path)
    headers = {"ETag": ETAG, "Accept-Ranges": "bytes"}
    if range_header is None:
        with open(path, "rb") as source:
            return 200, source.read(), headers, None
    match = re.fullmatch(r"bytes=([0-9]+)-([0-9]*)", range_header)
    if not match or len(range_header) > 64:
        return 416, b"", {**headers, "Content-Range": f"bytes */{total}"}, None
    begin = int(match[1]); end = min(int(match[2]), total - 1) if match[2] else total - 1
    if not 0 <= begin <= end < total:
        return 416, b"", {**headers, "Content-Range": f"bytes */{total}"}, None
    with open(path, "rb") as source:
        source.seek(begin)
        body = source.read(end - begin + 1)
    assert len(body) == end-begin+1
    return 206, body, {**headers, "Content-Range": f"bytes {begin}-{end}/{total}"}, (begin, end)
