// AIDX MPEG-1 and MPEG-2 decoder: progressive and interlaced, 4:2:0, 4:2:2 and 4:4:4, as on DVD and in broadcasts.
//
// Slices do not depend on each other, so they are read and drawn in one go, spread over all workers.
#include <algorithm>
#include <array>
#include <cstring>
#include <deque>
#include <string>
#include "aidx.h"
#include "bits.h"
#include "idct8.h"
#include "pipe.h"

namespace aidx {
namespace mpeg2 {
namespace {

struct Bad { const char* why; };
struct Unsupported { const char* why; };

// ---- Code tables (ISO/IEC 13818-2, annex B). Written as text: value then code.
struct Vlc {
  int bits = 0;
  std::vector<int16_t> t;  // value << 5 | length, 0 when no code starts like this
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
  int read(Bits& b) const {
    const int v = t[b.peek(bits)];
    if (!v) throw Bad{"code"};
    b.skip(v & 31);
    return v >> 5;
  }
};
const Vlc& steps() {
  static const Vlc v{{1,"1"},{2,"011"},{3,"010"},{4,"0011"},{5,"0010"},{6,"00011"},{7,"00010"},{8,"0000111"},{9,"0000110"},{10,"00001011"},{11,"00001010"},{12,"00001001"},{13,"00001000"},{14,"00000111"},{15,"00000110"},
    {16,"0000010111"},{17,"0000010110"},{18,"0000010101"},{19,"0000010100"},{20,"0000010011"},{21,"0000010010"},{22,"00000100011"},{23,"00000100010"},{24,"00000100001"},{25,"00000100000"},{26,"00000011111"},{27,"00000011110"},
    {28,"00000011101"},{29,"00000011100"},{30,"00000011011"},{31,"00000011010"},{32,"00000011001"},{33,"00000011000"},{34,"00000001000"},{35,"00000001111"}};
  return v;
}
enum { kIntra = 1, kPattern = 2, kBack = 4, kForward = 8, kQuant = 16 };
const Vlc& types(int kind) {
  static const Vlc i{{kIntra,"1"},{kIntra | kQuant,"01"}};
  static const Vlc p{{kForward | kPattern,"1"},{kPattern,"01"},{kForward,"001"},{kIntra,"00011"},{kForward | kPattern | kQuant,"00010"},{kPattern | kQuant,"00001"},{kIntra | kQuant,"000001"}};
  static const Vlc b{{kForward | kBack,"10"},{kForward | kBack | kPattern,"11"},{kBack,"010"},{kBack | kPattern,"011"},{kForward,"0010"},{kForward | kPattern,"0011"},{kIntra,"00011"},
    {kForward | kBack | kPattern | kQuant,"00010"},{kForward | kPattern | kQuant,"000011"},{kBack | kPattern | kQuant,"000010"},{kIntra | kQuant,"000001"}};
  return kind == 1 ? i : kind == 2 ? p : b;
}
const Vlc& patterns() {
  static const Vlc v{{60,"111"},{4,"1101"},{8,"1100"},{16,"1011"},{32,"1010"},{12,"10011"},{48,"10010"},{20,"10001"},{40,"10000"},{28,"01111"},{44,"01110"},{52,"01101"},{56,"01100"},{1,"01011"},{61,"01010"},{2,"01001"},{62,"01000"},
    {24,"001111"},{36,"001110"},{3,"001101"},{63,"001100"},{5,"0010111"},{9,"0010110"},{17,"0010101"},{33,"0010100"},{6,"0010011"},{10,"0010010"},{18,"0010001"},{34,"0010000"},{7,"00011111"},{11,"00011110"},{19,"00011101"},{35,"00011100"},
    {13,"00011011"},{49,"00011010"},{21,"00011001"},{41,"00011000"},{14,"00010111"},{50,"00010110"},{22,"00010101"},{42,"00010100"},{15,"00010011"},{51,"00010010"},{23,"00010001"},{43,"00010000"},{25,"00001111"},{37,"00001110"},
    {26,"00001101"},{38,"00001100"},{29,"00001011"},{45,"00001010"},{53,"00001001"},{57,"00001000"},{30,"00000111"},{46,"00000110"},{54,"00000101"},{58,"00000100"},{31,"000000111"},{47,"000000110"},{55,"000000101"},{59,"000000100"},
    {27,"000000011"},{39,"000000010"},{0,"000000001"}};
  return v;
}
const Vlc& motions() {
  static const Vlc v{{0,"1"},{1,"01"},{2,"001"},{3,"0001"},{4,"000011"},{5,"0000101"},{6,"0000100"},{7,"0000011"},{8,"000001011"},{9,"000001010"},{10,"000001001"},{11,"0000010001"},{12,"0000010000"},{13,"0000001111"},{14,"0000001110"},{15,"0000001101"},{16,"0000001100"}};
  return v;
}
const Vlc& averages(bool colour) {
  static const Vlc y{{0,"100"},{1,"00"},{2,"01"},{3,"101"},{4,"110"},{5,"1110"},{6,"11110"},{7,"111110"},{8,"1111110"},{9,"11111110"},{10,"111111110"},{11,"111111111"}};
  static const Vlc c{{0,"00"},{1,"01"},{2,"10"},{3,"110"},{4,"1110"},{5,"11110"},{6,"111110"},{7,"1111110"},{8,"11111110"},{9,"111111110"},{10,"1111111110"},{11,"1111111111"}};
  return colour ? c : y;
}
// Coefficients: run and level, without the sign.
struct Coefs {
  struct Entry { uint8_t run, level, bits; };  // level 0: end of block, 255: written out, bits 0: no code
  std::vector<Entry> t;
  Coefs(bool second) : t(65536, Entry{0, 0, 0}) {
    auto put = [&](int run, int level, uint32_t code, int n) { for (uint32_t k = code << (16 - n); k < (code + 1) << (16 - n); k++) t[k] = {(uint8_t)run, (uint8_t)level, (uint8_t)n}; };
    auto text = [&](int run, int level, const char* s) { uint32_t v = 0; int n = 0; for (; s[n]; n++) v = v << 1 | (s[n] - '0'); put(run, level, v, n); };
    put(0, 255, 1, 6);
    // Long codes, the same in both tables
    for (int i = 0; i < 16; i++) put(0, 16 + i, 31 - i, 14);
    for (int i = 0; i < 9; i++) put(0, 32 + i, 24 - i, 15);
    for (int i = 0; i < 7; i++) put(1, 8 + i, 31 - i, 15);
    for (int i = 0; i < 4; i++) put(1, 15 + i, 19 - i, 16);
    put(1, 6, 22, 13); put(1, 7, 21, 13); put(2, 5, 20, 13); put(3, 4, 19, 13); put(5, 3, 18, 13); put(9, 2, 17, 13); put(10, 2, 16, 13);
    put(6, 3, 20, 16);
    for (int i = 0; i < 6; i++) put(11 + i, 2, 26 - i, 16);
    for (int i = 0; i < 5; i++) { put(22 + i, 1, 31 - i, 13); put(27 + i, 1, 31 - i, 16); }
    put(3, 3, 28, 12); put(4, 3, 18, 12); put(6, 2, 30, 12); put(7, 2, 21, 12); put(8, 2, 17, 12);
    put(17, 1, 31, 12); put(18, 1, 26, 12); put(19, 1, 25, 12); put(20, 1, 23, 12); put(21, 1, 22, 12);
    if (!second) {
      text(0, 0, "10"); text(0, 1, "11"); text(0, 2, "0100"); text(0, 3, "00101"); text(0, 4, "0000110"); text(0, 5, "00100110"); text(0, 6, "00100001"); text(0, 7, "0000001010");
      put(0, 8, 29, 12); put(0, 9, 24, 12); put(0, 10, 19, 12); put(0, 11, 16, 12); for (int i = 0; i < 4; i++) put(0, 12 + i, 26 - i, 13);
      text(1, 1, "011"); text(1, 2, "000110"); text(1, 3, "00100101"); text(1, 4, "0000001100"); put(1, 5, 27, 12);
      text(2, 1, "0101"); text(2, 2, "0000100"); text(2, 3, "0000001011"); put(2, 4, 20, 12);
      text(3, 1, "00111"); text(3, 2, "00100100"); text(4, 1, "00110"); text(4, 2, "0000001111"); text(5, 1, "000111"); text(5, 2, "0000001001");
      text(6, 1, "000101"); text(7, 1, "000100"); text(8, 1, "0000111"); text(9, 1, "0000101"); text(10, 1, "00100111"); text(11, 1, "00100011"); text(12, 1, "00100010"); text(13, 1, "00100000");
      text(14, 1, "0000001110"); text(15, 1, "0000001101"); text(16, 1, "0000001000");
    } else {
      static const char* const zero[15] = {"10","110","0111","11100","11101","000101","000100","1111011","1111100","00100011","00100010","11111010","11111011","11111110","11111111"};
      text(0, 0, "0110"); for (int i = 0; i < 15; i++) text(0, 1 + i, zero[i]);
      text(1, 1, "010"); text(1, 2, "00110"); text(1, 3, "1111001"); text(1, 4, "00100111"); text(1, 5, "00100000");
      text(2, 1, "00101"); text(2, 2, "0000111"); text(2, 3, "11111100"); text(2, 4, "0000001100");
      text(3, 1, "00111"); text(3, 2, "00100110"); text(4, 1, "000110"); text(4, 2, "11111101"); text(5, 1, "000111"); text(5, 2, "000000100");
      text(6, 1, "0000110"); text(7, 1, "0000100"); text(8, 1, "0000101"); text(9, 1, "1111000"); text(10, 1, "1111010"); text(11, 1, "00100001"); text(12, 1, "00100101"); text(13, 1, "00100100");
      text(14, 1, "000000101"); text(15, 1, "000000111"); text(16, 1, "0000001101");
    }
  }
};
const Coefs& coefs(bool second) { static const Coefs a(false), b(true); return second ? b : a; }

const uint8_t kZigzag[2][64] = {
  {0,1,8,16,9,2,3,10,17,24,32,25,18,11,4,5,12,19,26,33,40,48,41,34,27,20,13,6,7,14,21,28,35,42,49,56,57,50,43,36,29,22,15,23,30,37,44,51,58,59,52,45,38,31,39,46,53,60,61,54,47,55,62,63},
  {0,8,16,24,1,9,2,10,17,25,32,40,48,56,57,49,41,33,26,18,3,11,4,12,19,27,34,42,50,58,35,43,51,59,20,28,5,13,6,14,21,29,36,44,52,60,37,45,53,61,22,30,7,15,23,31,38,46,54,62,39,47,55,63}};
const uint8_t kIntraMatrix[64] = {8,16,19,22,26,27,29,34,16,16,22,24,27,29,34,37,19,22,26,27,29,34,34,38,22,22,26,27,29,34,37,40,22,26,27,29,32,35,40,48,26,27,29,32,35,40,48,58,26,27,29,34,38,46,56,69,27,29,35,38,46,56,69,83};
const uint8_t kSteep[32] = {0,1,2,3,4,5,6,7,8,10,12,14,16,18,20,22,24,28,32,36,40,44,48,52,56,64,72,80,88,96,104,112};

struct Planes {
  std::vector<uint8_t> mem; uint8_t* p[3]; int stride[3], w, h;
  Planes(int W, int H, int sx, int sy) : w(W), h(H) {
    stride[0] = W; stride[1] = stride[2] = W >> sx;
    const size_t a = (size_t)W * H, b = a >> (sx + sy);
    mem.assign(a + 2 * b, 128);
    p[0] = mem.data(); p[1] = p[0] + a; p[2] = p[1] + b;
  }
};
struct Sequence {
  int w = 0, h = 0, cf = 1, sx = 1, sy = 1, colorspace = 0; bool two = false, progressive = true, lowDelay = false;  // two: MPEG-2
  uint8_t matrix[4][64];  // intra, other, and the same for colour
};
struct Header {
  int type = 0, code[2][2] = {{15, 15}, {15, 15}}, dc = 0, structure = 3; bool full[2] = {};
  bool topFirst = true, frameOnly = true, concealment = false, steep = false, second = false, alternate = false;
};
struct Pic {
  std::shared_ptr<Planes> px; int64_t pts = 0; std::atomic<bool> corrupt{false}; bool interlaced = false; int fields = 0;
  PipeJobP job[2];
};
using PicP = std::shared_ptr<Pic>;
struct SliceData { uint32_t at, size; int row; };

struct Job final : PipeJob {
  Sequence s; Header h; PicP pic, ref[2]; bool secondField = false, light = false;
  std::vector<uint8_t> data; std::vector<SliceData> slices;
  std::unique_ptr<std::atomic<uint8_t>[]> drawn;  // one flag per macroblock
  void read() override {}
  void draw(Workers& pool) override;
};

// One slice: compressed data straight to pixels.
class Slice {
 public:
  explicit Slice(Job& j) : j_(j), s_(j.s), h_(j.h), px_(*j.pic->px), field_(j.h.structure != 3), low_(j.h.structure == 2), rows_((j.h.structure == 3 ? px_.h : px_.h / 2) / 16) {}
  void run(const SliceData& d) {
    b_ = Bits(j_.data.data() + d.at, d.size);
    const int cols = s_.w;
    int row = d.row;
    if (px_.h > 2800) row += b_.get(3) << 7;
    if (row >= rows_) throw Bad{"slice row"};
    setQuant(b_.get(5));
    while (b_.bit()) b_.get(8);
    resetDc(); resetMotion();
    int x = -1; bool first = true;
    for (;;) {
      int step = 0, v;
      while ((v = steps().read(b_)) >= 34) if (v == 34) step += 33;  // 35 is stuffing in MPEG-1
      step += v;
      if (first) { x += step; first = false; }
      else {
        for (int k = 1; k < step; k++) { x++; wrap(x, row, cols); skip(x, row); }
        x++;
      }
      wrap(x, row, cols);
      macroblock(x, row);
      if (b_.overrun()) throw Bad{"slice data"};
      if (!b_.peek(23)) return;  // the next start code, or the end
    }
  }

