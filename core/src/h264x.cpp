// AIDX H.264 decoder for special formats: interlaced video (field pictures and mixed pairs), 10 bits per
// sample, black-and-white, 4:2:2 and 4:4:4 colour and lossless. Ordinary video uses the faster decoder in h264.cpp.
//
// Everything is stored as frames. The macroblocks of the two fields lie in alternating rows, exactly like the
// two halves of a mixed pair, so neighbours, motion and pixels are found the same way in all cases.
#include <algorithm>
#include <array>
#include <climits>
#include <deque>
#include <map>
#include "aidx.h"
#include "bits.h"
#include "cabac.h"
#include "h264_dsp.h"
#include "h264_tables.h"
#include "pipe.h"

namespace aidx {
namespace h264x {
namespace {

#include "h264_head.inc"

enum Kind : uint8_t { kI4, kI8, kI16, kPcm, kInter };
struct Mb {
  int32_t slice = -1; uint32_t coef = 0;
  Kind kind = kInter; bool skip = false, direct = false, t8 = false, field = false, bad = false, raw = false;  // raw: lossless
  int8_t qp = 0; uint8_t cbp = 0, i16 = 0, chroma = 0, dcFlags = 0, part = 0;
  uint8_t sub[4] = {}, refGt0[2] = {}, refGt1[2] = {}, ipred[16] = {}, nnz[3][16] = {}, cnz[2][8] = {};
  uint16_t nz[3] = {};  // blocks with coefficients; colour planes only when they have full size
  int8_t ref[2][4]; int32_t refId[2][4]; int16_t mv[2][16][2];
  uint8_t mvd[2][16][2] = {};
  bool intra() const { return kind != kInter; }
};
struct Planes {
  std::vector<uint8_t> mem; uint8_t* p[3]; int stride[3];
  Planes(int w, int h, int bytes, int grey, int sx, int sy) {
    const size_t a = (size_t)w * h * bytes, b = a >> (sx + sy);
    stride[0] = w; stride[1] = stride[2] = w >> sx;
    mem.assign(a + 2 * b, grey);
    if (bytes == 2) std::fill_n((uint16_t*)mem.data(), mem.size() / 2, (uint16_t)grey);
    p[0] = mem.data(); p[1] = p[0] + a; p[2] = p[1] + b;
  }
};
struct Store;
struct Ref {
  std::shared_ptr<Store> s; int par = 0;  // 0 the frame, 1 its upper field, 2 its lower field
  int id() const; int poc() const;
  bool operator==(const Ref& o) const { return s == o.s && par == o.par; }
};
struct Slice {
  int type = 0; const Pps* pps = nullptr; std::shared_ptr<Pps> hold;
  int num[2] = {}, deblock = 0, alphaOff = 0, betaOff = 0, wmode = 0, wd[2] = {};
  std::vector<Ref> list[2];
  int16_t w[2][32][3], o[2][32][3];
  std::vector<std::array<std::array<int16_t, 32>, 32>> iw;  // [frame, upper field, lower field] implicit weight of list 1
  int scale[3][32]; bool spatial = true, colLong = false;
  // In field macroblocks of a mixed picture every frame in the list stands for its two fields.
  Ref ref(int l, int i, bool own, int low) const { if (!own) return list[l][i]; Ref r = list[l][i >> 1]; r.par = 1 + (low ^ (i & 1)); return r; }
};
struct Store {
  std::shared_ptr<Planes> px; std::vector<Mb> mb;
  int id = 0, poc[2] = {INT_MAX, INT_MAX}, frameNum = 0, wrap = 0, longIdx = -1, shortRef = 0, longRef = 0, have = 0;  // masks: 1 upper, 2 lower field
  bool mbaff = false, fields = false, idr = false, missing = false; int refIdc = 0;
  std::atomic<bool> corrupt{false}; int64_t pts = 0;
  PipeJobP job;
  int pocOf(int par) const { return par ? poc[par - 1] : std::min(poc[0], poc[1]); }
};
int Ref::id() const { return s->id * 4 + par; }
int Ref::poc() const { return s->pocOf(par); }
using StoreP = std::shared_ptr<Store>;
struct SliceData { std::vector<uint8_t> bytes; Bits at; Slice* slice; int id, first, qp, cabacIdc; };
struct Picture { StoreP store; Ref before; int par = 0; bool mbaff = false, light = false; std::deque<Slice> slices; std::vector<SliceData> data; std::vector<int32_t> coef; };

#include "h264x_read.inc"
#include "h264x_draw.inc"

struct Shelf { std::mutex m; std::vector<std::shared_ptr<Planes>> px; std::vector<std::vector<int32_t>> coef; std::vector<std::vector<Mb>> mb; };
struct Job final : PipeJob {
  Picture p; std::shared_ptr<Sps> sps; std::shared_ptr<Shelf> shelf; bool last = true;
  void read() override { { std::lock_guard<std::mutex> l(shelf->m); if (!shelf->coef.empty()) { p.coef = std::move(shelf->coef.back()); shelf->coef.pop_back(); } } Reader(p, sps->mbW, sps->mbH, *sps).picture(); }
  void draw(Workers& pool) override {
    if (sps->depth > 8) Drawer<uint16_t>(p, sps->mbW, sps->mbH, *sps).picture(pool); else Drawer<uint8_t>(p, sps->mbW, sps->mbH, *sps).picture(pool);
    p.before.s.reset(); p.slices.clear();  // lets go of the pictures this one was made from
    std::lock_guard<std::mutex> l(shelf->m);
    if (shelf->coef.size() < 4) shelf->coef.push_back(std::move(p.coef));
    p.store.reset();
  }
};

class Decoder final : public VideoDecoder {
 public:
  explicit Decoder(int threads) : shelf_(std::make_shared<Shelf>()), pipe_(threads, 1) {}
  bool configure(const uint8_t* d, size_t n) override {
    if (n > 6 && d[0] == 1) {  // avcC
      nalLen_ = (d[4] & 3) + 1;
      size_t p = 5;
      for (int pass = 0; pass < 2 && p < n; pass++) {
        int k = d[p++] & (pass ? 255 : 31);
        while (k-- && p + 2 <= n) { const size_t l = d[p] << 8 | d[p + 1]; p += 2; if (p + l > n) break; if (!nalSafe(d + p, l, 0)) return false; p += l; }
      }
      return true;
    }
    return annexB(d, n, 0);
  }
  bool decode(const uint8_t* d, size_t n, int64_t pts) override {
    draining_ = false;
    if (!err_.empty()) return false;
    const bool annex = n > 3 && !d[0] && !d[1] && (d[2] == 1 || (!d[2] && d[3] == 1));
    if (annex || !nalLen_) { if (!annexB(d, n, pts)) return false; }
    else for (size_t p = 0; p + nalLen_ <= n;) {
      size_t l = 0;
      for (int i = 0; i < nalLen_; i++) l = l << 8 | d[p++];
      l = std::min(l, n - p);
      if (!nalSafe(d + p, l, pts)) return false;
      p += l;
    }
    finishPicture();
    return true;
  }
  bool next(Frame* f) override {
    if (out_.empty()) return false;
    StoreP p = out_.front();
    if (p->job) { if (!draining_ && !pipe_.done(*p->job)) return false; pipe_.wait(*p->job); }
    out_.pop_front();
    *f = Frame();
    f->width = cropW_; f->height = cropH_; f->depth = active_->depth; f->ssx = active_->sx; f->ssy = active_->sy; f->interlaced = p->fields || p->mbaff;
    const int bytes = f->depth > 8 ? 2 : 1;
    for (int i = 0; i < 3; i++) { f->stride[i] = p->px->stride[i]; f->plane[i] = p->px->p[i] + ((size_t)(cropY_ >> (i ? active_->sy : 0)) * f->stride[i] + (cropX_ >> (i ? active_->sx : 0))) * bytes; }
    f->pts = p->pts; f->corrupt = p->corrupt; f->colorspace = active_->colorspace; f->fullRange = active_->fullRange; f->owner = p->px;
    return true;
  }
  void drain() override { finishPicture(); complete(); bump(0); draining_ = true; }
  void flush() override {
    finishPicture(); cur_.reset(); out_.clear(); wait_.clear(); dpb_.clear(); lastRef_ = Ref();
    prevMsb_ = prevLsb_ = prevFrameNum_ = prevOffset_ = 0; needIdr_ = true;
  }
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
      const size_t b = i + 3, e = start(b); size_t t = e;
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
    const int type = d[0] & 31, refIdc = d[0] >> 5 & 3;
    if (type >= 2 && type <= 4) throw Unsupported{"data partitioning is not covered"};
    if (type != 1 && type != 5 && type != 7 && type != 8) return;
    rbsp_ = unescape(d + 1, n - 1); b_ = Bits(rbsp_.data(), rbsp_.size());
    int id;
    if (type == 7 || type == 8) {
      auto& old = seen_[type - 7][Bits(rbsp_.data() + (type == 7 ? 3 : 0), rbsp_.size() > 3 ? rbsp_.size() - 3 * (type == 7) : 0).ue() & 255];
      if (old == rbsp_) return;
      old = rbsp_;
      if (type == 7) seen_[1].clear();
    }
    if (type == 7) { auto s = std::make_shared<Sps>(parseSps(b_, &id, true)); finishPicture(); sps_[id] = s; }
    else if (type == 8) { auto p = std::make_shared<Pps>(parsePps(b_, &id, sps_)); finishPicture(); pps_[id] = p; }
    else slice(type == 5, refIdc, pts);
  }

