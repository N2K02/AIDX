// Compressed data -> block records (included by av1.cpp).

inline int msb(uint32_t v) { return 31 - __builtin_clz(v); }

// ---- The arithmetic decoder. Keeps the inverted bit stream in a 64-bit window, `cnt_` spare bits below the value.
class Symbols {
 public:
  void init(const uint8_t* d, size_t n, bool adapt) { d_ = d; end_ = d + n; dif_ = 0; cnt_ = -15; rng_ = 1 << 15; adapt_ = adapt; over_ = 0; fill(); }
  // `icdf` holds n entries of 32768 minus the cumulative probability and a counter.
  int get(uint16_t* icdf, int n) {
    const uint32_t r = rng_ >> 8;
    uint32_t u, v = rng_;
    int s = -1;
    do { s++; u = v; v = ((r * (icdf[s] >> 6)) >> 1) + 4 * (n - 1 - s); } while (dif_ < (uint64_t)v << cnt_);
    take(u, v);
    if (adapt_) {
      const int c = icdf[n], rate = 3 + (c > 15) + (c > 31) + (n > 3 ? 2 : 1);
      int i = 0;
      for (; i < s; i++) icdf[i] += (32768 - icdf[i]) >> rate;
      for (; i < n - 1; i++) icdf[i] -= icdf[i] >> rate;
      icdf[n] = c + (c < 32);
    }
    return s;
  }
  // The usual case: up to four choices, without a single branch that depends on the data.
  template <int K> __attribute__((always_inline)) int few(uint16_t* icdf) {
    const uint32_t r = rng_ >> 8, d = (uint32_t)(dif_ >> cnt_);
    uint32_t v[K + 1];
    v[0] = rng_; v[K] = 0;
    int s = 0;
    for (int i = 0; i < K - 1; i++) { v[i + 1] = ((r * (icdf[i] >> 6)) >> 1) + 4 * (K - 1 - i); s += d < v[i + 1]; }
    take(v[s], v[s + 1]);
    if (adapt_) {
      const int c = icdf[K], rate = 3 + (c > 15) + (c > 31) + (K > 3 ? 2 : 1);
      for (int i = 0; i < K - 1; i++) { const int up = -(i < s), a = icdf[i]; icdf[i] = a + ((((32768 - a) >> rate) & up) - ((a >> rate) & ~up)); }
      icdf[K] = c + (c < 32);
    }
    return s;
  }
  template <size_t N> int get(uint16_t (&a)[N]) { if constexpr (N <= 5) return few<(int)N - 1>(a); else return get(a, N - 1); }
  __attribute__((always_inline)) int fixed(int icdf) {  // a yes/no choice that is not learned
    const uint32_t v = (((rng_ >> 8) * (icdf >> 6)) >> 1) + 4;
    const bool one = dif_ < (uint64_t)v << cnt_;
    if (one) take(v, 0); else take(rng_, v);
    return one;
  }
  int bit() { return fixed(16384); }
  int lit(int n) { int v = 0; while (n--) v = v << 1 | bit(); return v; }
  int uniform(int n) {  // NS(n)
    int w = msb(n) + 1, m = (1 << w) - n, v = lit(w - 1);
    return v < m ? v : (v << 1) - m + bit();
  }
  bool overrun() const { return over_ > 12; }
 private:
  __attribute__((always_inline)) void take(uint32_t u, uint32_t v) {
    dif_ -= (uint64_t)v << cnt_;
    rng_ = u - v;
    const int d = 15 - msb(rng_);
    rng_ <<= d; cnt_ -= d;
    if (cnt_ < 0) fill();
  }
  void fill() {
    if (end_ - d_ >= 8) {
      uint64_t w;
      memcpy(&w, d_, 8);
      const int k = (40 - cnt_) / 8 + 1;
      dif_ = dif_ << (8 * k) | ~__builtin_bswap64(w) >> (64 - 8 * k);
      cnt_ += 8 * k; d_ += k;
      return;
    }
    while (cnt_ <= 40) {
      uint8_t b = 0;
      if (d_ < end_) b = *d_++; else over_++;
      dif_ = dif_ << 8 | (uint8_t)~b; cnt_ += 8;
    }
  }
  const uint8_t *d_ = nullptr, *end_ = nullptr;
  uint64_t dif_ = 0;
  int cnt_ = 0, over_ = 0;
  uint32_t rng_ = 0;
  bool adapt_ = true;
};

