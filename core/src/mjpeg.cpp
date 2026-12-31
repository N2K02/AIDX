// AIDX Motion JPEG decoder: baseline Huffman JPEG, gray / 4:2:0 / 4:2:2 / 4:4:4, output as 4:2:0.
#include <algorithm>
#include <cstring>
#include <deque>
#include "aidx.h"
#include "h264_tables.h"
#include "mjpeg_tables.h"

namespace aidx {
namespace {

struct Bad {};

struct Huff {
  uint16_t look[65536];  // symbol << 8 | length
  bool set = false;
  void build(const uint8_t* cnt, const uint8_t* sym) {
    memset(look, 0, sizeof look);
    int code = 0, k = 0;
    for (int l = 1; l <= 16; l++, code <<= 1)
      for (int i = 0; i < cnt[l - 1]; i++, code++, k++) {
        if (code >= 1 << l) throw Bad{};
        std::fill_n(look + (code << (16 - l)), 1 << (16 - l), (uint16_t)(sym[k] << 8 | l));
      }
    set = true;
  }
};

struct Planes { std::vector<uint8_t> p[3]; int stride[3]; int w, h; };

class Mjpeg final : public VideoDecoder {
 public:
  Mjpeg() : dc_(new Huff[4]), ac_(new Huff[4]) {
    dc_[0].build(kDcY, kDcY + 16); dc_[1].build(kDcC, kDcC + 16);
    ac_[0].build(kAcY, kAcY + 16); ac_[1].build(kAcC, kAcC + 16);
  }
  bool configure(const uint8_t*, size_t) override { return true; }
  bool decode(const uint8_t* d, size_t n, int64_t pts) override {
    if (!err_.empty()) return false;
    auto o = std::make_shared<Planes>();
    bool bad = false;
    started_ = false;
    try { picture(d, n, *o); } catch (const Bad&) { bad = true; }
    if (!err_.empty()) return false;
    if (!started_) return true;
    Frame f;
    f.width = o->w; f.height = o->h; f.pts = pts; f.corrupt = bad; f.colorspace = 1;
    for (int i = 0; i < 3; i++) { f.plane[i] = o->p[i].data(); f.stride[i] = o->stride[i]; }
    f.owner = o;
    out_.push_back(f);
    return true;
  }
  bool next(Frame* f) override { if (out_.empty()) return false; *f = out_.front(); out_.pop_front(); return true; }
  void drain() override {}
  void flush() override { out_.clear(); }
  const std::string& error() const override { return err_; }

 private:
  struct Comp { int id, h, v, q, dc = 0, ac = 0, pred = 0, stride = 0; std::vector<uint8_t> px; };

  void picture(const uint8_t* d, size_t n, Planes& o) {
    size_t i = 2;
    int w = 0, h = 0, restart = 0;
    std::vector<Comp> c;
    while (i + 4 <= n) {
      if (d[i] != 0xFF) { i++; continue; }
      int m = d[i + 1];
      if (m == 0xFF) { i++; continue; }
      if (m == 0xD8 || m == 0 || m == 1 || (m >= 0xD0 && m <= 0xD7)) { i += 2; continue; }
      if (m == 0xD9) return;
      size_t l = d[i + 2] << 8 | d[i + 3];
      if (l < 2 || i + 2 + l > n) throw Bad{};
      const uint8_t *s = d + i + 4, *e = d + i + 2 + l;
      i += 2 + l;
      if (m == 0xDB) while (s < e) {
        int t = *s++, wide = t >> 4;
        if ((t & 15) > 3 || e - s < 64 * (1 + wide)) throw Bad{};
        for (int k = 0; k < 64; k++) { q_[t & 15][kZig8[k]] = wide ? s[0] << 8 | s[1] : s[0]; s += 1 + wide; }
      } else if (m == 0xC4) while (s < e) {
        if (e - s < 17) throw Bad{};
        int t = s[0], cnt = 0;
        for (int k = 1; k < 17; k++) cnt += s[k];
        if ((t & 15) > 3 || t > 31 || cnt > 256 || e - s < 17 + cnt) throw Bad{};
        (t >> 4 ? ac_ : dc_)[t & 15].build(s + 1, s + 17);
        s += 17 + cnt;
      } else if (m == 0xDD) { if (e - s < 2) throw Bad{}; restart = s[0] << 8 | s[1]; }
      else if (m == 0xC0 || m == 0xC1) {
        if (e - s < 6) throw Bad{};
        if (s[0] != 8) { err_ = "only 8-bit JPEG is covered"; return; }
        h = s[1] << 8 | s[2]; w = s[3] << 8 | s[4];
        int k = s[5];
        if ((k != 1 && k != 3) || e - s < 6 + 3 * k || !w || !h || w > 8192 || h > 8192 || !c.empty()) throw Bad{};
        for (int j = 0; j < k; j++) { Comp x; x.id = s[6 + j * 3]; x.h = s[7 + j * 3] >> 4; x.v = s[7 + j * 3] & 15; x.q = s[8 + j * 3] & 3; c.push_back(std::move(x)); }
        if (k == 1) c[0].h = c[0].v = 1;
        else if (c[0].h > 2 || c[0].v > 2 || c[0].h < 1 || c[0].v < 1 || c[1].h < 1 || c[1].v < 1 ||
                 c[1].h > c[0].h || c[1].v > c[0].v || c[2].h != c[1].h || c[2].v != c[1].v) { err_ = "JPEG sampling layout is not covered"; return; }
      } else if (m >= 0xC2 && m <= 0xCF && m != 0xC8 && m != 0xCC) { err_ = "progressive or lossless JPEG is not covered"; return; }
      else if (m == 0xDA) {
        if (c.empty() || e - s < 1 + 2 * (int)c.size() || s[0] != c.size()) throw Bad{};
        for (auto& x : c) for (int j = 0; j < s[0]; j++) if (s[1 + j * 2] == x.id) { x.dc = s[2 + j * 2] >> 4 & 3; x.ac = s[2 + j * 2] & 3; }
        int mw = (w + c[0].h * 8 - 1) / (c[0].h * 8), mh = (h + c[0].v * 8 - 1) / (c[0].v * 8);
        for (auto& x : c) { x.stride = mw * x.h * 8; x.px.assign((size_t)x.stride * mh * x.v * 8, 128); }
        started_ = true;
        struct Emit { Mjpeg* s; std::vector<Comp>& c; Planes& o; int w, h; ~Emit() { s->emit(c, o, w, h); } } emit{this, c, o, w, h};
        scan(d, n, i, c, mw, mh, restart);
        return;
      }
    }
  }

