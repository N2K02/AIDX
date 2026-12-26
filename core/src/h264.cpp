// AIDX H.264 decoder: Baseline (no FMO/ASO), Main and High, 8-bit 4:2:0, progressive.
//
// Three stages run at the same time:
//   1. the caller's thread reads slice headers and manages reference pictures;
//   2. readers turn the compressed data of several pictures into per-macroblock records, one picture each;
//   3. a reconstruction thread turns finished records into pixels, with rows spread over all workers.
// Stage 2 never needs pixels. Of an earlier picture it needs only the motion at the same position (for
// direct prediction), so a reader follows a little behind the reader of that picture.
#include <algorithm>
#include <array>
#include <climits>
#include <deque>
#include <map>
#include "aidx.h"
#include "bits.h"
#include "cabac_tables.h"
#include "h264_dsp.h"
#include "h264_tables.h"
#include "workers.h"

namespace aidx {
namespace {

struct Bad { const char* why; };          // damaged data: conceal and carry on
struct Unsupported { const char* why; };  // outside coverage: hand over to another decoder

struct Sps {
  int profile = 0, level = 0, frameNumBits = 4, pocType = 0, pocLsbBits = 4;
  bool deltaPicZero = false, gaps = false, frameOnly = true, direct8 = false;
  int offNonRef = 0, offTopBottom = 0;
  std::vector<int> offRef;
  int refs = 0, mbW = 0, mbH = 0, crop[4] = {}, reorder = -1, matrix = 0, colorspace = 0;
  bool fullRange = false;
  uint8_t s4[6][16], s8[2][64];
};
struct Pps {
  int sps = 0, refs[2] = {1, 1}, bipred = 0, qp = 26, cqp[2] = {};
  bool cabac = false, picOrder = false, weighted = false, deblockCtl = false, constrainedIntra = false, redundant = false, t8 = false;
  int32_t l4[6][52][16], l8[2][52][64];  // level scale << (qp / 6), raster order
};

enum Kind : uint8_t { kI4, kI8, kI16, kPcm, kInter };

struct Mb {
  int32_t slice = -1;
  Kind kind = kInter;
  bool skip = false, direct = false, t8 = false, bad = false;
  uint8_t qp = 0, cbp = 0, i16 = 0, chroma = 0, dcFlags = 0, part = 0;
  uint8_t sub[4] = {}, refGt0[2] = {};
  uint8_t ipred[16] = {}, nnz[16] = {}, cnz[2][4] = {};
  uint16_t nz = 0;                 // luma 4x4 blocks holding coefficients (for deblocking)
  int8_t ref[2][4];                // index in the slice's list, -1 unused
  int32_t refId[2][4];             // identity of the referenced picture
  int16_t mv[2][16][2];
  uint8_t mvd[2][16][2] = {};
  bool intra() const { return kind != kInter; }
};

struct Pic;
using PicP = std::shared_ptr<Pic>;
struct Slice {
  int type = 0;  // 0 P, 1 B, 2 I
  const Pps* pps = nullptr;
  std::shared_ptr<Pps> hold;
  int num[2] = {}, deblock = 0, alphaOff = 0, betaOff = 0, wmode = 0, wd[2] = {};
  std::vector<PicP> list[2];
  int16_t w[2][32][3], o[2][32][3];
  int16_t iw[32][32];  // implicit weight of list 1
  bool spatial = true;
  int scale[32];           // direct prediction in time, one factor per reference
  bool colLong = false;    // the co-located picture is a long-term reference
};

struct Planes {
  std::vector<uint8_t> mem;
  uint8_t* p[3];
  int stride[3];
  Planes(int w, int h) {
    int cw = w / 2, ch = h / 2;
    stride[0] = w; stride[1] = stride[2] = cw;
    mem.assign((size_t)w * h + 2 * (size_t)cw * ch, 128);
    p[0] = mem.data(); p[1] = p[0] + (size_t)w * h; p[2] = p[1] + (size_t)cw * ch;
  }
};

// Records are large, so pictures hand them back for the next one.
struct Shelf {
  std::mutex m;
  std::vector<std::vector<Mb>> mb;
};

struct Pic {
  ~Pic() {
    if (!shelf || mb.empty()) return;
    std::lock_guard<std::mutex> l(shelf->m);
    if (shelf->mb.size() < 8) shelf->mb.push_back(std::move(mb));
  }
  std::shared_ptr<Shelf> shelf;
  std::shared_ptr<Planes> px;
  std::vector<Mb> mb;
  std::vector<int16_t> coef;
  std::deque<Slice> slices;
  int id = 0, poc = 0, frameNum = 0, picNum = 0, longIdx = -1;
  bool ref = false, idr = false, missing = false, light = false;
  std::atomic<bool> corrupt{false};
  std::atomic<int> read{0};  // macroblocks before this one are final
  int64_t pts = 0;
  bool done = false;  // guarded by Impl::m
};

// ---- CAVLC lookup tables, built once from the length/bits form.
struct Vlc {
  int bits = 0;
  std::vector<int16_t> t;  // value << 5 | length
  void build(const uint8_t* len, const uint8_t* code, int n) {
    for (int i = 0; i < n; i++) bits = std::max<int>(bits, len[i]);
    t.assign(1 << bits, 0);
    for (int i = 0; i < n; i++) if (len[i])
      for (int k = 0; k < 1 << (bits - len[i]); k++) t[(code[i] << (bits - len[i])) + k] = i << 5 | len[i];
  }
  int read(Bits& b) const {
    int v = t[b.peek(bits)];
    if (!v) throw Bad{"invalid VLC code"};
    b.skip(v & 31);
    return v >> 5;
  }
};
struct Vlcs {
  Vlc tok[4], tokDc, tz[15], tzDc[3], run[7];
  Vlcs() {
    for (int i = 0; i < 4; i++) tok[i].build(kTokLen[i], kTokBits[i], 68);
    tokDc.build(kTokDcLen, kTokDcBits, 20);
    for (int i = 0; i < 15; i++) tz[i].build(kTzLen[i], kTzBits[i], 16);
    for (int i = 0; i < 3; i++) tzDc[i].build(kTzDcLen[i], kTzDcBits[i], 4);
    for (int i = 0; i < 7; i++) run[i].build(kRunLen[i], kRunBits[i], 15);
  }
};
const Vlcs& vlcs() { static const Vlcs v; return v; }

class Cabac {
 public:
  void init(const uint8_t* d, size_t n, size_t pos) {
    d_ = d; n_ = n; at_ = pos; range_ = 510; val_ = 0; bits_ = -9; over_ = 0;
    fill();
  }
  void contexts(int model, int qp) {
    for (int i = 0; i < 460; i++) {
      const int8_t* t = kCtxInit + i * 8 + model * 2;
      int s = dsp::clip3(1, 126, ((t[0] * qp) >> 4) + t[1]);
      st_[i] = s <= 63 ? (63 - s) << 1 : (s - 64) << 1 | 1;
    }
  }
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
  size_t rawPos() const { return (at_ * 8 - (bits_ - 7) + 7) / 8; }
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
  uint8_t st_[460];
};

inline int blkX(int b) { return (b & 1) | (b >> 1 & 2); }
inline int blkY(int b) { return (b >> 1 & 1) | (b >> 2 & 2); }
inline int median(int a, int b, int c) { return std::max(std::min(a, b), std::min(std::max(a, b), c)); }

// ---- Parameter sets
bool scalingList(Bits& b, uint8_t* out, int n) {  // false: use the default
  int last = 8, next = 8;
  for (int i = 0; i < n; i++) {
    if (next) {
      next = (last + b.se()) & 255;
      if (!i && !next) return false;
    }
    out[i] = next ? next : last;
    last = out[i];
  }
  return true;
}
void scalingMatrix(Bits& b, uint8_t s4[6][16], uint8_t s8[2][64], int n, const uint8_t (*f4)[16], const uint8_t (*f8)[64]) {
  for (int i = 0; i < n; i++) {
    bool present = b.bit();
    if (i < 6) {
      if (present) { if (!scalingList(b, s4[i], 16)) memcpy(s4[i], kDef4[i / 3], 16); }
      else memcpy(s4[i], i % 3 ? s4[i - 1] : f4[i / 3], 16);
    } else {
      if (present) { if (!scalingList(b, s8[i - 6], 64)) memcpy(s8[i - 6], kDef8[i - 6], 64); }
      else memcpy(s8[i - 6], f8[i - 6], 64);
    }
  }
}

Sps parseSps(Bits& b, int* id) {
  Sps s;
  s.profile = b.get(8);
  int cons = b.get(8);
  s.level = b.get(8);
  *id = b.ue();
  if (*id > 31) throw Bad{"SPS id"};
  memset(s.s4, 16, sizeof s.s4); memset(s.s8, 16, sizeof s.s8);
  static const int high[] = {100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135};
  if (std::find(std::begin(high), std::end(high), s.profile) != std::end(high)) {
    if (b.ue() != 1) throw Unsupported{"only 4:2:0 colour is covered"};
    if (b.ue() || b.ue()) throw Unsupported{"only 8-bit video is covered"};
    if (b.bit()) throw Unsupported{"lossless bypass is not covered"};
    if (b.bit()) { s.matrix = 1; scalingMatrix(b, s.s4, s.s8, 8, kDef4, kDef8); }
  } else if (s.profile == 88) throw Unsupported{"Extended profile is not covered"};
  s.frameNumBits = b.ue() + 4;
  s.pocType = b.ue();
  if (s.pocType == 0) s.pocLsbBits = b.ue() + 4;
  else if (s.pocType == 1) {
    s.deltaPicZero = b.bit(); s.offNonRef = b.se(); s.offTopBottom = b.se();
    int n = b.ue();
    if (n > 255) throw Bad{"POC cycle"};
    for (int i = 0; i < n; i++) s.offRef.push_back(b.se());
  }
  if (s.frameNumBits > 16 || s.pocLsbBits > 16 || s.pocType > 2) throw Bad{"SPS fields"};
  s.refs = b.ue(); s.gaps = b.bit();
  uint32_t w = b.ue() + 1, h = b.ue() + 1;
  s.frameOnly = b.bit();
  if (!s.frameOnly) throw Unsupported{"interlaced video is not covered"};
  s.direct8 = b.bit();
  if (w > 512 || h > 512 || w * h > 36864 || s.refs > 16 || b.overrun()) throw Bad{"SPS size"};
  s.mbW = w; s.mbH = h;
  if (b.bit()) for (int& c : s.crop) { c = b.ue() * 2; }
  if ((unsigned)s.crop[0] + s.crop[1] >= w * 16 || (unsigned)s.crop[2] + s.crop[3] >= h * 16 ||
      *std::min_element(s.crop, s.crop + 4) < 0) memset(s.crop, 0, sizeof s.crop);
  if (b.bit()) {  // VUI: only the reorder depth matters here
    if (b.bit() && b.get(8) == 255) b.get(32);
    if (b.bit()) b.bit();
    if (b.bit()) {
      b.get(3); s.fullRange = b.bit();
      if (b.bit()) {
        b.get(16);
        int m = b.get(8);  // matrix_coefficients
        s.colorspace = m == 1 ? 2 : m == 5 || m == 6 ? 1 : m == 9 || m == 10 ? 3 : 0;
      }
    }
    if (b.bit()) { b.ue(); b.ue(); }
    if (b.bit()) { b.get(32); b.get(32); b.bit(); }
    auto hrd = [&] { int n = b.ue() + 1; b.get(8); for (int i = 0; i < n && i < 32; i++) { b.ue(); b.ue(); b.bit(); } b.get(20); };
    bool n = b.bit(); if (n) hrd();
    bool v = b.bit(); if (v) hrd();
    if (n || v) b.bit();
    b.bit();
    if (b.bit()) { b.bit(); b.ue(); b.ue(); b.ue(); b.ue(); int r = b.ue(); b.ue(); if (!b.overrun() && r <= 16) s.reorder = r; }
  }
  if (s.reorder < 0) {
    static const int lim[][2] = {{10,396},{11,900},{12,2376},{13,2376},{20,2376},{21,4752},{22,8100},{30,8100},{31,18000},{32,20480},
      {40,32768},{41,32768},{42,34816},{50,110400},{51,184320},{52,184320},{60,696320},{61,696320},{62,696320}};
    int mbs = 696320;
    for (auto& l : lim) if (s.level <= l[0]) { mbs = l[1]; break; }
    s.reorder = s.pocType == 2 || s.profile == 66 || ((s.profile == 44 || s.profile == 100 || s.profile == 110) && (cons & 16))
      ? 0 : std::min(16, mbs / (int)(w * h));
  }
  return s;
}

Pps parsePps(Bits& b, int* id, const std::map<int, std::shared_ptr<Sps>>& sps) {
  Pps p;
  *id = b.ue(); p.sps = b.ue();
  if (*id > 255) throw Bad{"PPS id"};
  auto it = sps.find(p.sps);
  if (it == sps.end()) throw Bad{"PPS without SPS"};
  const Sps& s = *it->second;
  p.cabac = b.bit(); p.picOrder = b.bit();
  if (b.ue()) throw Unsupported{"slice groups (FMO) are not covered"};
  p.refs[0] = b.ue() + 1; p.refs[1] = b.ue() + 1;
  p.weighted = b.bit(); p.bipred = b.get(2);
  p.qp = 26 + b.se(); b.se();
  p.cqp[0] = p.cqp[1] = b.se();
  p.deblockCtl = b.bit(); p.constrainedIntra = b.bit(); p.redundant = b.bit();
  uint8_t s4[6][16], s8[2][64];
  memcpy(s4, s.s4, sizeof s4); memcpy(s8, s.s8, sizeof s8);
  if (b.more()) {
    p.t8 = b.bit();
    if (b.bit()) {
      uint8_t a4[2][16], a8[2][64];
      for (int i = 0; i < 2; i++) { memcpy(a4[i], s.matrix ? s.s4[i * 3] : kDef4[i], 16); memcpy(a8[i], s.matrix ? s.s8[i] : kDef8[i], 64); }
      scalingMatrix(b, s4, s8, 6 + 2 * p.t8, a4, a8);
    }
    p.cqp[1] = b.se();
  }
  if (p.refs[0] > 32 || p.refs[1] > 32 || p.bipred > 2 || abs(p.cqp[0]) > 12 || abs(p.cqp[1]) > 12 || p.qp < 0 || p.qp > 51) throw Bad{"PPS fields"};
  for (int q = 0; q < 52; q++) {
    for (int l = 0; l < 6; l++) for (int i = 0; i < 16; i++) {
      int r = kZig4[i], x = r & 1, y = r >> 2 & 1;
      p.l4[l][q][r] = s4[l][i] * kNorm4[q % 6][x && y ? 1 : x || y ? 2 : 0] << (q / 6);
    }
    for (int l = 0; l < 2; l++) for (int i = 0; i < 64; i++) {
      int r = kZig8[i], x = r & 3, y = r >> 3 & 3;
      int k = (x & 1) && (y & 1) ? 1 : (x & 1) || (y & 1) ? ((x | y) & 1 && (x == 2 || y == 2) ? 5 : 3) : x == 2 && y == 2 ? 2 : x == 2 || y == 2 ? 4 : 0;
      p.l8[l][q][r] = s8[l][i] * kNorm8[q % 6][k] << (q / 6);
    }
  }
  // Positions are classified as: 0 both multiples of 4, 1 both odd, 2 both 2 mod 4, 3 odd/0, 4 2/0, 5 odd/2.
  return p;
}

// ---- Decoder
// The data of one slice, ready to be read by any thread.
struct SliceData { std::vector<uint8_t> bytes; Bits at; Slice* slice; int id, first, qp, cabacIdc; };
struct Job {
  PicP pic, before;  // `before` fills holes in damaged pictures
  std::vector<SliceData> data;
  int w, h;
  bool direct8, taken = false, ready = false;
};

// Lets readers wait for each other's progress.
class Progress {
 public:
  void publish(Pic& p, int mb) {
    p.read.store(mb);
    if (sleepers_.load() > 0) { { std::lock_guard<std::mutex> l(m_); } cv_.notify_all(); }
  }
  int wait(const Pic& p, int mb, int comfortable) {
    int v = p.read.load();
    if (v > mb) return v;
    std::unique_lock<std::mutex> l(m_);
    sleepers_++;
    cv_.wait(l, [&] { return p.read.load() > comfortable; });
    sleepers_--;
    return p.read.load();
  }
 private:
  std::mutex m_;
  std::condition_variable cv_;
  std::atomic<int> sleepers_{0};
};

// ---- Stage 2. One per thread; holds everything that changes from macroblock to macroblock.
class Reader {
 public:
  explicit Reader(Progress& p) : progress_(p) {}
  void picture(Job& j) {
    Pic& p = *j.pic;
    cur_ = &p; w_ = j.w; h_ = j.h; direct8_ = j.direct8;
    const int total = w_ * h_;
    if (p.shelf) {
      std::lock_guard<std::mutex> l(p.shelf->m);
      while (p.mb.empty() && !p.shelf->mb.empty()) { p.mb = std::move(p.shelf->mb.back()); p.shelf->mb.pop_back(); if ((int)p.mb.size() != total) p.mb.clear(); }
    }
    if (p.mb.empty()) p.mb.resize(total); else for (Mb& m : p.mb) m.slice = -1;
    if (p.coef.size() != (size_t)total * 384) p.coef.assign((size_t)total * 384, 0);
    open_ = true;
    int end = 0;
    for (size_t i = 0; i < j.data.size(); i++) {
      SliceData& d = j.data[i];
      limit_ = total;  // a later slice may write these macroblocks again
      for (size_t k = i + 1; k < j.data.size(); k++) limit_ = std::min(limit_, j.data[k].first);
      if (d.first > end) open_ = false;  // a hole, filled at the end
      b_ = d.at; sl_ = d.slice; pps_c_ = d.slice->pps; sid_ = d.id; qp_ = d.qp; lastDqp_ = false; colRead_ = -1;
      try {
        if (pps_c_->cabac) {
          c_.init(b_.data(), b_.size() / 8, (b_.pos() + 7) / 8);
          c_.contexts(d.cabacIdc + 1, d.qp);
          sliceData<true>(d.first);
        } else sliceData<false>(d.first);
      } catch (const Bad&) { p.corrupt = true; open_ = false; }
      end = std::max(end, mbi_ + 1);
    }
    conceal(j);
    j.data.clear();
    progress_.publish(p, INT_MAX);
  }
  static int chromaQp(const Pps& p, int qp, int c) { return kChromaQp[dsp::clip3(0, 51, qp + p.cqp[c])]; }

