  // ---- Motion compensation (part of Drawer)
  struct Source { const P* p; int stride, lastX, lastY, w, h; bool scaled; };
  Source source(const Block& b, int ref, int c) const {
    const int sx = h_.sx(c), sy = h_.sy(c);
    if (b.copy) return {plane(c), out_.stride[c], (h_.miCols * 4 >> sx) - 1, (h_.miRows * 4 >> sy) - 1, h_.w, h_.h, false};
    const RefView& r = refs_[ref];
    return {(const P*)r.view.p[c], r.view.stride[c], ((r.w + sx) >> sx) - 1, ((r.h + sy) >> sy) - 1, r.w, r.h, h_.scaled[ref]};
  }
  static const int16_t* taps(int type, int size, int frac) {
    if (size <= 4) type = type == 0 || type == 2 ? 4 : type == 1 ? 5 : type;
    return kSubpel[type][frac];
  }
  // Fetches w x h samples around (x, y); outside the picture its edge continues.
  const P* fetch(const Source& r, int x, int y, int w, int h, P* mem, int* stride) const {
    if (x >= 0 && y >= 0 && x + w - 1 <= r.lastX && y + h - 1 <= r.lastY) { *stride = r.stride; return r.p + (ptrdiff_t)y * r.stride + x; }
    const int a = clip3(0, w, -x), z = clip3(0, w, x + w - 1 - r.lastX);
    for (int j = 0; j < h; j++) {
      const P* q = r.p + (ptrdiff_t)clip3(0, r.lastY, y + j) * r.stride; P* o = mem + j * w;
      if (a + z >= w) { std::fill_n(o, w, a ? q[0] : q[r.lastX]); if (a && z) for (int i = 0; i < w; i++) o[i] = q[clip3(0, r.lastX, x + i)]; continue; }
      std::fill_n(o, a, q[0]); memcpy(o + a, q + x + a, (w - a - z) * sizeof(P)); std::fill_n(o + w - z, z, q[r.lastX]);
    }
    *stride = w; return mem;
  }
  // One prediction. `deep`: keep extra precision for blending two of them (rounds by r1 = 7), otherwise plain samples.
  void predict(const Block& cand, int l, int c, int x, int y, int w, int h, int16_t* o, bool deep) const {
    const int subX = h_.sx(c), subY = h_.sy(c), r0 = bd_ == 12 ? 5 : 3, r1 = deep ? 7 : bd_ == 12 ? 9 : 11;
    const Source r = source(cand, cand.ref[l], c);
    const Mv mv = cand.mv[l];
    P mem[(128 * 2 + 16) * (128 * 2 + 16)];
    int16_t im[(128 * 2 + 16) * 128];
    if (r.scaled) {
      const int64_t sx = (((int64_t)r.w << 14) + h_.w / 2) / h_.w, sy = (((int64_t)r.h << 14) + h_.h / 2) / h_.h;
      const int64_t ox = (x << 4) + ((2 * mv.x) >> subX) + 8, oy = (y << 4) + ((2 * mv.y) >> subY) + 8;
      const int px = (int)round2s(ox * sx - (8 << 14), 8) + 32, py = (int)round2s(oy * sy - (8 << 14), 8) + 32, dx = (int)round2s(sx, 4), dy = (int)round2s(sy, 4);
      const int H = (((h - 1) * dy + (1 << 10) - 1) >> 10) + 8, W = (((w - 1) * dx + (1 << 10) - 1) >> 10) + 9;
      int st; const P* q = fetch(r, (px >> 10) - 3, (py >> 10) - 3, W, H, mem, &st);
      for (int j = 0; j < H; j++) for (int i = 0; i < w; i++) {
        const int p = (px & 1023) + dx * i; const int16_t* f = taps(cand.filter[1], w, p >> 6 & 15); int v = 0;
        for (int t = 0; t < 8; t++) v += f[t] * q[(ptrdiff_t)j * st + (p >> 10) + t];
        im[j * w + i] = (v + (1 << (r0 - 1))) >> r0;
      }
      for (int j = 0; j < h; j++) {
        const int p = (py & 1023) + dy * j; const int16_t* f = taps(cand.filter[0], h, p >> 6 & 15); const int16_t* e = im + (p >> 10) * w;
        for (int i = 0; i < w; i++) { int v = 0; for (int t = 0; t < 8; t++) v += f[t] * e[t * w + i]; o[j * w + i] = (v + (1 << (r1 - 1))) >> r1; }
      }
      return;
    }
    const int px = (x << 4) + ((2 * mv.x) >> subX), py = (y << 4) + ((2 * mv.y) >> subY), fx = px & 15, fy = py & 15;
    const int before = fy ? 3 : 0, H = h + (fy ? 7 : 0);
    int st; const P* q = fetch(r, (px >> 4) - 3, (py >> 4) - before, w + 7, H, mem, &st);
    q += 3;
    const int whole = 7 - r0;  // what a filter of 128 leaves
    if (!fx && !fy) { for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) o[j * w + i] = deep ? q[(ptrdiff_t)j * st + i] << whole : q[(ptrdiff_t)j * st + i]; return; }
    if (!fy) {
      const int down = r1 - 7, half = down ? 1 << (down - 1) : 0;
      filter(q, st, 1, w, h, taps(cand.filter[1], w, fx), r0, o);
      if (down) for (int i = 0; i < w * h; i++) o[i] = (o[i] + half) >> down;
      return;
    }
    const int16_t* f = taps(cand.filter[0], h, fy);
    if (!fx) { filter(q + 3 * (ptrdiff_t)st, st, st, w, h, f, r1 - whole, o); return; }
    filter(q, st, 1, w, H, taps(cand.filter[1], w, fx), r0, im);
    const int half = 1 << (r1 - 1);
    const bool six = !f[0] && !f[7];
    for (int j = 0; j < h; j++) {
      const int16_t* e = im + j * w; int16_t* z = o + j * w;
      if (six) for (int i = 0; i < w; i++) z[i] = (e[i + w] * f[1] + e[i + 2 * w] * f[2] + e[i + 3 * w] * f[3] + e[i + 4 * w] * f[4] + e[i + 5 * w] * f[5] + e[i + 6 * w] * f[6] + half) >> r1;
      else for (int i = 0; i < w; i++) z[i] = (e[i] * f[0] + e[i + w] * f[1] + e[i + 2 * w] * f[2] + e[i + 3 * w] * f[3] + e[i + 4 * w] * f[4] + e[i + 5 * w] * f[5] + e[i + 6 * w] * f[6] + e[i + 7 * w] * f[7] + half) >> r1;
    }
  }
  // Eight taps along `dx`. All filters are even, so with 8-bit samples half of them fits 16-bit arithmetic.
  static void filter(const P* q, int st, ptrdiff_t dx, int w, int h, const int16_t* f, int sh, int16_t* __restrict o) {
    if (sizeof(P) == 1) {
      const int16_t a = f[0] / 2, b = f[1] / 2, c = f[2] / 2, d = f[3] / 2, e = f[4] / 2, g = f[5] / 2, k = f[6] / 2, l = f[7] / 2, half = 1 << (sh - 2);
      const int down = sh - 1;
      if (!a && !l) for (int j = 0; j < h; j++, q += st, o += w) for (int i = 0; i < w; i++)
        o[i] = (int16_t)(q[i - 2 * dx] * b + q[i - dx] * c + q[i] * d + q[i + dx] * e + q[i + 2 * dx] * g + q[i + 3 * dx] * k + half) >> down;
      else for (int j = 0; j < h; j++, q += st, o += w) for (int i = 0; i < w; i++)
        o[i] = (int16_t)(q[i - 3 * dx] * a + q[i - 2 * dx] * b + q[i - dx] * c + q[i] * d + q[i + dx] * e + q[i + 2 * dx] * g + q[i + 3 * dx] * k + q[i + 4 * dx] * l + half) >> down;
      return;
    }
    const int half = 1 << (sh - 1);
    for (int j = 0; j < h; j++, q += st, o += w) for (int i = 0; i < w; i++)
      o[i] = (q[i - 3 * dx] * f[0] + q[i - 2 * dx] * f[1] + q[i - dx] * f[2] + q[i] * f[3] + q[i + dx] * f[4] + q[i + 2 * dx] * f[5] + q[i + 3 * dx] * f[6] + q[i + 4 * dx] * f[7] + half) >> sh;
  }
  void bend(const int32_t* m, int ref, int c, int x, int y, int w, int h, int16_t* o, bool deep) const {
    int sh[4];
    shear(m, sh);
    const int subX = h_.sx(c), subY = h_.sy(c), r0 = bd_ == 12 ? 5 : 3, r1 = deep ? 7 : bd_ == 12 ? 9 : 11;
    const RefView& r = refs_[ref];
    const P* p = (const P*)r.view.p[c]; const int st = r.view.stride[c], lx = ((r.w + subX) >> subX) - 1, ly = ((r.h + subY) >> subY) - 1;
    for (int j8 = 0; j8 < h; j8 += 8) for (int i8 = 0; i8 < w; i8 += 8) {
      const int64_t sx = (int64_t)(x + i8 + 4) << subX, sy = (int64_t)(y + j8 + 4) << subY;
      const int64_t X = (m[2] * sx + m[3] * sy + m[0]) >> subX, Y = (m[4] * sx + m[5] * sy + m[1]) >> subY;
      const int ix = (int)std::max<int64_t>(-100000, std::min<int64_t>(100000, X >> 16)), iy = (int)std::max<int64_t>(-100000, std::min<int64_t>(100000, Y >> 16)), fx = X & 65535, fy = Y & 65535;
      int im[15][8];
      for (int j = -7; j < 8; j++) {
        const P* q = p + (ptrdiff_t)clip3(0, ly, iy + j) * st;
        P row[16];
        for (int i = 0; i < 15; i++) row[i] = q[clip3(0, lx, ix - 7 + i)];
        for (int i = -4; i < 4; i++) {
          const int16_t* f = kWarp[((fx + sh[0] * i + sh[1] * j + 512) >> 10) + 64]; int v = 0;
          for (int t = 0; t < 8; t++) v += f[t] * row[i + 4 + t];
          im[j + 7][i + 4] = (v + (1 << (r0 - 1))) >> r0;
        }
      }
      for (int j = -4; j < 4; j++) for (int i = -4; i < 4; i++) {
        const int16_t* f = kWarp[((fy + sh[2] * i + sh[3] * j + 512) >> 10) + 64]; int v = 0;
        for (int t = 0; t < 8; t++) v += f[t] * im[j + 4 + t][i + 4];
        o[(j8 + j + 4) * w + i8 + i + 4] = (v + (1 << (r1 - 1))) >> r1;
      }
    }
  }

  void inter(const Block& b) {
    alignas(16) uint8_t mask[128 * 128];
    const int bw = kW4[b.size] * 4, bh = kH4[b.size] * 4;
    for (int c = 0; c < (b.chroma ? 3 : 1); c++) {
      const int sx = h_.sx(c), sy = h_.sy(c), ps = kSubsampled[b.size][sx][sy], w = kW4[ps] * 4, h = kH4[ps] * 4, x = (b.col >> sx) * 4, y = (b.row >> sy) * 4;
      if (b.interIntra) {
        static const uint8_t m[4] = {DC, V, H, SMOOTH};
        intra(b, c, x, y, w, h, c ? b.leftC : b.left, c ? b.upC : b.up, b.corner >> (2 * c) & 1, b.corner >> (2 * c + 1) & 1, m[b.interIntra - 1], false);
      }
      const int pw = bw >> sx, ph = bh >> sy;
      if (!b.copy && (pw < w || ph < h)) {  // colour of several tiny blocks at once
        const int r0 = b.row & ~sy, c0 = b.col & ~sx;
        bool all = true;
        for (int j = 0; j < h / 4 << sy; j++) for (int i = 0; i < w / 4 << sx; i++) all &= at(std::min(r0 + j, h_.miRows - 1), std::min(c0 + i, h_.miCols - 1))->ref[0] > 0;
        if (all) {
          for (int j = 0, r = 0; j < h; j += ph, r++) for (int i = 0, k = 0; i < w; i += pw, k++) simple(b, *at(r0 + r, c0 + k), c, x + i, y + j, pw, ph);
          continue;
        }
      }
      simple(b, b, c, x, y, w, h, mask);
      if (b.motion == OBMC) overlap(b, c, w, h);
    }
  }
  void simple(const Block& b, const Block& cand, int c, int x, int y, int w, int h, uint8_t* mask = nullptr) {
    alignas(16) int16_t pred[2][128 * 128];
    const int sx = h_.sx(c), sy = h_.sy(c), st = out_.stride[c]; const bool comp = cand.ref[1] > 0;
    for (int l = 0; l < 1 + comp; l++) {
      const int ref = cand.ref[l]; const int32_t* m = nullptr;
      if (w >= 8 && h >= 8 && !h_.wholeMv) {
        if (b.motion == WARPED && b.warp && b.warp->ok) m = b.warp->p;
        else if ((b.mode == GLOBAL || b.mode == GLOBAL_GLOBAL) && h_.gmType[ref] > 1 && !h_.scaled[ref] && h_.gmOk[ref]) m = h_.gm[ref];
      }
      if (m) bend(m, ref, c, x, y, w, h, pred[l], comp); else predict(cand, l, c, x, y, w, h, pred[l], comp);
    }
    P* d = plane(c) + (size_t)y * st + x;
    const int post = comp ? 14 - (bd_ == 12 ? 5 : 3) - 7 : 0;
    if (!comp && !b.interIntra) { for (int j = 0; j < h; j++) { const int16_t* q = pred[0] + j * w; P* o = d + (ptrdiff_t)j * st; for (int i = 0; i < w; i++) o[i] = q[i] < 0 ? 0 : q[i] > top_ ? top_ : q[i]; } return; }
    auto blend = [&](int a, int z, int sh) {
      const int half = 1 << (sh - 1);
      for (int j = 0; j < h; j++) { const int16_t *p = pred[0] + j * w, *q = pred[1] + j * w; P* o = d + (ptrdiff_t)j * st; for (int i = 0; i < w; i++) { const int v = (p[i] * a + q[i] * z + half) >> sh; o[i] = v < 0 ? 0 : v > top_ ? top_ : v; } }
    };
    if (comp && b.compType == AVERAGE) { blend(1, 1, 1 + post); return; }
    if (comp && b.compType == DISTANCE) {
      const int d1 = clip3(0, 31, abs(h_.dist(h_.hints[(int)cand.ref[0]], h_.hint))), d0 = clip3(0, 31, abs(h_.dist(h_.hints[(int)cand.ref[1]], h_.hint))), order = d0 <= d1;
      int i = 3;
      if (d0 && d1) for (i = 0; i < 3; i++) { const int a = d0 * kDistWeight[i][order], z = d1 * kDistWeight[i][!order]; if (order ? a > z : a < z) break; }
      blend(kDistLookup[i][order], kDistLookup[i][!order], 4 + post);
      return;
    }
    const int bw = kW4[b.size] * 4;
    // A mask has the size of the brightness; colour takes averages.
    auto shrink = [&](const uint8_t* m, int i, int j) -> int {
      if (!sx) return m[j * bw + i];
      if (!sy) return (m[j * bw + 2 * i] + m[j * bw + 2 * i + 1] + 1) >> 1;
      return (m[2 * j * bw + 2 * i] + m[2 * j * bw + 2 * i + 1] + m[(2 * j + 1) * bw + 2 * i] + m[(2 * j + 1) * bw + 2 * i + 1] + 2) >> 2;
    };
    if (b.interIntra) {
      const bool wedge = b.wedgeIi; const uint8_t* m = wedge ? masks().get(b.size, 0, b.wedge) : nullptr;
      const int scale = 128 / std::max(w, h);
      for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) {
        int k;
        if (wedge) k = shrink(m, i, j);
        else k = b.interIntra == 2 ? kIiWeights[j * scale] : b.interIntra == 3 ? kIiWeights[i * scale] : b.interIntra == 4 ? kIiWeights[std::min(i, j) * scale] : 32;
        P& o = d[(ptrdiff_t)j * st + i];
        o = (k * o + (64 - k) * clip(pred[0][j * w + i]) + 32) >> 6;
      }
      return;
    }
    if (!c) {
      if (b.compType == WEDGE) memcpy(mask, masks().get(b.size, b.wedgeSign, b.wedge), (size_t)w * h);
      else { const int sh = bd_ - 8 + post, half = 1 << (sh - 1); for (int i = 0; i < w * h; i++) { const int v = std::min(64, 38 + ((abs(pred[0][i] - pred[1][i]) + half) >> sh) / 16); mask[i] = b.maskType ? 64 - v : v; } }
    }
    const int sh = 6 + post, half = 1 << (sh - 1);
    for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) {
      const int k = shrink(mask, i, j);
      d[(ptrdiff_t)j * st + i] = clip((k * pred[0][j * w + i] + (64 - k) * pred[1][j * w + i] + half) >> sh);
    }
  }
  // Softens the border to neighbours that move differently by mixing in their motion.
  void overlap(const Block& b, int c, int w, int h) {
    const int sx = h_.sx(c), sy = h_.sy(c), st = out_.stride[c], w4 = kW4[b.size], h4 = kH4[b.size];
    const uint8_t* const m[6] = {nullptr, kObmc2, kObmc4, kObmc8, kObmc16, kObmc32};
    int16_t q[64 * 64];
    auto mix = [&](const Block& n, int x4, int y4, int pw, int ph, bool up) {
      const int x = x4 * 4 >> sx, y = y4 * 4 >> sy;
      predict(n, 0, c, x, y, pw, ph, q, false);
      P* d = plane(c) + (size_t)y * st + x; const uint8_t* k = m[msb(up ? ph : pw)];
      for (int j = 0; j < ph; j++) for (int i = 0; i < pw; i++) { P& o = d[(ptrdiff_t)j * st + i]; const int v = k[up ? j : i]; o = (v * o + (64 - v) * clip(q[j * pw + i]) + 32) >> 6; }
    };
    if (b.up && kSubsampled[b.size][sx][sy] >= B8x8) for (int x = b.col, n = 0; n < std::min<int>(4, kLogW4[b.size]) && x < std::min(h_.miCols, b.col + w4);) {
      const Block& a = *at(b.row - 1, x | 1); const int step = clip3(2, 16, kW4[a.size]);
      if (a.ref[0] > 0) { n++; mix(a, x, b.row, std::min(w, step * 4 >> sx), std::min(h >> 1, 32 >> sy), true); }
      x += step;
    }
    if (b.left) for (int y = b.row, n = 0; n < std::min<int>(4, kLogH4[b.size]) && y < std::min(h_.miRows, b.row + h4);) {
      const Block& a = *at(y | 1, b.col - 1); const int step = clip3(2, 16, kH4[a.size]);
      if (a.ref[0] > 0) { n++; mix(a, b.col, y, std::min(w >> 1, 32 >> sx), std::min(h, step * 4 >> sy), false); }
      y += step;
    }
  }
