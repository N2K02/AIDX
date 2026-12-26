// Stage 3: drawing steps -> pixels (included by hevc.cpp).
template <class P>
class Drawer {
 public:
  Drawer(Pic& p, const Pic* before, const Sps& s, Work& w, bool light) : pic_(p), before_(before), s_(s), k_(w), light_(light), planes_(s.cf ? 3 : 1), w4_(s.cw << (s.ctb - 2)) {}

  void picture(Workers& pool) {
    pool.wavefront(s_.cw, s_.ch, [&](int x, int y) { block(x, y); });
    if (light_) return;
    bool filter = false, sao = false;
    for (auto& s : pic_.slices) { filter |= !s.noDeblock; sao |= s.sao[0] || s.sao[1]; }
    if (filter) {
      pool.rows(s_.ch, [&](int y) { edges(y, false); });
      pool.rows(s_.ch, [&](int y) { edges(y, true); });
    }
    if (!sao) return;
    copy_ = std::make_unique<Planes>(s_.cw << s_.ctb, s_.ch << s_.ctb, (int)sizeof(P), s_.sx, s_.sy);
    pool.rows(s_.ch, [&](int y) {
      for (int c = 0; c < planes_; c++) {
        const int h = 1 << (s_.ctb - (c ? s_.sy : 0)), st = pic_.px->stride[c];
        memcpy((P*)copy_->p[c] + (size_t)y * h * st, plane(c) + (size_t)y * h * st, (size_t)h * st * sizeof(P));
      }
    });
    pool.rows(s_.ch, [&](int y) { for (int x = 0; x < s_.cw; x++) for (int c = 0; c < planes_; c++) smooth(x, y, c); });
  }

 private:
  P* plane(int c) const { return (P*)pic_.px->p[c]; }

  void block(int cx, int cy) {
    if (!s_.cf) for (int c = 1; c < 3; c++) {  // black-and-white
      const int n = 1 << (s_.ctb - 1), st = pic_.px->stride[c];
      for (int y = 0; y < n; y++) std::fill_n(plane(c) + (size_t)(cy * n + y) * st + cx * n, n, (P)(1 << (s_.depth - 1)));
    }
    const int rs = cy * s_.cw + cx;
    if (pic_.slice[rs] < 0) {  // never arrived: repeat the previous picture
      const bool copy = before_ && before_->px->mem.size() == pic_.px->mem.size();
      for (int c = 0; c < 3; c++) {
        const int n = 1 << (s_.ctb - (c ? s_.sx : 0)), m = 1 << (s_.ctb - (c ? s_.sy : 0)), st = pic_.px->stride[c];
        P* d = plane(c) + (size_t)cy * m * st + cx * n;
        const P* r = copy ? (const P*)before_->px->p[c] + (size_t)cy * m * st + cx * n : nullptr;
        for (int y = 0; y < m; y++) if (r) memcpy(d + y * st, r + y * st, n * sizeof(P)); else std::fill_n(d + y * st, n, (P)(1 << (s_.depth - 1)));
      }
      return;
    }
    const Slice& sl = pic_.slices[pic_.slice[rs]];
    for (uint32_t i = k_.range[rs].first; i < k_.range[rs].second; i++) {
      const Op& o = k_.ops[i];
      const int st = pic_.px->stride[o.comp], n = 1 << o.lg;
      P* d = plane(o.comp) + (size_t)o.y * st + o.x;
      if (o.kind == Op::kIntra) intra(d, st, n, o.mode, o.have, o.comp && s_.sx ? 2 : 4, !o.comp, !o.comp || s_.cf == 3, s_.strong, s_.depth);
      else if (o.kind == Op::kResidual) {
        int16_t* c = &k_.coef[o.coef];
        alignas(16) int16_t r[32 * 32];
        if (o.flags & kBypass) { add(d, st, c, n, s_.depth); continue; }
        if (o.flags & kSkipTransform) { const int sh = 20 - s_.depth; for (int k = 0; k < 16; k++) r[k] = (c[k] * 128 + (1 << (sh - 1))) >> sh; }
        else if (o.flags & kSine) idst4(c, r, s_.depth);
        else if (o.lg == 2) idct<4>(c, r, o.right, o.low, s_.depth);
        else if (o.lg == 3) idct<8>(c, r, o.right, o.low, s_.depth);
        else if (o.lg == 4) idct<16>(c, r, o.right, o.low, s_.depth);
        else idct<32>(c, r, o.right, o.low, s_.depth);
        add(d, st, r, n, s_.depth);
      } else if (o.kind == Op::kInter) inter(sl, k_.parts[o.coef], o.x, o.y, o.w4 * 4, o.h4 * 4);
      else {
        const int16_t* c = &k_.coef[o.coef];
        for (int p = 0; p < planes_; p++) {
          const int sx = p ? s_.sx : 0, sy = p ? s_.sy : 0, m = n >> sx, t = pic_.px->stride[p];
          P* q = plane(p) + (size_t)(o.y >> sy) * t + (o.x >> sx);
          for (int y = 0; y < n >> sy; y++) for (int x = 0; x < m; x++) q[y * t + x] = *c++;
        }
      }
    }
  }