 private:
  // Macroblocks that never arrived: copy the last reference, or plain gray without one.
  void conceal(Job& j) {
    Pic* c = j.pic.get();
    bool any = false;
    for (Mb& m : c->mb) if (m.slice < 0 || m.bad) any = true;
    if (!any) return;
    c->corrupt = true;
    c->slices.emplace_back();
    Slice& s = c->slices.back();
    s.hold = std::make_shared<Pps>(); s.pps = s.hold.get(); s.deblock = 1;
    const PicP& r = j.before;
    if (r) { s.num[0] = 1; s.list[0] = {r}; }
    for (size_t i = 0; i < c->mb.size(); i++) if (c->mb[i].slice < 0 || c->mb[i].bad) {
      Mb& m = c->mb[i];
      m = Mb(); m.slice = (int)c->slices.size() - 1; m.skip = true;
      memset(m.mv, 0, sizeof m.mv); memset(m.ref, -1, sizeof m.ref); memset(m.refId, -1, sizeof m.refId);
      memset(&c->coef[i * 384], 0, 768);
      if (r) for (int k = 0; k < 4; k++) { m.ref[0][k] = 0; m.refId[0][k] = r->id; }
      else { m.kind = kI16; m.i16 = 2; }
    }
  }
#include "h264_parse.inc"
  Progress& progress_;
  Pic* cur_ = nullptr;
  Slice* sl_ = nullptr;
  const Pps* pps_c_ = nullptr;
  Bits b_;
  Cabac c_;
  int w_ = 0, h_ = 0, limit_ = 0, colRead_ = -1;
  bool direct8_ = false, open_ = true;
};

class H264 final : public VideoDecoder {
 public:
  explicit H264(int threads) : pool_(std::max(1, threads)), most_(std::max(1, threads)), recon_([this] { reconLoop(); }) {
    const int n = most_ >= 6 ? 4 : most_ >= 4 ? 3 : most_ >= 2 ? 2 : 1;
    for (int i = 0; i < n; i++) readers_.emplace_back([this, i] { readLoop(i); });
    setThreads(threads);
  }
  ~H264() override {
    { std::lock_guard<std::mutex> l(m_); stop_ = true; }
    cv_.notify_all();
    for (auto& t : readers_) t.join();
    recon_.join();
  }

