// AIDX MPEG-4 part 2 decoder: Simple and Advanced Simple profile, as made by DivX, Xvid and older phones.
//
// Headers are read on the caller's thread. One reader turns compressed data into macroblock records; nothing in
// this format predicts pixels inside a picture, so drawing is spread over all workers row by row.
#include <algorithm>
#include <cstring>
#include <deque>
#include <initializer_list>
#include <queue>
#include <string>
#include "aidx.h"
#include "bits.h"
#include "idct8.h"
#include "mpeg4_tables.h"
#include "pipe.h"

namespace aidx {
namespace mpeg4 {
namespace {

struct Bad { const char* why; };
struct Unsupported { const char* why; };

inline int clip3(int a, int b, int v) { return v < a ? a : v > b ? b : v; }
inline int nearest(int a, int b) { return (a >= 0 ? a + (b >> 1) : a - (b >> 1)) / b; }  // b > 0
inline int64_t nearest64(int64_t a, int64_t b) { return (a >= 0 ? a + (b >> 1) : a - (b >> 1)) / b; }
inline int median(int a, int b, int c) { return std::max(std::min(a, b), std::min(std::max(a, b), c)); }

struct Vlc {
  int bits = 0;
  std::vector<int16_t> t;
  struct Code { int value; const char* code; };
  Vlc(std::initializer_list<Code> codes) {
    for (auto& c : codes) bits = std::max(bits, (int)strlen(c.code));
    t.assign((size_t)1 << bits, 0);
    for (auto& c : codes) {
      const int n = (int)strlen(c.code); int v = 0;
      for (int i = 0; i < n; i++) v = v << 1 | (c.code[i] - '0');
      for (int k = 0; k < 1 << (bits - n); k++) t[(v << (bits - n)) + k] = c.value << 5 | n;
    }
  }
  int read(Bits& b) const { const int v = t[b.peek(bits)]; if (!v) throw Bad{"code"}; b.skip(v & 31); return v >> 5; }
};
enum { kInter, kInterQ, kInter4, kIntra, kIntraQ, kStuffing };
// Kind of macroblock and which colour blocks are coded: kind * 4 + pattern.
const Vlc& kinds(bool intra) {
  static const Vlc i{{12,"1"},{13,"001"},{14,"010"},{15,"011"},{16,"0001"},{17,"000001"},{18,"000010"},{19,"000011"},{20,"000000001"}};
  static const Vlc p{{0,"1"},{1,"0011"},{2,"0010"},{3,"000101"},{4,"011"},{5,"0000111"},{6,"0000110"},{7,"000000101"},{8,"010"},{9,"0000101"},{10,"0000100"},{11,"00000101"},
    {12,"00011"},{13,"00000100"},{14,"00000011"},{15,"0000011"},{16,"000100"},{17,"000000100"},{18,"000000011"},{19,"000000010"},{20,"000000001"}};
  return intra ? i : p;
}
const Vlc& patterns() {
  static const Vlc v{{0,"0011"},{1,"00101"},{2,"00100"},{3,"1001"},{4,"00011"},{5,"0111"},{6,"000010"},{7,"1011"},{8,"00010"},{9,"000011"},{10,"0101"},{11,"1010"},{12,"0100"},{13,"1000"},{14,"0110"},{15,"11"}};
  return v;
}
const Vlc& motions() {
  static const Vlc v{{0,"1"},{1,"01"},{2,"001"},{3,"0001"},{4,"000011"},{5,"0000101"},{6,"0000100"},{7,"0000011"},{8,"000001011"},{9,"000001010"},{10,"000001001"},{11,"0000010001"},{12,"0000010000"},{13,"0000001111"},{14,"0000001110"},{15,"0000001101"},
    {16,"0000001100"},{17,"0000001011"},{18,"0000001010"},{19,"0000001001"},{20,"0000001000"},{21,"0000000111"},{22,"0000000110"},{23,"0000000101"},{24,"0000000100"},{25,"00000000111"},{26,"00000000110"},{27,"00000000101"},{28,"00000000100"},
    {29,"00000000011"},{30,"00000000010"},{31,"000000000011"},{32,"000000000010"}};
  return v;
}
const Vlc& averages(bool colour) {
  static const Vlc y{{0,"011"},{1,"11"},{2,"10"},{3,"010"},{4,"001"},{5,"0001"},{6,"00001"},{7,"000001"},{8,"0000001"},{9,"00000001"},{10,"000000001"},{11,"0000000001"},{12,"00000000001"}};
  static const Vlc c{{0,"11"},{1,"10"},{2,"01"},{3,"001"},{4,"0001"},{5,"00001"},{6,"000001"},{7,"0000001"},{8,"00000001"},{9,"000000001"},{10,"0000000001"},{11,"00000000001"},{12,"000000000001"}};
  return colour ? c : y;
}
const Vlc& paths() {
  static const Vlc v{{0,"00"},{1,"010"},{2,"011"},{3,"100"},{4,"101"},{5,"110"},{6,"1110"},{7,"11110"},{8,"111110"},{9,"1111110"},{10,"11111110"},{11,"111111110"},{12,"1111111110"},{13,"11111111110"},{14,"111111111110"}};
  return v;
}
struct Coefs {
  struct Entry { uint8_t last, run, level, bits; };  // bits 0: no code, level 0: escape
  Entry t[4096]; uint8_t mostLevel[2][64] = {}, mostRun[2][64] = {};
  explicit Coefs(const CoefCode* c) {
    memset(t, 0, sizeof t);
    for (int i = 0; i < 102; i++) {
      for (int k = c[i].code << (12 - c[i].bits); k < (c[i].code + 1) << (12 - c[i].bits); k++) t[k] = {c[i].last, c[i].run, c[i].level, c[i].bits};
      auto &a = mostLevel[c[i].last][c[i].run], &b = mostRun[c[i].last][c[i].level];
      a = std::max(a, c[i].level); b = std::max(b, c[i].run);
    }
    for (int k = 3 << 5; k < 4 << 5; k++) t[k] = {0, 0, 0, 7};
  }
};
const Coefs& coefs(bool intra) { static const Coefs a(kInterCodes), b(kIntraCodes); return intra ? b : a; }

const uint8_t kScan[3][64] = {  // zigzag, along rows, along columns
  {0,1,8,16,9,2,3,10,17,24,32,25,18,11,4,5,12,19,26,33,40,48,41,34,27,20,13,6,7,14,21,28,35,42,49,56,57,50,43,36,29,22,15,23,30,37,44,51,58,59,52,45,38,31,39,46,53,60,61,54,47,55,62,63},
  {0,1,2,3,8,9,16,17,10,11,4,5,6,7,15,14,13,12,19,18,24,25,32,33,26,27,20,21,22,23,28,29,30,31,34,35,40,41,48,49,42,43,36,37,38,39,44,45,46,47,50,51,56,57,58,59,52,53,54,55,60,61,62,63},
  {0,8,16,24,1,9,2,10,17,25,32,40,48,56,57,49,41,33,26,18,3,11,4,12,19,27,34,42,50,58,35,43,51,59,20,28,5,13,6,14,21,29,36,44,52,60,37,45,53,61,22,30,7,15,23,31,38,46,54,62,39,47,55,63}};
const uint8_t kIntraMatrix[64] = {8,17,18,19,21,23,25,27,17,18,19,21,23,25,27,28,20,21,22,23,24,26,28,30,21,22,23,24,26,28,30,32,22,23,24,26,28,30,32,35,23,24,26,28,30,32,35,38,25,26,28,30,32,35,38,41,27,28,30,32,35,38,41,45};
const uint8_t kInterMatrix[64] = {16,17,18,19,20,21,22,23,17,18,19,20,21,22,23,24,18,19,20,21,22,23,24,25,19,20,21,22,23,24,26,27,20,21,22,23,25,26,27,28,21,22,23,24,26,27,28,30,22,23,24,26,27,28,30,31,23,24,25,27,28,30,31,33};
inline int averageStep(int q, bool colour) { return colour ? q < 5 ? 8 : q < 25 ? (q + 13) / 2 : q - 6 : q < 5 ? 8 : q < 9 ? 2 * q : q < 25 ? q + 8 : 2 * q - 16; }

struct Mv { int16_t x = 0, y = 0; };
struct Mb {
  Mv mv[2][4];                 // [direction][8x8 block, or field]
  uint32_t coef = 0;           // 1 + first block of coefficients
  uint8_t pattern = 0, flat = 0, use = 0, from[2] = {};  // use: 1 forward, 2 backward; from: fields taken, one bit each
  bool intra = false, four = false, field = false, fieldDct = false, skipped = false, global = false;
  uint8_t qp = 0;
};
struct Planes {
  std::vector<uint8_t> mem; uint8_t* p[3]; int stride[3], w, h;
  Planes(int W, int H) : w(W), h(H) {
    stride[0] = W; stride[1] = stride[2] = W / 2;
    const size_t a = (size_t)W * H; mem.assign(a + a / 2, 128);
    p[0] = mem.data(); p[1] = p[0] + a; p[2] = p[1] + a / 4;
  }
};
struct Pic {
  std::shared_ptr<Planes> px; std::vector<Mb> mb; std::atomic<bool> corrupt{false}; bool interlaced = false; PipeJobP job;
};
using PicP = std::shared_ptr<Pic>;

struct Layer {
  int w = 0, h = 0, mw = 0, mh = 0, resolution = 0, timeBits = 1, sprite = 0, points = 0, accuracy = 0, colorspace = 0;
  bool interlaced = false, matrixQuant = false, quarter = false, resync = false, split = false, lowDelay = false;
  uint8_t matrix[2][64];
};
enum { kI, kP, kB, kS };
// Movement of the whole picture: position = offset + delta * place, 16 fraction bits below the sprite accuracy.
struct Sprite { bool simple = true; int64_t offset[2][2] = {}, delta[2][2] = {}; };
struct Header {
  int type = 0, quant = 0, code[2] = {1, 1}, dcLimit = 99, round = 0;  // round: 1 rounds halves down
  int trb = 0, trd = 0, fieldTrb = 0, fieldTrd = 0; bool topFirst = false, columns = false;
  Sprite sprite;
};

struct Job final : PipeJob {
  Layer l; Header h; PicP pic, ref[2]; bool light = false;
  std::vector<uint8_t> data; size_t at = 0;
  std::vector<int16_t> coef;
  void read() override;
  void draw(Workers& pool) override;
  void row(int y);
};

class Reader {
 public:
  explicit Reader(Job& j) : j_(j), l_(j.l), h_(j.h), b_(j.data.data(), j.data.size()), mb_(j.pic->mb), qp_(j.h.quant), keep_((size_t)j.l.mw * j.l.mh) { b_.skip(j.at); }
  void picture() {
    const int total = l_.mw * l_.mh;
    int n = 0;
    while (n < total) {
      const int packet = n; first_ = n; stamp_++;
      resetB();
      try {
        if (l_.split && h_.type != kB) n = parts(n);
        else while (n < total) {
          if (n % l_.mw == 0) resetB();
          place(n);
          if (h_.type == kB) sideBlock(); else block();
          if (b_.overrun()) throw Bad{"picture data"};
          n++;
          if (n < total && l_.resync && atMarker()) break;
        }
      } catch (const Bad&) { j_.pic->corrupt = true; }
      if (n >= total) return;
      // On to the next packet, if there is one.
      if (!l_.resync || !nextPacket(&n) || n <= packet) { j_.pic->corrupt = true; return; }
    }
  }