  void fetch(int16_t* out, const Pic& r, int c, int x, int y, int w, int h, Mv v) {
    const int sx = c ? s_.sx : 0, sy = c ? s_.sy : 0, T = c ? 4 : 8, st = r.px->stride[c], W = s_.w >> sx, H = s_.h >> sy;
    // Colour vectors count in eighths, whatever the size of the plane.
    const int fx = c ? (v.x & ((4 << sx) - 1)) << (1 - sx) : v.x & 3, fy = c ? (v.y & ((4 << sy) - 1)) << (1 - sy) : v.y & 3;
    x = (x >> sx) + (v.x >> (2 + sx)); y = (y >> sy) + (v.y >> (2 + sy)); w >>= sx; h >>= sy;
    const int b = T / 2 - 1;
    const P* s = (const P*)r.px->p[c] + (ptrdiff_t)y * st + x; int ss = st;
    P t[80 * 72];
    if (x < b || y < b || x + w + T / 2 > W || y + h + T / 2 > H) {
      for (int j = 0; j < h + T - 1; j++) {
        const P* q = (const P*)r.px->p[c] + (size_t)clip3(0, H - 1, y - b + j) * st;
        for (int i = 0; i < w + T - 1; i++) t[j * 80 + i] = q[clip3(0, W - 1, x - b + i)];
      }
      s = t + b * 80 + b; ss = 80;
    }
    if (c) sample<4>(out, s, ss, w, h, fx ? kChroma[fx] : nullptr, fy ? kChroma[fy] : nullptr, s_.depth);
    else sample<8>(out, s, ss, w, h, fx ? kLuma[fx] : nullptr, fy ? kLuma[fy] : nullptr, s_.depth);
  }
  void inter(const Slice& sl, const Motion& m, int x, int y, int w, int h) {
    alignas(16) int16_t buf[2][64 * 64];
    const Pic* ref[2] = {};
    for (int l = 0; l < 2; l++) if (m.use >> l & 1) { ref[l] = sl.list[l][m.ref[l]].get(); if (ref[l]->px->mem.size() != pic_.px->mem.size()) return; }
    for (int c = 0; c < planes_; c++) {
      const int sx = c ? s_.sx : 0, sy = c ? s_.sy : 0, st = pic_.px->stride[c];
      P* d = plane(c) + (size_t)(y >> sy) * st + (x >> sx);
      for (int l = 0; l < 2; l++) if (ref[l]) fetch(buf[l], *ref[l], c, x, y, w, h, m.mv[l]);
      const int a = ref[0] ? 0 : 1;
      const int16_t* second = ref[0] && ref[1] ? buf[1] : nullptr;
      if (!sl.weighted) store(d, st, buf[a], second, w >> sx, h >> sy, s_.depth);
      else storeWeighted(d, st, buf[a], second, w >> sx, h >> sy, s_.depth, sl.lgW[c > 0], sl.w[a][m.ref[a]][c], second ? sl.w[1][m.ref[1]][c] : Weight{0, 0});
    }
  }

