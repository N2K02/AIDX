// Filters over the finished picture: block edges, ringing, widening, restoration, film grain (included by av1.cpp).

template <class P>
class Finish {
 public:
  Finish(const Header& h, const Work& k) : h_(h), k_(k), up_(h.depth - 8), top_((1 << h.depth) - 1) {
    for (int s = 0; s < 8; s++) for (int r = 0; r < 8; r++) for (int m = 0; m < 2; m++) for (int i = 0; i < 4; i++) level_[s][r][m][i] = strength(s, r, m, i, 0);
  }

  // ---- Block edges
  void edges(const View& v, Workers& pool) {
    for (int pass = 0; pass < 2; pass++) pool.rows((h_.miRows + 15) >> 4, [&](int y) {
      for (int c = 0; c < (h_.mono ? 1 : 3); c++) {
        if (c ? !h_.lfLevel[1 + c] : !h_.lfLevel[0] && !h_.lfLevel[1]) continue;
        for (int r = y * 16; r < std::min(h_.miRows, y * 16 + 16); r += 1 << h_.sy(c)) if (r * 4 < h_.h) edgeRow(v, c, pass, r);
      }
    });
  }

  // ---- Ringing around sharp edges. Writes 64 rows of `to`.
  void ringing(const View& from, const View& to, int y64) {
    static const uint8_t kTurn[2][8] = {{0, 1, 2, 3, 4, 5, 6, 7}, {7, 0, 2, 4, 5, 6, 6, 6}};  // 4:2:2 samples are not square
    const int r1 = std::min(h_.miRows, y64 * 16 + 16);
    for (int c = 0; c < (h_.mono ? 1 : 3); c++) {
      const int s = h_.sy(c), w = h_.miCols * 4 >> h_.sx(c);
      for (int y = y64 * 64 >> s; y < r1 * 4 >> s; y++) memcpy((P*)to.p[c] + (size_t)y * to.stride[c], (const P*)from.p[c] + (size_t)y * from.stride[c], w * sizeof(P));
    }
    for (int r = y64 * 16; r < r1; r += 2) for (int c = 0; c < h_.miCols; c += 2) {
      const int idx = k_.cdef[(size_t)y64 * k_.cdefStride + (c >> 4)];
      if (idx < 0) continue;
      auto skip = [&](int y, int x) { return at(y, x)->skip; };
      if (skip(r, c) && skip(r + 1, c) && skip(r, c + 1) && skip(r + 1, c + 1)) continue;
      const int yp = h_.cdefY[idx] >> 2, ys = h_.cdefY[idx] & 3, cp = h_.cdefUv[idx] >> 2, cs = h_.cdefUv[idx] & 3;
      if (!h_.cdefY[idx] && !h_.cdefUv[idx]) continue;
      int var = 0; const int dir = yp || cp ? direction(from, r, c, &var) : 0;
      if (h_.cdefY[idx]) {
        const int vs = var >> 6 ? std::min(msb(var >> 6), 12) : 0, pri = var ? ((yp << up_) * (4 + vs) + 8) >> 4 : 0;
        ring(from, to, 0, r, c, pri, (ys == 3 ? 4 : ys) << up_, h_.cdefDamping + up_, yp ? dir : 0);
      }
      if (h_.cdefUv[idx] && !h_.mono) for (int p = 1; p < 3; p++) ring(from, to, p, r, c, cp << up_, (cs == 3 ? 4 : cs) << up_, h_.cdefDamping + up_ - 1, cp ? kTurn[h_.subX != h_.subY][dir] : 0);
    }
  }

  // ---- A picture coded narrower than it is shown
  void widen(const View& from, const View& to, int c, int y) const {
    const int s = h_.sx(c), dw = (h_.w + s) >> s, uw = (h_.upW + s) >> s;
    const int step = ((dw << 14) + uw / 2) / uw, err = uw * step - (dw << 14);
    const int first = ((-((uw - dw) << 13) + uw / 2) / uw + 128 - err / 2) & 16383, last = (h_.miCols * 4 >> s) - 1;
    const P* q = (const P*)from.p[c] + (size_t)y * from.stride[c]; P* o = (P*)to.p[c] + (size_t)y * to.stride[c];
    for (int x = 0; x < uw; x++) {
      const int pos = -(1 << 14) + first + x * step, px = pos >> 14; const int16_t* f = kUpscaleFilter[(pos & 16383) >> 8];
      int v = 64;
      for (int k = 0; k < 8; k++) v += f[k] * q[clip3(0, last, px + k - 3)];
      o[x] = clip(v >> 7);
    }
  }