 private:
  struct Keep { int16_t dc[6]; int16_t row[6][7], col[6][7]; int stamp = 0; uint8_t qp = 0; };  // what intra blocks leave for their neighbours

  void place(int n) { n_ = n; x_ = n % l_.mw; y_ = n / l_.mw; m_ = &mb_[n]; *m_ = Mb(); m_->qp = qp_; }
  void resetB() { memset(last_, 0, sizeof last_); }
  bool same(int x, int y) const { return x >= 0 && y >= 0 && x < l_.mw && y * l_.mw + x >= first_; }

  int markerBits() const { return h_.type == kI ? 17 : h_.type == kB ? 16 + std::max({2, h_.code[0], h_.code[1]}) : 16 + h_.code[0]; }
  // Is the next thing a packet header? Stuffing (a zero, then ones up to the byte) comes before it.
  bool atMarker() const {
    const int pad = 8 - (int)(b_.pos() & 7), n = markerBits();
    Bits t = b_;
    if (t.get(pad) != (1u << (pad - 1)) - 1) return false;
    return t.get(n) == 1 && !t.overrun();
  }
  bool nextPacket(int* mb) {
    const int n = markerBits();
    size_t at = (b_.pos() + 7) / 8 ? (b_.pos() / 8) : 0;
    for (;; at++) {
      if (at * 8 + n + 8 > b_.size()) return false;
      Bits t(b_.data(), b_.size() / 8); t.skip(at * 8);
      if (t.get(n) != 1) continue;
      b_ = t;
      int bits = 0; while (1 << bits < l_.mw * l_.mh) bits++;
      *mb = b_.get(bits);
      const int q = b_.get(5);
      if (q) qp_ = q;
      if (*mb >= l_.mw * l_.mh) { b_.skip(0); continue; }
      if (b_.bit()) {  // the picture header again
        while (b_.bit()) if (b_.overrun()) return false;
        b_.bit(); b_.get(l_.timeBits); b_.bit(); b_.get(2); b_.get(3);
        if (h_.type == kS && l_.sprite == 2) for (int i = 0; i < l_.points; i++) for (int k = 0; k < 2; k++) { b_.get(paths().read(b_)); b_.bit(); }
        if (h_.type != kI) b_.get(3);
        if (h_.type == kB) b_.get(3);
      }
      return true;
    }
  }

  void changeQuant() { static const int8_t d[4] = {-1, -2, 1, 2}; qp_ = clip3(1, 31, qp_ + d[b_.get(2)]); m_->qp = qp_; }
  int vector(int before, int f) {
    const int c = motions().read(b_);
    if (!c) return wrap(before, f);
    const bool neg = b_.bit(); const int size = f - 1;
    const int d = ((c - 1) << size) + 1 + (size ? (int)b_.get(size) : 0);
    return wrap(before + (neg ? -d : d), f);
  }
  static int wrap(int v, int f) { const int r = 32 << (f - 1); return v < -r ? v + 2 * r : v >= r ? v - 2 * r : v; }