  // ---- Smoothing of block edges
  int strength(int q, int p, bool transform, const Slice& sq, const Slice& sp) const {
    const Motion &a = pic_.motion[q], &b = pic_.motion[p];
    if (!a.use || !b.use) return 2;
    if (transform && (k_.cbf[q] || k_.cbf[p])) return 1;
    const int na = (a.use == 3) + 1, nb = (b.use == 3) + 1;
    if (na != nb) return 1;
    auto far = [](Mv u, Mv v) { return abs(u.x - v.x) >= 4 || abs(u.y - v.y) >= 4; };
    if (na == 1) {
      const int i = a.use == 1 ? 0 : 1, j = b.use == 1 ? 0 : 1;
      return sq.id[i][a.ref[i]] != sp.id[j][b.ref[j]] || far(a.mv[i], b.mv[j]);
    }
    const int a0 = sq.id[0][a.ref[0]], a1 = sq.id[1][a.ref[1]], b0 = sp.id[0][b.ref[0]], b1 = sp.id[1][b.ref[1]];
    if (!((a0 == b0 && a1 == b1) || (a0 == b1 && a1 == b0))) return 1;
    const bool straight = far(a.mv[0], b.mv[0]) || far(a.mv[1], b.mv[1]), cross = far(a.mv[0], b.mv[1]) || far(a.mv[1], b.mv[0]);
    if (a0 == a1) return straight && cross;
    return a0 == b0 ? straight : cross;
  }
  void edges(int cy, bool flat) {  // flat: horizontal edges
    static const uint8_t kTc[54] = {0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,1,1,1,1,1,1,1,1,1,2,2,2,2,3,3,3,3,4,4,4,5,5,6,6,7,8,9,10,11,13,14,16,18,20,22,24};
    const int n4 = 1 << (s_.ctb - 2), y0 = cy * n4, y1 = std::min(y0 + n4, (s_.h + 3) >> 2), x1 = (s_.w + 3) >> 2, up = 1 << (s_.depth - 8);
    const int st[3] = {pic_.px->stride[0], pic_.px->stride[1], pic_.px->stride[2]};
    auto beta = [](int q) { q = clip3(0, 51, q); return q < 16 ? 0 : q < 29 ? q - 10 : 2 * q - 38; };
    for (int y = y0; y < y1; y += flat ? 2 : 1) for (int x = 0; x < x1; x += flat ? 1 : 2) {
      const int q = y * w4_ + x, e = flat ? k_.edge[q] >> 1 & 5 : k_.edge[q] & 5;
      if (!e || (flat ? !y : !x)) continue;
      const int p = q - (flat ? w4_ : 1), cq = cy * s_.cw + (x >> (s_.ctb - 2)), cp = ((y - flat) >> (s_.ctb - 2)) * s_.cw + ((x - !flat) >> (s_.ctb - 2));
      const int iq = pic_.slice[cq], ip = pic_.slice[cp];
      if (iq < 0 || ip < 0) continue;
      const Slice &sq = pic_.slices[iq], &sp = pic_.slices[ip];
      if (sq.noDeblock) continue;
      if (cq != cp) {
        if (iq != ip && !(iq > ip ? sq : sp).across) continue;
        if (sq.pps->tiles && !sq.pps->acrossTiles && sq.pps->tile[cq] != sq.pps->tile[cp]) continue;
      }
      const int bs = strength(q, p, e & 1, sq, sp);
      if (!bs) continue;
      const int qp = (k_.qp[q] + k_.qp[p] + 1) >> 1;
      const bool kp = k_.keep[p], kq = k_.keep[q];
      const int tc = kTc[clip3(0, 53, qp + 2 * (bs - 1) + sq.tc)] * up;
      edgeLuma(plane(0) + (size_t)y * 4 * st[0] + x * 4, flat ? st[0] : 1, flat ? 1 : st[0], beta(qp + sq.beta) * up, tc, kp, kq, s_.depth);
      // Colour edges lie eight samples of their own plane apart.
      if (bs == 2 && s_.cf && !((flat ? y << (1 - s_.sy) : x << (1 - s_.sx)) & 3)) for (int c = 0; c < 2; c++) {
        const int qc = chromaQp(qp + sq.pps->cqp[c], s_.cf);
        edgeChroma(plane(c + 1) + (size_t)(y * 4 >> s_.sy) * st[1] + (x * 4 >> s_.sx), flat ? st[1] : 1, flat ? 1 : st[1], 4 >> (flat ? s_.sx : s_.sy), kTc[clip3(0, 53, qc + 2 + sq.tc)] * up, kp, kq, s_.depth);
      }
    }
  }

