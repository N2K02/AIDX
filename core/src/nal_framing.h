#pragma once
#include <cstddef>
#include <cstdint>

namespace aidx {

// ABI mirrored by #[repr(C)] in core/rust. Rust only returns offsets, never
// pointers or allocated memory; the caller owns the packet for the whole walk.
struct NalRange {
  size_t offset, length, next;
};

extern "C" uint8_t aidx_nal_next(const uint8_t* data, size_t len, size_t offset,
                                 size_t prefixBytes, uint8_t trimZeros, NalRange* result);
extern "C" size_t aidx_rbsp_unescape(const uint8_t* data, size_t len,
                                      uint8_t* output, size_t capacity);

// prefixBytes=0 for Annex B, else 1..4 for a big-endian length prefix. The
// parser clamps truncated final lengths and trims Annex B padding as before.
template <class F>
bool forEachNal(const uint8_t* data, size_t n, size_t prefixBytes, bool trimZeros, F&& visit) {
  size_t cursor = 0;
  NalRange r{};
  while (aidx_nal_next(data, n, cursor, prefixBytes, trimZeros ? 1 : 0, &r)) {
    // Validate the foreign range again, so an ABI mismatch cannot hand an
    // invalid range to a C++ decoder or cause the iterator to stop advancing.
    if (r.next <= cursor || r.next > n || r.offset > r.next || r.length > r.next - r.offset)
      return false;
    if (!visit(data + r.offset, r.length)) return false;
    cursor = r.next;
  }
  return true;
}

}  // namespace aidx