  // ---- Intra and predicted pictures
  void block() {
    Mb& m = *m_;
    int kind;
    for (;;) {
      if (h_.type != kI && b_.bit()) { left(); return; }
      const int v = kinds(h_.type == kI).read(b_);
      kind = v >> 2; m.pattern = v & 3;
      if (kind != kStuffing) break;
    }
    m.use = 1;
    if (h_.type == kS && l_.sprite == 2 && (kind == kInter || kind == kInterQ)) m.global = b_.bit();
    if (kind >= kIntra) {
      const bool ac = b_.bit();
      m.pattern |= patterns().read(b_) << 2;
      const bool dc = qp_ < h_.dcLimit;
      if (kind == kIntraQ) changeQuant();
      if (l_.interlaced) m.fieldDct = b_.bit();
      intraBlocks(ac, dc);
      return;
    }
    m.pattern |= (15 - patterns().read(b_)) << 2;
    if (kind == kInterQ) changeQuant();
    if (l_.interlaced) {
      if (m.pattern) m.fieldDct = b_.bit();
      if (!m.global && kind != kInter4) { m.field = b_.bit(); if (m.field) { m.from[0] = b_.bit(); m.from[0] |= b_.bit() << 1; } }
    }
    move(kind);
    if (m.pattern) for (int i = 0; i < 6; i++) if (m.pattern >> (5 - i) & 1) residual(i);
  }
  // A macroblock without any data repeats the picture before, or follows its overall movement.
  void left() {
    Mb& m = *m_; m.use = 1;
    if (h_.type == kS && l_.sprite == 2) { m.global = true; const Mv v = average(); for (Mv& q : m.mv[0]) q = v; }
    else m.skipped = true;
  }
  void move(int kind) {
    Mb& m = *m_;
    if (m.global) { const Mv v = average(); for (Mv& q : m.mv[0]) q = v; return; }
    if (kind == kInter4) {
      m.four = true;
      for (int i = 0; i < 4; i++) { const Mv p = guess(i); m.mv[0][i].x = vector(p.x, h_.code[0]); m.mv[0][i].y = vector(p.y, h_.code[0]); }
      return;
    }
    const Mv p = guess(0);
    if (m.field) {
      for (int i = 0; i < 2; i++) { m.mv[0][i].x = vector(p.x, h_.code[0]); m.mv[0][i].y = vector(p.y / 2, h_.code[0]); }
      return;
    }
    Mv v; v.x = vector(p.x, h_.code[0]); v.y = vector(p.y, h_.code[0]);
    for (Mv& q : m.mv[0]) q = v;
  }
  // The vector of an 8x8 block as its neighbours see it.
  Mv seen(const Mb& m, int i) const {
    if (m.intra) return {};
    if (!m.field) return m.mv[0][i];
    const int x = m.mv[0][0].x + m.mv[0][1].x;
    return {(int16_t)((x >> 1) | (x & 1)), (int16_t)(m.mv[0][0].y + m.mv[0][1].y)};
  }
  Mv guess(int i) const {
    // Left, above, above and to the right of block i.
    const bool L = i & 1 || same(x_ - 1, y_), T = i > 1 || same(x_, y_ - 1), R = i == 0 || i == 1 ? same(x_ + 1, y_ - 1) : true;
    Mv a, b, c;
    if (L) a = i & 1 ? seen(*m_, i - 1) : seen(m_[-1], i + 1);
    if (T) b = i > 1 ? seen(*m_, i - 2) : seen(m_[-l_.mw], i + 2);
    bool hasC;
    if (i < 2) { hasC = R; if (R) c = seen(m_[1 - l_.mw], 2); }
    else { hasC = true; c = i == 2 ? seen(*m_, 1) : seen(*m_, 0); }
    if (i == 2) b = seen(*m_, 0);
    if (!T && !hasC) return a;
    if (!L && !hasC) return b;
    if (!L && !T) return c;
    Mv r; r.x = median(a.x, b.x, c.x); r.y = median(a.y, b.y, c.y);
    return r;
  }
  // Mean vector of a macroblock that follows the picture.
  Mv average() const {
    const Sprite& s = h_.sprite; const int acc = l_.accuracy, q = l_.quarter, limit = 32 << (h_.code[0] - 1);
    auto down = [](int64_t a, int b) { const int64_t half = b > 0 ? 1ll << (b - 1) : 0; return b <= 0 ? a * (1 << -b) : a > 0 ? (a + half) >> b : (a + half - 1) >> b; };
    int64_t v[2];
    for (int k = 0; k < 2; k++) {
      if (s.simple) { v[k] = down(s.offset[0][k] * (1 << q), acc); continue; }
      int64_t dx = s.delta[k][0], dy = s.delta[k][1], sum = 0;
      (k ? dy : dx) -= 1ll << (16 + acc + 1);
      const int64_t at = s.offset[0][k] + dx * x_ * 16 + dy * y_ * 16;
      for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) sum += (at + dy * y + dx * x) >> 16;
      v[k] = down(sum, acc + 8 - q);
    }
    return {(int16_t)std::max<int64_t>(-limit, std::min<int64_t>(limit - 1, v[0])), (int16_t)std::max<int64_t>(-limit, std::min<int64_t>(limit - 1, v[1]))};
  }