  bool configure(const uint8_t* d, size_t n) override {
    if (n > 6 && d[0] == 1) {  // avcC
      nalLen_ = (d[4] & 3) + 1;
      size_t p = 5;
      for (int pass = 0; pass < 2 && p < n; pass++) {
        int k = d[p++] & (pass ? 255 : 31);
        while (k-- && p + 2 <= n) {
          size_t l = d[p] << 8 | d[p + 1]; p += 2;
          if (p + l > n) break;
          if (!nalSafe(d + p, l, 0)) return false;
          p += l;
        }
      }
      return true;
    }
    return annexB(d, n, 0);
  }

  bool decode(const uint8_t* d, size_t n, int64_t pts) override {
    draining_ = false;
    if (!err_.empty()) return false;
    bool annex = n > 3 && !d[0] && !d[1] && (d[2] == 1 || (!d[2] && d[3] == 1));
    if (annex || !nalLen_) { if (!annexB(d, n, pts)) return false; }
    else for (size_t p = 0; p + nalLen_ <= n;) {
      size_t l = 0;
      for (int i = 0; i < nalLen_; i++) l = l << 8 | d[p++];
      if (l > n - p) l = n - p;
      if (!nalSafe(d + p, l, pts)) return false;
      p += l;
    }
    finishPicture();
    return true;
  }