  void need() {
    while (cnt_ <= 24) {
      int b = 0;
      if (p_ < end_) {
        b = *p_;
        if (b == 0xFF) {
          if (p_ + 1 < end_ && p_[1] == 0) p_ += 2;
          else { b = 0; pad_++; }  // marker: feed zeros until the caller resyncs
        } else p_++;
      } else pad_++;
      buf_ = buf_ << 8 | b; cnt_ += 8;
    }
    if (pad_ > 64) throw Bad{};
  }
  int sym(const Huff& h) {
    need();
    int v = h.look[buf_ >> (cnt_ - 16) & 0xFFFF];
    if (!v) throw Bad{};
    cnt_ -= v & 255;
    return v >> 8;
  }
  int ext(int s) {
    if (!s) return 0;
    if (s > 15) throw Bad{};
    need();
    int v = buf_ >> (cnt_ - s) & ((1 << s) - 1);
    cnt_ -= s;
    return v < 1 << (s - 1) ? v - (1 << s) + 1 : v;
  }
  void scan(const uint8_t* d, size_t n, size_t at, std::vector<Comp>& c, int mw, int mh, int restart) {
    p_ = d + at; end_ = d + n; buf_ = 0; cnt_ = 0; pad_ = 0;
    for (int m = 0; m < mw * mh; m++) {
      if (restart && m && m % restart == 0) {
        while (p_ + 1 < end_ && !(p_[0] == 0xFF && p_[1] >= 0xD0 && p_[1] <= 0xD7)) { if (p_[0] == 0xFF && p_[1] == 0xD9) throw Bad{}; p_++; }
        p_ = std::min(end_, p_ + 2); buf_ = 0; cnt_ = 0; pad_ = 0;
        for (auto& x : c) x.pred = 0;
      }
      for (auto& x : c) for (int j = 0; j < x.v; j++) for (int i = 0; i < x.h; i++) {
        int b[64] = {};
        x.pred += ext(sym(dc_[x.dc]));
        b[0] = x.pred * q_[x.q][0];
        for (int k = 1; k < 64; k++) {
          int v = sym(ac_[x.ac]);
          if (!(v & 15)) { if (v != 0xF0) break; k += 15; continue; }
          k += v >> 4;
          if (k > 63) throw Bad{};
          b[kZig8[k]] = ext(v & 15) * q_[x.q][kZig8[k]];
        }
        idct(b, &x.px[(size_t)((m / mw * x.v + j) * 8) * x.stride + (m % mw * x.h + i) * 8], x.stride);
      }
    }
  }
  static void idct(int* b, uint8_t* o, int st) {
    // Separable transform with 13-bit constants (Loeffler, Ligtenberg, Moschytz).
    auto line = [](int* v, int step, int shift) {
      int64_t s0 = v[0], s1 = v[step], s2 = v[2 * step], s3 = v[3 * step], s4 = v[4 * step], s5 = v[5 * step], s6 = v[6 * step], s7 = v[7 * step];
      int64_t z = (s2 + s6) * 4433, t2 = z - s6 * 15137, t3 = z + s2 * 6270, t0 = (s0 + s4) * 8192, t1 = (s0 - s4) * 8192;
      int64_t a0 = t0 + t3, a3 = t0 - t3, a1 = t1 + t2, a2 = t1 - t2;
      int64_t z1 = s7 + s1, z2 = s5 + s3, z3 = s7 + s3, z4 = s5 + s1, z5 = (z3 + z4) * 9633;
      z1 *= -7373; z2 *= -20995; z3 = z3 * -16069 + z5; z4 = z4 * -3196 + z5;
      int64_t o0 = s7 * 2446 + z1 + z3, o1 = s5 * 16819 + z2 + z4, o2 = s3 * 25172 + z2 + z3, o3 = s1 * 12299 + z1 + z4, r = 1ll << (shift - 1);
      v[0] = (a0 + o3 + r) >> shift; v[7 * step] = (a0 - o3 + r) >> shift;
      v[step] = (a1 + o2 + r) >> shift; v[6 * step] = (a1 - o2 + r) >> shift;
      v[2 * step] = (a2 + o1 + r) >> shift; v[5 * step] = (a2 - o1 + r) >> shift;
      v[3 * step] = (a3 + o0 + r) >> shift; v[4 * step] = (a3 - o0 + r) >> shift;
    };
    for (int i = 0; i < 8; i++) line(b + i * 8, 1, 11);
    for (int i = 0; i < 8; i++) line(b + i, 8, 18);
    for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) o[y * st + x] = std::min(255, std::max(0, b[y * 8 + x] + 128));
  }
  void emit(std::vector<Comp>& c, Planes& o, int w, int h) {
    o.w = w; o.h = h;
    int cw = (w + 1) / 2, ch = (h + 1) / 2;
    o.stride[0] = c[0].stride; o.stride[1] = o.stride[2] = cw;
    for (int k = 1; k < 3; k++) {
      o.p[k].assign((size_t)cw * ch, 128);
      if (c.size() < 3) continue;
      const Comp& x = c[k];
      int fx = c[0].h == x.h, fy = c[0].v == x.v, rows = (int)(x.px.size() / x.stride);  // extra chroma detail to average away
      for (int j = 0; j < ch; j++) for (int i = 0; i < cw; i++) {
        int s = 0;
        for (int b = 0; b <= fy; b++) for (int a = 0; a <= fx; a++)
          s += x.px[(size_t)std::min(rows - 1, (j << fy) + b) * x.stride + std::min(x.stride - 1, (i << fx) + a)];
        o.p[k][(size_t)j * cw + i] = (s + ((1 << (fx + fy)) >> 1)) >> (fx + fy);
      }
    }
    toVideoRange(c[0].px, o);
    o.p[0] = std::move(c[0].px);
  }
  // JPEG is full range; players and the GPU stage expect video range.
  static void toVideoRange(std::vector<uint8_t>& y, Planes& o) {
    uint8_t ly[256], lc[256];
    for (int i = 0; i < 256; i++) { ly[i] = (i * 219 + 127) / 255 + 16; lc[i] = 128 + ((i - 128) * 224 + (i < 128 ? -127 : 127)) / 255; }
    for (auto& v : y) v = ly[v];
    for (int k = 1; k < 3; k++) for (auto& v : o.p[k]) v = lc[v];
  }