  void slice(bool idr, int refIdc, int64_t pts) {
    Bits& b = b_;
    const int first = b.ue(), type = b.ue() % 5;
    if (type > 2) throw Unsupported{"SP/SI slices are not covered"};
    auto it = pps_.find(b.ue()); if (it == pps_.end()) throw Bad{"no PPS"};
    std::shared_ptr<Pps> pps = it->second;
    auto is = sps_.find(pps->sps); if (is == sps_.end()) throw Bad{"no SPS"};
    const Sps& s = *is->second;
    if (needIdr_ && !idr && type != 2) return;
    if (ease_ >= 2 && !refIdc) return;
    const int frameNum = b.get(s.frameNumBits); int par = 0;
    if (!s.frameOnly && b.bit()) par = 1 + b.bit();
    const int idrId = idr ? b.ue() : 0; int lsb = 0, dBottom = 0, d0 = 0, d1 = 0;
    if (s.pocType == 0) { lsb = b.get(s.pocLsbBits); if (pps->picOrder && !par) dBottom = b.se(); }
    if (s.pocType == 1 && !s.deltaPicZero) { d0 = b.se(); if (pps->picOrder && !par) d1 = b.se(); }
    if (pps->redundant && b.ue()) return;
    if (job_ && (first == 0 || frameNum != frameNum_ || par != job_->p.par || idr != idr_ || (refIdc_ != refIdc && (!refIdc_ || !refIdc)) || lsb != lsb_ || d0 != d0_ || idrId != idrId_)) finishPicture();
    if (!job_) {
      if (is->second != active_) activate(is->second);
      startPicture(idr, refIdc, frameNum, par, lsb, dBottom, d0, d1, pts);
      lsb_ = lsb; d0_ = d0; idrId_ = idrId; idr_ = idr; frameNum_ = frameNum;
    }
    Store& pic = *cur_;
    auto& slices = job_->p.slices;
    slices.emplace_back();
    Slice& sl = slices.back();
    sl.type = type; sl.hold = pps; sl.pps = pps.get();
    if (type == 1) sl.spatial = b.bit();
    if (type != 2) {
      sl.num[0] = pps->refs[0]; sl.num[1] = type == 1 ? pps->refs[1] : 0;
      if (b.bit()) { sl.num[0] = b.ue() + 1; if (type == 1) sl.num[1] = b.ue() + 1; }
      if (sl.num[0] > (par ? 32 : 16) || sl.num[1] > (par ? 32 : 16) || sl.num[0] < 1 || sl.num[1] < (type == 1)) throw Bad{"reference count"};
      buildLists(sl);
      for (int l = 0; l <= type; l++) if (b.bit()) reorder(sl, l);
      for (int l = 0; l <= type; l++) {
        Ref any = lastRef_;
        for (auto& p : sl.list[l]) if (p.s) any = p;
        if (!any.s) any = gray();
        if (par && !any.par) any.par = par;
        if (!par) any.par = 0;
        sl.list[l].resize(sl.num[l]);
        for (auto& p : sl.list[l]) if (!p.s) p = any;
      }
    }
    weights(sl);
    if (refIdc) marking(idr);
    const int cabacIdc = pps->cabac && type != 2 ? b.ue() : -1;
    if (cabacIdc > 2) throw Bad{"cabac_init_idc"};
    const int qp = pps->qp + b.se();
    if (qp < -6 * (s.depth - 8) || qp > 51) throw Bad{"slice QP"};
    if (pps->deblockCtl) {
      sl.deblock = b.ue();
      if (sl.deblock != 1) { sl.alphaOff = b.se() * 2; sl.betaOff = b.se() * 2; }
      if (sl.deblock > 2 || abs(sl.alphaOff) > 12 || abs(sl.betaOff) > 12) throw Bad{"deblocking fields"};
    }
    const int start = first * (job_->p.mbaff ? 2 : 1);
    if (b.overrun() || first < 0 || start >= w_ * h_ / (par ? 2 : 1)) throw Bad{"slice header"};
    needIdr_ = false;
    if (type == 1) {
      sl.colLong = sl.list[1][0].s->longRef != 0;
      for (int k = 0; k < (job_->p.mbaff ? 3 : 1); k++) {
        const bool own = k > 0; const int cur = own ? pic.poc[k - 1] : pic.pocOf(par); const Ref c = sl.ref(1, 0, own, k == 2);
        for (int i = 0; i < std::min(32, sl.num[0] << own); i++) { const Ref a = sl.ref(0, i, own, k == 2); sl.scale[k][i] = a.s->longRef || a.poc() == c.poc() ? INT_MAX : distScale(cur, a.poc(), c.poc()); }
      }
    }
    job_->p.data.push_back({std::move(rbsp_), b, &sl, (int)slices.size() - 1, start, qp, cabacIdc});
  }