  bool next(Frame* f) override {
    if (out_.empty()) return false;
    PicP p = out_.front();
    {
      // Hand over what is finished; waiting here would stop the readers from working ahead.
      std::unique_lock<std::mutex> l(m_);
      if (!p->done && !draining_) return false;
      cv_.wait(l, [&] { return p->done; });
    }
    out_.pop_front();
    f->width = cropW_; f->height = cropH_;
    for (int i = 0; i < 3; i++) {
      int sh = i ? 1 : 0;
      f->stride[i] = p->px->stride[i];
      f->plane[i] = p->px->p[i] + (cropY_ >> sh) * f->stride[i] + (cropX_ >> sh);
    }
    f->pts = p->pts; f->corrupt = p->corrupt; f->colorspace = active_->colorspace; f->fullRange = active_->fullRange;
    f->owner = p->px;
    return true;
  }
  void drain() override { finishPicture(); bump(0); draining_ = true; }
  void flush() override {
    finishPicture();
    out_.clear(); wait_.clear(); dpb_.clear(); lastRef_.reset();
    prevMsb_ = prevLsb_ = prevFrameNum_ = prevOffset_ = 0; needIdr_ = true;
  }
  // The split between reading and drawing follows what this video really needs.
  void setThreads(int n) override {
    n = std::min(std::max(1, n), most_);
    const double r = (double)readNanos_, d = (double)pool_.nanos();
    const int most = std::min((int)readers_.size(), std::max(1, n - 1));
    int read = r + d > 0 ? (int)(n * r / (r + d) + 0.5) : (n + 1) / 3;
    read = std::min(std::max(1, read), most);
    { std::lock_guard<std::mutex> l(m_); activeReaders_ = read; }
    cv_.notify_all();
    pool_.setActive(std::max(1, n - read));
  }
  void setEase(int level) override { ease_ = level; }
  void work(uint64_t* nanos, uint64_t* pictures) const override { *nanos = readNanos_ + pool_.nanos(); *pictures = drawn_; }
  const std::string& error() const override { return err_; }

