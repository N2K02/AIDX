// Block records -> pixels (included by av1.cpp).

struct Masks {  // wedge shapes for blending two predictions
  std::vector<uint8_t> mem; uint32_t at[22] = {};
  const uint8_t* get(int size, int sign, int index) const { return &mem[at[size] + (size_t)(sign * 16 + index) * kW4[size] * kH4[size] * 16]; }
  Masks() {
    static uint8_t m[6][64][64];
    for (int j = 0; j < 64; j++) for (int i = 0, shift = 16; i < 64; i += 2) {
      m[3][i][j] = kWedgeEven[clip3(0, 63, j - shift)]; shift--;
      m[3][i + 1][j] = kWedgeOdd[clip3(0, 63, j - shift)];
      m[1][i][j] = m[1][i + 1][j] = kWedgeVert[j];
    }
    for (int i = 0; i < 64; i++) for (int j = 0; j < 64; j++) { const int v = m[3][i][j]; m[2][j][i] = v; m[4][i][63 - j] = m[5][63 - j][i] = 64 - v; m[0][j][i] = m[1][i][j]; }
    for (int s = 0; s < 22; s++) if (kWedgeBits[s]) {
      const int w = kW4[s] * 4, h = kH4[s] * 4, shape = h > w ? 0 : h < w ? 1 : 2;
      at[s] = (uint32_t)mem.size(); mem.resize(mem.size() + (size_t)32 * w * h);
      for (int k = 0; k < 16; k++) {
        const uint8_t* c = kWedgeBook[shape][k]; const int x = 32 - ((c[1] * w) >> 3), y = 32 - ((c[2] * h) >> 3);
        int sum = 0;
        for (int i = 0; i < w; i++) sum += m[c[0]][y][x + i];
        for (int i = 1; i < h; i++) sum += m[c[0]][y + i][x];
        const int flip = (sum + (w + h - 1) / 2) / (w + h - 1) < 32;
        for (int i = 0; i < h; i++) for (int j = 0; j < w; j++) { const int v = m[c[0]][y + i][x + j]; mem[at[s] + (size_t)(flip * 16 + k) * w * h + i * w + j] = v; mem[at[s] + (size_t)(!flip * 16 + k) * w * h + i * w + j] = 64 - v; }
      }
    }
  }
};
const Masks& masks() { static const Masks m; return m; }


template <class P>
class Drawer {
 public:
  Drawer(const Header& h, const Work& k, const View& out, const RefView* refs) : h_(h), k_(k), out_(out), refs_(refs), bd_(h.depth), top_((1 << h.depth) - 1) {}

  void area(int x, int y) { for (const Block* b = k_.first[(size_t)y * k_.sbCols + x]; b; b = b->next) block(*b); }

 private:
  P* plane(int c) const { return (P*)out_.p[c]; }
  const Block* at(int r, int c) const { return k_.grid[(size_t)r * k_.stride + c]; }
  int clip(int v) const { return v < 0 ? 0 : v > top_ ? top_ : v; }

  void block(const Block& b) {
    lumaW_ = lumaH_ = 0;
    if (b.inter) inter(b);
    for (uint32_t i = 0; i < b.countTx; i++) {
      const Tx& t = k_.tx[b.firstTx + i];
      const int p = t.plane, sx = h_.sx(p), sy = h_.sy(p), st = out_.stride[p], x = t.x * 4, y = t.y * 4, w = kTxW[t.size], h = kTxH[t.size];
      P* d = plane(p) + (size_t)y * st + x;
      if (!b.inter) {
        const int bx = b.col >> sx, by = b.row >> sy;
        if (p ? b.palUv : b.palY) {
          const int bw = std::max(4, kW4[b.size] * 4 >> sx);
          const uint8_t* m = b.map[p > 0] + (size_t)(y - by * 4) * bw + x - bx * 4; const uint16_t* c = b.pal->c[p];
          for (int j = 0; j < h; j++) for (int i2 = 0; i2 < w; i2++) d[j * st + i2] = c[m[j * bw + i2]];
        } else {
          const bool cfl = p && b.uvMode == CFL;
          intra(b, p, x, y, w, h, (p ? b.leftC : b.left) || t.x > bx, (p ? b.upC : b.up) || t.y > by, t.corner & 1, t.corner >> 1 & 1, p ? (cfl ? (int)DC : (int)b.uvMode) : b.mode, !p && b.filterIntra);
          if (cfl) fromLuma(b, d, st, x, y, w, h, b.cfl[p - 1]);
        }
        if (!p) { lumaW_ = x + w; lumaH_ = y + h; }
      }
      if (t.count) add(b, t, d, st);
    }
  }

