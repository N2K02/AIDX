// AIDX AV1 decoder: every colour format, 8 to 12 bits per sample, with film grain.
//
// The caller's thread reads the headers. Readers turn the compressed data of up
// to four pictures into block records at the same time; one that continues the probabilities or the motion of
// another waits for it. Drawing and the filters after it are spread
// over all workers.
#include <algorithm>
#include <array>
#include <cstring>
#include "aidx.h"
#include "av1_dsp.h"
#include "av1_tables.h"
#include "bits.h"
#include "pipe.h"

namespace aidx {
namespace av1 {
namespace {

struct Bad { const char* why; };
struct Unsupported { const char* why; };
inline int clip3(int a, int b, int v) { return v < a ? a : v > b ? b : v; }

enum { B4x4, B4x8, B8x4, B8x8, B8x16, B16x8, B16x16, B16x32, B32x16, B32x32, B32x64, B64x32, B64x64, B64x128, B128x64, B128x128 };
enum { DC, V, H, D45, D135, D113, D157, D203, D67, SMOOTH, SMOOTH_V, SMOOTH_H, PAETH, CFL, NEAREST = 13, NEAR, GLOBAL, NEWMV, NEAREST_NEAREST, NEAR_NEAR, NEAREST_NEWMV, NEW_NEARESTMV, NEAR_NEW, NEW_NEARMV, GLOBAL_GLOBAL, NEW_NEWMV };
enum { WEDGE, DIFFWTD, AVERAGE, INTRA_MIX, DISTANCE };
enum { SIMPLE, OBMC, WARPED };

struct Mv { int16_t y = 0, x = 0; bool operator==(const Mv& o) const { return x == o.x && y == o.y; } bool operator!=(const Mv& o) const { return !(*this == o); } };

struct GrainInfo {
  bool on = false, fromLuma = false, overlap = false, limited = false;
  uint16_t seed = 0; uint8_t count[3] = {}, point[3][16][2] = {};
  int scaleShift = 8, lag = 0, arShift = 6, grainShift = 0, mult[2] = {}, lumaMult[2] = {}, offset[2] = {};
  int16_t ar[3][25] = {};
};
struct Sequence {
  int subX = 1, subY = 1;
  int profile = 0, wBits = 0, hBits = 0, maxW = 0, maxH = 0, idDelta = 0, idBits = 0, hintBits = 0, forceScreen = 2, forceWhole = 2, depth = 8, colorspace = 0, transfer = 0, matrix = 2, op = 0;
  int points = 1, opIdc[32] = {}, removalBits = 0, presentBits = 0; bool opModel[32] = {};
  bool still = false, reduced = false, model = false, equalTime = false, ids = false, sb128 = false, filterIntra = false, edgeFilter = false, interIntra = false, masked = false, warped = false, dual = false, order = false, jnt = false, refMvs = false, superres = false, cdef = false, restoration = false, mono = false, uvDelta = false, grain = false, fullRange = false;
  std::vector<uint8_t> raw;
};
struct Header {
  int w = 0, h = 0, upW = 0, denom = 8, miCols = 0, miRows = 0, depth = 8, type = 0, hint = 0, hintBits = 0, refresh = 0;
  bool show = true, showable = false, robust = false, mono = false, sb128 = false, superres = false, fixedCdf = false, keepCdf = true, screen = false, wholeMv = false, hp = false, intrabc = false, motionSwitch = false, useMvs = false, warpOk = false, smallSet = false, refSelect = false, skipMode = false;
  bool filterIntra = false, edgeFilter = false, interIntra = false, masked = false, dualFilter = false, jntComp = false, cdefOn = false;
  int primary = 7, ref[7] = {}, hints[8] = {}, skipRef[2] = {}, filter = 0; bool bias[8] = {}, scaled[8] = {};
  int tileCols = 1, tileRows = 1, colLog = 0, rowLog = 0, ctxTile = 0, sizeBytes = 4; std::vector<int> colStart, rowStart;
  int qp = 0, dq[3][2] = {}, qm[3] = {15, 15, 15}; bool qmOn = false;
  bool segOn = false, segUpdate = false, segTime = false, segPreSkip = false, segHas[8][8] = {}; int segData[8][8] = {}, lastSeg = 0;
  bool deltaQ = false, deltaLf = false, deltaLfMulti = false; int deltaQRes = 0, deltaLfRes = 0;
  bool lossless[8] = {}, codedLossless = false, allLossless = false, txSelect = false;
  int lfLevel[4] = {}, lfSharp = 0, refDelta[8] = {1, 0, 0, 0, -1, 0, -1, -1}, modeDelta[2] = {}; bool lfDeltas = false;
  int cdefDamping = 3, cdefBits = 0, cdefY[8] = {}, cdefUv[8] = {};
  int lrType[3] = {}, lrSize[3] = {64, 64, 64};
  int gmType[8] = {}; int32_t gm[8][6]; bool gmOk[8] = {};
  GrainInfo grain;
  int subX = 1, subY = 1;  // colour planes: 1 half, 0 full size
  int sx(int plane) const { return plane ? subX : 0; }
  int sy(int plane) const { return plane ? subY : 0; }
  bool intra() const { return type == 0 || type == 2; }
  int dist(int a, int b) const { if (!hintBits) return 0; const int d = a - b, m = 1 << (hintBits - 1); return (d & (m - 1)) - (d & m); }
  int qindex(int seg, int base) const { return segOn && segHas[seg][0] ? clip3(0, 255, base + segData[seg][0]) : base; }
  int qindexBase(int seg) const { return qindex(seg, qp); }
};

struct Planes {
  std::vector<uint8_t> mem; uint8_t* p[3]; int stride[3], w, h, bytes, sx, sy;
  Planes(int W, int H_, int b, int sx_, int sy_) : w(W), h(H_), bytes(b), sx(sx_), sy(sy_) {
    stride[0] = ((W + 127) & ~127) + 64; stride[1] = stride[2] = stride[0] >> sx;
    const size_t a = (size_t)stride[0] * ((H_ + 127) & ~127) * b, c = a >> (sx + sy);
    mem.assign(a + 2 * c + 64, 0);
    p[0] = mem.data(); p[1] = p[0] + a; p[2] = p[1] + c;
  }
};
struct Trace { int8_t ref = 0; Mv mv; };
struct Pic {
  std::shared_ptr<Planes> px;
  int w = 0, h = 0, codedW = 0, depth = 8, miCols = 0, miRows = 0, hint = 0, hints[8] = {}, colorspace = 0, transfer = 0; bool fullRange = false, mono = false, intraOnly = false, key = false, showable = false;
  std::atomic<bool> corrupt{false};
  std::atomic<int> readDone{0};  // 1: its probabilities can be used, 2: everything
  std::vector<Trace> motion; std::vector<uint8_t> segs; std::shared_ptr<Cdfs> cdf;
  int subX = 1, subY = 1, refDelta[8], modeDelta[2]; bool segHas[8][8]; int segData[8][8]; int32_t gm[8][6]; GrainInfo grain;
  PipeJobP job;
};
using PicP = std::shared_ptr<Pic>;

struct Palette { uint16_t c[3][8]; };
struct Warp { int32_t p[6]; int shear[4]; bool ok; };
struct Block {
  Block* next; Palette* pal; uint8_t* map[2]; Warp* warp;
  uint32_t firstTx, countTx;
  uint16_t row, col; Mv mv[2];
  uint8_t size, mode, uvMode, seg, qidx, tx, filter[2], motion, compType, compGroup, compIdx, interIntra, wedge, wedgeSign, maskType, palY, palUv, filterIntra, corner;
  int8_t ref[2], angle[2], cfl[2], lf[4];
  bool inter, copy, skip, skipMode, chroma, up, left, upC, leftC, lossless, wedgeIi;
};
struct Tx { uint32_t at, count; uint16_t x, y, eob; uint8_t plane, size, type, corner; };
struct LrUnit { uint8_t type = 0, set = 0; int8_t v[2][3] = {}, xqd[2] = {}; };

class Arena {  // memory for one picture's records, given back all at once
 public:
  uint8_t* bytes(size_t n) {
    n = (n + 15) & ~(size_t)15;
    if (at_ + n > kSize) { if (++page_ >= pages_.size()) pages_.emplace_back(new uint8_t[kSize + 16]); at_ = 0; }
    uint8_t* p = (uint8_t*)(((uintptr_t)pages_[page_].get() + 15) & ~(uintptr_t)15) + at_;
    at_ += n;
    return p;
  }
  template <class T> T* make() { return new (bytes(sizeof(T))) T(); }
  void reset() { page_ = 0; at_ = pages_.empty() ? kSize : 0; if (pages_.empty()) page_ = (size_t)-1; }
 private:
  static constexpr size_t kSize = 1 << 18;
  std::vector<std::unique_ptr<uint8_t[]>> pages_;
  size_t page_ = (size_t)-1, at_ = kSize;
};
struct Work {
  Arena arena;
  std::vector<Tx> tx; std::vector<int32_t> coef;
  std::vector<Block*> grid, first;  // per 4x4, per superblock
  std::vector<uint8_t> lfTx[2]; std::vector<int8_t> cdef; std::vector<LrUnit> lr[3];
  int stride = 0, sbCols = 0, sbRows = 0, cdefStride = 0, lrCols[3] = {}, lrRows[3] = {};
};
struct TileData { size_t at, size; };

#include "av1_read.inc"
struct View { void* p[3] = {}; int stride[3] = {}; };  // one picture in memory
inline View view(const Planes& q) { View v; for (int i = 0; i < 3; i++) { v.p[i] = q.p[i]; v.stride[i] = q.stride[i]; } return v; }
struct RefView { View view; int w = 0, h = 0; };
#include "av1_draw.inc"
#include "av1_post.inc"

// Pictures and block records are large, so they are used again.
struct Shelf {
  Progress progress;
  std::mutex m; std::vector<std::unique_ptr<Work>> work; std::vector<std::shared_ptr<Planes>> px;
  std::shared_ptr<Planes> take(int w, int h, int bytes, int sx, int sy) {
    std::lock_guard<std::mutex> l(m);
    for (size_t i = 0; i < px.size(); i++) if (px[i].use_count() == 1) { if (px[i]->w == w && px[i]->h == h && px[i]->bytes == bytes && px[i]->sx == sx && px[i]->sy == sy) return px[i]; px.erase(px.begin() + i--); }
    px.push_back(std::make_shared<Planes>(w, h, bytes, sx, sy));
    return px.back();
  }
};

struct Job final : PipeJob {
  Header h; PicP pic, ref[7], prev; std::shared_ptr<Shelf> shelf;
  std::vector<uint8_t> data; std::vector<TileData> tiles; bool light = false, broken = false;
  std::unique_ptr<Work> work;
  // Several pictures are read at once. Each waits for those whose probabilities or motion it continues.
  void read() override {
    if (prev) shelf->progress.wait(prev->readDone, h.segOn ? 2 : 1);
    if (h.useMvs) for (auto& r : ref) if (r) shelf->progress.wait(r->readDone, 2);
    records();
    shelf->progress.publish(pic->readDone, 2);
  }
  void records() {
    { std::lock_guard<std::mutex> l(shelf->m); if (!shelf->work.empty()) { work = std::move(shelf->work.back()); shelf->work.pop_back(); } }
    if (!work) work = std::make_unique<Work>();
    auto start = std::make_unique<Cdfs>();
    if (prev && prev->cdf) *start = *prev->cdf;
    else { defaultModes(*start); defaultCoefs(*start, h.qp <= 20 ? 0 : h.qp <= 60 ? 1 : h.qp <= 120 ? 2 : 3); }
    pic->cdf = std::make_shared<Cdfs>(*start);
    if (!h.keepCdf) { clearCounts(*pic->cdf); shelf->progress.publish(pic->readDone, 1); }
    const Pic* refs[7]; for (int i = 0; i < 7; i++) refs[i] = ref[i].get();
    const bool same = h.segOn && prev && prev->miCols == h.miCols && prev->miRows == h.miRows && !prev->segs.empty();
    try {
      if (broken) throw Bad{"tiles are missing"};
      auto r = std::make_unique<Reader>(h, *pic, *work, refs, h.segOn && same ? prev->segs.data() : nullptr);
      r->picture(tiles, data.data(), *start, h.keepCdf ? pic->cdf.get() : nullptr);
    } catch (const Bad&) { broken = true; pic->corrupt = true; pic->motion.clear(); pic->segs.clear(); }
    if (h.keepCdf) clearCounts(*pic->cdf);
    prev.reset();
  }
  void draw(Workers& pool) override {
    if (h.depth > 8) paint<uint16_t>(pool); else paint<uint8_t>(pool);
    for (auto& r : ref) r.reset();
    pic.reset();
    std::lock_guard<std::mutex> l(shelf->m);
    if (shelf->work.size() < 4) shelf->work.push_back(std::move(work));
  }
  template <class P> void paint(Workers& pool) {
    auto cur = shelf->take(std::max(h.upW, h.w), h.h, sizeof(P), h.subX, h.subY);
    if (broken) { conceal<P>(*cur); pic->px = cur; return; }
    RefView refs[8];
    for (int i = 0; i < 7; i++) if (ref[i] && ref[i]->px) { refs[i + 1].view = view(*ref[i]->px); refs[i + 1].w = ref[i]->w; refs[i + 1].h = ref[i]->h; }
    const View a = view(*cur);
    if (h.mono) for (int c = 1; c < 3; c++) std::fill_n((P*)a.p[c], (size_t)a.stride[c] * (((h.h + 127) & ~127) / 2), (P)(1 << (h.depth - 1)));
    pool.wavefront(work->sbCols, work->sbRows, [&](int x, int y) { Drawer<P>(h, *work, a, refs).area(x, y); });
    Finish<P> f(h, *work);
    if (h.lfLevel[0] || h.lfLevel[1]) f.edges(a, pool);
    const bool lr = !light && (h.lrType[0] || h.lrType[1] || h.lrType[2]);
    bool ring = false;
    if (!light && h.cdefOn && !h.codedLossless && !h.intrabc) for (int i = 0; i < 1 << h.cdefBits; i++) ring |= h.cdefY[i] || h.cdefUv[i];
    auto after = cur;
    auto next = [&] { auto q = shelf->take(std::max(h.upW, h.w), h.h, sizeof(P), h.subX, h.subY); if (h.mono) for (int c = 1; c < 3; c++) memcpy(q->p[c], cur->p[c], (size_t)q->stride[c] * (((h.h + 127) & ~127) / 2) * sizeof(P)); return q; };
    if (ring) { after = next(); const View b = view(*after); pool.rows((h.miRows + 15) >> 4, [&](int y) { f.ringing(a, b, y); }); }
    if (h.superres) {
      auto wide = [&](const std::shared_ptr<Planes>& q) {
        auto o = next(); const View from = view(*q), to = view(*o);
        pool.rows((h.h + 31) >> 5, [&](int n) { for (int c = 0; c < (h.mono ? 1 : 3); c++) { const int s = h.sy(c); for (int y = n * 32 >> s; y < std::min((h.h + s) >> s, (n + 1) * 32 >> s); y++) f.widen(from, to, c, y); } });
        return o;
      };
      const bool one = after == cur;
      after = wide(after);
      cur = one || !lr ? after : wide(cur);
    }
    if (lr) { auto o = next(); const View p = view(*cur), q = view(*after), t = view(*o); pool.rows(f.stripes(), [&](int n) { f.restore(p, q, t, n); }); after = o; }
    pic->px = after;
  }
  template <class P> void conceal(Planes& o) {
    const Pic* r = nullptr;
    for (auto& q : ref) if (q && q->px && q->w == h.upW && q->h == h.h && q->depth == h.depth) { r = q.get(); break; }
    if (r) memcpy(o.mem.data(), r->px->mem.data(), o.mem.size());
    else std::fill_n((P*)o.mem.data(), o.mem.size() / sizeof(P), (P)(1 << (h.depth - 1)));
  }
  template <size_t N> static void zero(uint16_t (&a)[N]) { a[N - 1] = 0; }
  template <class T, size_t M, size_t N> static void zero(T (&a)[M][N]) { for (auto& q : a) zero(q); }
  static void clearCounts(Cdfs& c);
};
void Job::clearCounts(Cdfs& c) {
#define AIDX_ZERO(name) zero(c.name);
  AIDX_AV1_CDFS(AIDX_ZERO)
#undef AIDX_ZERO
  // Colour choices share one shape; the counter sits behind the last colour in use.
  for (int n = 0; n < 7; n++) for (int k = 0; k < 5; k++) c.paletteYColor[n][k][n + 2] = c.paletteUvColor[n][k][n + 2] = 0;
}

// What leaves the decoder. Film grain is added to a copy, never to the picture others refer to.
struct Shown {
  PicP pic; int64_t pts = 0; std::shared_ptr<Planes> px; PipeJobP job;
};
struct GrainJob final : PipeJob {
  PicP pic; GrainInfo g; std::shared_ptr<Shown> out; std::shared_ptr<Shelf> shelf; bool identity = false;
  void read() override {}
  void draw(Workers& pool) override {
    if (pic->depth > 8) run<uint16_t>(pool); else run<uint8_t>(pool);
    pic.reset(); out.reset();
  }
  template <class P> void run(Workers& pool) {
    if (!pic->px) return;
    auto o = shelf->take(pic->w, pic->h, sizeof(P), pic->subX, pic->subY);
    const View a = view(*pic->px), b = view(*o);
    if (pic->mono) for (int c = 1; c < 3; c++) for (int y = 0; y < (pic->h + 1) / 2; y++) memcpy((P*)b.p[c] + (size_t)y * b.stride[c], (P*)a.p[c] + (size_t)y * a.stride[c], (pic->w + 1) / 2 * sizeof(P));
    auto n = std::make_unique<Grain<P>>(g, pic->w, pic->h, pic->depth, pic->mono, identity, pic->subX, pic->subY);
    pool.rows(n->stripes(), [&](int y) { n->add(a, b, y); });
    out->px = o;
  }
};

#include "av1_header.inc"

}  // namespace
}  // namespace av1

std::unique_ptr<VideoDecoder> createAv1(int threads) { return std::make_unique<av1::Av1>(threads); }
std::string probeAv1(const uint8_t* config, size_t size) { return av1::Av1::probe(config, size); }

}  // namespace aidx
