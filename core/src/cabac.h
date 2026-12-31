// The arithmetic decoder shared by H.264 and H.265.
#pragma once
#include <cstddef>
#include <cstdint>
#include <cstring>
#include "bits.h"
#include "cabac_tables.h"

namespace aidx {

class Cabac {
 public:
  void init(const uint8_t* d, size_t n, size_t pos) {
    d_ = d; n_ = n; at_ = pos; range_ = 510; val_ = 0; bits_ = -9; over_ = 0;
    fill();
  }
  // Bernoulli model for one context: `v` is 1 to 126, larger means ones are likelier.
  void set(int ctx, int v) { st_[ctx] = v <= 63 ? (63 - v) << 1 : (v - 64) << 1 | 1; }
  struct Saved { uint8_t st[460]; };
  void save(Saved* s) const { memcpy(s->st, st_, sizeof s->st); }
  void load(const Saved& s) { memcpy(st_, s.st, sizeof s.st); }
  int get(int ctx) { return step(st_[ctx], range_, val_, bits_); }
  int bypass() {
    if (--bits_ < 0) fill();
    uint64_t sc = (uint64_t)range_ << bits_;
    if (val_ < sc) return 0;
    val_ -= sc;
    return 1;
  }
  int terminate() {
    range_ -= 2;
    uint64_t sc = (uint64_t)range_ << bits_;
    if (val_ >= sc) return 1;
    if (range_ < 256) { range_ <<= 1; if (--bits_ < 0) fill(); }
    return 0;
  }
  // The same decoder with its registers in local variables. Context bytes could alias the members, so
  // through `this` every bin would reload them; in long coefficient runs that costs more than decoding.
  class Fast {
   public:
    explicit Fast(Cabac& c) : c_(c), val_(c.val_), range_(c.range_), bits_(c.bits_) {}
    ~Fast() { c_.val_ = val_; c_.range_ = range_; c_.bits_ = bits_; }
    int get(int ctx) { return c_.step(c_.st_[ctx], range_, val_, bits_); }
    int bypass() {
      if (--bits_ < 0) c_.fill(val_, bits_);
      uint64_t sc = (uint64_t)range_ << bits_;
      if (val_ < sc) return 0;
      val_ -= sc;
      return 1;
    }
   private:
    Cabac& c_;
    uint64_t val_;
    uint32_t range_;
    int bits_;
  };
  // Byte position of raw data following a terminate() that returned 1.
  size_t rawPos() const { return (at_ * 8 - bits_ + 7) / 8; }
  int bypass(int n) { int v = 0; while (n--) v = v << 1 | bypass(); return v; }
  // Raw data in the middle of a slice: read from rest(), then restart() after it.
  Bits rest() const { Bits b(d_, n_); b.skip(rawPos() * 8); return b; }
  void restart(size_t pos) { init(d_, n_, pos); }
  bool overrun() const { return over_ > 16; }

 private:
  // Range and next state for every state byte, so that no step has to be computed twice.
  struct Steps {
    uint8_t lps[128][4], likely[128], unlikely[128];
    Steps() {
      for (int s = 0; s < 128; s++) {
        const int state = s >> 1, bin = s & 1;
        for (int q = 0; q < 4; q++) lps[s][q] = kRangeLps[state * 4 + q];
        likely[s] = kStateTrans[state * 2 + 1] << 1 | bin;
        unlikely[s] = kStateTrans[state * 2] << 1 | (state ? bin : bin ^ 1);
      }
    }
  };
  inline static const Steps kSteps;
  inline __attribute__((always_inline)) int step(uint8_t& st, uint32_t& range, uint64_t& val, int& bits) {
    const uint8_t s = st;
    const uint32_t lps = kSteps.lps[s][range >> 6 & 3];
    range -= lps;
    const uint64_t sc = (uint64_t)range << bits;
    int bin = s & 1;
    if (__builtin_expect(val < sc, 1)) {
      st = kSteps.likely[s];
      const int sh = range < 256;
      range <<= sh; bits -= sh;
    } else {
      val -= sc;
      const int sh = __builtin_clz(lps) - 23;
      range = lps << sh; bits -= sh;
      st = kSteps.unlikely[s];
      bin ^= 1;
    }
    if (__builtin_expect(bits < 0, 0)) fill(val, bits);
    return bin;
  }
  void fill() { fill(val_, bits_); }
  void fill(uint64_t& val, int& bits) {  // keeps bits >= 0; at most 9 + 47 bits held
    if (at_ + 8 <= n_ && bits < 0) {     // all bytes at once, away from the end
      const int k = (47 - bits) / 8;
      uint64_t v;
      memcpy(&v, d_ + at_, 8);
      v = __builtin_bswap64(v) >> (64 - 8 * k);
      val = val << (8 * k) | v;
      bits += 8 * k; at_ += k;
      return;
    }
    while (bits < 40) {
      uint8_t b = 0;
      if (at_ < n_) b = d_[at_]; else over_++;
      at_++;
      val = val << 8 | b;
      bits += 8;
    }
  }
  const uint8_t* d_ = nullptr;
  size_t n_ = 0, at_ = 0;
  uint64_t val_ = 0;
  uint32_t range_ = 0;
  int bits_ = 0, over_ = 0;
  uint8_t st_[1392];  // the first 460 for ordinary video
};


}  // namespace aidx