 private:
  // ---- NAL handling
  bool annexB(const uint8_t* d, size_t n, int64_t pts) {
    size_t i = 0;
    auto start = [&](size_t k) { while (k + 3 <= n && !(d[k] == 0 && d[k + 1] == 0 && d[k + 2] == 1)) k++; return k + 3 <= n ? k : n; };
    i = start(0);
    while (i < n) {
      size_t b = i + 3, e = start(b), t = e;
      while (t > b && !d[t - 1]) t--;
      if (!nalSafe(d + b, t - b, pts)) return false;
      i = e;
    }
    return true;
  }
  bool nalSafe(const uint8_t* d, size_t n, int64_t pts) {
    if (!n) return true;
    try { nal(d, n, pts); }
    catch (const Bad&) { if (cur_) cur_->corrupt = true; }
    catch (const Unsupported& u) { err_ = u.why; return false; }
    return true;
  }
  void nal(const uint8_t* d, size_t n, int64_t pts) {
    int type = d[0] & 31, refIdc = d[0] >> 5 & 3;
    if (type != 1 && type != 5 && type != 7 && type != 8) {
      if (type >= 2 && type <= 4) throw Unsupported{"data partitioning is not covered"};
      return;
    }
    rbsp_ = unescape(d + 1, n - 1);
    b_ = Bits(rbsp_.data(), rbsp_.size());
    int id;
    if (type == 7 || type == 8) {  // encoders repeat identical headers: they must not reset anything
      auto& old = seen_[type - 7][Bits(rbsp_.data() + (type == 7 ? 3 : 0), rbsp_.size() > 3 ? rbsp_.size() - 3 * (type == 7) : 0).ue() & 255];
      if (old == rbsp_) return;
      old = rbsp_;
      if (type == 7) seen_[1].clear();  // picture headers depend on the sequence header
    }
    if (type == 7) {
      auto s = std::make_shared<Sps>(parseSps(b_, &id));
      finishPicture();
      sps_[id] = s;
    } else if (type == 8) {
      auto p = std::make_shared<Pps>(parsePps(b_, &id, sps_));
      finishPicture();
      pps_[id] = p;
    } else slice(type == 5, refIdc, pts);
  }

  // ---- Slice header
  void slice(bool idr, int refIdc, int64_t pts) {
    Bits& b = b_;
    int first = b.ue(), type = b.ue() % 5;
    if (type > 2) throw Unsupported{"SP/SI slices are not covered"};
    auto it = pps_.find(b.ue());
    if (it == pps_.end()) throw Bad{"no PPS"};
    std::shared_ptr<Pps> pps = it->second;
    auto is = sps_.find(pps->sps);
    if (is == sps_.end()) throw Bad{"no SPS"};
    if (needIdr_ && !idr && type != 2) return;  // wait for a clean entry point
    if (ease_ >= 2 && !refIdc) return;          // nothing refers to this picture
    int frameNum = b.get(is->second->frameNumBits), idrId = idr ? b.ue() : 0, lsb = 0, dBottom = 0, d0 = 0, d1 = 0;
    const Sps& s = *is->second;
    if (s.pocType == 0) { lsb = b.get(s.pocLsbBits); if (pps->picOrder) dBottom = b.se(); }
    if (s.pocType == 1 && !s.deltaPicZero) { d0 = b.se(); if (pps->picOrder) d1 = b.se(); }
    if (pps->redundant && b.ue()) return;

    if (cur_ && (first == 0 || frameNum != cur_->frameNum || idr != cur_->idr || (refIdc_ != refIdc && (!refIdc_ || !refIdc)) ||
                 lsb != lsb_ || d0 != d0_ || idrId != idrId_ || pts != cur_->pts)) finishPicture();
    if (!cur_) {
      if (is->second != active_) activate(is->second);
      startPicture(idr, refIdc, frameNum, lsb, dBottom, d0, d1, pts);
      lsb_ = lsb; d0_ = d0; idrId_ = idrId;
    }
    Pic& pic = *cur_;
    pic.slices.emplace_back();
    Slice& sl = pic.slices.back();
    sl.type = type; sl.hold = pps; sl.pps = pps.get();
    if (type == 1) sl.spatial = b.bit();
    if (type != 2) {
      sl.num[0] = pps->refs[0]; sl.num[1] = type == 1 ? pps->refs[1] : 0;
      if (b.bit()) { sl.num[0] = b.ue() + 1; if (type == 1) sl.num[1] = b.ue() + 1; }
      if (sl.num[0] > 32 || sl.num[1] > 32 || sl.num[0] < 1) throw Bad{"reference count"};
      buildLists(sl, frameNum);
      for (int l = 0; l <= type; l++) if (b.bit()) reorder(sl, l, frameNum);
      for (int l = 0; l <= type; l++) {
        PicP any = lastRef_;
        for (auto& p : sl.list[l]) if (p) any = p;
        if (!any) any = gray();
        sl.list[l].resize(sl.num[l]);
        for (auto& p : sl.list[l]) if (!p) p = any;
      }
    }
    weights(sl);
    if (refIdc) marking(idr);
    int cabacIdc = pps->cabac && type != 2 ? b.ue() : -1;
    if (cabacIdc > 2) throw Bad{"cabac_init_idc"};
    int qp = pps->qp + b.se();
    if (qp < 0 || qp > 51) throw Bad{"slice QP"};
    if (pps->deblockCtl) {
      sl.deblock = b.ue();
      if (sl.deblock != 1) { sl.alphaOff = b.se() * 2; sl.betaOff = b.se() * 2; }
      if (sl.deblock > 2 || abs(sl.alphaOff) > 12 || abs(sl.betaOff) > 12) throw Bad{"deblocking fields"};
    }
    if (b.overrun() || first >= w_ * h_) throw Bad{"slice header"};
    needIdr_ = false;
    if (type == 1) {  // now, because marking may change these pictures before the data is read
      const Pic& col = *sl.list[1][0];
      sl.colLong = col.longIdx >= 0;
      for (int i = 0; i < sl.num[0]; i++) {
        const Pic& a = *sl.list[0][i];
        sl.scale[i] = a.longIdx >= 0 || a.poc == col.poc ? INT_MAX : distScale(a.poc, col.poc);
      }
    }
    job_->data.push_back({std::move(rbsp_), b, &sl, (int)pic.slices.size() - 1, first, qp, cabacIdc});
  }

