# Bounded playlist structure scanning
The Rust index scans existing UTF-16 text, skips comments, trims JVM-compatible
whitespace, identifies M3U tags, locates the quote-aware metadata comma and
returns bounded source offsets. The Android parser remains authoritative for
metadata interpretation, address policy, headers, relative URI resolution,
channel ordering, 20,000-channel limit and own-list handling. Small inputs,
unavailable native code and dense or oversized input fall back to the same
managed implementation. No media fetching or playback logic changes.
The pinned Rust 1.101.0 host tests include malformed UTF-16, CR/LF/BOM, Unicode
case, bounded output and the quoted delimiter. Actual JNI/Kotlin parity used
101 generated fixtures and 20,000-channel cap. Synthetic 2.19M-character
20,000-item list with ignored metadata comments, JDK21, alternating 30 warm
runs: median 13.16ms managed / 13.26ms Rust-assisted; Java allocations 33,981,528
/ 33,181,464 bytes. Comparable timing and 2.4% lower Java allocation in this
host fixture; native temporary buffers are not included. No physical-device
battery or performance claim. Signed local file opening exercises the actual
index; existing native self-check compares synthetic managed/native results.