  // ---- Restoration of one 64-row stripe. `plain`: before the ringing filter, `from`: after it.
  int stripes() const { return (h_.h + 8 + 63) >> 6; }
  void restore(const View& plain, const View& from, const View& to, int n) {
    for (int c = 0; c < (h_.mono ? 1 : 3); c++) {
      const int s = h_.sy(c), sx = h_.sx(c), W = (h_.upW + sx) >> sx, H = (h_.h + s) >> s, y0 = std::max(0, (n * 64 - 8) >> s), y1 = std::min(H, ((n + 1) * 64 - 8) >> s);
      if (y0 >= y1) continue;
      const P* f = (const P*)from.p[c]; P* o = (P*)to.p[c];
      for (int y = y0; y < y1; y++) memcpy(o + (size_t)y * to.stride[c], f + (size_t)y * from.stride[c], W * sizeof(P));
      if (!h_.lrType[c]) continue;
      const int size = h_.lrSize[c], rows = k_.lrRows[c], cols = k_.lrCols[c], top = (n * 64 - 8) >> s, bottom = top + (64 >> s) - 1, h = y1 - y0;
      const LrUnit* u = &k_.lr[c][(size_t)std::min(rows - 1, (y0 + (8 >> s)) / size) * cols];
      for (int x = 0; x < W;) {
        const LrUnit& q = u[std::min(cols - 1, x / size)];
        const int end = std::min(W, x / size >= cols - 1 ? W : (x / size + 1) * size), w = std::min(64, end - x);
        if (!q.type) { x = end; continue; }
        // The block with three more samples on every side; beyond the stripe two rows come from the plain picture.
        uint16_t in[70 * 72];
        for (int j = -3; j < h + 3; j++) {
          int y = clip3(0, H - 1, y0 + j); const P* r;
          if (y < top) r = (const P*)plain.p[c] + (size_t)std::max(top - 2, y) * plain.stride[c];
          else if (y > bottom) r = (const P*)plain.p[c] + (size_t)std::min(bottom + 2, y) * plain.stride[c];
          else r = f + (size_t)y * from.stride[c];
          uint16_t* z = in + (j + 3) * 72;
          if (x >= 3 && x + w + 3 <= W) for (int i = 0; i < w + 6; i++) z[i] = r[x - 3 + i];
          else for (int i = 0; i < w + 6; i++) z[i] = r[clip3(0, W - 1, x - 3 + i)];
        }
        P* d = o + (size_t)y0 * to.stride[c] + x;
        if (q.type == 1) wiener(q, in, d, to.stride[c], w, h); else guided(q, in, d, to.stride[c], w, h);
        x += w;
      }
    }
  }

 private:
  const Block* at(int r, int c) const { return k_.grid[(size_t)r * k_.stride + c]; }
  int clip(int v) const { return v < 0 ? 0 : v > top_ ? top_ : v; }