  void activate(const std::shared_ptr<Sps>& s) {
    bump(0);
    dpb_.clear(); lastRef_.reset();
    active_ = s; w_ = s->mbW; h_ = s->mbH;
    cropX_ = s->crop[0]; cropY_ = s->crop[2];
    cropW_ = w_ * 16 - s->crop[0] - s->crop[1]; cropH_ = h_ * 16 - s->crop[2] - s->crop[3];
    std::lock_guard<std::mutex> l(m_);
    freePx_.clear(); freeCoef_.clear();
  }

  std::shared_ptr<Planes> takePlanes() {
    std::shared_ptr<Planes> p;
    {
      std::lock_guard<std::mutex> l(m_);
      for (auto& q : freePx_) if (q.use_count() == 1) { p = q; break; }
    }
    if (p) return p;
    p = std::make_shared<Planes>(w_ * 16, h_ * 16);
    std::lock_guard<std::mutex> l(m_);
    freePx_.push_back(p);
    return p;
  }
  PicP gray() {
    auto p = std::make_shared<Pic>();
    p->px = std::make_shared<Planes>(w_ * 16, h_ * 16);
    p->mb.resize(w_ * h_);
    for (Mb& m : p->mb) { m.kind = kI16; memset(m.ref, -1, sizeof m.ref); memset(m.mv, 0, sizeof m.mv); }
    p->id = nextId_++; p->done = true; p->missing = true; p->read = INT_MAX;
    lastRef_ = p;
    return p;
  }

  void startPicture(bool idr, int refIdc, int frameNum, int lsb, int dBottom, int d0, int d1, int64_t pts) {
    const Sps& s = *active_;
    int maxNum = 1 << s.frameNumBits;
    if (idr) { for (auto& p : dpb_) p->ref = false; dpb_.clear(); prevMsb_ = prevLsb_ = 0; prevFrameNum_ = 0; prevOffset_ = 0; }
    else if (frameNum != prevFrameNum_ && frameNum != (prevFrameNum_ + 1) % maxNum && !dpb_.empty()) {
      // Missing reference pictures: stand in with the latest one so prediction stays usable.
      int gap = (frameNum - prevFrameNum_ - 1 + maxNum) % maxNum;
      int fn = (prevFrameNum_ + 1) % maxNum;
      if (gap > 16) { fn = (frameNum - 16 + maxNum) % maxNum; }
      for (; fn != frameNum; fn = (fn + 1) % maxNum) {
        PicP src = lastRef_ ? lastRef_ : gray();
        auto g = std::make_shared<Pic>();
        waitDone(*src);
        g->px = src->px; g->mb = src->mb; g->frameNum = fn; g->ref = true; g->missing = true; g->done = true; g->read = INT_MAX;
        g->id = nextId_++; g->poc = src->poc;
        slide(); dpb_.push_back(g);
        if (fn < prevFrameNum_) prevOffset_ += maxNum;
        prevFrameNum_ = fn;
      }
    }
    // Picture order count
    int poc = 0, off = idr ? 0 : prevOffset_ + (prevFrameNum_ > frameNum ? maxNum : 0);
    if (s.pocType == 0) {
      int maxLsb = 1 << s.pocLsbBits, msb = prevMsb_;
      if (lsb < prevLsb_ && prevLsb_ - lsb >= maxLsb / 2) msb += maxLsb;
      else if (lsb > prevLsb_ && lsb - prevLsb_ > maxLsb / 2) msb -= maxLsb;
      poc = msb + lsb + std::min(0, dBottom);
      if (refIdc) { prevMsb_ = msb; prevLsb_ = lsb; }
    } else if (s.pocType == 1) {
      int n = (int)s.offRef.size(), abs = n ? off + frameNum : 0;
      if (!refIdc && abs > 0) abs--;
      if (abs > 0) {
        int sum = 0; for (int v : s.offRef) sum += v;
        poc = (abs - 1) / n * sum;
        for (int i = 0; i <= (abs - 1) % n; i++) poc += s.offRef[i];
      }
      if (!refIdc) poc += s.offNonRef;
      poc += d0;
      poc = std::min(poc, poc + s.offTopBottom + d1);
    } else poc = idr ? 0 : 2 * (off + frameNum) - (refIdc ? 0 : 1);
    prevOffset_ = off;
    prevFrameNum_ = frameNum;

    cur_ = std::make_shared<Pic>();
    Pic& p = *cur_;
    p.px = takePlanes();
    p.shelf = shelf_;
    p.light = ease_ >= 1 && !refIdc;
    job_ = std::make_unique<Job>();
    job_->pic = cur_; job_->w = w_; job_->h = h_; job_->direct8 = s.direct8;
    {
      std::lock_guard<std::mutex> l(m_);
      if (!freeCoef_.empty()) { p.coef = std::move(freeCoef_.back()); freeCoef_.pop_back(); }
    }
    p.id = nextId_++; p.poc = poc; p.frameNum = frameNum; p.idr = idr; p.pts = pts;
    refIdc_ = refIdc; mmco_.clear(); longIdr_ = false; adaptive_ = false;
  }