  // ---- Coefficients
  int16_t* room(int i) {
    if (!m_->coef) { m_->coef = (uint32_t)j_.coef.size() / 384 + 1; j_.coef.resize(j_.coef.size() + 384); }
    return &j_.coef[(size_t)(m_->coef - 1) * 384 + i * 64];
  }
  // Calls put(position, level) for every coefficient.
  template <class F> void levels(bool intra, int n, F put) {
    const Coefs& t = coefs(intra);
    for (;;) {
      auto e = t.t[b_.peek(12)];
      if (!e.bits) throw Bad{"coefficient"};
      b_.skip(e.bits);
      int run = e.run, level = e.level; bool last = e.last, neg;
      if (!level) {
        if (b_.bit()) {
          if (b_.bit()) {  // written out
            last = b_.bit(); run = b_.get(6); b_.bit();
            level = b_.get(12); b_.bit();
            neg = level > 2047; if (neg) level = 4096 - level;
            if (!level) throw Bad{"coefficient"};
            n += run;
            if (n > 63) throw Bad{"coefficient"};
            put(n++, neg ? -level : level);
            if (last) return;
            continue;
          }
          e = t.t[b_.peek(12)]; if (!e.bits || !e.level) throw Bad{"coefficient"};
          b_.skip(e.bits); last = e.last; level = e.level; run = e.run + t.mostRun[last][level] + 1;
        } else {
          e = t.t[b_.peek(12)]; if (!e.bits || !e.level) throw Bad{"coefficient"};
          b_.skip(e.bits); last = e.last; run = e.run; level = e.level + t.mostLevel[last][run];
        }
      }
      neg = b_.bit();
      n += run;
      if (n > 63) throw Bad{"coefficient"};
      put(n++, neg ? -level : level);
      if (last) return;
    }
  }
  int scale(int v, int p, bool intra, int& sum) const {
    const int q = m_->qp, a = abs(v); int o;
    if (!l_.matrixQuant) o = 2 * q * a + ((q - 1) | 1);
    else o = intra ? (a * l_.matrix[0][p] * q) >> 3 : ((2 * a + 1) * l_.matrix[1][p] * q) >> 4;
    o = v < 0 ? std::max(-2048, -o) : std::min(2047, o);
    sum += o;
    return o;
  }
  void residual(int i) {
    int16_t* f = room(i); const uint8_t* z = kScan[h_.columns ? 2 : 0]; int sum = 0, most = 0;
    levels(false, 0, [&](int n, int v) { f[z[n]] = scale(v, z[n], false, sum); most = n; });
    if (l_.matrixQuant && !(sum & 1)) { f[63] ^= 1; most = 63; }
    if (!most) m_->flat |= 1 << i;
  }
  // The averages may come first for the whole macroblock (data in parts), then `given` holds them.
  int readAverage(int i) {
    const int size = averages(i > 3).read(b_);
    if (!size) return 0;
    if (size > 8) { const int v = b_.get(size); b_.bit(); return v < 1 << (size - 1) ? v - (1 << size) + 1 : v; }
    const int v = b_.get(size);
    return v < 1 << (size - 1) ? v - (1 << size) + 1 : v;
  }
  void intraBlocks(bool ac, bool dcFirst, const int* given = nullptr) {
    m_->intra = true;
    Keep& me = keep_[n_]; me.stamp = stamp_; me.qp = m_->qp;
    for (int i = 0; i < 6; i++) {
      // Blocks to the left (A), above left (B) and above (C)
      static const Keep none = [] { Keep k; for (auto& v : k.dc) v = 1024; memset(k.row, 0, sizeof k.row); memset(k.col, 0, sizeof k.col); return k; }();
      auto at = [&](int dx, int dy) -> const Keep& { const int x = x_ + dx, y = y_ + dy; if (!same(x, y)) return none; const Keep& k = keep_[(size_t)y * l_.mw + x]; return k.stamp == stamp_ && mb_[(size_t)y * l_.mw + x].intra ? k : none; };
      const Keep *a, *c; int ia, ic, B;
      if (i > 3) { a = &at(-1, 0); c = &at(0, -1); ia = ic = i; B = at(-1, -1).dc[i]; }
      else {
        a = i & 1 ? &me : &at(-1, 0); ia = i ^ 1; c = i & 2 ? &me : &at(0, -1); ic = i ^ 2;
        B = i == 3 ? me.dc[0] : i == 2 ? at(-1, 0).dc[1] : i == 1 ? at(0, -1).dc[2] : at(-1, -1).dc[3];
      }
      const bool above = abs(a->dc[ia] - B) < abs(B - c->dc[ic]);
      const int step = averageStep(m_->qp, i > 3), before = above ? c->dc[ic] : a->dc[ia];
      int16_t q[64] = {}; int most = 0;
      const uint8_t* z = kScan[h_.columns ? 2 : !ac ? 0 : above ? 1 : 2];
      if (dcFirst) q[0] = given ? given[i] : readAverage(i);
      if (m_->pattern >> (5 - i) & 1) levels(true, dcFirst, [&](int n, int v) { q[z[n]] = v; most = n; });
      int dc = q[0] + nearest(before, step);
      if (ac) {
        const Keep& k = above ? *c : *a; const int kq = k.stamp ? k.qp : m_->qp;
        for (int n = 1; n < 8; n++) {
          int v = above ? k.row[ic][n - 1] : k.col[ia][n - 1];
          if (kq != m_->qp) v = nearest(v * kq, m_->qp);
          if (v) { q[above ? n : n * 8] += v; most = 63; }
        }
      }
      for (int n = 1; n < 8; n++) { me.row[i][n - 1] = q[n]; me.col[i][n - 1] = q[n * 8]; }
      dc = clip3(-2048, 2047, dc * step);
      me.dc[i] = dc;
      int16_t* f = room(i); int sum = dc;
      f[0] = dc;
      if (most) for (int n = 1; n < 64; n++) if (q[n]) f[n] = scale(q[n], n, true, sum);
      if (l_.matrixQuant && !(sum & 1)) { f[63] ^= 1; most = 63; }
      if (!most) m_->flat |= 1 << i;
    }
    m_->pattern = 63;
  }

  // ---- Pictures between two others
  void sideBlock() {
    Mb& m = *m_; const Mb& later = j_.ref[1]->mb[n_];
    if (later.skipped) { m.use = 1; m.skipped = true; return; }
    const bool plain = b_.bit(); int kind = 0;
    if (!plain) {
      const bool noPattern = b_.bit();
      while (!b_.bit()) if (++kind > 3) throw Bad{"macroblock type"};
      if (!noPattern) m.pattern = b_.get(6);
      if (kind && m.pattern && b_.bit()) { qp_ = clip3(1, 31, qp_ + (b_.bit() ? 2 : -2)); m.qp = qp_; }
    }
    if (!plain && l_.interlaced) {
      if (m.pattern) m.fieldDct = b_.bit();
      if (kind) {
        m.field = b_.bit();
        if (m.field) for (int l = 0; l < 2; l++) if (l ? kind != 3 : kind != 2) { m.from[l] = b_.bit(); m.from[l] |= b_.bit() << 1; }
      }
    }
    if (!kind) direct(later, plain);
    else {
      m.use = kind == 1 ? 3 : kind == 2 ? 2 : 1;
      for (int l = 0; l < 2; l++) if (m.use >> l & 1) {
        const int f = h_.code[l]; Mv* v = m.mv[l]; Mv* p = last_[l];
        if (m.field) for (int i = 0; i < 2; i++) {
          v[i].x = p[i].x = vector(p[i].x, f);
          v[i].y = vector(p[i].y / 2, f); p[i].y = v[i].y * 2;
        } else {
          Mv q; q.x = vector(p[0].x, f); q.y = vector(p[0].y, f);
          p[0] = p[1] = q;
          for (int i = 0; i < 4; i++) v[i] = q;
        }
      }
    }
    if (m.pattern) for (int i = 0; i < 6; i++) if (m.pattern >> (5 - i) & 1) residual(i);
  }
  // Follows the vectors of the later picture, shortened to the moment of this one.
  void direct(const Mb& later, bool plain) {
    Mb& m = *m_;
    int dx = 0, dy = 0;
    if (!plain) { dx = vector(0, 1); dy = vector(0, 1); }
    m.use = 3;
    auto split = [&](Mv p, int tb, int td, Mv& f, Mv& b) {
      if (td <= 0) td = 1;
      f.x = p.x * tb / td + dx; f.y = p.y * tb / td + dy;
      b.x = dx ? f.x - p.x : p.x * (tb - td) / td; b.y = dy ? f.y - p.y : p.y * (tb - td) / td;
    };
    if (!later.intra && later.field) {
      m.field = true; m.from[0] = later.from[0]; m.from[1] = 2;
      for (int i = 0; i < 2; i++) {
        const int from = later.from[0] >> i & 1, d = h_.topFirst ? i - from : from - i;
        split(later.mv[0][i], h_.fieldTrb + d, h_.fieldTrd + d, m.mv[0][i], m.mv[1][i]);
      }
      return;
    }
    m.four = l_.quarter || (!later.intra && later.four);
    for (int i = 0; i < 4; i++) split(later.intra ? Mv() : later.mv[0][i], h_.trb, h_.trd, m.mv[0][i], m.mv[1][i]);
  }