inline int negDeinterleave(int d, int r, int max) {
  if (!r) return d;
  if (r >= max - 1) return max - d - 1;
  if (2 * r < max) return d <= 2 * r ? (d & 1 ? r + ((d + 1) >> 1) : r - (d >> 1)) : d;
  return d <= 2 * (max - r - 1) ? (d & 1 ? r + ((d + 1) >> 1) : r - (d >> 1)) : max - (d + 1);
}
inline int recenter(int r, int v) { return v > 2 * r ? v : v & 1 ? r - ((v + 1) >> 1) : r + (v >> 1); }
inline int64_t round2s(int64_t v, int n) { return n ? (v < 0 ? -((-v + (1ll << (n - 1))) >> n) : (v + (1ll << (n - 1))) >> n) : v; }
void divisor(int64_t d, int* shift, int* factor) {
  const uint64_t a = d < 0 ? -d : d;
  const int n = 63 - __builtin_clzll(a);
  const int64_t e = a - (1ull << n), f = n > 8 ? (e + (1ll << (n - 9))) >> (n - 8) : e << (8 - n);
  *shift = n + 14; *factor = d < 0 ? -kDivLut[f] : kDivLut[f];
}
// Splits a warp into two shears. False when it bends too much for the filters.
bool shear(const int32_t* p, int* out) {
  if (p[2] <= 0) return false;
  int sh, f; divisor(p[2], &sh, &f);
  auto c = [](int64_t v) { return (int)std::max<int64_t>(-32768, std::min<int64_t>(32767, v)); };
  const int v[4] = {c((int64_t)p[2] - 65536), c(p[3]), c(round2s((int64_t)p[4] * 65536 * f, sh)), c(p[5] - round2s((int64_t)p[3] * p[4] * f, sh) - 65536)};
  for (int i = 0; i < 4; i++) out[i] = (int)round2s(v[i], 6) * 64;
  return 4 * abs(out[0]) + 7 * abs(out[1]) < 65536 && 4 * abs(out[2]) + 4 * abs(out[3]) < 65536;
}
inline Mv project(Mv m, int num, int den) {
  den = std::min(31, den); num = clip3(-31, 31, num);
  auto f = [&](int v) { return (int16_t)clip3(-16383, 16383, (int)round2s((int64_t)v * num * kDivMult[den], 14)); };
  Mv r; r.y = f(m.y); r.x = f(m.x); return r;
}

enum { S_Q, S_LF, S_REF = 5, S_SKIP, S_GLOBAL };
inline bool directional(int m) { return m >= V && m <= D67; }
inline bool hasNew(int m) { return m == NEWMV || m == NEW_NEWMV || (m >= NEAREST_NEWMV && m <= NEW_NEARMV); }

class Reader {
 public:
  Reader(const Header& h, Pic& p, Work& w, const Pic* const* refs, const uint8_t* before) : h_(h), pic_(p), k_(w), before_(before) {
    for (int i = 0; i < 7; i++) ref_[i] = refs[i];
    cols_ = h.miCols; rows_ = h.miRows; sb_ = h.sb128 ? 32 : 16;
    stride_ = (cols_ + 31) & ~31;
  }
  void picture(const std::vector<TileData>& tiles, const uint8_t* data, Cdfs& start, Cdfs* keep) {
    const size_t mi = (size_t)stride_ * ((rows_ + 31) & ~31);
    k_.arena.reset(); k_.tx.clear(); k_.coef.clear();
    k_.stride = stride_; k_.grid.assign(mi, nullptr);
    txMap_.assign(mi, 0);
    k_.lfTx[0].assign(mi, 0); k_.lfTx[1].assign(mi >> (h_.subX + h_.subY), 0);
    k_.sbCols = (cols_ + sb_ - 1) / sb_; k_.sbRows = (rows_ + sb_ - 1) / sb_;
    k_.first.assign((size_t)k_.sbCols * k_.sbRows, nullptr);
    k_.cdefStride = (stride_ + 15) >> 4; k_.cdef.assign((size_t)k_.cdefStride * ((rows_ + 47) >> 4), -1);
    for (int p = 0; p < 3; p++) if (h_.lrType[p]) {
      const int size = h_.lrSize[p], sx = h_.sx(p), sy = h_.sy(p);
      k_.lrCols[p] = std::max(1, (((h_.upW + sx) >> sx) + (size >> 1)) / size); k_.lrRows[p] = std::max(1, (((h_.h + sy) >> sy) + (size >> 1)) / size);
      k_.lr[p].assign((size_t)k_.lrCols[p] * k_.lrRows[p], {});
    }
    pic_.segs.assign(mi, 0);
    above_.assign((size_t)(stride_ + 32) * 6, 0); aboveSeg_.assign(stride_ + 32, 0);
    if (h_.useMvs) motionField();
    cdf_ = std::make_unique<Cdfs>();
    for (size_t t = 0; t < tiles.size(); t++) {
      *cdf_ = start;
      s_.init(data + tiles[t].at, tiles[t].size, !h_.fixedCdf);
      const int c = (int)t % h_.tileCols, r = (int)t / h_.tileCols;
      tile(h_.rowStart[r], h_.rowStart[r + 1], h_.colStart[c], h_.colStart[c + 1]);
      if (s_.overrun()) throw Bad{"tile ends early"};
      if (keep && (int)t == h_.ctxTile) *keep = *cdf_;
    }
    if (h_.segOn && !h_.segUpdate && before_) memcpy(pic_.segs.data(), before_, mi);
    storeMotion();
  }

