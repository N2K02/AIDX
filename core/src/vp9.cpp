// AIDX VP9 decoder: profiles 0 and 2 (4:2:0, 8 to 12 bits per sample).
//
// Headers are read on the caller's thread. One reader turns compressed data into block records, in order,
// because every picture teaches the next one its probabilities. Drawing is spread over all workers.
#include <array>
#include <cstring>
#include "aidx.h"
#include "bits.h"
#include "pipe.h"
#include "vp9_tables.h"

namespace aidx {
namespace vp9 {
namespace {

struct Bad { const char* why; };
struct Unsupported { const char* why; };
inline int clip3(int a, int b, int v) { return v < a ? a : v > b ? b : v; }

enum { DC, V, H, D45, D135, D117, D153, D207, D63, TM, NEAREST, NEAR, ZERO, NEW };
enum { B4x4, B4x8, B8x4, B8x8, B8x16, B16x8, B16x16, B16x32, B32x16, B32x32, B32x64, B64x32, B64x64 };
const uint8_t kW8[13] = {1,1,1,1,1,2,2,2,4,4,4,8,8}, kH8[13] = {1,1,1,1,2,1,2,4,2,4,8,4,8};
const uint8_t kMaxTx[13] = {0,0,0,1,1,1,2,2,2,3,3,3,3}, kGroup[13] = {0,0,0,1,1,1,2,2,2,3,3,3,3};
const uint8_t kSub[4][4] = {{B8x8, B16x16, B32x32, B64x64}, {B8x4, B16x8, B32x16, B64x32}, {B4x8, B8x16, B16x32, B32x64}, {B4x4, B8x8, B16x16, B32x32}};  // [partition][size]
const uint8_t kPartAbove[13] = {15,15,14,14,14,12,12,12,8,8,8,0,0}, kPartLeft[13] = {15,14,15,14,12,14,12,8,12,8,0,8,0};
const int8_t kModeTree[18] = {-DC, 2, -TM, 4, -V, 6, 8, 12, -H, 10, -D135, -D117, -D45, 14, -D63, 16, -D153, -D207};
const int8_t kInterTree[6] = {-2, 2, 0, 4, -1, -3}, kPartTree[6] = {0, 2, -1, 4, -2, -3}, kFilterTree[4] = {0, 2, -1, -2};
const int8_t kSegTree[14] = {2, 4, 6, 8, 10, 12, 0, -1, -2, -3, -4, -5, -6, -7}, kJointTree[6] = {0, 2, -1, 4, -2, -3};
const int8_t kClassTree[20] = {0, 2, -1, 4, 6, 8, -2, -3, 10, 12, -4, -5, -6, 14, 16, 18, -7, -8, -9, -10}, kFpTree[6] = {0, 2, -1, 4, -2, -3};

struct Mv { int16_t y = 0, x = 0; bool operator==(const Mv& o) const { return x == o.x && y == o.y; } bool operator!=(const Mv& o) const { return !(*this == o); } };

// ---- Probabilities and how often each choice was made
struct MvProbs { uint8_t joint[3]; struct { uint8_t sign, cls[10], c0, bits[10], c0fp[2][3], fp[3], c0hp, hp; } c[2]; };
struct Probs {
  uint8_t tx8[2][1], tx16[2][2], tx32[2][3], coef[4][2][2][6][6][3], skip[3], inter[7][3], filter[4][2], isInter[4], comp[5], single[5][2], compRef[5];
  uint8_t y[4][9], uv[10][9], part[16][3];
  MvProbs mv;
};
struct Counts {
  uint32_t tx8[2][2], tx16[2][3], tx32[2][4], coef[4][2][2][6][6][4], eob[4][2][2][6][6], skip[3][2], inter[7][4], filter[4][3], isInter[4][2], comp[5][2], single[5][2][2], compRef[5][2];
  uint32_t y[4][10], uv[10][10], part[16][4], joint[4];
  struct { uint32_t sign[2], cls[11], c0[2], bits[10][2], c0fp[2][4], fp[4], c0hp[2], hp[2]; } c[2];
};
Probs defaults() {
  Probs p{};
  static const uint8_t t8[2][1] = {{100}, {66}}, t16[2][2] = {{20, 152}, {15, 101}}, t32[2][3] = {{3, 136, 37}, {5, 52, 13}}, sk[3] = {192, 128, 64};
  static const uint8_t f[4][2] = {{235, 162}, {36, 255}, {34, 3}, {149, 144}}, ii[4] = {9, 102, 187, 225}, ci[5] = {239, 183, 119, 96, 41}, cr[5] = {50, 126, 123, 221, 226};
  static const uint8_t sr[5][2] = {{33, 16}, {77, 74}, {142, 142}, {172, 170}, {238, 247}};
  memcpy(p.tx8, t8, sizeof t8); memcpy(p.tx16, t16, sizeof t16); memcpy(p.tx32, t32, sizeof t32); memcpy(p.skip, sk, sizeof sk);
  memcpy(p.filter, f, sizeof f); memcpy(p.isInter, ii, sizeof ii); memcpy(p.comp, ci, sizeof ci); memcpy(p.compRef, cr, sizeof cr); memcpy(p.single, sr, sizeof sr);
  memcpy(p.coef, kCoef, sizeof kCoef); memcpy(p.inter, kInterMode, sizeof kInterMode); memcpy(p.y, kY, sizeof kY); memcpy(p.uv, kUv, sizeof kUv); memcpy(p.part, kPartition, sizeof kPartition);
  p.mv = {{32, 64, 96}, {{128, {224,144,192,168,192,176,192,198,198,245}, 216, {136,140,148,160,176,192,224,234,234,240}, {{128,128,64}, {96,112,64}}, {64,96,64}, 160, 128},
                         {128, {216,128,176,160,176,176,192,198,198,208}, 208, {136,140,148,160,176,192,224,234,234,240}, {{128,128,64}, {96,112,64}}, {64,96,64}, 160, 128}}};
  return p;
}

// ---- The arithmetic decoder
class Bool {
 public:
  void init(const uint8_t* d, size_t n) { d_ = d; end_ = d + n; val_ = 0; bits_ = -8; range_ = 255; over_ = 0; fill(); if (get(128)) throw Bad{"marker bit"}; }
  inline int get(int p) {
    const uint32_t split = 1 + (((range_ - 1) * p) >> 8);
    if (bits_ < 0) fill();
    const uint64_t big = (uint64_t)split << (bits_ + 0);
    int bit;
    if (val_ < big) { range_ = split; bit = 0; } else { val_ -= big; range_ -= split; bit = 1; }
    const int sh = __builtin_clz(range_) - 24;
    range_ <<= sh; bits_ -= sh;
    return bit;
  }
  int lit(int n) { int v = 0; while (n--) v = v << 1 | get(128); return v; }
  int tree(const int8_t* t, const uint8_t* p) { int i = 0; do i = t[i + get(p[i >> 1])]; while (i > 0); return -i; }
  bool overrun() const { return over_ > 16; }
 private:
  void fill() {
    while (bits_ < 40) {
      uint8_t b = 0;
      if (d_ < end_) b = *d_++; else over_++;
      val_ = val_ << 8 | b; bits_ += 8;
    }
  }
  const uint8_t *d_ = nullptr, *end_ = nullptr;
  uint64_t val_ = 0;
  uint32_t range_ = 255;
  int bits_ = 0, over_ = 0;
};

// ---- Learning from a finished picture
inline uint8_t mix(int before, int now, int f) { return (before * (256 - f) + now * f + 128) >> 8; }
inline uint8_t rate(uint32_t a, uint32_t n) { return clip3(1, 255, (int)(((uint64_t)a * 256 + (n >> 1)) / n)); }
inline uint8_t learn(uint8_t p, uint32_t a, uint32_t b, int most = 20, int strength = 128) {
  const uint32_t n = a + b;
  return n ? mix(p, rate(a, n), strength * std::min<uint32_t>(n, most) / most) : p;
}
uint32_t learnTree(const int8_t* t, int i, const uint8_t* before, const uint32_t* c, uint8_t* out) {
  const int l = t[i], r = t[i + 1];
  const uint32_t a = l <= 0 ? c[-l] : learnTree(t, l, before, c, out), b = r <= 0 ? c[-r] : learnTree(t, r, before, c, out);
  out[i >> 1] = learn(before[i >> 1], a, b);
  return a + b;
}

struct Header {
  int w = 0, h = 0, cols = 0, rows = 0, depth = 8, colorspace = 0, profile = 0;
  bool fullRange = false, key = false, show = true, robust = false, intraOnly = false, refreshCtx = false, parallel = true, hp = false;
  int reset = 0, ctx = 0, refresh = 0, ref[3] = {}, bias[4] = {}, filter = 0, tileCols = 0, tileRows = 0;
  int level = 0, sharp = 0, refDelta[4] = {1, 0, -1, -1}, modeDelta[2] = {}; bool deltas = true;
  int qp = 0, dq[3] = {};
  bool lossless = false;
  bool seg = false, segMap = false, segTime = false, segAbs = false; uint8_t segTree[7], segPred[3]; bool segOn[8][4] = {}; int segData[8][4] = {};
  bool intra() const { return key || intraOnly; }
};

struct Planes {
  std::vector<uint8_t> mem; uint8_t* p[3]; int stride[3];
  Planes(int w, int h, int bytes) {
    stride[0] = (w + 63) & ~63; stride[1] = stride[2] = stride[0] / 2;
    h = (h + 63) & ~63;
    const size_t a = (size_t)stride[0] * h * bytes;
    mem.assign(a + a / 2, 0);
    p[0] = mem.data(); p[1] = p[0] + a; p[2] = p[1] + a / 4;
  }
};
struct Trace { int8_t ref[2]; Mv mv[2]; };  // what the next picture may borrow
struct Pic {
  std::shared_ptr<Planes> px;
  int w = 0, h = 0, depth = 8, colorspace = 0;
  bool fullRange = false;
  std::atomic<bool> corrupt{false};
  std::vector<Trace> trace;
  PipeJobP job;
};
using PicP = std::shared_ptr<Pic>;

struct Block {
  uint8_t size, mode, uvMode, tx, uvTx, filter, seg; int8_t ref[2]; bool skip, segFlag, draw;  // draw: has coefficients
  uint8_t sub[4]; Mv mv[4][2];
  uint16_t row, col;
  uint32_t eob, coef;  // into the lists below
  bool inter() const { return ref[0] > 0; }
};
struct Work {
  std::vector<Block> blocks; std::vector<uint32_t> grid;  // per 8x8
  std::vector<std::pair<uint32_t, uint32_t>> range;       // per 64x64
  std::vector<uint16_t> eobs; std::vector<int32_t> coef;
};

// What passes from picture to picture inside the reading stage
struct Memory {
  Probs saved[4];
  std::vector<uint8_t> segs;
  std::mutex m; std::vector<std::unique_ptr<Work>> shelf;
};

#include "vp9_read.inc"
#include "vp9_draw.inc"

struct Job final : PipeJob {
  Header h; PicP pic, ref[3], before; Memory* mem = nullptr;
  std::vector<uint8_t> data; size_t first = 0;
  int resetCtx = 0;
  bool borrow = false, fresh = false, lastKey = false, light = false, blind = false;  // blind: only read, nobody will see it
  std::unique_ptr<Work> work;
  void read() override {
    { std::lock_guard<std::mutex> l(mem->m); if (!mem->shelf.empty()) { work = std::move(mem->shelf.back()); mem->shelf.pop_back(); } }
    if (!work) work = std::make_unique<Work>();
    auto r = std::make_unique<Reader>(h, *pic, *work, *mem, borrow ? before.get() : nullptr);
    try { r->picture(data, first, fresh, resetCtx, lastKey); } catch (const Bad&) { pic->corrupt = true; r->abandon(); }
    before.reset();
  }
  void draw(Workers& pool) override {
    if (blind) return;
    const Pic* refs[3] = {ref[0].get(), ref[1].get(), ref[2].get()};
    if (h.depth > 8) Drawer<uint16_t, int64_t>(h, *pic, refs, *work, light).picture(pool);
    else Drawer<uint8_t, int32_t>(h, *pic, refs, *work, light).picture(pool);
    for (auto& r : ref) r.reset();
    pic.reset();
    std::lock_guard<std::mutex> l(mem->m);
    if (mem->shelf.size() < 4) mem->shelf.push_back(std::move(work));
  }
};

class Vp9 final : public VideoDecoder {
 public:
  explicit Vp9(int threads) : pipe_(threads, 1) {}
  bool configure(const uint8_t*, size_t) override { return true; }
  bool decode(const uint8_t* d, size_t n, int64_t pts) override {
    draining_ = false;
    if (!err_.empty()) return false;
    if (!n) return true;
    // Several pictures may share one packet; an index at the end lists their sizes.
    size_t size[8] = {n}; int count = 1;
    const uint8_t last = d[n - 1];
    if ((last & 0xe0) == 0xc0) {
      const int k = (last & 7) + 1, mag = (last >> 3 & 3) + 1; const size_t idx = 2 + mag * k;
      if (n >= idx && d[n - idx] == last) {
        const uint8_t* p = d + n - idx + 1; size_t left = n - idx;
        count = k;
        for (int i = 0; i < k; i++) { size[i] = 0; for (int b = 0; b < mag; b++) size[i] |= (size_t)*p++ << (8 * b); size[i] = std::min(size[i], left); left -= size[i]; }
      }
    }
    for (int i = 0; i < count; d += size[i++]) {
      if (!size[i]) continue;
      try { picture(d, size[i], pts); }
      catch (const Bad&) { damaged_ = true; }
      catch (const Unsupported& u) { err_ = u.why; return false; }
    }
    return true;
  }
  bool next(Frame* f) override {
    if (out_.empty()) return false;
    PicP p = out_.front().first;
    if (p->job) { if (!draining_ && !pipe_.done(*p->job)) return false; pipe_.wait(*p->job); }
    f->width = p->w; f->height = p->h; f->depth = p->depth; f->pts = out_.front().second; f->corrupt = p->corrupt; f->colorspace = p->colorspace; f->fullRange = p->fullRange; f->transfer = 0;
    for (int i = 0; i < 3; i++) { f->plane[i] = p->px->p[i]; f->stride[i] = p->px->stride[i]; }
    f->owner = p->px;
    out_.pop_front();
    return true;
  }
  void drain() override { draining_ = true; }
  void flush() override { out_.clear(); for (auto& r : slot_) r.reset(); start_ = true; }
  void setThreads(int n) override { pipe_.setThreads(n); }
  void setEase(int level) override { ease_ = level; }
  void work(uint64_t* n, uint64_t* p) const override { pipe_.work(n, p); }
  void pace(uint64_t* r, uint64_t* d) const override { pipe_.pace(r, d); }
  void crew(std::vector<int>* r, std::vector<int>* p) override { pipe_.crew(r, p); }
  const std::string& error() const override { return err_; }