  int strength(int seg, int ref, int mode, int i, int delta) const {
    int l = clip3(0, 63, delta + h_.lfLevel[i]);
    if (h_.segOn && h_.segHas[seg][1 + i]) l = clip3(0, 63, l + h_.segData[seg][1 + i]);
    if (h_.lfDeltas) { const int k = 1 << (l >> 5); l = clip3(0, 63, l + h_.refDelta[ref] * k + (ref ? h_.modeDelta[mode] * k : 0)); }
    return l;
  }
  int level(const Block& b, int i) const {
    const int ref = std::max<int>(0, b.ref[0]), mode = b.mode >= NEAREST && b.mode != GLOBAL && b.mode != GLOBAL_GLOBAL;
    return h_.deltaLf ? strength(b.seg, ref, mode, i, b.lf[h_.deltaLfMulti ? i : 0]) : level_[b.seg][ref][mode][i];
  }
  void edgeRow(const View& v, int c, int pass, int row) {
    const int sx = h_.sx(c), sy = h_.sy(c), st = v.stride[c], mapSt = k_.stride >> sx, i = c ? c + 1 : pass;
    const uint8_t* map = k_.lfTx[c > 0].data() + (size_t)(row >> sy) * mapSt;
    if (pass && !row) return;
    P* line = (P*)v.p[c] + (size_t)(row >> sy) * 4 * st;
    const int my = row | sy;
    for (int col = 0; col < h_.miCols;) {
      if (col * 4 >= h_.w) break;
      const int t = map[col >> sx], tw = kTxW[t] >> 2, th = kTxH[t] >> 2, step = pass ? 1 << sx : tw << sx;
      const int xp = col >> sx, yp = row >> sy;
      if (pass ? (yp & (th - 1)) != 0 : !col || (xp & (tw - 1)) != 0) { col += pass ? step : 1 << sx; continue; }
      const int mx = col | sx;
      const Block& b = *at(my, mx);
      const int pr = pass ? my - (1 << sy) : my, pc = pass ? mx : mx - (1 << sx);
      const Block& q = *at(pr, pc);
      const int ps = kSubsampled[b.size][sx][sy];
      const bool blockEdge = pass ? !(yp & (kH4[ps] - 1)) : !(xp & (kW4[ps] - 1));
      if (blockEdge || !b.skip || b.ref[0] <= 0) {
        int l = level(b, i);
        if (!l) l = level(q, i);
        if (l) {
          const int t2 = k_.lfTx[c > 0][(size_t)(pr >> sy) * mapSt + (pc >> sx)], size = std::min<int>(c ? 8 : 16, pass ? std::min(kTxH[t], kTxH[t2]) : std::min(kTxW[t], kTxW[t2]));
          P* d = line + xp * 4;
          if (pass) smooth(d, st, 1, size, c > 0, l); else smooth(d, 1, st, size, c > 0, l);
        }
      }
      col += step;
    }
  }
  // Four samples along an edge; `dx` steps across it.
  void smooth(P* p, ptrdiff_t dx, ptrdiff_t dy, int size, bool colour, int lvl) const {
    const int sh = h_.lfSharp > 4 ? 2 : h_.lfSharp > 0;
    int lim = h_.lfSharp > 0 ? clip3(1, 9 - h_.lfSharp, lvl >> sh) : std::max(1, lvl >> sh);
    const int blim = (2 * (lvl + 2) + lim) << up_, thr = (lvl >> 4) << up_, one = 1 << up_, taps = size == 4 ? 4 : colour ? 6 : size == 8 ? 8 : 16;
    lim <<= up_;
    const int lo = -(128 << up_), hi = (128 << up_) - 1, mid = 128 << up_;
    for (int n = 0; n < 4; n++, p += dy) {
      const int p1 = p[-2 * dx], p0 = p[-dx], q0 = p[0], q1 = p[dx];
      if (abs(p1 - p0) > lim || abs(q1 - q0) > lim || abs(p0 - q0) * 2 + abs(p1 - q1) / 2 > blim) continue;
      if (taps >= 6) {
        const int p2 = p[-3 * dx], q2 = p[2 * dx];
        if (abs(p2 - p1) > lim || abs(q2 - q1) > lim) continue;
        bool flat = abs(p1 - p0) <= one && abs(q1 - q0) <= one && abs(p2 - p0) <= one && abs(q2 - q0) <= one;
        int p3 = 0, q3 = 0;
        if (taps >= 8) {
          p3 = p[-4 * dx]; q3 = p[3 * dx];
          if (abs(p3 - p2) > lim || abs(q3 - q2) > lim) continue;
          flat = flat && abs(p3 - p0) <= one && abs(q3 - q0) <= one;
        }
        if (flat && taps == 6) {
          p[-2 * dx] = (p2 * 3 + p1 * 2 + p0 * 2 + q0 + 4) >> 3; p[-dx] = (p2 + p1 * 2 + p0 * 2 + q0 * 2 + q1 + 4) >> 3;
          p[0] = (p1 + p0 * 2 + q0 * 2 + q1 * 2 + q2 + 4) >> 3; p[dx] = (p0 + q0 * 2 + q1 * 2 + q2 * 3 + 4) >> 3;
          continue;
        }
        if (flat) {
          bool wide = taps == 16;
          for (int k = 4; k < 7 && wide; k++) wide = abs(p[-(k + 1) * dx] - p0) <= one && abs(p[k * dx] - q0) <= one;
          if (wide) {
            int v[14]; for (int k = 0; k < 14; k++) v[k] = p[(k - 7) * dx];
            for (int k = 1; k < 13; k++) {  // thirteen samples, the middle three twice
              int t = 8;
              for (int j = -6; j <= 6; j++) t += v[clip3(0, 13, k + j)] * (abs(j) <= 1 ? 2 : 1);
              p[(k - 7) * dx] = t >> 4;
            }
            continue;
          }
          p[-3 * dx] = (p3 * 3 + p2 * 2 + p1 + p0 + q0 + 4) >> 3; p[-2 * dx] = (p3 * 2 + p2 + p1 * 2 + p0 + q0 + q1 + 4) >> 3; p[-dx] = (p3 + p2 + p1 + p0 * 2 + q0 + q1 + q2 + 4) >> 3;
          p[0] = (p2 + p1 + p0 + q0 * 2 + q1 + q2 + q3 + 4) >> 3; p[dx] = (p1 + p0 + q0 + q1 * 2 + q2 + q3 * 2 + 4) >> 3; p[2 * dx] = (p0 + q0 + q1 + q2 * 2 + q3 * 3 + 4) >> 3;
          continue;
        }
      }
      const bool steep = abs(p1 - p0) > thr || abs(q1 - q0) > thr;
      int f = steep ? clip3(lo, hi, p1 - q1) : 0;
      f = clip3(lo, hi, f + 3 * (q0 - p0));
      const int f1 = clip3(lo, hi, f + 4) >> 3, f2 = clip3(lo, hi, f + 3) >> 3;
      p[0] = clip3(lo, hi, q0 - mid - f1) + mid; p[-dx] = clip3(lo, hi, p0 - mid + f2) + mid;
      if (!steep) { const int g = (f1 + 1) >> 1; p[dx] = clip3(lo, hi, q1 - mid - g) + mid; p[-2 * dx] = clip3(lo, hi, p1 - mid + g) + mid; }
    }
  }