  void activate(const std::shared_ptr<Sps>& s) {
    complete(); bump(0);
    dpb_.clear(); lastRef_ = Ref();
    active_ = s; w_ = s->mbW; h_ = s->mbH; cropX_ = s->crop[0]; cropY_ = s->crop[2];
    cropW_ = w_ * 16 - s->crop[0] - s->crop[1]; cropH_ = h_ * 16 - s->crop[2] - s->crop[3];
    shelf_ = std::make_shared<Shelf>();
  }
  std::shared_ptr<Planes> takePlanes() {
    std::lock_guard<std::mutex> l(shelf_->m);
    for (auto& q : shelf_->px) if (q.use_count() == 1) return q;
    shelf_->px.push_back(std::make_shared<Planes>(w_ * 16, h_ * 16, active_->depth > 8 ? 2 : 1, 128 << (active_->depth - 8), active_->sx, active_->sy));
    return shelf_->px.back();
  }
  StoreP blank() {
    auto p = std::make_shared<Store>();
    p->px = std::make_shared<Planes>(w_ * 16, h_ * 16, active_->depth > 8 ? 2 : 1, 128 << (active_->depth - 8), active_->sx, active_->sy);
    p->mb.resize((size_t)w_ * h_);
    for (Mb& m : p->mb) { m.kind = kI16; memset(m.ref, -1, sizeof m.ref); memset(m.refId, -1, sizeof m.refId); memset(m.mv, 0, sizeof m.mv); }
    p->id = nextId_++; p->missing = true; p->poc[0] = p->poc[1] = 0; p->have = 3;
    return p;
  }
  Ref gray() { lastRef_.s = blank(); lastRef_.par = 0; return lastRef_; }