  // ---- Data in parts: first the kinds and vectors (or averages) of a whole packet, then the rest
  int parts(int n) {
    const int total = l_.mw * l_.mh, begin = n; const bool intra = h_.type == kI;
    struct Extra { bool ac = false, dc = false, quant = false; int avg[6]; };
    std::vector<Extra> e;
    const uint32_t mark = intra ? 0x6B001 : 0x1F001; const int bits = intra ? 19 : 17;
    std::vector<int> kind;
    while (n < total) {
      if (b_.peek(bits) == mark) break;
      place(n); e.emplace_back(); kind.push_back(-1); Extra& x = e.back();
      Mb& m = *m_;
      if (!intra && b_.bit()) { left(); n++; continue; }
      const int v = kinds(intra).read(b_);
      if (v >> 2 == kStuffing) { e.pop_back(); kind.pop_back(); continue; }
      kind.back() = v >> 2; m.pattern = v & 3; m.use = 1;
      if (intra) {
        if (kind.back() == kIntraQ) { static const int8_t d[4] = {-1, -2, 1, 2}; x.dc = qp_ < h_.dcLimit; qp_ = clip3(1, 31, qp_ + d[b_.get(2)]); m.qp = qp_; } else x.dc = qp_ < h_.dcLimit;
        if (x.dc) for (int i = 0; i < 6; i++) x.avg[i] = readAverage(i);
        m.intra = true;
      } else if (kind.back() < kIntra) move(kind.back());
      else m.intra = true;
      if (b_.overrun()) throw Bad{"picture data"};
      n++;
    }
    if (b_.get(bits) != mark) throw Bad{"parts"};
    const int end = n;
    // Second part: which blocks are coded, quantisers, averages of intra blocks
    for (int k = begin; k < end; k++) {
      Extra& x = e[k - begin]; Mb& m = mb_[k]; const int t = kind[k - begin];
      if (t < 0) { m.qp = qp_; continue; }
      if (intra) { x.ac = b_.bit(); m.pattern |= patterns().read(b_) << 2; continue; }
      if (t >= kIntra) x.ac = b_.bit();
      const int p = patterns().read(b_);
      m.pattern |= (t >= kIntra ? p : 15 - p) << 2;
      if (t >= kIntra) x.dc = qp_ < h_.dcLimit;
      if (t == kInterQ || t == kIntraQ) { static const int8_t d[4] = {-1, -2, 1, 2}; qp_ = clip3(1, 31, qp_ + d[b_.get(2)]); }
      m.qp = qp_;
      if (t >= kIntra && x.dc) for (int i = 0; i < 6; i++) x.avg[i] = readAverage(i);
    }
    // Third part: coefficients
    for (int k = begin; k < end; k++) {
      const Extra& x = e[k - begin];
      n_ = k; x_ = k % l_.mw; y_ = k / l_.mw; m_ = &mb_[k];
      if (m_->intra) intraBlocks(x.ac, x.dc, x.avg);
      else if (m_->pattern) for (int i = 0; i < 6; i++) if (m_->pattern >> (5 - i) & 1) residual(i);
      if (b_.overrun()) throw Bad{"picture data"};
    }
    return end;
  }