 private:
  // ---- Motion of earlier pictures, projected onto this one
  struct Trail { Mv mv; uint8_t off = 0; };  // off: pictures the vector spans, 0 none
  void motionField() {
    field_.assign((size_t)(stride_ >> 1) * (rows_ >> 1), {});
    if (ref_[0] && ref_[0]->hints[7] != h_.hints[4]) cast(1, -1);
    int left = 1;
    if (h_.dist(h_.hints[5], h_.hint) > 0 && cast(5, 1)) left--;
    if (h_.dist(h_.hints[6], h_.hint) > 0 && cast(6, 1)) left--;
    if (h_.dist(h_.hints[7], h_.hint) > 0 && left >= 0 && cast(7, 1)) left--;
    if (left >= 0) cast(2, -1);
  }
  bool cast(int src, int sign) {
    const Pic& r = *ref_[src - 1];
    if (r.miRows != rows_ || r.miCols != cols_ || r.intraOnly || r.motion.empty()) return false;
    const int w8 = cols_ >> 1, h8 = rows_ >> 1, st = stride_ >> 1, toCur = h_.dist(h_.hints[src], h_.hint);
    if (abs(toCur) > 31) return true;
    for (int y = 0; y < h8; y++) for (int x = 0; x < w8; x++) {
      const Trace& t = r.motion[(size_t)y * st + x];
      if (t.ref <= 0) continue;
      const int off = h_.dist(h_.hints[src], r.hints[t.ref]);
      if (off > 31 || off <= 0) continue;
      const Mv m = project(t.mv, toCur * sign, off);
      bool ok = true;
      auto go = [&](int v, int d, int max, int far) {
        const int base = v & ~7; v += sign * (d >= 0 ? d >> 6 : -(-d >> 6));
        if (v < 0 || v >= max || v < base - far || v >= base + 8 + far) ok = false;
        return v;
      };
      const int py = go(y, m.y, h8, 0), px = go(x, m.x, w8, 8);
      if (ok) { Trail& f = field_[(size_t)py * st + px]; f.mv = t.mv; f.off = off; }
    }
    return true;
  }
  void storeMotion() {
    const int st = stride_ >> 1;
    pic_.motion.assign((size_t)st * (rows_ >> 1), {});
    if (h_.intra()) return;
    bool old[8] = {};
    for (int i = 1; i < 8; i++) old[i] = h_.dist(h_.hints[i], h_.hint) < 0;
    for (int y = 0; y < rows_ >> 1; y++) for (int x = 0; x < cols_ >> 1; x++) {
      const Block* b = k_.grid[(size_t)(y * 2 + 1) * stride_ + x * 2 + 1];
      if (!b) continue;
      Trace& t = pic_.motion[(size_t)y * st + x];
      for (int l = 0; l < 2; l++) if (b->ref[l] > 0 && old[(int)b->ref[l]] && abs(b->mv[l].y) <= 4095 && abs(b->mv[l].x) <= 4095) { t.ref = b->ref[l]; t.mv = b->mv[l]; }
    }
  }