  // The two fields of a frame arrive one after the other. Finishes a frame whose second field is not coming.
  void complete() {
    if (!cur_) return;
    StoreP c = std::move(cur_); cur_.reset();
    if (c->have != 3) {  // show the lone field as both
      if (c->poc[0] == INT_MAX) c->poc[0] = c->poc[1];
      if (c->poc[1] == INT_MAX) c->poc[1] = c->poc[0];
    }
    if (c->idr) bump(0);
    wait_.push_back(c);
    bump(active_->reorder);
  }
  void startPicture(bool idr, int refIdc, int frameNum, int par, int lsb, int dBottom, int d0, int d1, int64_t pts) {
    const Sps& s = *active_; const int maxNum = 1 << s.frameNumBits;
    const bool second = cur_ && par && cur_->fields && cur_->have == 3 - par && cur_->frameNum == frameNum && !idr && (cur_->refIdc ? true : !refIdc);
    if (!second) complete();
    if (idr) { for (auto& p : dpb_) p->shortRef = p->longRef = 0; dpb_.clear(); prevMsb_ = prevLsb_ = 0; prevFrameNum_ = 0; prevOffset_ = 0; }
    else if (!second && frameNum != prevFrameNum_ && frameNum != (prevFrameNum_ + 1) % maxNum && !dpb_.empty()) {
      const int gap = (frameNum - prevFrameNum_ - 1 + maxNum) % maxNum;
      int fn = gap > 16 ? (frameNum - 16 + maxNum) % maxNum : (prevFrameNum_ + 1) % maxNum;
      for (; fn != frameNum; fn = (fn + 1) % maxNum) {
        StoreP src = lastRef_.s ? lastRef_.s : gray().s;
        if (src->job) pipe_.wait(*src->job);
        auto g = std::make_shared<Store>();
        g->px = src->px; g->mb = src->mb; g->mbaff = src->mbaff; g->fields = src->fields; g->frameNum = fn; g->shortRef = 3; g->have = 3; g->missing = true; g->id = nextId_++; g->poc[0] = src->pocOf(0); g->poc[1] = src->pocOf(0);
        slide(fn); dpb_.push_back(g);
        if (fn < prevFrameNum_) prevOffset_ += maxNum;
        prevFrameNum_ = fn;
      }
    }
    // Picture order count of the upper and the lower field
    int top = 0, low = 0; const int off = idr ? 0 : prevOffset_ + (prevFrameNum_ > frameNum ? maxNum : 0);
    if (s.pocType == 0) {
      const int maxLsb = 1 << s.pocLsbBits; int m = prevMsb_;
      if (lsb < prevLsb_ && prevLsb_ - lsb >= maxLsb / 2) m += maxLsb; else if (lsb > prevLsb_ && lsb - prevLsb_ > maxLsb / 2) m -= maxLsb;
      top = m + lsb; low = top + dBottom;
      if (refIdc) { prevMsb_ = m; prevLsb_ = lsb; }
    } else if (s.pocType == 1) {
      const int n = (int)s.offRef.size(); int abs = n ? off + frameNum : 0, e = 0;
      if (!refIdc && abs > 0) abs--;
      if (abs > 0) { int sum = 0; for (int v : s.offRef) sum += v; e = (abs - 1) / n * sum; for (int i = 0; i <= (abs - 1) % n; i++) e += s.offRef[i]; }
      if (!refIdc) e += s.offNonRef;
      top = e + d0; low = par ? e + s.offTopBottom + d0 : top + s.offTopBottom + d1;
    } else top = low = idr ? 0 : 2 * (off + frameNum) - (refIdc ? 0 : 1);
    prevOffset_ = off; prevFrameNum_ = frameNum;

    if (!second) {
      cur_ = std::make_shared<Store>();
      Store& p = *cur_;
      p.px = takePlanes(); p.mb.resize((size_t)w_ * h_);
      p.id = nextId_++; p.frameNum = frameNum; p.idr = idr; p.pts = pts; p.fields = par > 0; p.mbaff = !par && s.mbaff;
    }
    Store& p = *cur_;
    if (!par || par == 1) p.poc[0] = top;
    if (!par || par == 2) p.poc[1] = low;
    p.refIdc |= refIdc;
    job_ = std::make_shared<Job>();
    job_->p.store = cur_; job_->p.par = par; job_->p.mbaff = p.mbaff; job_->p.light = ease_ >= 1 && !refIdc; job_->sps = active_; job_->shelf = shelf_;
    refIdc_ = refIdc; mmco_.clear(); longIdr_ = false; adaptive_ = false; second_ = second;
  }

