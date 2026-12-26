// AIDX H.265 decoder: black-and-white, 4:2:0, 4:2:2 and 4:4:4, 8 to 12 bits per sample, with tiles.
//
// Three stages, as in h264.cpp: headers on the caller's thread, readers that turn the compressed data of
// several pictures into lists of drawing steps, and a drawing stage spread over all workers.
#include <array>
#include <cstdio>
#include <map>
#include "aidx.h"
#include "bits.h"
#include "cabac.h"
#include "hevc_dsp.h"
#include "pipe.h"

namespace aidx {
namespace hevc {
namespace {

struct Bad { const char* why; };
struct Unsupported { const char* why; };

struct Rps { int neg = 0, pos = 0; int delta[32]; bool used[32]; int count() const { return neg + pos; } };  // negatives first
struct Lists { uint8_t s4[6][16], s8[6][64], s16[6][64], s32[6][64], dc16[6], dc32[6]; };

struct Sps {
  int cf = 1, sx = 1, sy = 1;  // colour format as numbered by the standard, and its shifts
  int w = 0, h = 0, crop[4] = {}, depth = 8, pocBits = 4, reorder = 0, dpb = 1, latency = 0;
  int minCb = 3, ctb = 4, minTb = 2, maxTb = 5, depthInter = 0, depthIntra = 0;
  bool scaling = false, amp = false, sao = false, pcm = false, pcmNoFilter = false, longTerm = false, mvp = false, strong = false;
  Lists lists;
  int pcmDepth[2] = {}, pcmMin = 0, pcmMax = 0;
  std::vector<Rps> rps;
  std::vector<int> ltPoc; std::vector<bool> ltUsed;
  int colorspace = 0, transfer = 0;
  bool fullRange = false;
  int cw = 0, ch = 0;  // coding tree blocks
};
struct Pps {
  int sps = 0, refs[2] = {1, 1}, qp = 26, qgDepth = 0, cqp[2] = {}, beta = 0, tc = 0, parMerge = 2, extraBits = 0;
  bool dependent = false, outputFlag = false, signHiding = false, cabacInit = false, constrainedIntra = false, skipTransform = false, cuQp = false;
  bool sliceCqp = false, weighted = false, bipred = false, bypass = false, tiles = false, wpp = false, acrossTiles = true, across = false;
  bool deblockCtl = false, deblockOverride = false, noDeblock = false, scaling = false, modifyLists = false, extension = false;
  Lists lists;
  std::vector<int> colBd, rowBd;
  // Derived for the sequence header it is used with
  std::shared_ptr<Sps> made;
  std::vector<int> toTs, toRs, tile;
  std::vector<int> zs;  // decoding order of the smallest transform blocks
};

struct Mv { int16_t x, y; bool operator==(const Mv& o) const { return x == o.x && y == o.y; } };
struct Motion {
  Mv mv[2]; int8_t ref[2]; uint8_t use;  // use: bit 0 list 0, bit 1 list 1, 0 intra
  bool operator==(const Motion& o) const {
    return use == o.use && (!(use & 1) || (mv[0] == o.mv[0] && ref[0] == o.ref[0])) && (!(use & 2) || (mv[1] == o.mv[1] && ref[1] == o.ref[1]));
  }
};

struct Pic;
using PicP = std::shared_ptr<Pic>;
struct Slice {
  std::shared_ptr<Pps> pps; std::shared_ptr<Sps> sps;
  int type = 2, address = 0, qp = 26, cqp[2] = {}, num[2] = {}, maxMerge = 5, colList = 0, colRef = 0, beta = 0, tc = 0;
  bool sao[2] = {}, mvp = false, mvdZero = false, cabacInit = false, noDeblock = false, across = false;
  int lgW[2] = {}; Weight w[2][16][3]; bool weighted = false;
  PicP list[2][16];
  int poc[2][16] = {}, id[2][16] = {}; bool lt[2][16] = {};
};

struct Planes {
  std::vector<uint8_t> mem; uint8_t* p[3]; int stride[3];  // stride in samples
  Planes(int w, int h, int bytes, int sx, int sy) {
    stride[0] = (w + 31) & ~31; stride[1] = stride[2] = stride[0] >> sx;
    const size_t a = (size_t)stride[0] * h * bytes, b = (size_t)stride[1] * ((h + sy) >> sy) * bytes;
    mem.resize(a + 2 * b + 64);
    p[0] = mem.data(); p[1] = p[0] + a; p[2] = p[1] + b;
  }
};

struct Sao { uint8_t type[3] = {}, band[3] = {}, dir[3] = {}; int16_t off[3][5] = {}; };
// One drawing step of a coding tree block.
struct Op {
  enum Kind : uint8_t { kIntra, kResidual, kInter, kPcm } kind;
  uint8_t lg, comp, mode, flags, right, low, w4, h4;  // w4, h4: size in 4 samples (inter)
  uint16_t x, y;
  uint32_t coef;       // first coefficient, or index of the motion
  uint64_t have;       // neighbours (intra)
};
enum { kSkipTransform = 1, kBypass = 2, kSine = 4 };

struct Pic {
  std::shared_ptr<Planes> px;
  int poc = 0, id = 0;
  bool ref = false, lt = false, output = false, missing = false;
  std::atomic<bool> corrupt{false};
  std::atomic<int> read{0};       // finished rows of coding tree blocks
  std::vector<Motion> motion;     // per 4x4
  std::vector<int> slice;         // per coding tree block, -1 missing
  std::deque<Slice> slices;       // one per independent slice, plus dependent ones sharing it
  int64_t pts = 0;
  PipeJobP job;
  std::shared_ptr<Sps> sps;
};

// Everything needed only until a picture is drawn; reused for later pictures.
struct Work {
  std::vector<Op> ops; std::vector<std::pair<uint32_t, uint32_t>> range;  // per block
  std::vector<int16_t> coef;
  std::vector<Motion> parts;
  std::vector<int8_t> qp;               // per 4x4
  std::vector<uint8_t> edge, keep;      // per 4x4: 1/2 transform edge left/top, 4/8 motion edge; samples to leave alone
  std::vector<uint8_t> cbf;             // per 4x4: luma coefficients
  std::vector<Sao> sao;
  std::vector<uint8_t> mode, depth, skip;  // reading only
};
struct WorkShelf { std::mutex m; std::vector<std::unique_ptr<Work>> v; };

// ---- Context numbers
enum { cSao = 0, cSaoType = 1, cSplit = 2, cBypass = 5, cSkip = 6, cPredMode = 9, cPart = 10, cIntra = 14, cChroma = 15, cRootCbf = 16, cMerge = 17, cMergeIdx = 18,
  cInterDir = 19, cRef = 24, cMvp = 26, cSplitT = 27, cCbfL = 30, cCbfC = 32, cMvd = 37, cDqp = 39, cSkipT = 41, cLastX = 43, cLastY = 61, cGroup = 79, cSig = 83, cOne = 125, cTwo = 149, cCount = 155 };
const uint8_t kInit[3][cCount] = {
 {153, 200, 139,141,157, 154, 154,154,154, 154, 184,154,154,154, 184, 63, 154, 154, 154, 154,154,154,154,154, 154,154, 154, 153,138,138, 111,141, 94,138,182,154,154, 154,154, 154,154, 139,139,
  110,110,124,125,140,153,125,127,140,109,111,143,127,111,79,108,123,63, 110,110,124,125,140,153,125,127,140,109,111,143,127,111,79,108,123,63, 91,171,134,141,
  111,111,125,110,110,94,124,108,124,107,125,141,179,153,125,107,125,141,179,153,125,107,125,141,179,153,125,140,139,182,182,152,136,152,136,153,136,139,111,136,139,111,
  140,92,137,138,140,152,138,139,153,74,149,92,139,107,122,152,140,179,166,182,140,227,122,197, 138,153,136,167,152,152},
 {153, 185, 107,139,126, 154, 197,185,201, 149, 154,139,154,154, 154, 152, 79, 110, 122, 95,79,63,31,31, 153,153, 168, 124,138,94, 153,111, 149,107,167,154,154, 140,198, 154,154, 139,139,
  125,110,94,110,95,79,125,111,110,78,110,111,111,95,94,108,123,108, 125,110,94,110,95,79,125,111,110,78,110,111,111,95,94,108,123,108, 121,140,61,154,
  155,154,139,153,139,123,123,63,153,166,183,140,136,153,154,166,183,140,136,153,154,166,183,140,136,153,154,170,153,123,123,107,121,107,121,167,151,183,140,151,183,140,
  154,196,196,167,154,152,167,182,182,134,149,136,153,121,136,137,169,194,166,167,154,167,137,182, 107,167,91,122,107,167},
 {153, 160, 107,139,126, 154, 197,185,201, 134, 154,139,154,154, 183, 152, 79, 154, 137, 95,79,63,31,31, 153,153, 168, 224,167,122, 153,111, 149,92,167,154,154, 169,198, 154,154, 139,139,
  125,110,124,110,95,94,125,111,111,79,125,126,111,111,79,108,123,93, 125,110,124,110,95,94,125,111,111,79,125,126,111,111,79,108,123,93, 121,140,61,154,
  170,154,139,153,139,123,123,63,124,166,183,140,136,153,154,166,183,140,136,153,154,166,183,140,136,153,154,170,153,138,138,122,121,122,121,167,151,183,140,151,183,140,
  154,196,167,167,154,152,167,182,182,134,149,136,153,121,136,122,169,208,166,167,154,152,167,182, 107,167,91,107,107,167}};

struct Scans { uint8_t p[3][4][64], at[3][4][64]; };  // [order][log2 size]: y * 8 + x by position, and back
const Scans& scans() {
  static const Scans s = [] {
    Scans r;
    for (int lg = 0; lg < 4; lg++) {
      const int n = 1 << lg;
      int i = 0, x = 0, y = 0;
      while (i < n * n) {
        while (y >= 0) { if (x < n && y < n) r.p[0][lg][i++] = y * 8 + x; y--; x++; }
        y = x; x = 0;
      }
      for (i = 0; i < n * n; i++) { r.p[1][lg][i] = (i / n) * 8 + i % n; r.p[2][lg][i] = (i % n) * 8 + i / n; }
    }
    for (int o = 0; o < 3; o++) for (int lg = 0; lg < 4; lg++) for (int i = 0; i < 1 << (2 * lg); i++) r.at[o][lg][r.p[o][lg][i]] = i;
    return r;
  }();
  return s;
}
const uint8_t kIntra8[64] = {16,16,16,16,17,18,21,24,16,16,16,16,17,19,22,25,16,16,17,18,20,22,25,29,16,16,18,21,24,27,31,36,17,17,20,24,30,35,41,47,18,19,22,27,35,44,54,65,21,22,25,31,41,54,70,88,24,25,29,36,47,65,88,115};
const uint8_t kInter8[64] = {16,16,16,16,17,18,20,24,16,16,16,17,18,20,24,25,16,16,17,18,20,24,25,28,16,17,18,20,24,25,28,33,17,18,20,24,25,28,33,41,18,20,24,25,28,33,41,54,20,24,25,28,33,41,54,71,24,25,28,33,41,54,71,91};
const uint8_t kChromaQp[13] = {29,30,31,32,33,33,34,34,35,35,36,36,37};
inline int chromaQp(int q, int cf) { if (cf != 1) return std::min(q, 51); return q < 30 ? q : q >= 43 ? q - 6 : kChromaQp[q - 30]; }

// ---- Headers
void defaults(Lists& l) {  // raster order
  memset(l.s4, 16, sizeof l.s4); memset(l.dc16, 16, 6); memset(l.dc32, 16, 6);
  for (int m = 0; m < 6; m++) for (auto* t : {l.s8[m], l.s16[m], l.s32[m]}) memcpy(t, m < 3 ? kIntra8 : kInter8, 64);
}
void parseLists(Bits& b, Lists& l) {
  defaults(l);
  const auto& sc = scans();
  for (int size = 0; size < 4; size++) for (int m = 0; m < 6; m += size == 3 ? 3 : 1) {
    const int n = size ? 64 : 16;
    uint8_t* t = size == 0 ? l.s4[m] : size == 1 ? l.s8[m] : size == 2 ? l.s16[m] : l.s32[m];
    uint8_t* dc = size == 2 ? &l.dc16[m] : size == 3 ? &l.dc32[m] : nullptr;
    if (!b.bit()) {
      int d = b.ue() * (size == 3 ? 3 : 1);
      if (d > m) throw Bad{"scaling list"};
      if (!d) { if (size == 0) memset(t, 16, 16); else memcpy(t, m < 3 ? kIntra8 : kInter8, 64); if (dc) *dc = 16; }
      else { memcpy(t, size == 0 ? l.s4[m - d] : size == 1 ? l.s8[m - d] : size == 2 ? l.s16[m - d] : l.s32[m - d], n); if (dc) *dc = size == 2 ? l.dc16[m - d] : l.dc32[m - d]; }
    } else {
      int next = 8;
      if (size > 1) { next = b.se() + 8; *dc = next; }
      for (int i = 0; i < n; i++) {
        next = (next + b.se() + 256) & 255;
        int p = sc.p[0][size ? 3 : 2][i];
        t[size ? p : (p >> 3) * 4 + (p & 7)] = next;
      }
    }
  }
}
void parseLevels(Bits& b, int sub) {
  b.get(8); b.get(32); b.get(32); b.get(16); b.get(8);
  bool p[8] = {}, l[8] = {};
  for (int i = 0; i < sub; i++) { p[i] = b.bit(); l[i] = b.bit(); }
  if (sub) for (int i = sub; i < 8; i++) b.get(2);
  for (int i = 0; i < sub; i++) { if (p[i]) { b.get(32); b.get(32); b.get(24); } if (l[i]) b.get(8); }
}
Rps parseRps(Bits& b, int idx, const std::vector<Rps>& all, bool inSlice) {
  Rps r;
  if (idx && b.bit()) {
    int back = inSlice ? b.ue() + 1 : 1;
    if (back > idx) throw Bad{"reference set"};
    const Rps& o = all[idx - back];
    const int sign = b.bit(), dr = (1 - 2 * sign) * (int)(b.ue() + 1);
    const int n = o.count();
    bool used[33], take[33];
    for (int j = 0; j <= n; j++) { used[j] = b.bit(); take[j] = used[j] ? true : b.bit(); }
    std::vector<std::pair<int, bool>> neg, pos;
    auto put = [&](int j) { int d = (j < n ? o.delta[j] : 0) + dr; if (take[j]) { if (d < 0) neg.push_back({d, used[j]}); else if (d > 0) pos.push_back({d, used[j]}); } };
    for (int j = 0; j <= n; j++) put(j);
    std::sort(neg.begin(), neg.end(), [](auto& a, auto& c) { return a.first > c.first; });
    std::sort(pos.begin(), pos.end(), [](auto& a, auto& c) { return a.first < c.first; });
    if (neg.size() + pos.size() > 16) throw Bad{"reference set"};
    for (auto& v : {neg, pos}) for (auto& e : v) { int k = r.count(); r.delta[k] = e.first; r.used[k] = e.second; (e.first < 0 ? r.neg : r.pos)++; }
    return r;
  }
  r.neg = b.ue(); r.pos = b.ue();
  if ((unsigned)r.neg > 16 || (unsigned)r.pos > 16 || r.count() > 16) throw Bad{"reference set"};
  int at = 0;
  for (int i = 0; i < r.neg; i++) { at -= b.ue() + 1; r.delta[i] = at; r.used[i] = b.bit(); }
  at = 0;
  for (int i = 0; i < r.pos; i++) { at += b.ue() + 1; r.delta[r.neg + i] = at; r.used[r.neg + i] = b.bit(); }
  return r;
}

Sps parseSps(Bits& b, int* id) {
  Sps s;
  b.get(4);
  int sub = b.get(3); b.bit();
  parseLevels(b, sub);
  *id = b.ue();
  if (*id > 15 || sub > 6) throw Bad{"SPS id"};
  const uint32_t format = b.ue();
  if (format > 3) throw Bad{"SPS colour format"};
  if (format == 3 && b.bit()) throw Unsupported{"separate colour planes are not covered"};
  s.cf = format; s.sx = s.cf < 3; s.sy = s.cf < 2;
  s.w = b.ue(); s.h = b.ue();
  if (s.w < 8 || s.h < 8 || s.w > 8192 || s.h > 8192) throw Bad{"SPS size"};
  if (b.bit()) for (int i = 0; i < 4; i++) s.crop[i] = b.ue() << (s.cf && (i < 2 ? s.sx : s.sy));
  if ((unsigned)s.crop[0] + s.crop[1] >= (unsigned)s.w || (unsigned)s.crop[2] + s.crop[3] >= (unsigned)s.h || *std::min_element(s.crop, s.crop + 4) < 0) memset(s.crop, 0, sizeof s.crop);
  s.depth = b.ue() + 8;
  if (((int)b.ue() + 8 != s.depth && s.cf) || s.depth > 12) throw Unsupported{"this sample depth is not covered"};
  s.pocBits = b.ue() + 4;
  if (s.pocBits > 16) throw Bad{"SPS fields"};
  bool all = b.bit();
  for (int i = all ? 0 : sub; i <= sub; i++) { s.dpb = b.ue() + 1; s.reorder = b.ue(); s.latency = b.ue(); }
  s.minCb = b.ue() + 3; s.ctb = s.minCb + b.ue();
  s.minTb = b.ue() + 2; s.maxTb = s.minTb + b.ue();
  if (s.ctb < 4 || s.ctb > 6 || s.minCb > s.ctb || s.minTb >= s.minCb || s.maxTb > 5 || s.maxTb > s.ctb || s.reorder > 16 || s.dpb > 17) throw Bad{"SPS block sizes"};
  s.depthInter = b.ue(); s.depthIntra = b.ue();
  if ((s.scaling = b.bit())) { if (b.bit()) parseLists(b, s.lists); else defaults(s.lists); }
  s.amp = b.bit(); s.sao = b.bit();
  if ((s.pcm = b.bit())) {
    s.pcmDepth[0] = b.get(4) + 1; s.pcmDepth[1] = b.get(4) + 1;
    s.pcmMin = b.ue() + 3; s.pcmMax = s.pcmMin + b.ue(); s.pcmNoFilter = b.bit();
    if (s.pcmDepth[0] > s.depth || s.pcmDepth[1] > s.depth || s.pcmMax > 5) throw Bad{"PCM fields"};
  }
  int n = b.ue();
  if (n > 64) throw Bad{"reference sets"};
  for (int i = 0; i < n; i++) s.rps.push_back(parseRps(b, i, s.rps, false));
  if ((s.longTerm = b.bit())) {
    int k = b.ue();
    if (k > 32) throw Bad{"long-term pictures"};
    for (int i = 0; i < k; i++) { s.ltPoc.push_back(b.get(s.pocBits)); s.ltUsed.push_back(b.bit()); }
  }
  s.mvp = b.bit(); s.strong = b.bit();
  if (b.bit()) {  // VUI
    if (b.bit() && b.get(8) == 255) b.get(32);
    if (b.bit()) b.bit();
    if (b.bit()) {
      b.get(3); s.fullRange = b.bit();
      if (b.bit()) {
        b.get(8); s.transfer = b.get(8);
        int m = b.get(8);
        s.colorspace = m == 0 && s.cf == 3 ? 4 : m == 1 ? 2 : m == 5 || m == 6 ? 1 : m == 9 || m == 10 ? 3 : 0;
      }
    }
    if (b.bit()) { b.ue(); b.ue(); }
    b.bit();
    if (b.bit()) throw Unsupported{"interlaced H.265 is not covered"};
    b.bit();
    if (b.bit()) for (int i = 0; i < 4; i++) b.ue();
    if (b.bit()) {
      b.get(32); b.get(32);
      if (b.bit()) b.ue();
      if (b.bit()) {  // HRD
        bool nal = b.bit(), vcl = b.bit(), subPic = false;
        if (nal || vcl) { if ((subPic = b.bit())) b.get(19); b.get(8); if (subPic) b.get(4); b.get(15); }
        for (int i = 0; i <= sub; i++) {
          bool fixed = b.bit(), within = fixed || b.bit(), low = false;
          int cpb = 1;
          if (within) b.ue(); else low = b.bit();
          if (!low) cpb = b.ue() + 1;
          for (int k = 0; k < nal + vcl; k++) for (int c = 0; c < cpb && c < 32; c++) { b.ue(); b.ue(); if (subPic) { b.ue(); b.ue(); } b.bit(); }
        }
      }
    }
    if (b.bit()) { b.get(3); for (int i = 0; i < 5; i++) b.ue(); }
  }
  if (!b.overrun() && b.bit()) {  // extensions
    bool range = b.bit(); b.bit(); b.bit(); bool scc = b.bit(); b.get(4);
    if (range && b.get(9)) throw Unsupported{"range extension tools are not covered"};
    if (scc) throw Unsupported{"screen content tools are not covered"};
  }
  if (b.overrun()) throw Bad{"SPS"};
  s.cw = (s.w + (1 << s.ctb) - 1) >> s.ctb; s.ch = (s.h + (1 << s.ctb) - 1) >> s.ctb;
  if (s.w & ((1 << s.minCb) - 1) || s.h & ((1 << s.minCb) - 1)) throw Bad{"SPS size"};
  return s;
}

Pps parsePps(Bits& b, int* id) {
  Pps p;
  *id = b.ue(); p.sps = b.ue();
  if (*id > 63 || p.sps > 15) throw Bad{"PPS id"};
  p.dependent = b.bit(); p.outputFlag = b.bit(); p.extraBits = b.get(3); p.signHiding = b.bit(); p.cabacInit = b.bit();
  p.refs[0] = b.ue() + 1; p.refs[1] = b.ue() + 1;
  p.qp = 26 + b.se(); p.constrainedIntra = b.bit(); p.skipTransform = b.bit();
  if ((p.cuQp = b.bit())) p.qgDepth = b.ue();
  p.cqp[0] = b.se(); p.cqp[1] = b.se(); p.sliceCqp = b.bit();
  p.weighted = b.bit(); p.bipred = b.bit(); p.bypass = b.bit(); p.tiles = b.bit(); p.wpp = b.bit();
  if (p.tiles) {
    int c = b.ue() + 1, r = b.ue() + 1;
    if (c > 20 || r > 22 || c < 1 || r < 1) throw Bad{"tiles"};
    bool even = b.bit();
    p.colBd.assign(c, 0); p.rowBd.assign(r, 0);  // sizes for now; the last one stays 0
    if (!even) { for (int i = 0; i + 1 < c; i++) p.colBd[i] = b.ue() + 1; for (int i = 0; i + 1 < r; i++) p.rowBd[i] = b.ue() + 1; }
    p.acrossTiles = b.bit();
  } else { p.colBd = {0}; p.rowBd = {0}; }
  p.across = b.bit();
  if ((p.deblockCtl = b.bit())) { p.deblockOverride = b.bit(); p.noDeblock = b.bit(); if (!p.noDeblock) { p.beta = b.se() * 2; p.tc = b.se() * 2; } }
  if ((p.scaling = b.bit())) parseLists(b, p.lists);
  p.modifyLists = b.bit(); p.parMerge = b.ue() + 2; p.extension = b.bit();
  if (b.bit()) {
    bool range = b.bit(), multi = b.bit(), three = b.bit(), scc = b.bit(); b.get(4);
    if (range) { if (p.skipTransform && b.ue()) throw Unsupported{"range extension tools are not covered"}; if (b.bit() || b.bit() || b.ue() || b.ue()) throw Unsupported{"range extension tools are not covered"}; }
    if (scc && !multi && !three) throw Unsupported{"screen content tools are not covered"};
  }
  if (b.overrun() || p.refs[0] > 15 || p.refs[1] > 15 || p.parMerge > 6 || abs(p.cqp[0]) > 12 || abs(p.cqp[1]) > 12) throw Bad{"PPS"};
  return p;
}
void derive(Pps& p, const std::shared_ptr<Sps>& sp) {
  const Sps& s = *sp;
  if (p.qgDepth > s.ctb - s.minCb) throw Bad{"PPS"};
  auto bounds = [](std::vector<int> sizes, int total) {
    const int n = (int)sizes.size();
    std::vector<int> bd(n + 1, 0);
    bool even = true;
    for (int i = 0; i + 1 < n; i++) even &= !sizes[i];
    for (int i = 0; i < n; i++) bd[i + 1] = even ? (i + 1) * total / n : i + 1 < n ? bd[i] + sizes[i] : total;
    for (int i = 0; i < n; i++) if (bd[i + 1] <= bd[i] || bd[i + 1] > total) throw Bad{"tiles"};
    return bd;
  };
  const auto cols = bounds(p.colBd, s.cw), rows = bounds(p.rowBd, s.ch);
  const int n = s.cw * s.ch;
  p.toTs.assign(n, 0); p.toRs.assign(n, 0); p.tile.assign(n, 0);
  int ts = 0;
  for (size_t r = 0; r + 1 < rows.size(); r++) for (size_t c = 0; c + 1 < cols.size(); c++)
    for (int y = rows[r]; y < rows[r + 1]; y++) for (int x = cols[c]; x < cols[c + 1]; x++) {
      int rs = y * s.cw + x;
      p.toTs[rs] = ts; p.toRs[ts++] = rs; p.tile[rs] = (int)(r * cols.size() + c);
    }
  const int d = s.ctb - s.minTb, w = s.cw << d, h = s.ch << d;
  p.zs.assign((size_t)w * h, 0);
  for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
    int v = p.toTs[(y >> d) * s.cw + (x >> d)] << (2 * d);
    for (int i = 0; i < d; i++) v += (x >> i & 1) << (2 * i) | (y >> i & 1) << (2 * i + 1);
    p.zs[y * w + x] = v;
  }
  p.made = sp;
}

struct SliceData { std::vector<uint8_t> bytes; size_t at; Slice* slice; int index, first; bool dependent; };

#include "hevc_read.inc"
#include "hevc_draw.inc"

struct Job final : PipeJob {
  PicP pic, before;
  std::shared_ptr<Pps> pps; std::shared_ptr<Sps> sps;
  std::vector<SliceData> data;
  std::unique_ptr<Work> work;
  std::shared_ptr<WorkShelf> shelf;
  Progress* progress;
  bool light = false;
  void read() override {
    {
      std::lock_guard<std::mutex> l(shelf->m);
      if (!shelf->v.empty()) { work = std::move(shelf->v.back()); shelf->v.pop_back(); }
    }
    if (!work) work = std::make_unique<Work>();
    auto r = std::make_unique<Reader>(*pic, *sps, *work, *progress);
    r->picture(data);
    data.clear();
  }
  void draw(Workers& pool) override {
    if (sps->depth > 8) Drawer<uint16_t>(*pic, before.get(), *sps, *work, light).picture(pool);
    else Drawer<uint8_t>(*pic, before.get(), *sps, *work, light).picture(pool);
    for (auto& s : pic->slices) for (auto& l : s.list) for (auto& p : l) p.reset();
    before.reset();
    pic.reset();  // the picture points here, so this would be a circle
    std::lock_guard<std::mutex> l(shelf->m);
    if (shelf->v.size() < 6) shelf->v.push_back(std::move(work));
  }
};

class H265 final : public VideoDecoder {
 public:
  explicit H265(int threads) : pipe_(threads, 4) {}