  // ---- Intra prediction
  static bool smoothMode(int m) { return m >= SMOOTH && m <= SMOOTH_H; }
  bool smoothNear(const Block& b, int p) const {
    auto is = [&](int r, int c) { const Block* n = at(r, c); return n && (p ? n->ref[0] <= 0 && smoothMode(n->uvMode) : smoothMode(n->mode)); };
    if (p ? b.upC : b.up) { int r = b.row - 1, c = b.col; if (p) { if (h_.subX && !(c & 1)) c++; if (h_.subY && (b.row & 1)) r--; } if (is(r, c)) return true; }
    if (p ? b.leftC : b.left) { int r = b.row, c = b.col - 1; if (p) { if (h_.subX && (b.col & 1)) c--; if (h_.subY && !(r & 1)) r++; } if (is(r, c)) return true; }
    return false;
  }
  static int strength(int wh, bool type, int d) {
    d = abs(d);
    if (!type) return wh <= 8 ? d >= 56 : wh <= 16 ? d >= 40 : wh <= 24 ? (d >= 32 ? 3 : d >= 16 ? 2 : d >= 8) : wh <= 32 ? (d >= 32 ? 3 : d >= 4 ? 2 : 1) : 3;
    return wh <= 8 ? (d >= 64 ? 2 : d >= 40) : wh <= 16 ? (d >= 48 ? 2 : d >= 20) : wh <= 24 ? (d >= 4 ? 3 : 0) : 3;
  }
  static void soften(P* e, int n, int s) {  // e[-1] is the corner
    if (!s) return;
    static const uint8_t k[3][5] = {{0, 4, 8, 4, 0}, {0, 5, 6, 5, 0}, {2, 4, 4, 4, 2}};
    P c[140]; memcpy(c, e - 1, n * sizeof(P));
    for (int i = 1; i < n; i++) { int v = 8; for (int j = 0; j < 5; j++) v += k[s - 1][j] * c[clip3(0, n - 1, i - 2 + j)]; e[i - 1] = v >> 4; }
  }
  void finer(P* e, int n) const {
    P d[24]; d[0] = e[-1]; memcpy(d + 1, e - 1, (n + 1) * sizeof(P)); d[n + 2] = e[n - 1];
    e[-2] = d[0];
    for (int i = 0; i < n; i++) { e[2 * i - 1] = clip((9 * (d[i + 1] + d[i + 2]) - d[i] - d[i + 3] + 8) >> 4); e[2 * i] = d[i + 2]; }
  }
  void intra(const Block& b, int p, int x, int y, int w, int h, bool left, bool up, bool upRight, bool downLeft, int mode, bool filtered) {
    const int st = out_.stride[p], s = p > 0, maxX = (h_.miCols * 4 >> h_.sx(p)) - 1, maxY = (h_.miRows * 4 >> h_.sy(p)) - 1, n = w + h, mid = 1 << (bd_ - 1);
    P* d = plane(p) + (size_t)y * st + x;
    P am[288], lm[288]; P *a = am + 16, *l = lm + 16;
    if (up) {
      const int have = std::min(maxX - x + 1, std::min(n, upRight ? 2 * w : w));
      memcpy(a, d - st, have * sizeof(P)); std::fill(a + have, a + n, a[have - 1]);
    } else std::fill(a, a + n, (P)(left ? d[-1] : mid - 1));
    if (left) {
      const int have = std::min(maxY - y + 1, std::min(n, downLeft ? 2 * h : h));
      for (int i = 0; i < have; i++) l[i] = d[(ptrdiff_t)i * st - 1];
      std::fill(l + have, l + n, l[have - 1]);
    } else std::fill(l, l + n, (P)(up ? d[-st] : mid + 1));
    a[-1] = l[-1] = up && left ? d[-st - 1] : up ? d[-st] : left ? d[-1] : mid;
    if (filtered) { recursive(d, st, w, h, a, l, b.filterIntra - 1); return; }
    if (directional(mode)) { angled(b, p, d, st, x, y, w, h, left, up, kAngle[mode] + b.angle[s] * 3, a, l, maxX, maxY); return; }
    if (mode == DC) {
      int v = 0;
      if (up) for (int i = 0; i < w; i++) v += a[i];
      if (left) for (int i = 0; i < h; i++) v += l[i];
      v = up && left ? (v + (n >> 1)) / n : up ? (v + (w >> 1)) / w : left ? (v + (h >> 1)) / h : mid;
      for (int j = 0; j < h; j++) std::fill_n(d + (ptrdiff_t)j * st, w, (P)v);
    } else if (mode == PAETH) {
      const int c = a[-1];
      for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) {
        const int base = a[i] + l[j] - c, pl = abs(base - l[j]), pt = abs(base - a[i]), pc = abs(base - c);
        d[j * st + i] = pl <= pt && pl <= pc ? l[j] : pt <= pc ? a[i] : c;
      }
    } else {
      const uint8_t* const k[5] = {kSmooth4, kSmooth8, kSmooth16, kSmooth32, kSmooth64};
      const uint8_t *wx = k[msb(w) - 2], *wy = k[msb(h) - 2];
      const int r = a[w - 1], q = l[h - 1];
      for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) {
        const int v = wy[j] * a[i] + (256 - wy[j]) * q, u = wx[i] * l[j] + (256 - wx[i]) * r;
        d[j * st + i] = mode == SMOOTH ? (u + v + 256) >> 9 : ((mode == SMOOTH_V ? v : u) + 128) >> 8;
      }
    }
  }
  void recursive(P* d, int st, int w, int h, const P* a, const P* l, int mode) const {
    for (int y = 0; y < h; y += 2) for (int x = 0; x < w; x += 4) {
      P* o = d + (ptrdiff_t)y * st + x;
      int p[7];
      for (int i = 0; i < 5; i++) p[i] = !y ? a[x + i - 1] : !x && !i ? l[y - 1] : o[i - 1 - st];
      for (int i = 5; i < 7; i++) p[i] = !x ? l[y + i - 5] : o[(i - 5) * st - 1];
      for (int i = 0; i < 8; i++) { int v = 0; for (int j = 0; j < 7; j++) v += kFilterIntra[mode][i][j] * p[j]; o[(i >> 2) * st + (i & 3)] = clip(v < 0 ? -((-v + 8) >> 4) : (v + 8) >> 4); }
    }
  }
  void angled(const Block& b, int p, P* d, int st, int x, int y, int w, int h, bool left, bool up, int angle, P* a, P* l, int maxX, int maxY) {
    int ua = 0, ul = 0;
    if (h_.edgeFilter) {
      const bool type = angle != 90 && angle != 180 ? smoothNear(b, p) : false;
      if (angle != 90 && angle != 180) {
        if (angle > 90 && angle < 180 && w + h >= 24) a[-1] = l[-1] = (l[0] * 5 + a[-1] * 6 + a[0] * 5 + 8) >> 4;
        if (up) soften(a, std::min(w, maxX - x + 1) + (angle < 90 ? h : 0) + 1, strength(w + h, type, angle - 90));
        if (left) soften(l, std::min(h, maxY - y + 1) + (angle > 180 ? w : 0) + 1, strength(w + h, type, angle - 180));
      }
      auto fine = [&](int q) { q = abs(q); return q > 0 && q < 40 && w + h <= (type ? 8 : 16); };
      if ((ua = fine(angle - 90))) finer(a, w + (angle < 90 ? h : 0));
      if ((ul = fine(angle - 180))) finer(l, h + (angle > 180 ? w : 0));
    }
    if (angle < 90) {
      const int dx = kDerivative[angle], most = (w + h - 1) << ua;
      for (int i = 0; i < h; i++) {
        const int idx = (i + 1) * dx, f = ((idx << ua) >> 1) & 31; int q = idx >> (6 - ua);
        P* o = d + (ptrdiff_t)i * st;
        for (int j = 0; j < w; j++, q += 1 << ua) o[j] = q < most ? (a[q] * (32 - f) + a[q + 1] * f + 16) >> 5 : a[most];
      }
    } else if (angle > 90 && angle < 180) {
      const int dx = kDerivative[180 - angle], dy = kDerivative[angle - 90];
      for (int i = 0; i < h; i++) for (int j = 0; j < w; j++) {
        int idx = j * 64 - (i + 1) * dx, q = idx >> (6 - ua); const P* e = a; int u = ua;
        if (q < -(1 << ua)) { idx = i * 64 - (j + 1) * dy; q = idx >> (6 - ul); e = l; u = ul; }
        const int f = ((idx * (1 << u)) >> 1) & 31;
        d[(ptrdiff_t)i * st + j] = (e[q] * (32 - f) + e[q + 1] * f + 16) >> 5;
      }
    } else if (angle > 180) {
      const int dy = kDerivative[270 - angle];
      for (int j = 0; j < w; j++) {
        const int idx = (j + 1) * dy, f = ((idx << ul) >> 1) & 31; int q = idx >> (6 - ul);
        for (int i = 0; i < h; i++, q += 1 << ul) d[(ptrdiff_t)i * st + j] = (l[q] * (32 - f) + l[q + 1] * f + 16) >> 5;
      }
    } else if (angle == 90) for (int i = 0; i < h; i++) memcpy(d + (ptrdiff_t)i * st, a, w * sizeof(P));
    else for (int i = 0; i < h; i++) std::fill_n(d + (ptrdiff_t)i * st, w, l[i]);
  }
  void fromLuma(const Block&, P* d, int st, int x, int y, int w, int h, int alpha) const {
    int16_t v[32 * 32]; int sum = 0;
    const int ls = out_.stride[0];
    const int sx = h_.subX, sy = h_.subY;
    for (int j = 0; j < h; j++) {
      const P* q = plane(0) + (size_t)std::min((y + j) << sy, lumaH_ - (1 << sy)) * ls;
      if (sx && sy) for (int i = 0; i < w; i++) { const int c = std::min((x + i) * 2, lumaW_ - 2); sum += v[j * w + i] = (q[c] + q[c + 1] + q[c + ls] + q[c + ls + 1]) * 2; }
      else for (int i = 0; i < w; i++) { const int c = std::min((x + i) << sx, lumaW_ - (1 << sx)); sum += v[j * w + i] = (sx ? q[c] + q[c + 1] : q[c]) << (3 - sx); }
    }
    const int sh = msb(w) + msb(h), mean = (sum + (1 << (sh - 1))) >> sh;
    for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) { const int c = alpha * (v[j * w + i] - mean); P& o = d[(ptrdiff_t)j * st + i]; o = clip(o + (c < 0 ? -((-c + 32) >> 6) : (c + 32) >> 6)); }
  }

  // ---- Residual
  void add(const Block& b, const Tx& t, P* d, int st) {
    const int w = kTxW[t.size], h = kTxH[t.size], lw = kTxLogW[t.size], lh = kTxLogH[t.size], tw = std::min(w, 32), ltw = std::min(lw, 5), p = t.plane;
    static const uint8_t shifts[19] = {0, 1, 2, 2, 2, 0, 0, 1, 1, 1, 1, 1, 1, 1, 1, 2, 2, 2, 2}, denom[19] = {0, 0, 0, 1, 2, 0, 0, 0, 0, 1, 1, 2, 2, 0, 0, 0, 0, 1, 1};
    const int qi = (bd_ - 8) >> 1, dc = kDcQ[qi][clip3(0, 255, b.qidx + h_.dq[p][0])], ac = kAcQ[qi][clip3(0, 255, b.qidx + h_.dq[p][1])];
    const uint8_t* qm = h_.qmOn && t.type < 9 && !b.lossless && h_.qm[p] < 15 ? kQm[h_.qm[p]][p > 0] + kQmOffset[t.size] : nullptr;
    const int lim = 1 << (7 + bd_), rowS = shifts[t.size], colMax = 1 << (std::max(bd_ + 6, 16) - 1);
    const int32_t* c = &k_.coef[t.at];
    auto value = [&](int32_t e, int* pos) {
      *pos = e & 1023;
      int64_t q = *pos ? ac : dc;
      if (qm) q = (q * qm[*pos] + 16) >> 5;
      const int64_t v = (e >> 10) * q, m = ((v < 0 ? -v : v) & 0xFFFFFF) >> denom[t.size];
      return (int)std::max<int64_t>(-lim, std::min<int64_t>(lim - 1, v < 0 ? -m : m));
    };
    const bool rect = abs(lw - lh) == 1;
    auto r12 = [](int v, int k) { return (v * k + 2048) >> 12; };
    if (b.lossless) { walsh(c, t.count, d, st, value); return; }
    if (t.count == 1 && !(c[0] & 1023) && !t.type) {  // only an average: the whole block moves by one value
      int pos, v = value(c[0], &pos);
      if (rect) v = r12(v, 2896);
      v = r12(v, 2896); v = rowS ? (v + (1 << (rowS - 1))) >> rowS : v;
      v = clip3(-colMax, colMax - 1, v);
      v = (r12(v, 2896) + 8) >> 4;
      for (int j = 0; j < h; j++) { P* o = d + (ptrdiff_t)j * st; for (int i = 0; i < w; i++) { const int q = o[i] + v; o[i] = q < 0 ? 0 : q > top_ ? top_ : q; } }
      return;
    }
    // type: which kind of wave across (rows) and down (columns); flips are done when adding.
    static const uint8_t across[16] = {0, 0, 1, 1, 0, 1, 1, 1, 1, 2, 2, 0, 2, 1, 2, 1}, down[16] = {0, 1, 0, 1, 1, 0, 1, 1, 1, 2, 0, 2, 1, 2, 1, 2};
    const bool flipUD = t.type == 4 || t.type == 6 || t.type == 8 || t.type == 14, flipLR = t.type == 5 || t.type == 6 || t.type == 7 || t.type == 15;
    alignas(32) int32_t in[32 * 32], mid[64 * 64];
    const int th = std::min(h, 32);
    int last = 0;
    memset(in, 0, (size_t)tw * th * 4);
    for (uint32_t i = 0; i < t.count; i++) { int pos; const int v = value(c[i], &pos); in[pos] = v; last = std::max(last, pos >> ltw); }
    L8 v[64];
    Txfm f; f.t = v;
    f.lo = -(1 << (bd_ + 7)); f.hi = -f.lo - 1;
    const int rows = (last + 8) & ~7;
    for (int y = 0; y < rows; y += 8) {
      const int n = std::min(8, th - y);
      for (int x = 0; x < tw; x++) { v[x] = L8{}; for (int i = 0; i < n; i++) v[x][i] = in[(y + i) * tw + x]; }
      for (int x = tw; x < w; x++) v[x] = L8{};
      if (rect) for (int x = 0; x < tw; x++) v[x] = Txfm::r12(v[x] * 2896);
      f.run(across[t.type], lw);
      for (int x = 0; x < w; x++) {
        const L8 q = Txfm::limit(rowS ? (v[x] + (1 << (rowS - 1))) >> rowS : v[x], -colMax, colMax - 1);
        for (int i = 0; i < n; i++) mid[(y + i) * w + x] = q[i];
      }
    }
    f.lo = -colMax; f.hi = colMax - 1;
    const int live = std::min(rows, h);
    for (int x = 0; x < w; x += 8) {
      const int n = std::min(8, w - x);
      for (int y = 0; y < live; y++) { if (n == 8) memcpy(&v[y], &mid[y * w + x], 32); else { v[y] = L8{}; memcpy(&v[y], &mid[y * w + x], 16); } }
      for (int y = live; y < h; y++) v[y] = L8{};
      f.run(down[t.type], lh);
      for (int y = 0; y < h; y++) {
        const L8 q = (v[flipUD ? h - 1 - y : y] + 8) >> 4;
        P* o = d + (ptrdiff_t)y * st;
        if (!flipLR) { o += x; for (int i = 0; i < n; i++) { const int z = o[i] + q[i]; o[i] = z < 0 ? 0 : z > top_ ? top_ : z; } }
        else { o += w - 1 - x; for (int i = 0; i < n; i++) o[-i] = clip(o[-i] + q[i]); }
      }
    }
  }
  template <class F> void walsh(const int32_t* c, uint32_t count, P* d, int st, F value) const {
    int t[16] = {};
    for (uint32_t i = 0; i < count; i++) { int pos; const int v = value(c[i], &pos); t[pos & 15] = v; }
    for (int k = 0; k < 2; k++) for (int i = 0; i < 4; i++) {
      const int s = k ? 4 : 1, o = k ? i : i * 4, sh = k ? 0 : 2;
      int a = t[o] >> sh, q = t[o + s] >> sh, e = t[o + 2 * s] >> sh, b = t[o + 3 * s] >> sh;
      a += q; e -= b;
      const int m = (a - e) >> 1;
      b = m - b; q = m - q; a -= b; e += q;
      t[o] = a; t[o + s] = b; t[o + 2 * s] = q; t[o + 3 * s] = e;
    }
    for (int i = 0; i < 16; i++) { P& o = d[(i >> 2) * st + (i & 3)]; o = clip(o + t[i]); }
  }

#include "av1_inter.inc"

  const Header& h_; const Work& k_; const View out_; const RefView* refs_;
  const int bd_, top_;
  int lumaW_ = 0, lumaH_ = 0;
};