  int direction(const View& v, int r, int c, int* var) const {
    int sum[8][15] = {}, cost[8] = {};
    const P* q = (const P*)v.p[0] + (size_t)r * 4 * v.stride[0] + c * 4;
    for (int i = 0; i < 8; i++, q += v.stride[0]) for (int j = 0; j < 8; j++) {
      const int x = (q[j] >> up_) - 128;
      sum[0][i + j] += x; sum[1][i + j / 2] += x; sum[2][i] += x; sum[3][3 + i - j / 2] += x; sum[4][7 + i - j] += x; sum[5][3 - i / 2 + j] += x; sum[6][j] += x; sum[7][i / 2 + j] += x;
    }
    static const int div[9] = {0, 840, 420, 280, 210, 168, 140, 120, 105};
    auto sq = [](int a) { return a * a; };
    for (int i = 0; i < 8; i++) { cost[2] += sq(sum[2][i]); cost[6] += sq(sum[6][i]); }
    cost[2] *= 105; cost[6] *= 105;
    for (int i = 0; i < 7; i++) { cost[0] += (sq(sum[0][i]) + sq(sum[0][14 - i])) * div[i + 1]; cost[4] += (sq(sum[4][i]) + sq(sum[4][14 - i])) * div[i + 1]; }
    cost[0] += sq(sum[0][7]) * 105; cost[4] += sq(sum[4][7]) * 105;
    for (int i = 1; i < 8; i += 2) {
      for (int j = 0; j < 5; j++) cost[i] += sq(sum[i][3 + j]);
      cost[i] *= 105;
      for (int j = 0; j < 3; j++) cost[i] += (sq(sum[i][j]) + sq(sum[i][10 - j])) * div[2 * j + 2];
    }
    int best = 0, d = 0;
    for (int i = 0; i < 8; i++) if (cost[i] > best) { best = cost[i]; d = i; }
    *var = (best - cost[(d + 4) & 7]) >> 10;
    return d;
  }
  void ring(const View& from, const View& to, int c, int r4, int c4, int pri, int sec, int damping, int dir) const {
    if (!pri && !sec) return;
    typedef int16_t V8 __attribute__((vector_size(16)));
    constexpr int kFar = 30000;
    const int sx = h_.sx(c), sy = h_.sy(c), n = 8 >> sx, m = 8 >> sy, st = from.stride[c], x0 = c4 * 4 >> sx, y0 = r4 * 4 >> sy, W = h_.miCols * 4 >> sx, H = h_.miRows * 4 >> sy;
    // The block with two more samples on every side; outside the picture nothing counts.
    int16_t in[12][16];
    for (int j = 0; j < m + 4; j++) {
      const int y = y0 + j - 2;
      if (y < 0 || y >= H) { for (int i = 0; i < 16; i++) in[j][i] = kFar; continue; }
      const P* q = (const P*)from.p[c] + (ptrdiff_t)y * st;
      const int a = x0 ? 0 : 2, z = x0 + n >= W ? n + 2 : n + 4;
      for (int i = 0; i < 16; i++) in[j][i] = kFar;
      for (int i = a; i < z; i++) in[j][i] = q[x0 + i - 2];
    }
    const int ps = pri ? std::max(0, damping - msb(pri)) : 0, ss = sec ? std::max(0, damping - msb(sec)) : 0;
    const int odd = pri >> up_ & 1; const int pt[2] = {odd ? 3 : 4, odd ? 3 : 2};
    auto pickV = [](V8 m, V8 a, V8 b) { return (a & m) | (b & ~m); };
    for (int j = 0; j < m; j++) {
      V8 x; memcpy(&x, &in[j + 2][2], 16);
      V8 sum = {}, most = x, least = x;
      auto taste = [&](int dy, int dx, int str, int shift, int w) {
        V8 p; memcpy(&p, &in[j + 2 + dy][2 + dx], 16);
        const V8 far = p == (int16_t)kFar;
        p = pickV(far, x, p);
        most = pickV(p > most, p, most); least = pickV(p < least, p, least);
        if (!str) return;
        const V8 d = p - x, neg = d < 0, ab = pickV(neg, -d, d);
        V8 lim = (V8){} + (int16_t)str - (ab >> shift); lim = pickV(lim < 0, (V8){}, lim); lim = pickV(lim > ab, ab, lim);
        sum += pickV(neg, -lim, lim) * (int16_t)w;
      };
      for (int k = 0; k < 2; k++) {
        const int8_t *a = kCdefDir[dir][k], *b = kCdefDir[(dir + 2) & 7][k], *e = kCdefDir[(dir + 6) & 7][k];
        taste(a[0], a[1], pri, ps, pt[k]); taste(-a[0], -a[1], pri, ps, pt[k]);
        taste(b[0], b[1], sec, ss, 2 - k); taste(-b[0], -b[1], sec, ss, 2 - k); taste(e[0], e[1], sec, ss, 2 - k); taste(-e[0], -e[1], sec, ss, 2 - k);
      }
      V8 y = x + ((sum + 8 + (sum < 0)) >> 4);
      y = pickV(y < least, least, y); y = pickV(y > most, most, y);
      P* o = (P*)to.p[c] + (size_t)(y0 + j) * to.stride[c] + x0;
      for (int i = 0; i < n; i++) o[i] = y[i];
    }
  }