  Job& j_; const Layer& l_; const Header& h_;
  Bits b_; std::vector<Mb>& mb_;
  int qp_, n_ = 0, x_ = 0, y_ = 0, first_ = 0, stamp_ = 0;
  Mb* m_ = nullptr;
  Mv last_[2][2];
  std::vector<Keep> keep_;
};
void Job::read() {
  for (auto& m : pic->mb) { m = Mb(); m.use = 1; m.skipped = true; }  // what never arrives repeats the picture before
  coef.clear();
  Reader(*this).picture();
  data.clear(); data.shrink_to_fit();
}

// ---- Quarter samples: eight taps that never look outside the block, its border is mirrored instead.
// `step` between samples of a line, `a` and `o` move on by as and os per line.
template <int N> void lowpass(uint8_t* o, int os, const uint8_t* a, int as, int step, int lines, int ostep, int round) {
  for (int j = 0; j < lines; j++, a += as, o += os) {
    int v[N + 7];
    for (int i = 0; i <= N; i++) v[i + 3] = a[i * step];
    for (int i = 0; i < 3; i++) { v[2 - i] = v[3 + i]; v[N + 4 + i] = v[N + 3 - i]; }
    for (int i = 0; i < N; i++) {
      const int* q = v + i;
      const int s = (20 * (q[3] + q[4]) - 6 * (q[2] + q[5]) + 3 * (q[1] + q[6]) - (q[0] + q[7]) + 15 + round) >> 5;
      o[i * ostep] = s < 0 ? 0 : s > 255 ? 255 : s;
    }
  }
}
template <int N> void quarterPel(uint8_t* d, int ds, const uint8_t* a, int as, int fx, int fy, bool mix, int round) {
  uint8_t h[17 * 16], v[16 * 16]; const int rows = fy ? N + 1 : N;
  auto mean = [&](uint8_t* o, int os, const uint8_t* p, int ps, int lines) { for (int y = 0; y < lines; y++) for (int x = 0; x < N; x++) o[y * os + x] = (o[y * os + x] + p[y * ps + x] + round) >> 1; };
  if (!fx) for (int y = 0; y < rows; y++) memcpy(h + y * 16, a + y * as, N);
  else {
    lowpass<N>(h, 16, a, as, 1, rows, 1, round);
    if (fx & 1) mean(h, 16, a + (fx == 3), as, rows);
  }
  const uint8_t* r = h;
  if (fy) {
    lowpass<N>(v, 1, h, 1, 16, N, 16, round);
    if (fy & 1) mean(v, 16, h + (fy == 3 ? 16 : 0), 16, N);
    r = v;
  }
  for (int y = 0; y < N; y++) if (mix) for (int x = 0; x < N; x++) d[y * ds + x] = (d[y * ds + x] + r[y * 16 + x] + 1) >> 1; else memcpy(d + y * ds, r + y * 16, N);
}

void Job::row(int y) {
  const Planes& px = *pic->px;
  static const uint8_t six[16] = {0, 0, 0, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 2, 2};
  for (int x = 0; x < l.mw; x++) {
    const Mb& m = pic->mb[(size_t)y * l.mw + x];
    const int st[3] = {px.stride[0], px.stride[1], px.stride[2]};
    uint8_t* const o[3] = {px.p[0] + (size_t)y * 16 * st[0] + x * 16, px.p[1] + (size_t)y * 8 * st[1] + x * 8, px.p[2] + (size_t)y * 8 * st[2] + x * 8};
    // Copies from plane c of a reference. Field copies use every second line, but beyond the border both fields
    // see the outermost line of the picture, as Xvid and FFmpeg do.
    uint8_t edge[20 * 20];
    auto fetch = [&](const Planes& r, int c, int sx, int sy, int w, int n, int field, int* as) -> const uint8_t* {
      const int lines = field ? 2 : 1, W = r.stride[c], H = (c ? r.h / 2 : r.h) / lines; const uint8_t* p = r.p[c] + (field == 2 ? W : 0);
      if (sx >= 0 && sy >= 0 && sx + w <= W && sy + n <= H) { *as = W * lines; return p + (size_t)sy * W * lines + sx; }
      for (int j = 0; j < n; j++) { const uint8_t* q = r.p[c] + (size_t)clip3(0, H * lines - 1, (sy + j) * lines + (field == 2)) * W; for (int i = 0; i < w; i++) edge[j * 20 + i] = q[clip3(0, W - 1, sx + i)]; }
      *as = 20; return edge;
    };
    const int round = 1 - h.round;
    auto half = [&](const Planes& r, int c, uint8_t* d, int ds, int px_, int py, int w, int n, int vx, int vy, int field, bool mix) {
      int as; const uint8_t* a = fetch(r, c, px_ + (vx >> 1), py + (vy >> 1), w + 1, n + 1, field, &as);
      halfPel(d, ds, a, as, w, n, vx & 1, vy & 1, mix, round);
    };
    bool mix = false;
    if (!m.intra) for (int k = 0; k < 2; k++) if (m.use >> k & 1) {
      // A picture between two others points forward to the older one.
      const PicP& rp = ref[h.type == kB ? k : 0];
      if (!rp || !rp->px || rp->px->w != px.w || rp->px->h != px.h) { pic->corrupt = true; continue; }
      const Planes& r = *rp->px;
      if (m.skipped) { for (int c = 0; c < 3; c++) { const int n = c ? 8 : 16; for (int j = 0; j < n; j++) memcpy(o[c] + j * st[c], r.p[c] + (size_t)(y * n + j) * st[c] + x * n, n); } continue; }
      if (m.global) {
        const Sprite& s = h.sprite; const int acc = l.accuracy, sh = acc + 1, one = 1 << sh, bias = (1 << (2 * acc + 1)) - h.round;
        for (int c = 0; c < 3; c++) {
          const int n = c ? 8 : 16, W = px.stride[c], H = c ? px.h / 2 : px.h;
          for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
            const int X = x * n + i, Y = y * n + j; int64_t u, v;
            if (s.simple) { u = (int64_t)X * one + s.offset[c > 0][0]; v = (int64_t)Y * one + s.offset[c > 0][1]; }
            else { u = (s.offset[c > 0][0] + s.delta[0][0] * X + s.delta[0][1] * Y) >> 16; v = (s.offset[c > 0][1] + s.delta[1][0] * X + s.delta[1][1] * Y) >> 16; }
            const int fx = (int)(u & (one - 1)), fy = (int)(v & (one - 1)), ax = (int)(u >> sh), ay = (int)(v >> sh);
            const uint8_t *p = r.p[c] + (size_t)clip3(0, H - 1, ay) * W, *q = r.p[c] + (size_t)clip3(0, H - 1, ay + 1) * W; const int x0 = clip3(0, W - 1, ax), x1 = clip3(0, W - 1, ax + 1);
            o[c][j * st[c] + i] = ((p[x0] * (one - fx) + p[x1] * fx) * (one - fy) + (q[x0] * (one - fx) + q[x1] * fx) * fy + bias) >> (2 * sh);
          }
        }
        continue;
      }
      const Mv* v = m.mv[k]; const bool q4 = l.quarter;
      if (m.field) {
        for (int f = 0; f < 2; f++) {
          const int from = 1 + (m.from[k] >> f & 1);
          uint8_t* d = o[0] + f * st[0];
          if (q4) for (int b = 0; b < 2; b++) {
            int as; const uint8_t* a = fetch(r, 0, x * 16 + b * 8 + (v[f].x >> 2), y * 8 + (v[f].y >> 2), 9, 9, from, &as);
            quarterPel<8>(d + b * 8, 2 * st[0], a, as, v[f].x & 3, v[f].y & 3, mix, round);
          } else half(r, 0, d, 2 * st[0], x * 16, y * 8, 16, 8, v[f].x, v[f].y, from, mix);
          int cx = v[f].x, cy = v[f].y; if (q4) { cx /= 2; cy >>= 1; }
          cx = (cx >> 1) | (cx & 1); cy = (cy >> 1) | (cy & 1);
          for (int c = 1; c < 3; c++) half(r, c, o[c] + f * st[c], 2 * st[c], x * 8, y * 4, 8, 4, cx, cy, from, mix);
        }
      } else {
        int cx = 0, cy = 0;
        if (m.four) {
          for (int i = 0; i < 4; i++) {
            const int bx = (i & 1) * 8, by = (i >> 1) * 8; uint8_t* d = o[0] + by * st[0] + bx;
            if (q4) { int as; const uint8_t* a = fetch(r, 0, x * 16 + bx + (v[i].x >> 2), y * 16 + by + (v[i].y >> 2), 9, 9, 0, &as); quarterPel<8>(d, st[0], a, as, v[i].x & 3, v[i].y & 3, mix, round); }
            else half(r, 0, d, st[0], x * 16 + bx, y * 16 + by, 8, 8, v[i].x, v[i].y, 0, mix);
            cx += q4 ? v[i].x / 2 : v[i].x; cy += q4 ? v[i].y / 2 : v[i].y;
          }
          auto small = [&](int a) { const int b = abs(a), s = six[b & 15] + ((b >> 3) & ~1); return a < 0 ? -s : s; };
          cx = small(cx); cy = small(cy);
        } else {
          if (q4) { int as; const uint8_t* a = fetch(r, 0, x * 16 + (v[0].x >> 2), y * 16 + (v[0].y >> 2), 17, 17, 0, &as); quarterPel<16>(o[0], st[0], a, as, v[0].x & 3, v[0].y & 3, mix, round); }
          else half(r, 0, o[0], st[0], x * 16, y * 16, 16, 16, v[0].x, v[0].y, 0, mix);
          cx = q4 ? v[0].x / 2 : v[0].x; cy = q4 ? v[0].y / 2 : v[0].y;
          cx = (cx >> 1) | (cx & 1); cy = (cy >> 1) | (cy & 1);
        }
        for (int c = 1; c < 3; c++) half(r, c, o[c], st[c], x * 8, y * 8, 8, 8, cx, cy, 0, mix);
      }
      mix = true;
    }
    if (!m.coef) continue;
    const int16_t* f = &coef[(size_t)(m.coef - 1) * 384];
    for (int i = 0; i < 6; i++) if (m.pattern >> (5 - i) & 1) {
      const bool flat = m.flat >> i & 1;
      if (i > 3) { idct8(f + i * 64, o[i - 3], st[1], !m.intra, flat); continue; }
      uint8_t* d = o[0] + (i & 1) * 8 + (m.fieldDct ? (i >> 1) * st[0] : (i >> 1) * 8 * st[0]);
      idct8(f + i * 64, d, m.fieldDct ? 2 * st[0] : st[0], !m.intra, flat);
    }
  }
}
void Job::draw(Workers& pool) {
  pool.rows(l.mh, [&](int y) { row(y); });
  ref[0].reset(); ref[1].reset(); pic.reset();
}

class Mpeg4 final : public VideoDecoder {
 public:
  explicit Mpeg4(int threads) : pipe_(threads, 1) {}
  bool configure(const uint8_t* d, size_t n) override { return feed(d, n, false); }
  bool decode(const uint8_t* d, size_t n, int64_t pts) override {
    draining_ = false;
    if (!err_.empty()) return false;
    pictures_ = empty_ = 0;
    if (!feed(d, n, true)) return false;
    // Some files pack two pictures into one piece and leave the next one empty. Sorted times fit both kinds.
    if (pictures_) { times_.push(pts); spare_ += pictures_ - 1; }
    else if (empty_ && spare_ > 0) { times_.push(pts); spare_--; }
    settle();
    return true;
  }
  bool next(Frame* f) override {
    if (out_.empty()) return false;
    auto& s = out_.front(); PicP p = s.first;
    if (p->job) { if (!draining_ && !pipe_.done(*p->job)) return false; pipe_.wait(*p->job); }
    const int64_t pts = s.second;
    out_.pop_front();
    *f = Frame();
    f->width = l_.w; f->height = l_.h; f->interlaced = p->interlaced;
    for (int i = 0; i < 3; i++) { f->plane[i] = p->px->p[i]; f->stride[i] = p->px->stride[i]; }
    f->pts = pts; f->corrupt = p->corrupt; f->colorspace = l_.colorspace; f->owner = p->px;
    return true;
  }
  void drain() override { if (held_) { ready_.push_back(held_); held_.reset(); } settle(true); draining_ = true; }
  void flush() override { out_.clear(); ready_.clear(); held_.reset(); ref_[0].reset(); ref_[1].reset(); times_ = {}; spare_ = 0; start_ = true; }
  void setThreads(int n) override { pipe_.setThreads(n); }
  void setEase(int level) override { ease_ = level; }
  void work(uint64_t* n, uint64_t* p) const override { pipe_.work(n, p); }
  void pace(uint64_t* r, uint64_t* d) const override { pipe_.pace(r, d); }
  void crew(std::vector<int>* r, std::vector<int>* p) override { pipe_.crew(r, p); }
  const std::string& error() const override { return err_; }