  // ---- Reference lists
  void numbers(int frameNum) { const int maxNum = 1 << active_->frameNumBits; for (auto& p : dpb_) p->wrap = p->frameNum > frameNum ? p->frameNum - maxNum : p->frameNum; }
  static int seenPoc(const Store& p) { return std::min(p.have & 1 ? p.poc[0] : INT_MAX, p.have & 2 ? p.poc[1] : INT_MAX); }
  // Turns a list of frames into fields, alternating the parity and starting with that of the current field.
  static std::vector<Ref> split(const std::vector<StoreP>& f, int par, int Store::*mask) {
    std::vector<Ref> o; size_t i[2] = {0, 0}; int want = par - 1;
    auto next = [&](int q) { while (i[q] < f.size() && !((*f[i[q]]).*mask >> q & 1)) i[q]++; return i[q] < f.size(); };
    while (next(0) | next(1)) {
      if (!next(want)) { const int q = !want; while (next(q)) { o.push_back({f[i[q]], q + 1}); i[q]++; } break; }
      o.push_back({f[i[want]], want + 1}); i[want]++; want = !want;
    }
    return o;
  }
  void buildLists(Slice& sl) {
    const int par = job_->p.par; numbers(frameNum_ = cur_->frameNum);
    std::vector<StoreP> sh, lo;
    for (auto& p : dpb_) { if (par ? p->shortRef : p->shortRef == 3) sh.push_back(p); if (par ? p->longRef : p->longRef == 3) lo.push_back(p); }
    std::sort(lo.begin(), lo.end(), [](const StoreP& a, const StoreP& b) { return a->longIdx < b->longIdx; });
    auto frames = [](const std::vector<StoreP>& v) { std::vector<Ref> o; for (auto& p : v) o.push_back({p, 0}); return o; };
    auto join = [&](const std::vector<StoreP>& s) { auto o = par ? split(s, par, &Store::shortRef) : frames(s); auto l = par ? split(lo, par, &Store::longRef) : frames(lo); o.insert(o.end(), l.begin(), l.end()); return o; };
    if (sl.type == 0) { std::sort(sh.begin(), sh.end(), [](const StoreP& a, const StoreP& b) { return a->wrap > b->wrap; }); sl.list[0] = join(sh); }
    else {
      const int c = cur_->pocOf(par); std::vector<StoreP> before, after;
      for (auto& p : sh) ((par ? seenPoc(*p) <= c : p->pocOf(0) < c) ? before : after).push_back(p);
      std::sort(before.begin(), before.end(), [](const StoreP& a, const StoreP& b) { return seenPoc(*a) > seenPoc(*b); });
      std::sort(after.begin(), after.end(), [](const StoreP& a, const StoreP& b) { return seenPoc(*a) < seenPoc(*b); });
      for (int l = 0; l < 2; l++) { auto v = l ? after : before; auto& o = l ? before : after; v.insert(v.end(), o.begin(), o.end()); sl.list[l] = join(v); }
      if (sl.list[1].size() > 1 && sl.list[0] == sl.list[1]) std::swap(sl.list[1][0], sl.list[1][1]);
    }
    for (int l = 0; l < 2; l++) sl.list[l].resize(sl.num[l]);
  }
  // Finds a reference by its short or long number.
  Ref find(int num, bool isLong) const {
    const int par = job_ ? job_->p.par : 0;
    for (auto& p : dpb_) {
      const int have = isLong ? p->longRef : p->shortRef, v = isLong ? p->longIdx : p->wrap;
      if (!par) { if (have == 3 && v == num) return {p, 0}; }
      else for (int q = 1; q < 3; q++) if ((have >> (q - 1) & 1) && 2 * v + (q == par) == num) return {p, q};
    }
    return {};
  }
  void reorder(Slice& sl, int l) {
    const int par = job_->p.par, maxNum = (1 << active_->frameNumBits) << (par > 0), now = par ? 2 * cur_->frameNum + 1 : cur_->frameNum; int pred = now, at = 0;
    auto& L = sl.list[l];
    for (;;) {
      const int op = b_.ue();
      if (op == 3) return;
      if (op > 3 || at >= sl.num[l] || b_.overrun()) throw Bad{"list modification"};
      int v = b_.ue(); Ref hit;
      if (op < 2) { v++; pred = op == 0 ? pred - v : pred + v; pred = ((pred % maxNum) + maxNum) % maxNum; hit = find(pred > now ? pred - maxNum : pred, false); }
      else hit = find(v, true);
      if (!hit.s) { cur_->corrupt = true; at++; continue; }
      L.insert(L.begin() + at, hit); at++;
      for (size_t i = at; i < L.size(); i++) if (L[i] == hit) { L.erase(L.begin() + i); break; }
      L.resize(sl.num[l]);
    }
  }
  void weights(Slice& sl) {
    if (sl.type == 0 && sl.pps->weighted) sl.wmode = 1; else if (sl.type == 1) sl.wmode = sl.pps->bipred;
    if (sl.wmode == 1) {
      sl.wd[0] = b_.ue(); if (!active_->mono) sl.wd[1] = b_.ue();
      if (sl.wd[0] > 7 || sl.wd[1] > 7) throw Bad{"weight denominator"};
      for (int l = 0; l <= sl.type; l++) for (int i = 0; i < sl.num[l]; i++) {
        for (int c = 0; c < 3; c++) { sl.w[l][i][c] = 1 << sl.wd[c > 0]; sl.o[l][i][c] = 0; }
        if (b_.bit()) { sl.w[l][i][0] = b_.se(); sl.o[l][i][0] = b_.se(); }
        if (!active_->mono && b_.bit()) for (int c = 1; c < 3; c++) { sl.w[l][i][c] = b_.se(); sl.o[l][i][c] = b_.se(); }
      }
    } else if (sl.wmode == 2) {
      const int kinds = job_->p.mbaff ? 3 : 1; sl.iw.resize(kinds);
      for (int k = 0; k < kinds; k++) {
        const bool own = k > 0; const int cur = own ? cur_->poc[k - 1] : cur_->pocOf(job_->p.par);
        for (int i = 0; i < std::min(32, sl.num[0] << own); i++) for (int j = 0; j < std::min(32, sl.num[1] << own); j++) {
          const Ref a = sl.ref(0, i, own, k == 2), c = sl.ref(1, j, own, k == 2); int w = 32;
          if (!a.s->longRef && !c.s->longRef && a.poc() != c.poc()) { const int v = distScale(cur, a.poc(), c.poc()) >> 2; if (v >= -64 && v <= 128) w = v; }
          sl.iw[k][i][j] = (int16_t)w;
        }
      }
    }
  }
  static int distScale(int cur, int poc0, int poc1) {
    const int tb = dsp::clip3(-128, 127, cur - poc0), td = dsp::clip3(-128, 127, poc1 - poc0);
    if (!td) return 256;
    return dsp::clip3(-1024, 1023, (tb * ((16384 + abs(td / 2)) / td) + 32) >> 6);
  }

