#pragma once
#include <cstddef>
#include <cstdint>
#include <vector>

namespace aidx {

// Bounds-checked MSB-first reader. Reads past the end return zeros and set overrun().
class Bits {
 public:
  Bits() = default;
  Bits(const uint8_t* d, size_t n) : d_(d), n_(n * 8) {}
  uint32_t peek(int k) const {  // k <= 25
    size_t b = p_ >> 3;
    uint32_t v = 0;
    for (int i = 0; i < 4; i++) v = v << 8 | (b + i < n_ / 8 ? d_[b + i] : 0);
    return k ? (v << (p_ & 7)) >> (32 - k) : 0;
  }
  void skip(size_t k) { p_ += k; }
  uint32_t get(int k) {
    if (k > 24) { uint32_t h = get(k - 16); return h << 16 | get(16); }
    uint32_t v = peek(k); p_ += k; return v;
  }
  uint32_t bit() { uint32_t v = p_ < n_ ? d_[p_ >> 3] >> (7 - (p_ & 7)) & 1 : 0; p_++; return v; }
  uint32_t ue() {
    int z = 0;
    while (!bit()) if (++z > 31 || p_ >= n_) { p_ = n_ + 1; return 0; }
    return z ? (1u << z) - 1 + get(z) : 0;
  }
  int32_t se() { uint32_t v = ue(); return v & 1 ? (int32_t)((v + 1) >> 1) : -(int32_t)(v >> 1); }
  size_t pos() const { return p_; }
  size_t size() const { return n_; }
  bool overrun() const { return p_ > n_; }
  bool more() const {  // more_rbsp_data()
    if (p_ >= n_) return false;
    size_t e = n_ / 8;
    while (e && !d_[e - 1]) e--;
    if (!e) return false;
    int t = 0;
    while (!(d_[e - 1] >> t & 1)) t++;
    return p_ < e * 8 - t - 1;
  }
  const uint8_t* data() const { return d_; }

 private:
  const uint8_t* d_ = nullptr;
  size_t n_ = 0, p_ = 0;
};

inline std::vector<uint8_t> unescape(const uint8_t* d, size_t n) {
  std::vector<uint8_t> o;
  o.reserve(n + 8);
  int z = 0;
  for (size_t i = 0; i < n; i++) {
    if (z >= 2 && d[i] == 3) { z = 0; continue; }
    z = d[i] ? 0 : z + 1;
    o.push_back(d[i]);
  }
  return o;
}

}  // namespace aidx