 private:
  void settle(bool all = false) {
    while (!ready_.empty() && (!times_.empty() || all)) {
      if (!times_.empty()) { lastTime_ = times_.top(); times_.pop(); }
      out_.push_back({ready_.front(), lastTime_}); ready_.pop_front();
    }
  }
  bool feed(const uint8_t* d, size_t n, bool pictures) {
    auto start = [&](size_t k) { while (k + 3 < n && !(d[k] == 0 && d[k + 1] == 0 && d[k + 2] == 1)) k++; return k + 3 < n ? k : n; };
    for (size_t i = start(0); i < n;) {
      const size_t b = i + 3, e = start(b);
      try {
        Bits s(d + b + 1, e - b - 1); const int code = d[b];
        if (code >= 0x20 && code <= 0x2F) layer(s);
        else if (code == 0xB5) object(s);
        else if (code == 0xB3) { const int h = s.get(5), m = s.get(6); s.bit(); base_ = (h * 60 + m) * 60 + (int)s.get(6); }
        else if (code == 0xB6 && pictures) picture(s, d + b + 1, e - b - 1);
      } catch (const Bad&) { }
      catch (const Unsupported& u) { err_ = u.why; return false; }
      i = e;
    }
    return true;
  }
  void object(Bits& b) {
    if (b.bit()) { verid_ = b.get(4); b.get(3); }
    if (b.get(4) != 1) return;
    if (b.bit()) { b.get(3); b.bit(); if (b.bit()) { b.get(16); const int m = b.get(8); colorspace_ = m == 1 ? 2 : m == 5 || m == 6 ? 1 : 0; } }
  }
  void layer(Bits& b) {
    Layer l; int id = verid_;
    memcpy(l.matrix[0], kIntraMatrix, 64); memcpy(l.matrix[1], kInterMatrix, 64);
    b.bit(); b.get(8);
    if (b.bit()) { id = b.get(4); b.get(3); }
    if (b.get(4) == 15) b.get(16);
    if (b.bit()) { b.get(2); l.lowDelay = b.bit(); if (b.bit()) { b.get(16); b.get(16); b.get(16); b.get(15); b.get(16); } }
    if (b.get(2)) throw Unsupported{"video objects of any shape are not covered"};
    b.bit(); l.resolution = b.get(16); b.bit();
    if (!l.resolution) throw Bad{"time resolution"};
    while (1 << l.timeBits < l.resolution) l.timeBits++;
    if (b.bit()) b.get(l.timeBits);
    b.bit(); l.w = b.get(13); b.bit(); l.h = b.get(13); b.bit();
    if (l.w < 16 || l.h < 16 || l.w > 4096 || l.h > 4096) throw Unsupported{"this picture size is not covered"};
    l.mw = (l.w + 15) / 16; l.mh = (l.h + 15) / 16;
    l.interlaced = b.bit();
    if (!b.bit()) throw Unsupported{"overlapped motion is not covered"};
    l.sprite = b.get(id == 1 ? 1 : 2);
    if (l.sprite) {
      if (l.sprite != 2) throw Unsupported{"static sprites are not covered"};
      l.points = b.get(6); l.accuracy = b.get(2); if (b.bit()) throw Unsupported{"changing sprite brightness is not covered"};
      if (l.points > 3) throw Unsupported{"perspective movement is not covered"};
    }
    if (b.bit()) throw Unsupported{"more than 8 bits per sample are not covered"};
    if ((l.matrixQuant = b.bit())) for (int k = 0; k < 2; k++) if (b.bit()) {
      int last = 0;
      for (int i = 0; i < 64; i++) { const int v = b.get(8); if (!v) { for (; i < 64; i++) l.matrix[k][kScan[0][i]] = last; break; } l.matrix[k][kScan[0][i]] = last = v; }
    }
    if (id != 1) l.quarter = b.bit();
    if (!b.bit()) throw Unsupported{"complexity estimates are not covered"};
    l.resync = !b.bit(); l.split = b.bit();
    if (l.split && b.bit()) throw Unsupported{"reversible codes are not covered"};
    if (id != 1) { if (b.bit()) throw Unsupported{"new prediction is not covered"}; if (b.bit()) throw Unsupported{"reduced resolution is not covered"}; }
    if (b.bit()) throw Unsupported{"scalable video is not covered"};
    if (b.overrun()) throw Bad{"layer"};
    l.colorspace = colorspace_;
    if (l.mw != l_.mw || l.mh != l_.mh) { free_.clear(); ref_[0].reset(); ref_[1].reset(); if (held_) { ready_.push_back(held_); held_.reset(); } start_ = true; }
    l_ = l; known_ = true;
  }
  void picture(Bits& b, const uint8_t* d, size_t n) {
    if (!known_) return;
    Header h;
    h.type = b.get(2);
    // The clock: whole seconds are counted from the last picture that others refer to.
    int seconds = 0; while (b.bit()) if (++seconds > 1000 || b.overrun()) throw Bad{"time"};
    b.bit(); const int part = b.get(l_.timeBits); b.bit();
    int64_t now;
    if (h.type != kB) { olderBase_ = base_; base_ += seconds; now = (int64_t)base_ * l_.resolution + part; }
    else now = (int64_t)(olderBase_ + seconds) * l_.resolution + part;
    if (!b.bit()) { empty_++; return; }
    if (h.type == kP || (h.type == kS && l_.sprite == 2)) h.round = b.bit();
    static const uint8_t limit[8] = {99, 13, 15, 17, 19, 21, 23, 0};
    h.dcLimit = limit[b.get(3)];
    if (l_.interlaced) { h.topFirst = b.bit(); h.columns = b.bit(); }
    if (h.type == kS) { if (l_.sprite != 2) throw Unsupported{"static sprites are not covered"}; path(b, h.sprite); }
    h.quant = b.get(5); if (!h.quant) throw Bad{"quantiser"};
    if (h.type != kI) { h.code[0] = b.get(3); if (!h.code[0]) throw Bad{"vector range"}; }
    if (h.type == kB) { h.code[1] = b.get(3); if (!h.code[1]) throw Bad{"vector range"}; }
    if (start_ && h.type != kI) return;
    if (h.type == kB) {
      if (!ref_[0] || !ref_[1]) return;
      if (ease_ >= 2) { if (spare_ > 0) spare_--; return; }
      h.trd = (int)(time_[1] - time_[0]); h.trb = (int)(now - time_[0]);
      if (h.trd <= 0 || h.trb <= 0 || h.trb >= h.trd) { h.trd = std::max(2, h.trd); h.trb = clip3(1, h.trd - 1, h.trb); }
      if (!frame_) frame_ = h.trb;
      auto at = [&](int64_t t) { return (int)nearest64(t, frame_); };
      h.fieldTrd = (at(time_[1]) - at(time_[0])) * 2; h.fieldTrb = (at(now) - at(time_[0])) * 2;
      if (h.fieldTrd <= h.fieldTrb || h.fieldTrb <= 1) { h.fieldTrb = 2; h.fieldTrd = 4; }
    } else { time_[0] = time_[1]; time_[1] = now; start_ = false; }
    auto p = std::make_shared<Pic>();
    p->px = take(); p->mb.resize((size_t)l_.mw * l_.mh); p->interlaced = l_.interlaced;
    auto j = std::make_shared<Job>();
    j->l = l_; j->h = h; j->pic = p; j->data.assign(d, d + n); j->at = b.pos();
    if (h.type == kB) { j->ref[0] = ref_[0]; j->ref[1] = ref_[1]; ready_.push_back(p); }
    else {
      j->ref[0] = ref_[1]; ref_[0] = ref_[1]; ref_[1] = p;
      if (l_.lowDelay) ready_.push_back(p); else { if (held_) ready_.push_back(held_); held_ = p; }
    }
    p->job = j; pictures_++;
    pipe_.submit(j);
  }
  // Where the corners of the picture came from (ISO/IEC 14496-2, 7.8).
  void path(Bits& b, Sprite& s) {
    int d[3][2] = {};
    for (int i = 0; i < l_.points; i++) for (int k = 0; k < 2; k++) {
      const int size = paths().read(b);
      if (size) { const int v = b.get(size); d[i][k] = v < 1 << (size - 1) ? v - (1 << size) + 1 : v; }
      b.bit();
    }
    const int acc = l_.accuracy, a = 2 << acc, rho = 3 - acc, r = 16 / a; const int64_t w = l_.w, h = l_.h;
    int alpha = 0, beta = 0; while (1 << alpha < w) alpha++; while (1 << beta < h) beta++;
    const int64_t w2 = 1ll << alpha, h2 = 1ll << beta;
    // Corners in the reference, in units of the sprite accuracy
    int64_t c[3][2];
    for (int k = 0; k < 2; k++) {
      c[0][k] = (int64_t)(a >> 1) * d[0][k];
      c[1][k] = (int64_t)(a >> 1) * (2 * (k ? 0 : w) + d[0][k] + d[1][k]);
      c[2][k] = (int64_t)(a >> 1) * (2 * (k ? h : 0) + d[0][k] + d[2][k]);
    }
    s = Sprite();
    if (l_.points < 2) {
      for (int k = 0; k < 2; k++) { s.offset[0][k] = c[0][k]; s.offset[1][k] = (c[0][k] >> 1) | (c[0][k] & 1); }
      return;
    }
    // Virtual corners at powers of two
    int64_t v[2][2];
    v[0][0] = 16 * w2 + nearest64((w - w2) * (r * c[0][0]) + w2 * (r * c[1][0] - 16 * w), w);
    v[0][1] = nearest64((w - w2) * (r * c[0][1]) + w2 * (r * c[1][1]), w);
    v[1][0] = nearest64((h - h2) * (r * c[0][0]) + h2 * (r * c[2][0]), h);
    v[1][1] = 16 * h2 + nearest64((h - h2) * (r * c[0][1]) + h2 * (r * c[2][1] - 16 * h), h);
    int shift;
    if (l_.points == 2) {
      shift = alpha + rho;
      const int64_t ex = v[0][0] - r * c[0][0], ey = v[0][1] - r * c[0][1];
      s.offset[0][0] = (c[0][0] * (1ll << shift)) + (1ll << (shift - 1)); s.offset[0][1] = (c[0][1] * (1ll << shift)) + (1ll << (shift - 1));
      s.offset[1][0] = ex - ey + 2 * w2 * r * c[0][0] - 16 * w2 + (1ll << (shift + 1));
      s.offset[1][1] = ey + ex + 2 * w2 * r * c[0][1] - 16 * w2 + (1ll << (shift + 1));
      s.delta[0][0] = ex; s.delta[0][1] = -ey; s.delta[1][0] = ey; s.delta[1][1] = ex;
    } else {
      const int least = std::min(alpha, beta); const int64_t w3 = w2 >> least, h3 = h2 >> least;
      shift = alpha + beta + rho - least;
      s.delta[0][0] = (v[0][0] - r * c[0][0]) * h3; s.delta[0][1] = (v[1][0] - r * c[0][0]) * w3;
      s.delta[1][0] = (v[0][1] - r * c[0][1]) * h3; s.delta[1][1] = (v[1][1] - r * c[0][1]) * w3;
      for (int k = 0; k < 2; k++) {
        s.offset[0][k] = c[0][k] * (1ll << shift) + (1ll << (shift - 1));
        s.offset[1][k] = s.delta[k][0] + s.delta[k][1] + 2 * w2 * h3 * r * c[0][k] - 16 * w2 * h3 + (1ll << (shift + 1));
      }
    }
    const int64_t still = (int64_t)a << shift;
    if (s.delta[0][0] == still && !s.delta[0][1] && !s.delta[1][0] && s.delta[1][1] == still) {
      for (int k = 0; k < 2; k++) { s.offset[0][k] >>= shift; s.offset[1][k] >>= shift + 2; }
      return;
    }
    s.simple = false;
    auto lift = [](int64_t x, int by) { return by >= 0 ? x * (1ll << by) : x >> -by; };
    for (int k = 0; k < 2; k++) { s.offset[0][k] = lift(s.offset[0][k], 16 - shift); s.offset[1][k] = lift(s.offset[1][k], 14 - shift); for (int64_t& q : s.delta[k]) q = lift(q, 16 - shift); }
  }
  std::shared_ptr<Planes> take() {
    for (auto& q : free_) if (q.use_count() == 1) return q;
    free_.push_back(std::make_shared<Planes>(l_.mw * 16, l_.mh * 16));
    return free_.back();
  }

  std::string err_;
  Layer l_; int verid_ = 1, colorspace_ = 0, base_ = 0, olderBase_ = 0, ease_ = 0, pictures_ = 0, empty_ = 0, spare_ = 0, frame_ = 0;
  int64_t time_[2] = {}, lastTime_ = 0;
  bool known_ = false, start_ = true, draining_ = false;
  PicP ref_[2], held_;
  std::deque<PicP> ready_; std::deque<std::pair<PicP, int64_t>> out_;
  std::priority_queue<int64_t, std::vector<int64_t>, std::greater<int64_t>> times_;
  std::vector<std::shared_ptr<Planes>> free_;
  Pipe pipe_;  // last: its threads use everything above
};

}  // namespace
}  // namespace mpeg4

std::unique_ptr<VideoDecoder> createMpeg4(int threads) { return std::make_unique<mpeg4::Mpeg4>(threads); }

}  // namespace aidx