  // ---- Reference lists
  void buildLists(Slice& sl, int frameNum) {
    int maxNum = 1 << active_->frameNumBits;
    std::vector<PicP> sh, lo;
    for (auto& p : dpb_) if (p->ref) {
      if (p->longIdx >= 0) lo.push_back(p);
      else { p->picNum = p->frameNum > frameNum ? p->frameNum - maxNum : p->frameNum; sh.push_back(p); }
    }
    std::sort(lo.begin(), lo.end(), [](const PicP& a, const PicP& b) { return a->longIdx < b->longIdx; });
    if (sl.type == 0) {
      std::sort(sh.begin(), sh.end(), [](const PicP& a, const PicP& b) { return a->picNum > b->picNum; });
      sl.list[0] = sh;
      sl.list[0].insert(sl.list[0].end(), lo.begin(), lo.end());
    } else {
      int c = cur_->poc;
      std::vector<PicP> before, after;
      for (auto& p : sh) (p->poc < c ? before : after).push_back(p);
      std::sort(before.begin(), before.end(), [](const PicP& a, const PicP& b) { return a->poc > b->poc; });
      std::sort(after.begin(), after.end(), [](const PicP& a, const PicP& b) { return a->poc < b->poc; });
      for (int l = 0; l < 2; l++) {
        auto& L = sl.list[l];
        L = l ? after : before;
        auto& o = l ? before : after;
        L.insert(L.end(), o.begin(), o.end());
        L.insert(L.end(), lo.begin(), lo.end());
      }
      if (sl.list[1].size() > 1 && sl.list[0] == sl.list[1]) std::swap(sl.list[1][0], sl.list[1][1]);
    }
    for (int l = 0; l < 2; l++) sl.list[l].resize(sl.num[l]);
  }
  void reorder(Slice& sl, int l, int frameNum) {
    int maxNum = 1 << active_->frameNumBits, pred = frameNum, at = 0;
    auto& L = sl.list[l];
    for (;;) {
      int op = b_.ue();
      if (op == 3) return;
      if (op > 3 || at >= sl.num[l] || b_.overrun()) throw Bad{"list modification"};
      int v = b_.ue();
      PicP hit;
      if (op < 2) {
        v++;
        pred = op == 0 ? pred - v : pred + v;
        pred = ((pred % maxNum) + maxNum) % maxNum;
        int num = pred > frameNum ? pred - maxNum : pred;
        for (auto& p : dpb_) if (p->ref && p->longIdx < 0 && p->picNum == num) hit = p;
      } else for (auto& p : dpb_) if (p->ref && p->longIdx == v) hit = p;
      if (!hit) { cur_->corrupt = true; at++; continue; }
      L.insert(L.begin() + at, hit);
      at++;
      for (size_t i = at; i < L.size(); i++) if (L[i] == hit) { L.erase(L.begin() + i); break; }
      L.resize(sl.num[l]);
    }
  }
  void weights(Slice& sl) {
    if (sl.type == 0 && sl.pps->weighted) sl.wmode = 1;
    else if (sl.type == 1) sl.wmode = sl.pps->bipred;
    if (sl.wmode == 1) {
      sl.wd[0] = b_.ue(); sl.wd[1] = b_.ue();
      if (sl.wd[0] > 7 || sl.wd[1] > 7) throw Bad{"weight denominator"};
      for (int l = 0; l <= sl.type; l++) for (int i = 0; i < sl.num[l]; i++) {
        for (int c = 0; c < 3; c++) { sl.w[l][i][c] = 1 << sl.wd[c > 0]; sl.o[l][i][c] = 0; }
        if (b_.bit()) { sl.w[l][i][0] = b_.se(); sl.o[l][i][0] = b_.se(); }
        if (b_.bit()) for (int c = 1; c < 3; c++) { sl.w[l][i][c] = b_.se(); sl.o[l][i][c] = b_.se(); }
      }
    } else if (sl.wmode == 2) {
      for (int i = 0; i < sl.num[0]; i++) for (int j = 0; j < sl.num[1]; j++) {
        const Pic &a = *sl.list[0][i], &c = *sl.list[1][j];
        int s = 0, w = 32;
        if (a.longIdx < 0 && c.longIdx < 0 && a.poc != c.poc) { s = distScale(a.poc, c.poc) >> 2; if (s >= -64 && s <= 128) w = s; }
        sl.iw[i][j] = (int16_t)w;
      }
    }
  }
  int distScale(int poc0, int poc1) const {
    int tb = dsp::clip3(-128, 127, cur_->poc - poc0), td = dsp::clip3(-128, 127, poc1 - poc0);
    if (!td) return 256;
    int tx = (16384 + abs(td / 2)) / td;
    return dsp::clip3(-1024, 1023, (tb * tx + 32) >> 6);
  }

  // ---- Reference marking
  void marking(bool idr) {
    mmco_.clear();
    if (idr) { b_.bit(); longIdr_ = b_.bit(); return; }
    adaptive_ = b_.bit();
    if (!adaptive_) return;
    for (;;) {
      int op = b_.ue(), x = 0, y = 0;
      if (!op) return;
      if (op > 6 || b_.overrun() || mmco_.size() > 64) throw Bad{"marking"};
      if (op == 1 || op == 3) x = b_.ue();
      if (op == 2 || op == 3 || op == 4 || op == 6) y = b_.ue();
      mmco_.push_back({op, x, y});
    }
  }
  void slide() {
    int n = 0;
    for (auto& p : dpb_) n += p->ref;
    if (n >= std::max(1, active_->refs)) {
      Pic* best = nullptr;
      int maxNum = 1 << active_->frameNumBits, fn = cur_ ? cur_->frameNum : prevFrameNum_;
      auto num = [&](const Pic& p) { return p.frameNum > fn ? p.frameNum - maxNum : p.frameNum; };
      for (auto& p : dpb_) if (p->ref && p->longIdx < 0 && (!best || num(*p) < num(*best))) best = p.get();
      if (!best) for (auto& p : dpb_) if (p->ref) { best = p.get(); break; }
      if (best) best->ref = false;
    }
    purge();
  }
  void purge() { dpb_.erase(std::remove_if(dpb_.begin(), dpb_.end(), [](const PicP& p) { return !p->ref; }), dpb_.end()); }
  void mark(const PicP& c) {
    bool reset = false;
    if (c->idr) { if (longIdr_) c->longIdx = 0; }
    else if (adaptive_) {
      int maxNum = 1 << active_->frameNumBits;
      for (auto& p : dpb_) p->picNum = p->frameNum > c->frameNum ? p->frameNum - maxNum : p->frameNum;
      for (auto& m : mmco_) {
        int num = c->frameNum - (m[1] + 1);
        if (m[0] == 1) { for (auto& p : dpb_) if (p->longIdx < 0 && p->picNum == num) p->ref = false; }
        else if (m[0] == 2) { for (auto& p : dpb_) if (p->longIdx == m[2]) p->ref = false; }
        else if (m[0] == 3) {
          for (auto& p : dpb_) if (p->ref && p->longIdx == m[2]) p->ref = false;
          for (auto& p : dpb_) if (p->ref && p->longIdx < 0 && p->picNum == num) p->longIdx = m[2];
        } else if (m[0] == 4) { for (auto& p : dpb_) if (p->longIdx >= m[2]) p->ref = false; }
        else if (m[0] == 5) { for (auto& p : dpb_) p->ref = false; reset = true; }
        else { for (auto& p : dpb_) if (p->longIdx == m[2]) p->ref = false; c->longIdx = m[2]; }
      }
      purge();
    }
    slide();
    if (reset) {
      bump(0);
      c->poc = 0; c->frameNum = 0; prevFrameNum_ = 0; prevOffset_ = 0; prevMsb_ = 0; prevLsb_ = 0;
    }
    c->ref = true;
    dpb_.push_back(c);
  }