 private:
  // In MPEG-1 a slice may go on in the next row.
  void wrap(int& x, int& row, int cols) const { while (x >= cols) { if (s_.two || ++row >= rows_) throw Bad{"macroblock address"}; x -= cols; } }
  void setQuant(int c) { if (!c) throw Bad{"quantiser"}; q_ = h_.steep ? kSteep[c] : s_.two ? c * 2 : c; }
  void resetDc() { dc_[0] = dc_[1] = dc_[2] = 128 << h_.dc; }
  void resetMotion() { memset(pmv_, 0, sizeof pmv_); }
  int code(int l, int k) const { return h_.code[l][k]; }

  int vector(int before, int f) {
    int c = motions().read(b_), size = f - 1, range = 16 << size;
    if (!c) return before;
    const bool neg = b_.bit();
    int d = ((c - 1) << size) + 1 + (size ? (int)b_.get(size) : 0);
    int v = before + (neg ? -d : d);
    if (v < -range) v += 2 * range; else if (v >= range) v -= 2 * range;
    return v;
  }
  // Damaged data can send two slices to the same place, but only one may draw there.
  void claim(int x, int y) { if (j_.drawn[(size_t)y * s_.w + x].exchange(1, std::memory_order_relaxed)) throw Bad{"macroblock twice"}; }
  void skip(int x, int y) {
    claim(x, y);
    resetDc();
    if (h_.type == 1) throw Bad{"skipped macroblock"};
    if (h_.type == 2) { resetMotion(); kind_ = kForward; }
    else if (!(kind_ & (kForward | kBack))) throw Bad{"skipped macroblock"};
    // The last direction and vector go on, as prediction of a whole frame or a field of the same parity.
    for (int l = 0; l < 2; l++) if (kind_ >> (l ? 2 : 3) & 1) predict(x, y, l, 0, 16, pmv_[0][l][0] * (1 + h_.full[l]), pmv_[0][l][1] * (1 + h_.full[l]), field_ ? (low_ ? 2 : 1) : 0, 0, l && (kind_ & kForward));
  }
  void macroblock(int x, int y) {
    claim(x, y);
    kind_ = types(h_.type).read(b_);
    int motion = field_ ? 1 : 2; bool fieldDct = false;
    const bool moving = kind_ & (kForward | kBack);
    if (moving && s_.two && (field_ || !h_.frameOnly)) motion = b_.get(2);
    if (!field_ && !h_.frameOnly && (kind_ & (kIntra | kPattern))) fieldDct = b_.bit();
    if (!motion) throw Bad{"motion type"};
    if (kind_ & kQuant) setQuant(b_.get(5));
    if ((kind_ & kForward) || ((kind_ & kIntra) && h_.concealment)) { if (kind_ & kIntra) { concealment(); } else vectors(x, y, 0, motion); }
    if (kind_ & kBack) vectors(x, y, 1, motion);
    if ((kind_ & kIntra) && h_.concealment) b_.bit();
    if (h_.type == 2 && !(kind_ & (kIntra | kForward))) { resetMotion(); predict(x, y, 0, 0, 16, 0, 0, field_ ? (low_ ? 2 : 1) : 0, 0, false); }
    if (kind_ & kIntra) { if (!h_.concealment) resetMotion(); } else resetDc();
    const int blocks = s_.cf == 1 ? 6 : s_.cf == 2 ? 8 : 12;
    int pattern = kind_ & kIntra ? (1 << blocks) - 1 : 0;
    if (kind_ & kPattern) {
      pattern = patterns().read(b_) << (blocks - 6);
      if (blocks > 6) pattern |= b_.get(blocks - 6);
      else if (!pattern && !s_.two) throw Bad{"block pattern"};
    }
    for (int i = 0; i < blocks; i++) if (pattern >> (blocks - 1 - i) & 1) block(x, y, i, fieldDct);
  }
  void concealment() {
    if (field_) b_.bit();
    for (int k = 0; k < 2; k++) pmv_[0][0][k] = pmv_[1][0][k] = vector(pmv_[0][0][k], code(0, k));
  }
  // `motion`: field pictures 1 field, 2 two halves, 3 dual prime; frames 1 fields, 2 frame, 3 dual prime.
  void vectors(int x, int y, int l, int motion) {
    const bool mix = l && (kind_ & kForward); const int own = low_ ? 2 : 1;
    auto& p = pmv_;
    if (motion == 3) {  // one vector for both parities plus a small difference
      int v[2], d[2];
      for (int k = 0; k < 2; k++) {
        int before = p[0][l][k]; if (!field_ && k) before >>= 1;
        v[k] = vector(before, code(l, k));
        d[k] = b_.bit() ? (b_.bit() ? -1 : 1) : 0;
      }
      p[0][l][0] = p[1][l][0] = v[0]; p[0][l][1] = p[1][l][1] = field_ ? v[1] : v[1] * 2;
      auto scaled = [](int a, int m) { a *= m; return (a + (a > 0)) >> 1; };
      if (field_) {
        predict(x, y, l, 0, 16, v[0], v[1], own, 0, false);
        predict(x, y, l, 0, 16, scaled(v[0], 1) + d[0], scaled(v[1], 1) + d[1] + (low_ ? 1 : -1), 3 - own, 0, true);
      } else for (int f = 1; f < 3; f++) {
        const int m = (f == 1) == h_.topFirst ? 1 : 3;
        predict(x, y, l, 0, 8, v[0], v[1], f, f, false);
        predict(x, y, l, 0, 8, scaled(v[0], m) + d[0], scaled(v[1], m) + d[1] + (f == 1 ? -1 : 1), 3 - f, f, true);
      }
      return;
    }
    if (!field_ && motion == 2) {
      for (int k = 0; k < 2; k++) p[0][l][k] = p[1][l][k] = vector(p[0][l][k], code(l, k));
      if (h_.full[l]) predict(x, y, l, 0, 16, p[0][l][0] * 2, p[0][l][1] * 2, 0, 0, mix); else predict(x, y, l, 0, 16, p[0][l][0], p[0][l][1], 0, 0, mix);
    } else if (!field_) {
      for (int r = 0; r < 2; r++) {
        const int from = 1 + b_.bit();
        p[r][l][0] = vector(p[r][l][0], code(l, 0));
        const int v = vector(p[r][l][1] >> 1, code(l, 1));
        p[r][l][1] = v * 2;
        predict(x, y, l, 0, 8, p[r][l][0], v, from, 1 + r, mix);
      }
    } else if (motion == 1) {
      const int from = 1 + b_.bit();
      for (int k = 0; k < 2; k++) p[0][l][k] = p[1][l][k] = vector(p[0][l][k], code(l, k));
      predict(x, y, l, 0, 16, p[0][l][0], p[0][l][1], from, 0, mix);
    } else for (int r = 0; r < 2; r++) {
      const int from = 1 + b_.bit();
      for (int k = 0; k < 2; k++) p[r][l][k] = vector(p[r][l][k], code(l, k));
      predict(x, y, l, r * 8, 8, p[r][l][0], p[r][l][1], from, 0, mix);
    }
  }
  // Copies h lines from a reference. `from`: 0 frame, 1 or 2 the field it takes; `to`: in frames the field it fills.
  void predict(int mx, int my, int l, int y0, int h, int vx, int vy, int from, int to, bool mix) {
    // The second field of a P frame may refer to the first one of the same frame.
    const Pic* r = j_.ref[l].get();
    if (field_ && j_.secondField && h_.type == 2 && from && from != h_.structure) r = j_.pic.get();
    if (!r || !r->px) throw Bad{"reference"};
    const Planes& q = *r->px;
    for (int c = 0; c < 3; c++) {
      const int sx = c ? s_.sx : 0, sy = c ? s_.sy : 0, st = px_.stride[c], w = 16 >> sx, n = h >> sy;
      const int ax = c && sx ? vx / 2 : vx, ay = c && sy ? vy / 2 : vy;  // rounds towards zero
      const int skipLines = from ? 2 : 1, W = q.stride[c], H = (q.h >> sy) / skipLines;
      const uint8_t* src = q.p[c] + (from == 2 ? W : 0); const int ss = W * skipLines;
      const int line = field_ ? my * (16 >> sy) + (y0 >> sy) : to ? my * (8 >> sy) : my * (16 >> sy) + (y0 >> sy);
      const int x = mx * w + (ax >> 1), y = line + (ay >> 1), fx = ax & 1, fy = ay & 1;
      const int ds = field_ || to ? 2 * st : st;
      uint8_t* d = px_.p[c] + mx * w + (field_ ? (size_t)line * ds + (low_ ? st : 0) : to ? (size_t)(my * (16 >> sy) + to - 1) * st : (size_t)line * st);
      uint8_t t[18 * 18]; const uint8_t* a; int as;
      if (x < 0 || y < 0 || x + w + fx > W || y + n + fy > H) {
        for (int j = 0; j < n + fy; j++) { const uint8_t* e = src + (size_t)std::min(H - 1, std::max(0, y + j)) * ss; for (int i = 0; i < w + fx; i++) t[j * 18 + i] = e[std::min(W - 1, std::max(0, x + i))]; }
        a = t; as = 18;
      } else { a = src + (size_t)y * ss + x; as = ss; }
      halfPel(d, ds, a, as, w, n, fx, fy, mix);
    }
  }