  void wiener(const LrUnit& u, const uint16_t* in, P* d, int st, int w, int h) const {
    int f[2][7];
    for (int k = 0; k < 2; k++) { f[k][3] = 128; for (int i = 0; i < 3; i++) { f[k][i] = f[k][6 - i] = u.v[k][i]; f[k][3] -= 2 * u.v[k][i]; } }
    const int r0 = up_ == 4 ? 5 : 3, r1 = up_ == 4 ? 9 : 11, off = 1 << (up_ + 8 + 7 - r0 - 1), lim = (1 << (up_ + 8 + 8 - r0)) - 1;
    int im[70 * 64];
    const int* g = f[1];
    for (int j = 0; j < h + 6; j++) { const uint16_t* q = in + j * 72; int* o = im + j * 64; for (int i = 0; i < w; i++) {
      int v = (g[0] * (q[i] + q[i + 6]) + g[1] * (q[i + 1] + q[i + 5]) + g[2] * (q[i + 2] + q[i + 4]) + g[3] * q[i + 3] + (1 << (r0 - 1))) >> r0;
      v = v < -off ? -off : v; o[i] = v > lim - off ? lim - off : v;
    } }
    g = f[0];
    for (int j = 0; j < h; j++) { const int* q = im + j * 64; P* o = d + (ptrdiff_t)j * st; for (int i = 0; i < w; i++) {
      const int v = (g[0] * (q[i] + q[i + 6 * 64]) + g[1] * (q[i + 64] + q[i + 5 * 64]) + g[2] * (q[i + 2 * 64] + q[i + 4 * 64]) + g[3] * q[i + 3 * 64] + (1 << (r1 - 1))) >> r1;
      o[i] = v < 0 ? 0 : v > top_ ? top_ : v;
    } }
  }
  // Averages in small windows, weighted by how flat they are.
  void box(const uint16_t* in, int w, int h, int r, int eps, bool half, int32_t* F) const {
    const int n = (2 * r + 1) * (2 * r + 1), n2e = n * n * eps, s = ((1 << 20) + n2e / 2) / n2e, one = ((1 << 12) + n / 2) / n;
    int32_t A[66 * 68], B[66 * 68];
    for (int i = -1; i < h + 1; i++) {
      if (half && !(i & 1)) continue;
      uint32_t ca[72], cb[72];
      for (int x = 0; x < w + 6; x++) { uint32_t a = 0, b = 0; for (int y = -r; y <= r; y++) { const uint32_t v = in[(i + 3 + y) * 72 + x]; a += v * v; b += v; } ca[x] = a; cb[x] = b; }
      int32_t *oa = A + (i + 1) * 66, *ob = B + (i + 1) * 66;
      for (int j = -1; j < w + 1; j++) {
        uint32_t a = 0, b = 0;
        for (int x = -r; x <= r; x++) { a += ca[j + 3 + x]; b += cb[j + 3 + x]; }
        const uint32_t a8 = up_ ? (a + (1 << (2 * up_ - 1))) >> (2 * up_) : a, d = up_ ? (b + (1 << (up_ - 1))) >> up_ : b;
        const uint32_t p = a8 * n > d * d ? a8 * n - d * d : 0, z = (uint32_t)(((uint64_t)p * s + (1 << 19)) >> 20);
        const int a2 = z >= 255 ? 256 : !z ? 1 : (int)((z * 256 + z / 2) / (z + 1));
        oa[j + 1] = a2; ob[j + 1] = (int32_t)(((uint32_t)(256 - a2) * b * one + (1 << 11)) >> 12);
      }
    }
    for (int i = 0; i < h; i++) {
      const int32_t *a = A + (i + 1) * 66 + 1, *b = B + (i + 1) * 66 + 1; const uint16_t* q = in + (i + 3) * 72 + 3; int32_t* o = F + i * 64;
      const int k = 66;
      if (half) {
        if (i & 1) for (int j = 0; j < w; j++) o[j] = ((a[j] * 6 + (a[j - 1] + a[j + 1]) * 5) * q[j] + b[j] * 6 + (b[j - 1] + b[j + 1]) * 5 + (1 << 7)) >> 8;
        else for (int j = 0; j < w; j++) {
          const int32_t x = (a[j - k] + a[j + k]) * 6 + (a[j - k - 1] + a[j - k + 1] + a[j + k - 1] + a[j + k + 1]) * 5, y = (b[j - k] + b[j + k]) * 6 + (b[j - k - 1] + b[j - k + 1] + b[j + k - 1] + b[j + k + 1]) * 5;
          o[j] = (x * q[j] + y + (1 << 8)) >> 9;
        }
      } else for (int j = 0; j < w; j++) {
        const int32_t x = (a[j] + a[j - 1] + a[j + 1] + a[j - k] + a[j + k]) * 4 + (a[j - k - 1] + a[j - k + 1] + a[j + k - 1] + a[j + k + 1]) * 3, y = (b[j] + b[j - 1] + b[j + 1] + b[j - k] + b[j + k]) * 4 + (b[j - k - 1] + b[j - k + 1] + b[j + k - 1] + b[j + k + 1]) * 3;
        o[j] = (x * q[j] + y + (1 << 8)) >> 9;
      }
    }
  }
  void guided(const LrUnit& u, const uint16_t* in, P* d, int st, int w, int h) const {
    const uint8_t* g = kSgr[u.set];
    int32_t F[2][64 * 64];
    if (g[0]) box(in, w, h, g[0], g[1], true, F[0]);
    if (g[2]) box(in, w, h, g[2], g[3], false, F[1]);
    const int w0 = u.xqd[0], w1 = u.xqd[1], w2 = 128 - w0 - w1;
    for (int i = 0; i < h; i++) { const uint16_t* q = in + (i + 3) * 72 + 3; P* o = d + (ptrdiff_t)i * st; for (int j = 0; j < w; j++) {
      const int x = q[j] << 4;
      o[j] = clip((w1 * x + w0 * (g[0] ? F[0][i * 64 + j] : x) + w2 * (g[2] ? F[1][i * 64 + j] : x) + (1 << 10)) >> 11);
    } }
  }