  bool configure(const uint8_t* d, size_t n) override {
    if (n > 22 && d[0] == 1) {  // hvcC
      nalLen_ = (d[21] & 3) + 1;
      size_t p = 23;
      for (int a = 0; a < d[22] && p + 3 <= n; a++) {
        int k = d[p + 1] << 8 | d[p + 2]; p += 3;
        while (k-- && p + 2 <= n) { size_t l = d[p] << 8 | d[p + 1]; p += 2; if (p + l > n) break; if (!nalSafe(d + p, l, 0)) return false; p += l; }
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
    if (p->job) { if (!draining_ && !pipe_.done(*p->job)) return false; pipe_.wait(*p->job); }
    out_.pop_front();
    const Sps& s = *p->sps;
    f->width = s.w - s.crop[0] - s.crop[1]; f->height = s.h - s.crop[2] - s.crop[3]; f->depth = s.depth; f->ssx = s.sx; f->ssy = s.sy;
    const int bytes = s.depth > 8 ? 2 : 1;
    for (int i = 0; i < 3; i++) { f->stride[i] = p->px->stride[i]; f->plane[i] = p->px->p[i] + ((s.crop[2] >> (i ? s.sy : 0)) * (size_t)f->stride[i] + (s.crop[0] >> (i ? s.sx : 0))) * bytes; }
    f->pts = p->pts; f->corrupt = p->corrupt; f->colorspace = s.colorspace; f->transfer = s.transfer; f->fullRange = s.fullRange;
    f->owner = p->px;
    return true;
  }
  void drain() override { finishPicture(); bump(0); draining_ = true; }
  void flush() override { finishPicture(); out_.clear(); wait_.clear(); dpb_.clear(); start_ = true; }
  void setThreads(int n) override { pipe_.setThreads(n); }
  void setEase(int level) override { ease_ = level; }
  void work(uint64_t* n, uint64_t* p) const override { pipe_.work(n, p); }
  void pace(uint64_t* r, uint64_t* d) const override { pipe_.pace(r, d); }
  void crew(std::vector<int>* r, std::vector<int>* p) override { pipe_.crew(r, p); }
  const std::string& error() const override { return err_; }

 private:
  bool annexB(const uint8_t* d, size_t n, int64_t pts) {
    auto start = [&](size_t k) { while (k + 3 <= n && !(d[k] == 0 && d[k + 1] == 0 && d[k + 2] == 1)) k++; return k + 3 <= n ? k : n; };
    for (size_t i = start(0); i < n;) {
      size_t b = i + 3, e = start(b), t = e;
      while (t > b && !d[t - 1]) t--;
      if (!nalSafe(d + b, t - b, pts)) return false;
      i = e;
    }
    return true;
  }
  bool nalSafe(const uint8_t* d, size_t n, int64_t pts) {
    if (n < 3) return true;
    try { nal(d, n, pts); }
    catch (const Bad&) { if (cur_) cur_->corrupt = true; }
    catch (const Unsupported& u) { err_ = u.why; return false; }
    return true;
  }
  void nal(const uint8_t* d, size_t n, int64_t pts) {
    const int type = d[0] >> 1 & 63, layer = (d[0] & 1) << 5 | d[1] >> 3, tid = (d[1] & 7) - 1;
    if (layer) return;
    if (type == 36 || type == 37) { finishPicture(); start_ = true; return; }
    if (!(type <= 9 || (type >= 16 && type <= 21) || type == 33 || type == 34)) return;
    auto bytes = unescape(d + 2, n - 2);
    Bits b(bytes.data(), bytes.size());
    int id;
    if (type == 33) {
      auto s = std::make_shared<Sps>(parseSps(b, &id));
      if (sps_.count(id) && spsBytes_[id] == bytes) return;
      finishPicture();
      sps_[id] = s; spsBytes_[id] = bytes;
    } else if (type == 34) {
      auto p = std::make_shared<Pps>(parsePps(b, &id));
      if (pps_.count(id) && ppsBytes_[id] == bytes) return;
      finishPicture();
      pps_[id] = p; ppsBytes_[id] = bytes;
    } else slice(b, bytes, type, tid, pts);
  }

  void slice(Bits& b, std::vector<uint8_t>& bytes, int type, int tid, int64_t pts) {
    const bool first = b.bit(), irap = type >= 16 && type <= 23, idr = type == 19 || type == 20;
    if (irap) b.bit();
    auto it = pps_.find(b.ue());
    if (it == pps_.end()) throw Bad{"no PPS"};
    if (first) finishPicture();
    else if (!cur_) return;
    std::shared_ptr<Pps> pps = it->second;
    auto is = sps_.find(pps->sps);
    if (is == sps_.end()) throw Bad{"no SPS"};
    std::shared_ptr<Sps> sps = is->second;
    if (pps->made != sps) { auto q = std::make_shared<Pps>(*pps); derive(*q, sps); it->second = pps = q; }
    if (cur_ && cur_->sps != sps) throw Bad{"SPS changed inside a picture"};
    const Sps& s = *sps;
    const int total = s.cw * s.ch;
    bool dependent = false;
    int address = 0;
    if (!first) {
      if (pps->dependent) dependent = b.bit();
      int bits = 0; while (1 << bits < total) bits++;
      address = b.get(bits);
      if (address >= total) throw Bad{"slice address"};
    }
    if (dependent) {
      if (job_->data.empty()) throw Bad{"dependent slice without its start"};
      Slice* sl = job_->data.back().slice;
      push(b, bytes, *pps, sl, job_->data.back().index, address, true);
      return;
    }
    Slice sl;
    sl.pps = pps; sl.sps = sps; sl.address = address;
    b.get(pps->extraBits);
    sl.type = 2 - (int)b.ue();                 // 0 B, 1 P, 2 I in the stream; here 0 I, 1 P, 2 B
    if (sl.type < 0) throw Bad{"slice type"};
    bool output = true;
    if (pps->outputFlag) output = b.bit();
    int lsb = 0;
    Rps rps;
    struct Lt { int poc; bool msb, used; };
    std::vector<Lt> lts;
    if (!idr) {
      lsb = b.get(s.pocBits);
      if (!b.bit()) rps = parseRps(b, (int)s.rps.size(), s.rps, true);
      else { int bits = 0; while (1 << bits < (int)s.rps.size()) bits++; size_t k = b.get(bits); if (k >= s.rps.size()) throw Bad{"reference set"}; rps = s.rps[k]; }
    }
    const int poc = first ? pocOf(lsb, idr, irap, type, tid, s) : cur_->poc;
    if (!idr) {
      if (s.longTerm) {
        int fromSps = s.ltPoc.empty() ? 0 : b.ue(), more = b.ue(), delta = 0;
        if (fromSps + more > 16 || fromSps < 0 || more < 0) throw Bad{"long-term pictures"};
        int bits = 0; while (1 << bits < (int)s.ltPoc.size()) bits++;
        for (int i = 0; i < fromSps + more; i++) {
          Lt l;
          if (i < fromSps) { size_t k = b.get(bits); if (k >= s.ltPoc.size()) throw Bad{"long-term pictures"}; l.poc = s.ltPoc[k]; l.used = s.ltUsed[k]; }
          else { l.poc = b.get(s.pocBits); l.used = b.bit(); }
          if ((l.msb = b.bit())) { int v = b.ue(); delta = i == 0 || i == fromSps ? v : v + delta; l.poc += poc - delta * (1 << s.pocBits) - (poc & ((1 << s.pocBits) - 1)); }
          else if (i == 0 || i == fromSps) delta = 0;
          lts.push_back(l);
        }
      }
      if (s.mvp) sl.mvp = b.bit();
    }
    if (first) {
      const bool noRasl = irap && (idr || type <= 18 || start_);
      if (irap) skipRasl_ = noRasl && (type == 21 || type <= 18);
      if ((start_ && !irap) || ((type == 8 || type == 9) && skipRasl_)) return;
      if (ease_ >= 2 && !(type & 1) && type < 16) return;  // nothing refers to this picture
      start_ = false;
      if (type == 6 || type == 7 || type == 8 || type == 9) {} else if (tid == 0 && (type & 1 || type >= 16)) prevTid0_ = poc;
      begin(sps, pps, poc, pts, output, noRasl, rps, [&](auto fn) { for (auto& l : lts) fn(l.poc, l.msb, l.used); });
      job_->light = ease_ >= 1 && !(type & 1) && type < 16;
    }
    if (s.sao) { sl.sao[0] = b.bit(); if (s.cf) sl.sao[1] = b.bit(); }
    if (sl.type) {
      sl.num[0] = pps->refs[0]; sl.num[1] = sl.type == 2 ? pps->refs[1] : 0;
      if (b.bit()) { sl.num[0] = b.ue() + 1; if (sl.type == 2) sl.num[1] = b.ue() + 1; }
      if ((unsigned)sl.num[0] > 16 || (unsigned)sl.num[1] > 16) throw Bad{"reference count"};
      std::vector<PicP> cand[2];
      std::vector<bool> isLt[2];
      auto all = [&](int l, const std::vector<PicP>& v, bool lt) { for (auto& p : v) { cand[l].push_back(p); isLt[l].push_back(lt); } };
      all(0, before_, false); all(0, after_, false); all(0, long_, true);
      all(1, after_, false); all(1, before_, false); all(1, long_, true);
      const int n = (int)cand[0].size();
      if (!n) throw Bad{"no reference pictures"};
      int bits = 0; while (1 << bits < n) bits++;
      for (int l = 0; l < sl.type; l++) {
        const bool mod = pps->modifyLists && n > 1 && b.bit();
        for (int i = 0; i < sl.num[l]; i++) {
          int k = mod ? (int)b.get(bits) : i % n;
          if (k >= n) throw Bad{"reference list"};
          sl.list[l][i] = cand[l][k]; sl.poc[l][i] = cand[l][k]->poc; sl.id[l][i] = cand[l][k]->id; sl.lt[l][i] = isLt[l][k];
        }
      }
      if (sl.type == 2) sl.mvdZero = b.bit();
      if (pps->cabacInit) sl.cabacInit = b.bit();
      if (sl.mvp) {
        if (sl.type == 2) sl.colList = !b.bit();
        if (sl.num[sl.colList] > 1) sl.colRef = b.ue();
        if (sl.colRef >= sl.num[sl.colList]) throw Bad{"collocated picture"};
      }
      if ((sl.type == 1 && pps->weighted) || (sl.type == 2 && pps->bipred)) weights(b, sl, s);
      sl.maxMerge = 5 - b.ue();
      if (sl.maxMerge < 1 || sl.maxMerge > 5) throw Bad{"merge candidates"};
    }
    sl.qp = pps->qp + b.se();
    if (pps->sliceCqp) { sl.cqp[0] = b.se(); sl.cqp[1] = b.se(); }
    sl.noDeblock = pps->noDeblock; sl.beta = pps->beta; sl.tc = pps->tc;
    if (pps->deblockOverride && b.bit()) { sl.noDeblock = b.bit(); if (!sl.noDeblock) { sl.beta = b.se() * 2; sl.tc = b.se() * 2; } }
    sl.across = pps->across;
    if (pps->across && (sl.sao[0] || sl.sao[1] || !sl.noDeblock)) sl.across = b.bit();
    if (sl.qp < -6 * (s.depth - 8) || sl.qp > 51 || abs(sl.cqp[0]) > 12 || abs(sl.cqp[1]) > 12 || abs(sl.beta) > 12 || abs(sl.tc) > 12) throw Bad{"slice header"};
    cur_->slices.push_back(std::move(sl));
    push(b, bytes, *pps, &cur_->slices.back(), (int)cur_->slices.size() - 1, address, false);
  }
  void push(Bits& b, std::vector<uint8_t>& bytes, const Pps& pps, Slice* sl, int index, int address, bool dependent) {
    if (pps.tiles || pps.wpp) { int n = b.ue(); if (n > 0) { int k = b.ue() + 1; if (n > 65536 || k > 32) throw Bad{"entry points"}; for (int i = 0; i < n; i++) b.get(k); } }
    if (pps.extension) { int n = b.ue(); if (n > 256) throw Bad{"slice header"}; for (int i = 0; i < n; i++) b.get(8); }
    if (b.overrun()) throw Bad{"slice header"};
    b.bit();
    job_->data.push_back({std::move(bytes), (b.pos() + 7) / 8, sl, index, address, dependent});
  }
  void weights(Bits& b, Slice& sl, const Sps& s) {
    sl.weighted = true;
    sl.lgW[0] = b.ue(); sl.lgW[1] = s.cf ? sl.lgW[0] + (int)b.se() : 0;
    if ((unsigned)sl.lgW[0] > 7 || (unsigned)sl.lgW[1] > 7) throw Bad{"weights"};
    for (int l = 0; l < sl.type; l++) {
      bool y[16], c[16];
      // A picture that is in both the list and the current one cannot occur outside screen content coding.
      for (int i = 0; i < sl.num[l]; i++) y[i] = b.bit();
      for (int i = 0; i < sl.num[l]; i++) c[i] = s.cf && b.bit();
      for (int i = 0; i < sl.num[l]; i++) {
        for (int k = 0; k < 3; k++) sl.w[l][i][k] = {1 << sl.lgW[k > 0], 0};
        const int up = s.depth - 8;
        if (y[i]) { sl.w[l][i][0].w += b.se(); sl.w[l][i][0].o = b.se() * (1 << up); }
        if (c[i]) for (int k = 1; k < 3; k++) {
          int d = b.se(), w = (1 << sl.lgW[1]) + d, o = b.se();
          sl.w[l][i][k] = {w, clip3(-128, 127, (128 + o) - ((128 * w) >> sl.lgW[1])) * (1 << up)};
        }
      }
    }
  }
  int pocOf(int lsb, bool idr, bool irap, int type, int, const Sps& s) {
    if (idr) return 0;
    int msb = 0;
    if (!(irap && (type <= 18 || start_))) {
      const int max = 1 << s.pocBits, pl = prevTid0_ & (max - 1), pm = prevTid0_ - pl;
      msb = lsb < pl && pl - lsb >= max / 2 ? pm + max : lsb > pl && lsb - pl > max / 2 ? pm - max : pm;
    }
    return msb + lsb;
  }
  std::shared_ptr<Planes> takePlanes(const Sps& s) {
    if (!shape_ || shape_->w != s.w || shape_->h != s.h || shape_->depth != s.depth || shape_->cf != s.cf) { free_.clear(); shape_ = std::make_shared<Sps>(s); }
    for (auto& q : free_) if (q.use_count() == 1) { std::atomic_thread_fence(std::memory_order_acquire); return q; }
    free_.push_back(std::make_shared<Planes>(s.cw << s.ctb, s.ch << s.ctb, s.depth > 8 ? 2 : 1, s.sx, s.sy));
    return free_.back();
  }
  PicP missing(int poc, const std::shared_ptr<Sps>& sps) {
    auto p = std::make_shared<Pic>();
    const Sps& s = *sps;
    p->px = takePlanes(s); p->sps = sps; p->poc = poc; p->id = nextId_++; p->missing = true; p->ref = true;
    if (s.depth > 8) std::fill_n((uint16_t*)p->px->mem.data(), p->px->mem.size() / 2, (uint16_t)(1 << (s.depth - 1)));
    else std::fill(p->px->mem.begin(), p->px->mem.end(), 128);
    p->motion.assign((size_t)(s.cw << (s.ctb - 2)) * (s.ch << (s.ctb - 2)), Motion{});
    p->slice.assign(s.cw * s.ch, -1);
    p->read = INT_MAX;
    dpb_.push_back(p);
    return p;
  }
  template <class F>
  void begin(const std::shared_ptr<Sps>& sps, const std::shared_ptr<Pps>& pps, int poc, int64_t pts, bool output, bool clean, const Rps& rps, F eachLt) {
    if (clean) { bump(0); dpb_.clear(); }
    before_.clear(); after_.clear(); long_.clear();
    for (auto& p : dpb_) p->ref = false;
    PicP last = dpb_.empty() ? nullptr : dpb_.back();
    const int mask = (1 << sps->pocBits) - 1;
    bool lost = false;
    eachLt([&](int at, bool msb, bool used) {
      PicP hit;
      for (auto& p : dpb_) if (msb ? p->poc == at : (p->poc & mask) == at) hit = p;
      if (!hit && used) { hit = missing(at, sps); lost = true; }
      if (hit) { hit->ref = true; if (used) long_.push_back(hit); }
    });
    for (int i = 0; i < rps.count(); i++) {
      PicP hit;
      for (auto& p : dpb_) if (p->poc == poc + rps.delta[i]) hit = p;
      if (!hit && rps.used[i]) { hit = missing(poc + rps.delta[i], sps); lost = true; }
      if (hit) { hit->ref = true; if (rps.used[i]) (i < rps.neg ? before_ : after_).push_back(hit); }
    }
    dpb_.erase(std::remove_if(dpb_.begin(), dpb_.end(), [](const PicP& p) { return !p->ref; }), dpb_.end());
    cur_ = std::make_shared<Pic>();
    Pic& p = *cur_;
    p.sps = sps; p.px = takePlanes(*sps); p.poc = poc; p.id = nextId_++; p.pts = pts; p.output = output; p.corrupt = lost;
    job_ = std::make_shared<Job>();
    job_->pic = cur_; job_->sps = sps; job_->pps = pps; job_->shelf = shelf_; job_->progress = &progress_; job_->before = last;
    p.job = nullptr;
  }
  void finishPicture() {
    if (!cur_) return;
    PicP c = cur_;
    cur_.reset();
    dpb_.push_back(c);
    c->job = job_;
    // The job must not keep the picture alive in a circle once it is done.
    if (c->output) wait_.push_back(c);
    std::shared_ptr<Job> j = std::move(job_);
    pipe_.submit(j);
    bump(c->sps->reorder);
  }
  void bump(int keep) {
    while ((int)wait_.size() > keep) {
      auto it = std::min_element(wait_.begin(), wait_.end(), [](const PicP& a, const PicP& b) { return a->poc < b->poc; });
      out_.push_back(*it); wait_.erase(it);
    }
  }

  std::string err_;
  int nalLen_ = 0;
  std::map<int, std::shared_ptr<Sps>> sps_; std::map<int, std::shared_ptr<Pps>> pps_;
  std::map<int, std::vector<uint8_t>> spsBytes_, ppsBytes_;
  PicP cur_;
  std::shared_ptr<Job> job_;
  std::vector<PicP> dpb_, wait_, before_, after_, long_;
  std::deque<PicP> out_;
  std::vector<std::shared_ptr<Planes>> free_;
  std::shared_ptr<Sps> shape_;
  std::shared_ptr<WorkShelf> shelf_ = std::make_shared<WorkShelf>();
  bool start_ = true, skipRasl_ = false, draining_ = false;
  int prevTid0_ = 0, nextId_ = 1, ease_ = 0;
  Progress progress_;
  Pipe pipe_;  // last: its threads use everything above
};

}  // namespace
}  // namespace hevc

std::unique_ptr<VideoDecoder> createHevc(int threads) { return std::make_unique<hevc::H265>(threads); }
std::string probeHevc(const uint8_t* d, size_t n) {
  if (!n) return "";
  hevc::H265 probe(1);
  probe.configure(d, n);
  return probe.error();
}

}  // namespace aidx