  void block(int mx, int my, int i, bool fieldDct) {
    const int c = i < 4 ? 0 : 1 + (i & 1); const bool intra = kind_ & kIntra;
    alignas(32) int16_t f[64] = {};
    const uint8_t* const z = kZigzag[h_.alternate]; const uint8_t* const m = s_.matrix[(intra ? 0 : 1) + (c && s_.cf > 1 ? 2 : 0)];
    int n = 0, sum = 0, last = 0;
    if (intra) {
      const int size = averages(c > 0).read(b_);
      if (size) { const int v = b_.get(size); dc_[c] += v < 1 << (size - 1) ? v - (1 << size) + 1 : v; }
      f[0] = dc_[c] * (8 >> h_.dc); sum = f[0];
      n = 1;
    } else if (b_.peek(1)) {  // the first coefficient has a shorter code for one
      b_.skip(1);
      put(f, 0, m, z, 1, b_.bit(), intra, sum); n = 1;
    }
    const Coefs& t = coefs(intra && h_.second);
    for (;;) {
      const auto e = t.t[b_.peek(16)];
      if (!e.bits) throw Bad{"coefficient"};
      b_.skip(e.bits);
      if (!e.level) break;
      int level = e.level; bool neg;
      if (level == 255) {
        n += b_.get(6);
        if (s_.two) { level = b_.get(12); neg = level >> 11; if (neg) level = 4096 - level; if (!(level & 2047)) throw Bad{"coefficient"}; }
        else { level = b_.get(8); neg = level > 127; if (level == 0) level = b_.get(8); else if (level == 128) level = 256 - (int)b_.get(8); else if (neg) level = 256 - level; }
      } else { n += e.run; neg = b_.bit(); }
      if (n > 63) throw Bad{"coefficient"};
      put(f, n, m, z, level, neg, intra, sum);
      last = n++;
    }
    if (s_.two && !(sum & 1)) f[63] ^= 1;  // keeps all decoders together
    const bool flat = !last && n <= 1 && (!s_.two || sum & 1);
    const int sx = c ? s_.sx : 0, sy = c ? s_.sy : 0, st = px_.stride[c], w = 16 >> sx, h = 16 >> sy;
    int bx, by;  // position inside the macroblock
    if (!c) { bx = (i & 1) * 8; by = (i >> 1) * 8; } else { const int k = (i - 4) >> 1; bx = k >> 1 ? 8 : 0; by = (k & 1) * 8; }
    const int ds = field_ ? 2 * st : st; const bool split = fieldDct && h == 16;
    uint8_t* d = px_.p[c] + (field_ && low_ ? st : 0) + (size_t)my * h * ds + mx * w + bx;
    d += split ? (by >> 3) * st : by * ds;
    idct8(f, d, split ? 2 * ds : ds, !intra, flat);
  }
  void put(int16_t* f, int n, const uint8_t* m, const uint8_t* z, int level, bool neg, bool intra, int& sum) const {
    const int p = z[n]; int v;
    if (s_.two) { v = ((intra ? 2 * level : 2 * level + 1) * q_ * m[p]) >> 5; v = neg ? std::max(-2048, -v) : std::min(2047, v); }
    else { v = ((intra ? 2 * level : 2 * level + 1) * q_ * m[p]) >> 4; v = (v - 1) | 1; v = neg ? std::max(-2048, -v) : std::min(2047, v); }
    f[p] = v; sum += v;
  }