  // ---- Reference marking
  void marking(bool idr) {
    mmco_.clear();
    if (idr) { b_.bit(); longIdr_ = b_.bit(); return; }
    adaptive_ = b_.bit();
    if (!adaptive_) return;
    for (;;) {
      const int op = b_.ue(); int x = 0, y = 0;
      if (!op) return;
      if (op > 6 || b_.overrun() || mmco_.size() > 64) throw Bad{"marking"};
      if (op == 1 || op == 3) x = b_.ue();
      if (op == 2 || op == 3 || op == 4 || op == 6) y = b_.ue();
      mmco_.push_back({op, x, y});
    }
  }
  void slide(int frameNum) {
    numbers(frameNum);
    int n = 0; for (auto& p : dpb_) n += (p->shortRef | p->longRef) != 0;
    if (n >= std::max(1, active_->refs)) {
      Store* best = nullptr;
      for (auto& p : dpb_) if (p->shortRef && (!best || p->wrap < best->wrap)) best = p.get();
      if (!best) for (auto& p : dpb_) if (p->longRef) { best = p.get(); break; }
      if (best) best->shortRef = best->longRef = 0;
    }
    purge();
  }
  void purge() { dpb_.erase(std::remove_if(dpb_.begin(), dpb_.end(), [](const StoreP& p) { return !(p->shortRef | p->longRef); }), dpb_.end()); }
  static void drop(Store& p, int fields) { p.shortRef &= ~fields; p.longRef &= ~fields; }
  void mark(const StoreP& c, int par) {
    const int mine = par ? par : 3; bool reset = false;
    if (c->idr && !second_) { if (longIdr_) { c->longIdx = 0; c->longRef = mine; dpb_.push_back(c); return; } }
    else if (adaptive_) {
      numbers(c->frameNum);
      const int now = par ? 2 * c->frameNum + 1 : c->frameNum;
      auto mask = [](const Ref& r) { return r.par ? r.par : 3; };
      for (auto& m : mmco_) {
        if (m[0] == 1) { const Ref r = find(now - (m[1] + 1), false); if (r.s) r.s->shortRef &= ~mask(r); }
        else if (m[0] == 2) { const Ref r = find(m[2], true); if (r.s) r.s->longRef &= ~mask(r); }
        else if (m[0] == 3) {
          const Ref r = find(now - (m[1] + 1), false);
          for (auto& p : dpb_) if (p->longRef && p->longIdx == m[2] && !(r.s == p && par)) p->longRef = 0;
          if (r.s) { r.s->shortRef &= ~mask(r); r.s->longRef |= mask(r); r.s->longIdx = m[2]; }
        } else if (m[0] == 4) { for (auto& p : dpb_) if (p->longRef && p->longIdx >= m[2]) p->longRef = 0; }
        else if (m[0] == 5) { for (auto& p : dpb_) p->shortRef = p->longRef = 0; reset = true; }
        else { for (auto& p : dpb_) if (p != c && p->longRef && p->longIdx == m[2]) p->longRef = 0; c->longIdx = m[2]; c->longRef |= mine; c->shortRef &= ~mine; }
      }
    }
    const bool inside = std::find(dpb_.begin(), dpb_.end(), c) != dpb_.end();
    if (!adaptive_ && !(second_ && inside)) slide(c->frameNum); else { StoreP keep = c; purge(); }
    if (reset) {
      bump(0);
      const int base = par ? c->poc[par - 1] : c->pocOf(0);
      if (!par || par == 1) c->poc[0] -= base;
      if (!par || par == 2) c->poc[1] -= base;
      c->frameNum = 0; prevFrameNum_ = 0; prevOffset_ = 0; prevMsb_ = 0; prevLsb_ = par == 2 ? 0 : c->poc[0];
    }
    if (!(c->longRef & mine)) c->shortRef |= mine;
    if (std::find(dpb_.begin(), dpb_.end(), c) == dpb_.end()) {
      if (adaptive_) { int n = 0; for (auto& p : dpb_) n += (p->shortRef | p->longRef) != 0; if (n >= std::max(1, active_->refs)) slide(c->frameNum); }
      dpb_.push_back(c);
    }
  }