  const Header& h_; const Work& k_;
  const int up_, top_;
  uint8_t level_[8][8][2][4];
};

// ---- Film grain: noise the encoder took out, described by a few numbers
template <class P>
class Grain {
 public:
  Grain(const GrainInfo& g, int w, int h, int depth, bool mono, bool identity, int sx, int sy) : sx_(sx), sy_(sy), g_(g), w_(w), h_(h), bd_(depth), mono_(mono), identity_(identity) {
    const int c = 128 << (bd_ - 8); lo_ = -c; hi_ = (256 << (bd_ - 8)) - 1 - c;
    noise(y_, 73, 82, g.seed, g.count[0] > 0);
    const int L = g.lag;
    if (g.count[0]) for (int y = 3; y < 73; y++) for (int x = 3; x < 79; x++) {
      int s = 0, k = 0;
      for (int r = -L; r <= 0; r++) for (int q = -L; q <= L && (r || q); q++) s += y_[y + r][x + q] * g.ar[0][k++];
      y_[y][x] = clip3(lo_, hi_, y_[y][x] + ((s + (1 << (g.arShift - 1))) >> g.arShift));
    }
    if (!mono) for (int p = 0; p < 2; p++) {
      auto& u = uv_[p];
      noise(u, sy_ ? 38 : 73, sx_ ? 44 : 82, g.seed ^ (p ? 0x49d8 : 0xb524), g.count[1 + p] > 0 || g.fromLuma);
      if (!g.count[1 + p] && !g.fromLuma) continue;
      for (int y = 3; y < (sy_ ? 38 : 73); y++) for (int x = 3; x < (sx_ ? 41 : 79); x++) {
        int s = 0, k = 0;
        for (int r = -L; r <= 0; r++) for (int q = -L; q <= L && (r || q); q++) s += u[y + r][x + q] * g.ar[1 + p][k++];
        if (g.count[0]) {
          const int a = ((y - 3) << sy_) + 3, b = ((x - 3) << sx_) + 3, sh = sx_ + sy_; int l = 0;
          for (int i = 0; i <= sy_; i++) for (int j = 0; j <= sx_; j++) l += y_[a + i][b + j];
          s += ((l + (sh ? 1 << (sh - 1) : 0)) >> sh) * g.ar[1 + p][k];
        }
        u[y][x] = clip3(lo_, hi_, u[y][x] + ((s + (1 << (g.arShift - 1))) >> g.arShift));
      }
    }
    for (int p = 0; p < 3; p++) {
      const int src = p && !g.fromLuma ? p : 0, n = g.count[src]; const uint8_t(*pt)[2] = g.point[src];
      for (int x = 0; x < 257; x++) scale_[p][x] = 0;
      if (!n) continue;
      for (int x = 0; x < pt[0][0]; x++) scale_[p][x] = pt[0][1];
      for (int i = 0; i + 1 < n; i++) { const int dx = std::max(1, pt[i + 1][0] - pt[i][0]), d = (pt[i + 1][1] - pt[i][1]) * ((65536 + (dx >> 1)) / dx); for (int x = 0; x < dx; x++) scale_[p][std::min(256, pt[i][0] + x)] = pt[i][1] + ((x * d + 32768) >> 16); }
      for (int x = pt[n - 1][0]; x < 257; x++) scale_[p][x] = pt[n - 1][1];
    }
  }
  int stripes() const { return (h_ + 31) >> 5; }
  // Adds noise to 32 rows.
  void add(const View& from, const View& to, int n) const {
    std::vector<int16_t> now((size_t)(w_ + 64) * 34), before(n && g_.overlap ? now.size() : 0);
    const int yMin = g_.limited ? 16 << (bd_ - 8) : 0, yMax = g_.limited ? 235 << (bd_ - 8) : (256 << (bd_ - 8)) - 1, cMax = g_.limited ? (identity_ ? 235 : 240) << (bd_ - 8) : yMax, sh = g_.scaleShift, half = 1 << (sh - 1), top = (1 << bd_) - 1;
    auto look = [&](int p, int v) { const int s = bd_ - 8, x = v >> s; if (!s || x == 255) return (int)scale_[p][x]; return scale_[p][x] + (((scale_[p][x + 1] - scale_[p][x]) * (v - (x << s)) + (1 << (s - 1))) >> s); };
    for (int p = 0; p < (mono_ ? 1 : 3); p++) {
      const int s = p ? sy_ : 0, sx = p ? sx_ : 0, w = (w_ + sx) >> sx, h = (h_ + s) >> s, size = 32 >> s, y0 = n * size, y1 = std::min(h, y0 + size);
      const bool on = p ? g_.count[p] > 0 || g_.fromLuma : g_.count[0] > 0;
      const P* f = (const P*)from.p[p] + (size_t)y0 * from.stride[p]; P* o = (P*)to.p[p] + (size_t)y0 * to.stride[p];
      if (!on) { for (int y = y0; y < y1; y++, f += from.stride[p], o += to.stride[p]) memcpy(o, f, w * sizeof(P)); continue; }
      const int st = w_ + 64;
      stripe(p, n, now.data(), st);
      if (n && g_.overlap) stripe(p, n - 1, before.data(), st);
      for (int y = y0; y < y1; y++, f += from.stride[p], o += to.stride[p]) {
        const int i = y - y0; const int16_t* z = now.data() + (size_t)i * st;
        const int16_t* e = i < 2 >> s && n && g_.overlap ? before.data() + (size_t)(i + size) * st : nullptr;
        const int a = s ? 23 : i ? 17 : 27, b = s ? 22 : i ? 27 : 17;
        const P* l = (const P*)from.p[0] + (size_t)std::min(h_ - 1, y << s) * from.stride[0];
        for (int x = 0; x < w; x++) {
          const int q = e ? clip3(lo_, hi_, (e[x] * a + z[x] * b + 16) >> 5) : z[x];
          int at = f[x];
          if (p) {
            const int m = sx ? (l[x * 2] + l[std::min(x * 2 + 1, w_ - 1)] + 1) >> 1 : l[x];
            at = g_.fromLuma ? m : clip3(0, top, ((m * g_.lumaMult[p - 1] + f[x] * g_.mult[p - 1]) >> 6) + g_.offset[p - 1] * (1 << (bd_ - 8)));
          }
          o[x] = clip3(yMin, p ? cMax : yMax, f[x] + ((look(p, at) * q + half) >> sh));
        }
      }
    }
  }