  std::unique_ptr<Huff[]> dc_, ac_;
  int q_[4][64] = {};
  const uint8_t *p_ = nullptr, *end_ = nullptr;
  uint64_t buf_ = 0;
  int cnt_ = 0, pad_ = 0;
  bool started_ = false;
  std::deque<Frame> out_;
  std::string err_;
};

}  // namespace

std::unique_ptr<VideoDecoder> createH264(int threads);
std::unique_ptr<VideoDecoder> createHevc(int threads);
std::unique_ptr<VideoDecoder> createVp9(int threads);
std::unique_ptr<VideoDecoder> createAv1(int threads);
std::unique_ptr<VideoDecoder> createAv1Fast(int threads);
std::unique_ptr<VideoDecoder> createMpeg2(int threads);
std::unique_ptr<VideoDecoder> createMpeg4(int threads);
std::unique_ptr<VideoDecoder> createDecoder(Codec codec, int threads) {
  if (codec == Codec::kMjpeg) return std::make_unique<Mjpeg>();
  if (codec == Codec::kVp9) return createVp9(threads);
  if (codec == Codec::kAv1) return createAv1Fast(threads);
  if (codec == Codec::kAv1Own) return createAv1(threads);
  if (codec == Codec::kMpeg2) return createMpeg2(threads);
  if (codec == Codec::kMpeg4) return createMpeg4(threads);
  return codec == Codec::kHevc ? createHevc(threads) : createH264(threads);
}

}  // namespace aidx