  Job& j_; const Sequence& s_; const Header& h_; Planes& px_;
  const bool field_, low_; const int rows_;
  Bits b_;
  int q_ = 0, kind_ = 0, dc_[3] = {}, pmv_[2][2][2] = {};  // [first or second][list][across, down]
};

void Job::draw(Workers& pool) {
  const int rows = (h.structure == 3 ? pic->px->h : pic->px->h / 2) / 16;
  drawn.reset(new std::atomic<uint8_t>[(size_t)rows * s.w]());
  pool.rows((int)slices.size(), [&](int i) {
    Slice one(*this);
    try { one.run(slices[i]); } catch (const Bad&) { pic->corrupt = true; }
  });
  // What never arrived shows the previous picture.
  const Planes* old = ref[0] ? ref[0]->px.get() : nullptr;
  for (int y = 0; y < rows; y++) for (int x = 0; x < s.w; x++) if (!drawn[(size_t)y * s.w + x]) {
    pic->corrupt = true;
    for (int c = 0; old && c < 3; c++) {
      const int st = pic->px->stride[c], n = 16 >> (c ? s.sy : 0), w = 16 >> (c ? s.sx : 0), f = h.structure == 3 ? 1 : 2;
      for (int i = 0; i < n; i++) { const size_t at = (size_t)(y * n + i) * f * st + (h.structure == 2 ? st : 0) + x * w; memcpy(pic->px->p[c] + at, old->p[c] + at, w); }
    }
  }
  ref[0].reset(); ref[1].reset(); pic.reset();
  data.clear(); data.shrink_to_fit();
}

class Mpeg2 final : public VideoDecoder {
 public:
  explicit Mpeg2(int threads) : pipe_(threads, 1) { memcpy(seq_.matrix[0], kIntraMatrix, 64); }
  bool configure(const uint8_t* d, size_t n) override { return feed(d, n, 0); }
  bool decode(const uint8_t* d, size_t n, int64_t pts) override {
    draining_ = false;
    if (!err_.empty()) return false;
    if (!feed(d, n, pts)) return false;
    submit();
    return true;
  }
  bool next(Frame* f) override {
    if (out_.empty()) return false;
    PicP p = out_.front();
    for (auto& j : p->job) if (j) { if (!draining_ && !pipe_.done(*j)) return false; pipe_.wait(*j); }
    out_.pop_front();
    *f = Frame();
    f->width = width_; f->height = height_; f->ssx = seq_.sx; f->ssy = seq_.sy; f->interlaced = p->interlaced;
    for (int i = 0; i < 3; i++) { f->plane[i] = p->px->p[i]; f->stride[i] = p->px->stride[i]; }
    f->pts = p->pts; f->corrupt = p->corrupt; f->colorspace = seq_.colorspace; f->owner = p->px;
    return true;
  }
  void drain() override { submit(); complete(); if (held_) { out_.push_back(held_); held_.reset(); } draining_ = true; }
  void flush() override { submit(); out_.clear(); held_.reset(); ref_[0].reset(); ref_[1].reset(); cur_.reset(); start_ = true; }
  void setThreads(int n) override { pipe_.setThreads(n); }
  void setEase(int level) override { ease_ = level; }
  void work(uint64_t* n, uint64_t* p) const override { pipe_.work(n, p); }
  void pace(uint64_t* r, uint64_t* d) const override { pipe_.pace(r, d); }
  void crew(std::vector<int>* r, std::vector<int>* p) override { pipe_.crew(r, p); }
  const std::string& error() const override { return err_; }