 private:
  static int random(uint32_t& r, int bits) { const uint32_t b = (r ^ r >> 1 ^ r >> 3 ^ r >> 12) & 1; r = r >> 1 | b << 15; return r >> (16 - bits) & ((1 << bits) - 1); }
  template <int W> void noise(int16_t (*o)[W], int h, int w, uint32_t seed, bool on) const {
    const int s = 12 - bd_ + g_.grainShift, half = s ? 1 << (s - 1) : 0;
    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) o[y][x] = on ? (kGauss[random(seed, 11)] + half) >> s : 0;
  }
  void stripe(int p, int n, int16_t* o, int st) const {
    const int s = p ? sx_ : 0, sy = p ? sy_ : 0, size = 34 >> s, tall = 34 >> sy;
    uint32_t r = (uint32_t)g_.seed ^ ((n * 37 + 178) & 255) << 8 ^ ((n * 173 + 105) & 255);
    for (int x = 0; x < (w_ + 1) / 2; x += 16) {
      const int q = random(r, 8), ox = q >> 4, oy = q & 15, X = s ? 6 + ox : 9 + ox * 2, Y = sy ? 6 + oy : 9 + oy * 2, at = s ? x : x * 2;
      for (int i = 0; i < tall; i++) for (int j = 0; j < size; j++) {
        int g = p ? uv_[p - 1][Y + i][X + j] : y_[Y + i][X + j];
        int16_t& z = o[(size_t)i * st + at + j];
        if (x && g_.overlap && j < 2 >> s) g = clip3(lo_, hi_, ((s ? z * 23 + g * 22 : j ? z * 17 + g * 27 : z * 27 + g * 17) + 16) >> 5);
        z = g;
      }
    }
  }
  const int sx_, sy_;
  const GrainInfo& g_; const int w_, h_, bd_; const bool mono_, identity_;
  int lo_, hi_, scale_[3][257];
  int16_t y_[73][82], uv_[2][73][82];
};