  // ---- Sample adaptive offset
  void smooth(int cx, int cy, int c) {
    const int rs = cy * s_.cw + cx, si = pic_.slice[rs];
    if (si < 0) return;
    const Sao& o = k_.sao[rs];
    if (!o.type[c]) return;
    const int sx = c ? s_.sx : 0, sy = c ? s_.sy : 0, n = 1 << (s_.ctb - sx), nh = 1 << (s_.ctb - sy), st = pic_.px->stride[c], W = s_.w >> sx, H = s_.h >> sy, x0 = cx * n, y0 = cy * nh;
    const int w = std::min(n, W - x0), h = std::min(nh, H - y0), top = (1 << s_.depth) - 1;
    P* d = plane(c) + (size_t)y0 * st + x0;
    const P* r = (const P*)copy_->p[c] + (size_t)y0 * st + x0;
    if (o.type[c] == 1) {
      int16_t t[32] = {};
      for (int i = 0; i < 4; i++) t[(o.band[c] + i) & 31] = o.off[c][i + 1];
      const int s = s_.depth - 5;
      for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) d[y * st + x] = clip3(0, top, r[y * st + x] + t[r[y * st + x] >> s]);
    } else {
      static const int8_t dx[4] = {-1, 0, -1, 1}, dy[4] = {0, -1, -1, -1};
      const int a = dx[o.dir[c]], b = dy[o.dir[c]];
      bool ok[3][3];  // may this block look into its neighbour?
      const Slice& me = pic_.slices[si];
      for (int j = -1; j < 2; j++) for (int i = -1; i < 2; i++) {
        bool v = cx + i >= 0 && cx + i < s_.cw && cy + j >= 0 && cy + j < s_.ch;
        if (v && (i || j)) {
          const int k = rs + j * s_.cw + i, sk = pic_.slice[k];
          if (sk < 0) v = false;
          else if (sk != si && !(sk > si ? pic_.slices[sk] : me).across) v = false;
          else if (me.pps->tiles && !me.pps->acrossTiles && me.pps->tile[k] != me.pps->tile[rs]) v = false;
        }
        ok[j + 1][i + 1] = v;
      }
      static const uint8_t cat[5] = {1, 2, 0, 3, 4};
      const int16_t t[5] = {o.off[c][cat[0]], o.off[c][cat[1]], 0, o.off[c][cat[3]], o.off[c][cat[4]]};
      const ptrdiff_t step = (ptrdiff_t)b * st + a;
      auto inside = [&](int x, int y) {
        if (x0 + x < 0 || y0 + y < 0 || x0 + x >= W || y0 + y >= H) return false;
        return ok[(y < 0 ? -1 : y >= nh) + 1][(x < 0 ? -1 : x >= n) + 1];
      };
      auto run = [&](int y, int from, int to) {
        const P* q = r + y * st; P* z = d + y * st;
        // Written with masks instead of a table, so eight or sixteen samples are done at once.
        const int16_t t0 = t[0], t1 = t[1], t3 = t[3], t4 = t[4], most = top;
        for (int x = from; x < to; x++) {
          const int16_t v = q[x], u = q[x + step], l = q[x - step];
          const int16_t k = (int16_t)((v > u) - (v < u) + (v > l) - (v < l));
          int16_t o = (int16_t)(v + ((k == -2 ? t0 : 0) + (k == -1 ? t1 : 0) + (k == 1 ? t3 : 0) + (k == 2 ? t4 : 0)));
          o = o < 0 ? 0 : o; z[x] = o > most ? most : o;
        }
      };
      for (int y = 0; y < h; y++) {
        const bool rim = y == 0 || y == h - 1;
        for (int x = 0; x < w; x++) {
          if (!rim && x == 1 && w > 2) { run(y, 1, w - 1); x = w - 1; }
          if (inside(x + a, y + b) && inside(x - a, y - b)) run(y, x, x + 1);
        }
      }
    }
    if (s_.pcmNoFilter || me(si).pps->bypass) for (int y = 0; y < h; y++) for (int x = 0; x < w; x++)
      if (k_.keep[(((y0 + y) << sy) >> 2) * w4_ + (((x0 + x) << sx) >> 2)]) d[y * st + x] = r[y * st + x];
  }
  const Slice& me(int i) const { return pic_.slices[i]; }

  Pic& pic_; const Pic* before_; const Sps& s_; Work& k_;
  const bool light_;
  const int planes_;
  const int w4_;
  std::unique_ptr<Planes> copy_;
};