 private:
  bool feed(const uint8_t* d, size_t n, int64_t pts) {
    auto start = [&](size_t k) { while (k + 3 < n && !(d[k] == 0 && d[k + 1] == 0 && d[k + 2] == 1)) k++; return k + 3 < n ? k : n; };
    for (size_t i = start(0); i < n;) {
      const size_t b = i + 3, e = start(b);
      try { unit(d[b], d + b + 1, e - b - 1, pts); }
      catch (const Bad&) { if (job_) job_->pic->corrupt = true; }
      catch (const Unsupported& u) { err_ = u.why; return false; }
      i = e;
    }
    return true;
  }
  void unit(int code, const uint8_t* d, size_t n, int64_t pts) {
    if (code >= 1 && code <= 0xAF) {
      if (!job_ && !begin(pts)) return;
      job_->slices.push_back({(uint32_t)job_->data.size(), (uint32_t)n, code - 1});
      job_->data.insert(job_->data.end(), d, d + n);
      return;
    }
    Bits b(d, n);
    if (code == 0xB3) {
      submit();
      Sequence s; memset(s.matrix, 16, sizeof s.matrix); memcpy(s.matrix[0], kIntraMatrix, 64); memcpy(s.matrix[2], kIntraMatrix, 64);
      width_ = b.get(12); height_ = b.get(12); b.get(8); b.get(18); b.bit(); b.get(10); b.bit();
      for (int k = 0; k < 2; k++) if (b.bit()) { for (int i = 0; i < 64; i++) s.matrix[k][kZigzag[0][i]] = b.get(8); memcpy(s.matrix[k + 2], s.matrix[k], 64); }
      s.colorspace = 0; next_ = s; known_ = width_ >= 16 && height_ >= 16; have_ = false;
      if (!known_) throw Bad{"size"};
    } else if (code == 0xB5) extension(b);
    else if (code == 0x00) {
      submit();
      h_ = Header();
      b.get(10); h_.type = b.get(3); b.get(16);
      if (h_.type == 4) throw Unsupported{"MPEG-1 pictures of type D are not covered"};
      if (h_.type < 1 || h_.type > 3) { h_.type = 0; throw Bad{"picture type"}; }
      for (int l = 0; l < h_.type - 1; l++) { h_.full[l] = b.bit(); const int f = b.get(3); h_.code[l][0] = h_.code[l][1] = std::max(1, f); }
      have_ = true;
    } else if (code == 0xB7) { submit(); }
  }
  void extension(Bits& b) {
    const int id = b.get(4);
    if (id == 1) {
      b.get(8); next_.two = true; next_.progressive = b.bit(); next_.cf = b.get(2);
      if (!next_.cf) throw Bad{"colour format"};
      next_.sx = next_.cf < 3; next_.sy = next_.cf < 2;
      width_ += b.get(2) << 12; height_ += b.get(2) << 12;
      b.get(13); b.get(8); next_.lowDelay = b.bit();
    } else if (id == 2) {
      b.get(3);
      if (b.bit()) { b.get(16); const int m = b.get(8); next_.colorspace = m == 1 ? 2 : m == 5 || m == 6 ? 1 : 0; }
    } else if (id == 3) {
      for (int k = 0; k < 4; k++) if (b.bit()) { for (int i = 0; i < 64; i++) next_.matrix[k][kZigzag[0][i]] = b.get(8); if (k < 2) memcpy(next_.matrix[k + 2], next_.matrix[k], 64); }
    } else if (id == 8) {
      for (auto& l : h_.code) for (int& v : l) v = std::max<int>(1, b.get(4));
      h_.full[0] = h_.full[1] = false;
      h_.dc = b.get(2); h_.structure = b.get(2); h_.topFirst = b.bit(); h_.frameOnly = b.bit(); h_.concealment = b.bit(); h_.steep = b.bit(); h_.second = b.bit(); h_.alternate = b.bit();
      b.bit(); b.bit(); progressiveFrame_ = b.bit();
      if (!h_.structure) { h_.structure = 3; throw Bad{"picture structure"}; }
    }
  }
  bool begin(int64_t pts) {
    if (!known_ || !have_ || !h_.type) return false;
    if (width_ > 4096 || height_ > 4096) throw Unsupported{"the picture is too large"};
    const int mw = (width_ + 15) / 16, mh = next_.progressive ? (height_ + 15) / 16 : (height_ + 31) / 32 * 2;
    if (mw != seq_.w || mh != seq_.h || next_.cf != seq_.cf) { free_.clear(); ref_[0].reset(); ref_[1].reset(); complete(); if (held_) { out_.push_back(held_); held_.reset(); } }
    seq_ = next_; seq_.w = mw; seq_.h = mh;
    if (!seq_.two) { h_.frameOnly = true; h_.structure = 3; progressiveFrame_ = true; }
    const bool second = h_.structure != 3 && cur_ && cur_->fields == 3 - h_.structure && !(curType_ == 3 && h_.type != 3) && !(curType_ != 3 && h_.type == 3);
    if (!second) {
      complete();
      if (start_ && h_.type != 1) { if (h_.type == 3 || !ref_[1]) { have_ = false; return false; } }
      if (h_.type == 3 && !ref_[0]) { have_ = false; return false; }  // refers to a picture before the start
      if (h_.type == 3 && ease_ >= 2) { have_ = false; return false; }
      cur_ = std::make_shared<Pic>();
      cur_->px = take(mw * 16, mh * 16); cur_->pts = pts;
      cur_->interlaced = h_.structure != 3 || (seq_.two && !seq_.progressive && !progressiveFrame_);
      if (h_.type != 3) { ref_[0] = ref_[1]; ref_[1] = cur_; start_ = false; }
    }
    curType_ = h_.type;
    job_ = std::make_shared<Job>();
    job_->s = seq_; job_->h = h_; job_->pic = cur_; job_->secondField = second;
    if (h_.type == 3) { job_->ref[0] = ref_[0]; job_->ref[1] = ref_[1]; } else job_->ref[0] = ref_[0] ? ref_[0] : ref_[1] != cur_ ? ref_[1] : nullptr;
    cur_->fields |= h_.structure;
    cur_->job[second] = job_;
    side_ = h_.type == 3 || seq_.lowDelay;
    return true;
  }
  // Both fields are known, or the second one is not coming.
  void complete() {
    if (!cur_) return;
    PicP c = std::move(cur_); cur_.reset();
    if (side_) out_.push_back(c);
    else { if (held_) out_.push_back(held_); held_ = c; }
  }
  void submit() {
    if (!job_) return;
    auto j = std::move(job_); job_.reset(); have_ = false;
    if (cur_ && cur_->fields == 3) complete();
    pipe_.submit(j);
  }
  std::shared_ptr<Planes> take(int w, int h) {
    for (auto& q : free_) if (q.use_count() == 1) return q;
    free_.push_back(std::make_shared<Planes>(w, h, seq_.sx, seq_.sy));
    return free_.back();
  }

  std::string err_;
  Sequence seq_, next_; Header h_;
  int width_ = 0, height_ = 0, curType_ = 0, ease_ = 0;
  bool known_ = false, have_ = false, start_ = true, draining_ = false, side_ = false, progressiveFrame_ = true;
  PicP ref_[2], cur_, held_;
  std::shared_ptr<Job> job_;
  std::deque<PicP> out_;
  std::vector<std::shared_ptr<Planes>> free_;
  Pipe pipe_;  // last: its threads use everything above
};

}  // namespace
}  // namespace mpeg2

std::unique_ptr<VideoDecoder> createMpeg2(int threads) { return std::make_unique<mpeg2::Mpeg2>(threads); }

}  // namespace aidx