 private:
  void size(Bits& b, Header& h) { h.w = b.get(16) + 1; h.h = b.get(16) + 1; }
  void colours(Bits& b, Header& h) {
    h.depth = h.profile >= 2 ? (b.bit() ? 12 : 10) : 8;
    const int cs = b.get(3);
    if (cs == 7 || h.profile & 1) throw Unsupported{"only 4:2:0 colour is covered"};
    h.fullRange = b.bit();
    h.colorspace = cs == 2 ? 2 : cs == 5 ? 3 : cs == 1 || cs == 3 || cs == 4 ? 1 : 0;
  }
  void picture(const uint8_t* d, size_t n, int64_t pts) {
    Bits b(d, n);
    if (b.get(2) != 2) throw Bad{"frame marker"};
    Header h = last_;  // loop filter changes, segments and colours last until changed
    h.profile = b.bit(); h.profile |= b.bit() << 1;
    if (h.profile == 3) b.bit();
    if (b.bit()) {  // show a picture that is already there
      PicP p = slot_[b.get(3)];
      if (!p) throw Bad{"missing picture"};
      if (start_) return;
      out_.push_back({p, pts});
      return;
    }
    const bool lastIntraOnly = last_.intraOnly, lastShow = last_.show, lastKey = last_.key;
    h.key = !b.bit(); h.show = b.bit(); h.robust = b.bit();
    h.intraOnly = false; h.reset = 0; h.refresh = 255;
    PicP refs[3];
    if (h.key) {
      if (b.get(24) != 0x498342) throw Bad{"sync code"};
      colours(b, h); size(b, h);
      if (b.bit()) b.get(32);
    } else {
      h.intraOnly = h.show ? false : b.bit();
      h.reset = h.robust ? 0 : b.get(2);
      if (h.intraOnly) {
        if (b.get(24) != 0x498342) throw Bad{"sync code"};
        if (h.profile > 0) colours(b, h); else { h.depth = 8; }
        h.refresh = b.get(8);
        size(b, h);
        if (b.bit()) b.get(32);
      } else {
        h.refresh = b.get(8);
        for (int i = 0; i < 3; i++) { h.ref[i] = b.get(3); h.bias[i + 1] = b.bit(); refs[i] = slot_[h.ref[i]]; }
        if (start_) return;
        for (auto& r : refs) if (!r) throw Bad{"missing reference"};
        bool found = false;
        for (int i = 0; i < 3 && !found; i++) if ((found = b.bit())) { h.w = refs[i]->w; h.h = refs[i]->h; }
        if (!found) size(b, h);
        if (b.bit()) b.get(32);
        for (auto& r : refs) if (r->w != h.w || r->h != h.h || r->depth != h.depth) throw Unsupported{"a change of size without a new start is not covered"};
        h.hp = b.bit();
        static const uint8_t map[4] = {1, 0, 2, 3};
        h.filter = b.bit() ? 4 : map[b.get(2)];
      }
    }
    if (h.w > 8192 || h.h > 8192) throw Unsupported{"the picture is too large"};
    h.cols = (h.w + 7) >> 3; h.rows = (h.h + 7) >> 3;
    if (!h.robust) { h.refreshCtx = b.bit(); h.parallel = b.bit(); } else { h.refreshCtx = false; h.parallel = true; }
    h.ctx = b.get(2);
    const bool fresh = h.intra() || h.robust;
    const int ctx = h.ctx;
    if (fresh) {
      memset(h.segOn, 0, sizeof h.segOn); memset(h.segData, 0, sizeof h.segData); h.segAbs = false;
      h.refDelta[0] = 1; h.refDelta[1] = 0; h.refDelta[2] = h.refDelta[3] = -1; h.modeDelta[0] = h.modeDelta[1] = 0;
      h.ctx = 0;
    }
    auto sign = [&](int k) { int v = b.get(k); return b.bit() ? -v : v; };
    h.level = b.get(6); h.sharp = b.get(3);
    if ((h.deltas = b.bit()) && b.bit()) { for (int& v : h.refDelta) if (b.bit()) v = sign(6); for (int& v : h.modeDelta) if (b.bit()) v = sign(6); }
    h.qp = b.get(8);
    for (int& v : h.dq) v = b.bit() ? sign(4) : 0;
    h.lossless = !h.qp && !h.dq[0] && !h.dq[1] && !h.dq[2];
    h.segMap = h.segTime = false;
    if ((h.seg = b.bit())) {
      if ((h.segMap = b.bit())) {
        for (auto& p : h.segTree) p = b.bit() ? b.get(8) : 255;
        h.segTime = b.bit();
        for (auto& p : h.segPred) p = h.segTime && b.bit() ? b.get(8) : 255;
      }
      if (b.bit()) {
        h.segAbs = b.bit();
        static const int bits[4] = {8, 6, 2, 0};
        for (int i = 0; i < 8; i++) for (int k = 0; k < 4; k++) { h.segData[i][k] = 0; if ((h.segOn[i][k] = b.bit())) { int v = b.get(bits[k]); h.segData[i][k] = k < 2 && b.bit() ? -v : v; } }
      }
    }
    const int sb = (h.cols + 7) >> 3;
    int lo = 0, hi = 1;
    while ((64 << lo) < sb) lo++;
    while ((sb >> hi) >= 4) hi++;
    h.tileCols = lo;
    for (hi--; h.tileCols < hi && b.bit();) h.tileCols++;
    h.tileRows = b.bit(); if (h.tileRows) h.tileRows += b.bit();
    const size_t first = b.get(16), at = (b.pos() + 7) / 8;
    if (b.overrun() || !first || at + first > n) throw Bad{"header"};
    start_ = false;

    auto j = std::make_shared<Job>();
    auto p = std::make_shared<Pic>();
    p->px = take(h); p->w = h.w; p->h = h.h; p->depth = h.depth; p->colorspace = h.colorspace; p->fullRange = h.fullRange;
    p->corrupt = damaged_; if (h.key) damaged_ = p->corrupt = false;
    j->h = h; j->pic = p; j->mem = &mem_; j->first = first; j->data.assign(d + at, d + n);
    for (int i = 0; i < 3; i++) j->ref[i] = refs[i];
    j->borrow = !h.robust && before_ && before_->w == h.w && before_->h == h.h && !lastIntraOnly && lastShow;
    j->before = before_;
    j->fresh = fresh; j->lastKey = lastKey;
    j->h.reset = h.key || h.robust ? 3 : h.intraOnly ? h.reset : 0;  // which saved probabilities start again
    j->light = ease_ >= 1 && !h.refresh;
    j->blind = ease_ >= 2 && !h.refresh;
    j->resetCtx = ctx;
    p->job = j;
    for (int i = 0; i < 8; i++) if (h.refresh >> i & 1) slot_[i] = p;
    before_ = p; last_ = h;
    if (h.show && !j->blind) out_.push_back({p, pts});
    pipe_.submit(j);
  }
  std::shared_ptr<Planes> take(const Header& h) {
    if (h.w != poolW_ || h.h != poolH_ || h.depth != poolD_) { free_.clear(); poolW_ = h.w; poolH_ = h.h; poolD_ = h.depth; }
    for (auto& q : free_) if (q.use_count() == 1) return q;
    free_.push_back(std::make_shared<Planes>(h.w, h.h, h.depth > 8 ? 2 : 1));
    return free_.back();
  }
  std::string err_;
  Header last_;
  PicP slot_[8], before_;
  std::deque<std::pair<PicP, int64_t>> out_;
  std::vector<std::shared_ptr<Planes>> free_;
  int poolW_ = 0, poolH_ = 0, poolD_ = 0, ease_ = 0;
  bool start_ = true, draining_ = false, damaged_ = false;
  Memory mem_;
  Pipe pipe_;  // last: its threads use everything above
};

}  // namespace
}  // namespace vp9

std::unique_ptr<VideoDecoder> createVp9(int threads) { return std::make_unique<vp9::Vp9>(threads); }

}  // namespace aidx