  void finishPicture() {
    if (!job_) return;
    auto j = std::move(job_); job_.reset();
    const int par = j->p.par;
    j->p.before = lastRef_;
    if (j->p.before.s) j->p.before.par = par;
    cur_->have |= par ? par : 3;
    if (refIdc_) { mark(cur_, par); lastRef_.s = cur_; lastRef_.par = 0; }
    cur_->job = j;
    StoreP c = cur_;
    pipe_.submit(j);
    if (c->have == 3) complete();
  }
  void bump(int keep) {
    while ((int)wait_.size() > keep) {
      auto it = std::min_element(wait_.begin(), wait_.end(), [](const StoreP& a, const StoreP& b) { return a->pocOf(0) < b->pocOf(0); });
      out_.push_back(*it); wait_.erase(it);
    }
  }

  std::string err_; std::vector<uint8_t> rbsp_; Bits b_;
  std::map<int, std::vector<uint8_t>> seen_[2]; std::map<int, std::shared_ptr<Sps>> sps_; std::map<int, std::shared_ptr<Pps>> pps_;
  std::shared_ptr<Sps> active_; std::shared_ptr<Shelf> shelf_;
  std::vector<StoreP> dpb_, wait_; std::deque<StoreP> out_; StoreP cur_; std::shared_ptr<Job> job_; Ref lastRef_;
  std::vector<std::array<int, 3>> mmco_;
  int nalLen_ = 0, w_ = 0, h_ = 0, cropX_ = 0, cropY_ = 0, cropW_ = 0, cropH_ = 0, nextId_ = 1, ease_ = 0;
  int prevMsb_ = 0, prevLsb_ = 0, prevFrameNum_ = 0, prevOffset_ = 0, refIdc_ = 0, lsb_ = 0, d0_ = 0, idrId_ = 0, frameNum_ = 0;
  bool idr_ = false, second_ = false, needIdr_ = true, draining_ = false, longIdr_ = false, adaptive_ = false;
  Pipe pipe_;  // last: its threads use everything above
};

}  // namespace
}  // namespace h264x

std::unique_ptr<VideoDecoder> createH264Special(int threads) { return std::make_unique<h264x::Decoder>(threads); }

}  // namespace aidx