  void finishPicture() {
    if (!cur_) return;
    PicP c = cur_;
    job_->before = lastRef_;
    if (refIdc_) { mark(c); lastRef_ = c; }
    if (c->idr) bump(0);
    wait_.push_back(c);
    cur_.reset();
    {
      std::unique_lock<std::mutex> l(m_);
      cv_.wait(l, [this] { return (int)jobs_.size() < 2 + activeReaders_; });  // bounds memory
      jobs_.push_back(std::move(job_));
    }
    cv_.notify_all();
    bump(active_->reorder);
  }
  void bump(int keep) {
    while ((int)wait_.size() > keep) {
      auto it = std::min_element(wait_.begin(), wait_.end(), [](const PicP& a, const PicP& b) { return a->poc < b->poc; });
      out_.push_back(*it);
      wait_.erase(it);
    }
  }
  void waitDone(Pic& p) { std::unique_lock<std::mutex> l(m_); cv_.wait(l, [&] { return p.done; }); }

  // Pictures are taken in order, so whatever a reader waits for is already being read.
  void readLoop(int index) {
    Reader reader(progress_);
    for (;;) {
      Job* j = nullptr;
      {
        std::unique_lock<std::mutex> l(m_);
        auto open = [&] {
          j = nullptr;
          for (auto& q : jobs_) if (!q->taken) { j = q.get(); break; }
          return j && index < activeReaders_;
        };
        cv_.wait(l, [&] { return open() || (stop_ && !j); });
        if (!j) return;
        j->taken = true;
      }
      const uint64_t t = threadNanos();
      reader.picture(*j);
      readNanos_ += threadNanos() - t;
      { std::lock_guard<std::mutex> l(m_); j->ready = true; }
      cv_.notify_all();
    }
  }
#include "h264_recon.inc"

  // ---- State
  std::string err_;
  int nalLen_ = 0;
  std::map<int, std::shared_ptr<Sps>> sps_;
  std::map<int, std::shared_ptr<Pps>> pps_;
  std::shared_ptr<Sps> active_;
  std::vector<uint8_t> rbsp_;
  std::map<int, std::vector<uint8_t>> seen_[2];
  Bits b_;
  int w_ = 0, h_ = 0, cropX_ = 0, cropY_ = 0, cropW_ = 0, cropH_ = 0;
  PicP cur_, lastRef_;
  std::unique_ptr<Job> job_;  // the picture whose slices are arriving
  std::shared_ptr<Shelf> shelf_ = std::make_shared<Shelf>();
  bool draining_ = false;
  std::atomic<int> ease_{0};
  std::vector<PicP> dpb_, wait_;
  std::deque<PicP> out_;
  std::vector<std::array<int, 3>> mmco_;
  bool longIdr_ = false, adaptive_ = false, needIdr_ = true;
  int refIdc_ = 0, prevMsb_ = 0, prevLsb_ = 0, prevFrameNum_ = 0, prevOffset_ = 0, nextId_ = 1;
  int lsb_ = 0, d0_ = 0, idrId_ = 0;

  std::mutex m_;
  std::condition_variable cv_;
  std::deque<std::unique_ptr<Job>> jobs_;
  int activeReaders_ = 1;
  Progress progress_;
  std::atomic<uint64_t> readNanos_{0}, drawn_{0};
  std::vector<std::shared_ptr<Planes>> freePx_;
  std::vector<std::vector<int16_t>> freeCoef_;
  bool stop_ = false;
  Workers pool_;
  const int most_;
  std::thread recon_;  // last: these start after everything above exists
  std::vector<std::thread> readers_;
};

}  // namespace

std::unique_ptr<VideoDecoder> createH264(int threads) { return std::make_unique<H264>(threads); }

Support probeH264(const uint8_t* d, size_t n) {
  Support r;
  auto one = [&](const uint8_t* p, size_t l, std::map<int, std::shared_ptr<Sps>>& sps) {
    if (l < 2) return;
    auto v = unescape(p + 1, l - 1);
    Bits b(v.data(), v.size());
    int id;
    if ((p[0] & 31) == 7) {
      auto s = std::make_shared<Sps>(parseSps(b, &id));
      r.width = s->mbW * 16 - s->crop[0] - s->crop[1]; r.height = s->mbH * 16 - s->crop[2] - s->crop[3];
      sps[id] = s; r.ok = true;
    } else if ((p[0] & 31) == 8) parsePps(b, &id, sps);
  };
  std::map<int, std::shared_ptr<Sps>> sps;
  try {
    if (n > 6 && d[0] == 1) {
      size_t p = 5;
      for (int pass = 0; pass < 2 && p < n; pass++) {
        int k = d[p++] & (pass ? 255 : 31);
        while (k-- && p + 2 <= n) { size_t l = d[p] << 8 | d[p + 1]; p += 2; if (p + l > n) break; one(d + p, l, sps); p += l; }
      }
    } else {
      auto start = [&](size_t k) { while (k + 3 <= n && !(!d[k] && !d[k + 1] && d[k + 2] == 1)) k++; return k + 3 <= n ? k : n; };
      for (size_t i = start(0); i < n;) { size_t e = start(i + 3); one(d + i + 3, e - i - 3, sps); i = e; }
    }
    if (!r.ok) r.reason = "no sequence header";
  } catch (const Bad& e) { r.ok = false; r.reason = e.why; }
  catch (const Unsupported& e) { r.ok = false; r.reason = e.why; }
  return r;
}

}  // namespace aidx