  // ---- Tiles and partitions
  void tile(int r0, int r1, int c0, int c1) {
    row0_ = r0; row1_ = r1; col0_ = c0; col1_ = c1;
    for (int p = 0; p < 6; p++) std::fill_n(above_.begin() + (size_t)p * (stride_ + 32) + (c0 >> (p >= 2)), (c1 - c0 + 32) >> (p >= 2), 0);
    std::fill(aboveSeg_.begin() + c0, aboveSeg_.begin() + c1, 0);
    memset(lf_, 0, sizeof lf_);
    for (auto& p : refWiener_) for (auto& q : p) { q[0] = 3; q[1] = -7; q[2] = 15; }
    for (auto& p : refXqd_) { p[0] = -32; p[1] = 31; }
    q_ = h_.qp;
    for (int r = r0; r < r1; r += sb_) {
      memset(left_, 0, sizeof left_); memset(leftSeg_, 0, sizeof leftSeg_);
      for (int c = c0; c < c1; c += sb_) {
        deltas_ = h_.deltaQ;
        decoded(r, c);
        if (!h_.intrabc) for (int p = 0; p < 3; p++) if (h_.lrType[p]) restoration(r, c, p);
        last_ = &k_.first[(size_t)(r / sb_) * k_.sbCols + c / sb_];
        partition(r, c, h_.sb128 ? B128x128 : B64x64);
        if (s_.overrun()) throw Bad{"tile ends early"};
      }
    }
  }
  void decoded(int r, int c) {
    for (int p = 0; p < 2; p++) {
      const int sx = h_.sx(p), sy = h_.sy(p), w = (col1_ - c) >> sx, h = (row1_ - r) >> sy, nx = sb_ >> sx, ny = sb_ >> sy;
      memset(done_[p], 0, sizeof done_[p]);
      for (int x = -1; x <= nx; x++) done_[p][0][x + 1] = x < w;
      for (int y = 0; y <= ny; y++) done_[p][y + 1][0] = y < h;
      done_[p][ny + 1][0] = 0;
    }
    memcpy(done_[2], done_[1], sizeof done_[1]);
  }
  int subexp(int lo, int hi, int k, int r) {
    const int mx = hi - lo; r -= lo;
    int i = 0, mk = 0, v;
    for (;;) {
      const int b2 = i ? k + i - 1 : k, a = 1 << b2;
      if (mx <= mk + 3 * a) { v = s_.uniform(mx - mk) + mk; break; }
      if (!s_.bit()) { v = s_.lit(b2) + mk; break; }
      i++; mk += a;
    }
    return lo + ((r << 1) <= mx ? recenter(r, v) : mx - 1 - recenter(mx - 1 - r, v));
  }
  void restoration(int r, int c, int p) {
    const int s = p > 0, size = h_.lrSize[p], rowsN = k_.lrRows[p], colsN = k_.lrCols[p], mi = 4 >> h_.sy(p), mx = 4 >> h_.sx(p);
    const int num = h_.superres ? mx * h_.denom : mx, den = h_.superres ? size * 8 : size;
    const int y0 = (r * mi + size - 1) / size, y1 = std::min(rowsN, ((r + sb_) * mi + size - 1) / size);
    const int x0 = (c * num + den - 1) / den, x1 = std::min(colsN, ((c + sb_) * num + den - 1) / den);
    for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) {
      LrUnit& u = k_.lr[p][(size_t)y * colsN + x];
      u.type = h_.lrType[p] == 1 ? s_.get(cdf_->useWiener) : h_.lrType[p] == 2 ? 2 * s_.get(cdf_->useSgrproj) : s_.get(cdf_->restorationType);
      if (u.type == 1) {
        static const int8_t lo[3] = {-5, -23, -17}, hi[3] = {10, 8, 46};
        for (int q = 0; q < 2; q++) {
          u.v[q][0] = 0;
          for (int j = s; j < 3; j++) u.v[q][j] = refWiener_[p][q][j] = subexp(lo[j], hi[j] + 1, j + 1, refWiener_[p][q][j]);
        }
      } else if (u.type == 2) {
        u.set = s_.lit(4);
        static const int8_t lo[2] = {-96, -32}, hi[2] = {31, 95};
        for (int i = 0; i < 2; i++) {
          int v = 0;
          if (kSgr[u.set][i * 2]) v = subexp(lo[i], hi[i] + 1, 4, refXqd_[p][i]);
          else if (i == 1) v = clip3(lo[1], hi[1], 128 - refXqd_[p][0]);
          u.xqd[i] = refXqd_[p][i] = v;
        }
      }
    }
  }
  bool inside(int r, int c) const { return c >= col0_ && c < col1_ && r >= row0_ && r < row1_; }
  const Block* at(int r, int c) const { return k_.grid[(size_t)r * stride_ + c]; }

  void partition(int r, int c, int size) {
    if (r >= rows_ || c >= cols_) return;
    const int n = kW4[size], half = n >> 1, q = half >> 1, bsl = kLogW4[size];
    const bool hasR = r + half < rows_, hasC = c + half < cols_;
    int part = 0;
    if (size >= B8x8) {
      const bool a = inside(r - 1, c) && kLogW4[at(r - 1, c)->size] < bsl, l = inside(r, c - 1) && kLogH4[at(r, c - 1)->size] < bsl;
      const int ctx = l * 2 + a;
      uint16_t* p = bsl == 1 ? cdf_->partitionW8[ctx] : bsl == 2 ? cdf_->partitionW16[ctx] : bsl == 3 ? cdf_->partitionW32[ctx] : bsl == 4 ? cdf_->partitionW64[ctx] : cdf_->partitionW128[ctx];
      if (hasR && hasC) part = s_.get(p, bsl == 1 ? 4 : bsl == 5 ? 8 : 10);
      else if (hasR || hasC) {
        auto prob = [&](int i) { return (i ? p[i - 1] : 32768) - p[i]; };
        // Everything that would split the direction that does not fit counts as a split.
        int sum = hasC ? prob(2) + prob(3) + prob(4) + prob(6) + prob(7) + (bsl != 5 ? prob(9) : 0) : prob(1) + prob(3) + prob(4) + prob(5) + prob(6) + (bsl != 5 ? prob(8) : 0);
        if (bsl == 1) sum = hasC ? prob(2) + prob(3) : prob(1) + prob(3);
        part = s_.fixed(sum) ? 3 : hasC ? 1 : 2;
      } else part = 3;
    }
    const int sub = kSubSize[part][size], split = kSubSize[3][size];
    if (sub >= 22) throw Bad{"partition"};
    switch (part) {
      case 0: block(r, c, sub); break;
      case 1: block(r, c, sub); if (hasR) block(r + half, c, sub); break;
      case 2: block(r, c, sub); if (hasC) block(r, c + half, sub); break;
      case 3: for (int i = 0; i < 4; i++) partition(r + (i >> 1) * half, c + (i & 1) * half, sub); break;
      case 4: block(r, c, split); block(r, c + half, split); block(r + half, c, sub); break;
      case 5: block(r, c, sub); block(r + half, c, split); block(r + half, c + half, split); break;
      case 6: block(r, c, split); block(r + half, c, split); block(r, c + half, sub); break;
      case 7: block(r, c, sub); block(r, c + half, split); block(r + half, c + half, split); break;
      case 8: for (int i = 0; i < 4; i++) if (i < 3 || r + q * 3 < rows_) block(r + q * i, c, sub); break;
      default: for (int i = 0; i < 4; i++) if (i < 3 || c + q * 3 < cols_) block(r, c + q * i, sub);
    }
  }

  // ---- One block
  void block(int r, int c, int size) {
    Block* n = k_.arena.make<Block>();
    *last_ = n; last_ = &n->next;
    b_ = n; Block& b = *n;
    b.row = r; b.col = c; b.size = size;
    w4_ = kW4[size]; h4_ = kH4[size];
    b.chroma = !h_.mono && !(h_.subY && h4_ == 1 && !(r & 1)) && !(h_.subX && w4_ == 1 && !(c & 1));
    if (b.chroma && kSubsampled[size][h_.subX][h_.subY] == 22) throw Bad{"block shape"};
    b.up = inside(r - 1, c); b.left = inside(r, c - 1);
    a_ = b.up ? at(r - 1, c) : nullptr; l_ = b.left ? at(r, c - 1) : nullptr;
    if (b.chroma) { b.upC = h_.subY && h4_ == 1 ? inside(r - 2, c) : b.up; b.leftC = h_.subX && w4_ == 1 ? inside(r, c - 2) : b.left; }
    b.compIdx = 1; b.compType = AVERAGE;
    h_.intra() ? intraFrame() : interFrame();
    if (b.palY || b.palUv) paletteMap();
    txSizes();
    if (b.skip) {
      for (int p = 0; p < (b.chroma ? 3 : 1); p++) {
        const int sx = h_.sx(p), sy = h_.sy(p), x0 = c >> sx, y0 = (r & 31) >> sy;
        for (int k = 0; k < 2; k++) { std::fill_n(aboveCtx(p, k) + x0, ((c + w4_ + sx) >> sx) - x0, 0); std::fill_n(left_[p][k] + y0, (((r & 31) + h4_ + sy) >> sy) - y0, 0); }
      }
    }
    memcpy(b.lf, lf_, 4);
    b.qidx = h_.qindex(b.seg, h_.deltaQ ? q_ : h_.qp);
    const int y1 = std::min(rows_, r + h4_), x1 = std::min(cols_, c + w4_);
    for (int y = r; y < y1; y++) { std::fill(k_.grid.begin() + (size_t)y * stride_ + c, k_.grid.begin() + (size_t)y * stride_ + x1, n); memset(&pic_.segs[(size_t)y * stride_ + c], b.seg, x1 - c); }
    residual();
  }

  int readSegment(bool skip) {
    const Block& b = *b_;
    auto seg = [&](int y, int x) { return (int)pic_.segs[(size_t)y * stride_ + x]; };
    const int ul = b.up && b.left ? seg(b.row - 1, b.col - 1) : -1, u = b.up ? seg(b.row - 1, b.col) : -1, l = b.left ? seg(b.row, b.col - 1) : -1;
    const int pred = u == -1 ? (l == -1 ? 0 : l) : l == -1 ? u : ul == u ? u : l;
    if (skip) return pred;
    const int ctx = ul < 0 ? 0 : ul == u && ul == l ? 2 : ul == u || ul == l || u == l ? 1 : 0;
    return clip3(0, h_.lastSeg, negDeinterleave(s_.get(cdf_->segmentId[ctx]), pred, h_.lastSeg + 1));
  }
  bool feature(int f) const { return h_.segOn && h_.segHas[b_->seg][f]; }
  void readSkip() {
    if (h_.segPreSkip && feature(S_SKIP)) { b_->skip = true; return; }
    b_->skip = s_.get(cdf_->skip[(a_ && a_->skip) + (l_ && l_->skip)]);
  }
  void cdefAndDeltas() {
    Block& b = *b_;
    if (!b.skip && !h_.codedLossless && h_.cdefOn && !h_.intrabc) {
      const int y = b.row >> 4, x = b.col >> 4;
      int8_t* d = &k_.cdef[(size_t)y * k_.cdefStride + x];
      if (*d == -1) {
        const int v = s_.lit(h_.cdefBits);
        for (int j = 0; j < h4_; j += 16) for (int i = 0; i < w4_; i += 16) if (x + (i >> 4) < k_.cdefStride) d[(j >> 4) * k_.cdefStride + (i >> 4)] = v;
        *d = v;
      }
    }
    const bool whole = b.size == (h_.sb128 ? B128x128 : B64x64) && b.skip;
    if (!whole && deltas_) {
      auto delta = [&](uint16_t* p) {
        int v = s_.get(p, 4);
        if (v == 3) { const int n = s_.lit(3) + 1; v = s_.lit(n) + (1 << n) + 1; }
        return v && s_.bit() ? -v : v;
      };
      const int d = delta(cdf_->deltaQ);
      if (d) q_ = clip3(1, 255, q_ + d * (1 << h_.deltaQRes));
      if (h_.deltaLf) for (int i = 0; i < (h_.deltaLfMulti ? (h_.mono ? 2 : 4) : 1); i++) lf_[i] = clip3(-63, 63, lf_[i] + delta(h_.deltaLfMulti ? cdf_->deltaLfMulti[i] : cdf_->deltaLf) * (1 << h_.deltaLfRes));
    }
    deltas_ = false;
  }

  void intraFrame() {
    Block& b = *b_;
    if (h_.segPreSkip) b.seg = h_.segOn ? readSegment(false) : 0;
    readSkip();
    if (!h_.segPreSkip) b.seg = h_.segOn ? readSegment(b.skip) : 0;
    b.lossless = h_.lossless[b.seg];
    cdefAndDeltas();
    b.ref[0] = 0; b.ref[1] = -1;
    if (h_.intrabc && s_.get(cdf_->intrabc)) {
      b.inter = b.copy = true; b.filter[0] = b.filter[1] = 3;
      findMvs(false);
      Mv p = stack_[0].mv[0];
      if (!p.x && !p.y) p = stack_[1].mv[0];
      if (!p.x && !p.y) { if (b.row - sb_ < row0_) p.x = -(sb_ * 4 + 256) * 8; else p.y = -(sb_ * 4 * 8); }
      b.mv[0] = readMv(p, 1);
      return;
    }
    static const uint8_t m[13] = {0, 1, 2, 3, 4, 4, 4, 4, 3, 0, 1, 2, 0};
    // Copied blocks count as flat ones.
    b.mode = s_.get(cdf_->intraFrameYMode[a_ ? m[a_->mode] : 0][l_ ? m[l_->mode] : 0]);
    intraRest();
  }
  void intraRest() {
    Block& b = *b_;
    if (b.size >= B8x8 && directional(b.mode)) b.angle[0] = s_.get(cdf_->angleDelta[b.mode - V]) - 3;
    if (b.chroma) {
      const bool cfl = b.lossless ? kSubsampled[b.size][h_.subX][h_.subY] == B4x4 : std::max(w4_, h4_) <= 8;
      b.uvMode = cfl ? s_.get(cdf_->uvModeCflAllowed[b.mode]) : s_.get(cdf_->uvModeCflNotAllowed[b.mode]);
      if (b.uvMode == CFL) {
        const int s = s_.get(cdf_->cflSign), u = (s + 1) / 3, v = (s + 1) % 3;
        if (u) { const int a = 1 + s_.get(cdf_->cflAlpha[(u - 1) * 3 + v]); b.cfl[0] = u == 1 ? -a : a; }
        if (v) { const int a = 1 + s_.get(cdf_->cflAlpha[(v - 1) * 3 + u]); b.cfl[1] = v == 1 ? -a : a; }
      }
      if (b.size >= B8x8 && directional(b.uvMode)) b.angle[1] = s_.get(cdf_->angleDelta[b.uvMode - V]) - 3;
    }
    if (b.size >= B8x8 && w4_ <= 16 && h4_ <= 16 && h_.screen) palette();
    if (h_.filterIntra && b.mode == DC && !b.palY && std::max(w4_, h4_) <= 8 && s_.get(cdf_->filterIntra[b.size])) b.filterIntra = 1 + s_.get(cdf_->filterIntraMode);
  }

  // ---- Few-colour blocks
  void palette() {
    Block& b = *b_;
    const int ctx = kLogW4[b.size] + kLogH4[b.size] - 2, bd = h_.depth, top = (1 << bd) - 1;
    auto ensure = [&] { if (!b.pal) b.pal = k_.arena.make<Palette>(); };
    auto cache = [&](int p, uint16_t* out) {
      const Palette *A = (b.row & 15) && a_ && (p ? a_->palUv : a_->palY) ? a_->pal : nullptr, *L = l_ && (p ? l_->palUv : l_->palY) ? l_->pal : nullptr;
      const int an = A ? (p ? a_->palUv : a_->palY) : 0, ln = L ? (p ? l_->palUv : l_->palY) : 0;
      int i = 0, j = 0, n = 0;
      while (i < an || j < ln) {
        const int v = j >= ln || (i < an && A->c[p][i] <= L->c[p][j]) ? A->c[p][i++] : L->c[p][j++];
        if (!n || out[n - 1] != v) out[n++] = v;
      }
      return n;
    };
    auto colours = [&](int p, int count) {
      uint16_t seen[16], *o = b.pal->c[p];
      const int n = cache(p, seen);
      int k = 0;
      for (int i = 0; i < n && k < count; i++) if (s_.bit()) o[k++] = seen[i];
      if (k < count) {
        o[k++] = s_.lit(bd);
        int bits = k < count ? bd - 3 + s_.lit(2) : 0;
        while (k < count) {
          const int d = s_.lit(bits) + (p == 0);
          o[k] = std::min(top, o[k - 1] + d);
          const int range = (1 << bd) - o[k] - (p == 0);
          bits = std::min(bits, range > 1 ? msb(range - 1) + 1 : 0);
          k++;
        }
      }
      std::sort(o, o + count);
    };
    if (b.mode == DC && s_.get(cdf_->paletteYMode[ctx][(a_ && a_->palY) + (l_ && l_->palY)])) { ensure(); b.palY = 2 + s_.get(cdf_->paletteYSize[ctx]); colours(0, b.palY); }
    if (b.chroma && b.uvMode == DC && s_.get(cdf_->paletteUvMode[b.palY > 0])) {
      ensure(); b.palUv = 2 + s_.get(cdf_->paletteUvSize[ctx]); colours(1, b.palUv);
      uint16_t* v = b.pal->c[2];
      if (s_.bit()) {
        const int bits = bd - 4 + s_.lit(2);
        v[0] = s_.lit(bd);
        for (int i = 1; i < b.palUv; i++) {
          int d = s_.lit(bits);
          if (d && s_.bit()) d = -d;
          d += v[i - 1];
          if (d < 0) d += top + 1;
          if (d > top) d -= top + 1;
          v[i] = clip3(0, top, d);
        }
      } else for (int i = 0; i < b.palUv; i++) v[i] = s_.lit(bd);
    }
  }
  void paletteMap() {
    Block& b = *b_;
    for (int p = 0; p < 2; p++) {
      const int n = p ? b.palUv : b.palY;
      if (!n) continue;
      int w = w4_ * 4, h = h4_ * 4, sw = std::min(w, (cols_ - b.col) * 4), sh = std::min(h, (rows_ - b.row) * 4);
      if (p) { w >>= h_.subX; h >>= h_.subY; sw >>= h_.subX; sh >>= h_.subY; if (w < 4) { w += 2; sw += 2; } if (h < 4) { h += 2; sh += 2; } }
      uint8_t* m = k_.arena.bytes((size_t)w * h);
      b.map[p] = m;
      m[0] = s_.uniform(n);
      auto& probs = p ? cdf_->paletteUvColor[n - 2] : cdf_->paletteYColor[n - 2];
      for (int i = 1; i < sh + sw - 1; i++) for (int j = std::min(i, sw - 1); j >= std::max(0, i - sh + 1); j--) {
        const uint8_t* q = m + (i - j) * w + j;
        uint8_t score[8] = {}, order[8] = {0, 1, 2, 3, 4, 5, 6, 7};
        if (j) score[q[-1]] += 2;
        if (j && i > j) score[q[-w - 1]] += 1;
        if (i > j) score[q[-w]] += 2;
        for (int a = 0; a < 3; a++) {
          int best = a;
          for (int e = a + 1; e < n; e++) if (score[e] > score[best]) best = e;
          if (best != a) { const uint8_t sc = score[best], o = order[best]; for (int e = best; e > a; e--) { score[e] = score[e - 1]; order[e] = order[e - 1]; } score[a] = sc; order[a] = o; }
        }
        const int ctx = kPalCtx[score[0] + score[1] * 2 + score[2] * 2];
        m[(i - j) * w + j] = order[s_.get(probs[ctx < 0 ? 0 : ctx], n)];
      }
      for (int y = 0; y < sh; y++) memset(m + y * w + sw, m[y * w + sw - 1], w - sw);
      for (int y = sh; y < h; y++) memcpy(m + y * w, m + (sh - 1) * w, w);
    }
  }

  // ---- Transform sizes
  int aboveTx(int r, int c) const { if (r == b_->row) { if (!a_) return 64; const Block* q = at(r - 1, c); if (q->skip && q->inter) return kW4[q->size] * 4; } return kTxW[txMap_[(size_t)(r - 1) * stride_ + c]]; }
  int leftTx(int r, int c) const { if (c == b_->col) { if (!l_) return 64; const Block* q = at(r, c - 1); if (q->skip && q->inter) return kH4[q->size] * 4; } return kTxH[txMap_[(size_t)r * stride_ + c - 1]]; }
  void setTx(int r, int c, int w, int h, int t) { const int x1 = std::min(stride_, c + w), y1 = std::min(rows_, r + h); for (int y = r; y < y1; y++) memset(&txMap_[(size_t)y * stride_ + c], t, x1 - c); }
  void txSizes() {
    Block& b = *b_;
    const int most = kMaxTx[b.size];
    if (h_.txSelect && b.size > B4x4 && b.inter && !b.skip && !b.lossless) {
      const int w = kTxW[most] >> 2, h = kTxH[most] >> 2;
      for (int y = b.row; y < b.row + h4_; y += h) for (int x = b.col; x < b.col + w4_; x += w) varTx(y, x, most, 0);
      return;
    }
    b.tx = b.lossless ? 0 : most;
    if (!b.lossless && b.size > B4x4 && (!b.skip || !b.inter) && h_.txSelect) {
      const int W = kTxW[most], H = kTxH[most], d = kTxDepth[b.size];
      const int aw = !a_ ? 0 : a_->inter ? kW4[a_->size] * 4 : aboveTx(b.row, b.col), lh = !l_ ? 0 : l_->inter ? kH4[l_->size] * 4 : leftTx(b.row, b.col), ctx = (aw >= W) + (lh >= H);
      const int n = d == 4 ? s_.get(cdf_->tx64x64[ctx]) : d == 3 ? s_.get(cdf_->tx32x32[ctx]) : d == 2 ? s_.get(cdf_->tx16x16[ctx]) : s_.get(cdf_->tx8x8[ctx]);
      for (int i = 0; i < n; i++) b.tx = kSplitTx[b.tx];
    }
    setTx(b.row, b.col, w4_, h4_, b.tx);
  }
  void varTx(int r, int c, int t, int depth) {
    if (r >= rows_ || c >= cols_) return;
    bool split = false;
    if (t && depth < 2) {
      const int size = std::min(16, std::max(w4_, h4_)), most = msb(size);  // as a square transform
      const int ctx = (kTxSqrUp[t] != most) * 3 + (4 - most) * 6 + (aboveTx(r, c) < kTxW[t]) + (leftTx(r, c) < kTxH[t]);
      split = s_.get(cdf_->txfmSplit[ctx]);
    }
    const int w = kTxW[t] >> 2, h = kTxH[t] >> 2;
    if (split) { const int q = kSplitTx[t], sw = kTxW[q] >> 2, sh = kTxH[q] >> 2; for (int y = 0; y < h; y += sh) for (int x = 0; x < w; x += sw) varTx(r + y, c + x, q, depth + 1); }
    else { setTx(r, c, w, h, t); b_->tx = t; }
  }

#include "av1_motion.inc"
#include "av1_coef.inc"

  const Header& h_; Pic& pic_; Work& k_;
  const Pic* ref_[7];
  const uint8_t* before_;
  std::unique_ptr<Cdfs> cdf_;
  Symbols s_;
  int cols_, rows_, sb_, stride_, row0_ = 0, row1_ = 0, col0_ = 0, col1_ = 0, w4_ = 0, h4_ = 0, q_ = 0;
  int8_t lf_[4], refXqd_[3][2]; int8_t refWiener_[3][2][3];
  bool deltas_ = false;
  Block *b_ = nullptr, **last_ = nullptr;
  const Block *a_ = nullptr, *l_ = nullptr;
  std::vector<uint8_t> above_, aboveSeg_, txMap_;
  uint8_t* aboveCtx(int p, int k) { return above_.data() + (size_t)(p * 2 + k) * (stride_ + 32); }  // k: 0 level, 1 sign
  uint8_t left_[3][2][64], leftSeg_[64], done_[3][36][36], types_[32][32];
  std::vector<Trail> field_;
};
