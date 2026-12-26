// Macroblock records -> pixels for special formats (included by h264x.cpp).
namespace px {
template <class P> struct Lane { typedef typename std::conditional<sizeof(P) == 1, int, int>::type T; };

template <class P> void idct4(P* d, ptrdiff_t s, int32_t* c, int top) {
  int t[16];
  for (int i = 0; i < 4; i++) { const int32_t* r = c + i * 4; const int a = r[0] + r[2], b = r[0] - r[2], e = (r[1] >> 1) - r[3], f = r[1] + (r[3] >> 1); t[i * 4] = a + f; t[i * 4 + 1] = b + e; t[i * 4 + 2] = b - e; t[i * 4 + 3] = a - f; }
  for (int i = 0; i < 4; i++) {
    const int a = t[i] + t[8 + i], b = t[i] - t[8 + i], e = (t[4 + i] >> 1) - t[12 + i], f = t[4 + i] + (t[12 + i] >> 1), o[4] = {a + f, b + e, b - e, a - f};
    for (int j = 0; j < 4; j++) d[j * s + i] = dsp::clip3(0, top, d[j * s + i] + ((o[j] + 32) >> 6));
  }
}
inline void pass8(int* r, int s) {
  const int a0 = r[0] + r[4 * s], a2 = r[0] - r[4 * s], a4 = (r[2 * s] >> 1) - r[6 * s], a6 = r[2 * s] + (r[6 * s] >> 1), b0 = a0 + a6, b2 = a2 + a4, b4 = a2 - a4, b6 = a0 - a6;
  const int a1 = r[5 * s] - r[3 * s] - r[7 * s] - (r[7 * s] >> 1), a3 = r[s] + r[7 * s] - r[3 * s] - (r[3 * s] >> 1), a5 = r[7 * s] - r[s] + r[5 * s] + (r[5 * s] >> 1), a7 = r[3 * s] + r[5 * s] + r[s] + (r[s] >> 1);
  const int b1 = a1 + (a7 >> 2), b7 = a7 - (a1 >> 2), b3 = a3 + (a5 >> 2), b5 = (a3 >> 2) - a5;
  r[0] = b0 + b7; r[7 * s] = b0 - b7; r[s] = b2 + b5; r[6 * s] = b2 - b5; r[2 * s] = b4 + b3; r[5 * s] = b4 - b3; r[3 * s] = b6 + b1; r[4 * s] = b6 - b1;
}
template <class P> void idct8(P* d, ptrdiff_t s, int32_t* c, int top) {
  for (int i = 0; i < 8; i++) pass8(c + i * 8, 1);
  for (int i = 0; i < 8; i++) pass8(c + i, 8);
  for (int j = 0; j < 8; j++) for (int i = 0; i < 8; i++) d[j * s + i] = dsp::clip3(0, top, d[j * s + i] + ((c[j * 8 + i] + 32) >> 6));
}
template <class P> void fill(P* d, ptrdiff_t s, int w, int h, int v) { for (int y = 0; y < h; y++) std::fill_n(d + y * s, w, (P)v); }
// Directional modes; t[-1] is the corner, l the left column.
template <int N, class P> void directional(P* d, ptrdiff_t s, int mode, const P* t, const P* l) {
  P line[3 * N + 4]; P* z = line + N;  // the left column upwards, the corner, the top row
  for (int i = 0; i < N; i++) z[-1 - i] = l[i];
  z[0] = t[-1];
  for (int i = 0; i < N; i++) z[1 + i] = t[i];
  auto f2 = [](int a, int b) { return (a + b + 1) >> 1; };
  auto f3 = [](int a, int b, int c) { return (a + 2 * b + c + 2) >> 2; };
  auto T = [&](int i) { return (int)t[std::min(i, 2 * N - 1)]; };
  auto L = [&](int i) { return (int)l[std::min(i, N - 1)]; };
  for (int y = 0; y < N; y++) for (int x = 0; x < N; x++) {
    int v = 0;
    if (mode == 3) v = f3(T(x + y), T(x + y + 1), T(x + y + 2));
    else if (mode == 4) v = f3(z[x - y - 1], z[x - y], z[x - y + 1]);
    else if (mode == 5) { const int q = 2 * x - y, i = x - (y >> 1); v = q < -1 ? f3(z[-(y - 2 * x)], z[-(y - 2 * x) + 1], z[-(y - 2 * x) + 2]) : q & 1 ? f3(z[i - 1], z[i], z[i + 1]) : f2(z[i], z[i + 1]); }
    else if (mode == 6) { const int q = 2 * y - x, i = y - (x >> 1); v = q < -1 ? f3(z[x - 2 * y], z[x - 2 * y - 1], z[x - 2 * y - 2]) : q & 1 ? f3(z[-i + 1], z[-i], z[-i - 1]) : f2(z[-i], z[-i - 1]); }
    else if (mode == 7) { const int i = x + (y >> 1); v = y & 1 ? f3(T(i), T(i + 1), T(i + 2)) : f2(T(i), T(i + 1)); }
    else { const int i = y + (x >> 1); v = x & 1 ? f3(L(i), L(i + 1), L(i + 2)) : f2(L(i), L(i + 1)); }
    d[y * s + x] = v;
  }
}
// `av`: 1 left, 2 top, 4 top-right, 8 corner.
template <int N, class P> void intraSmall(P* d, ptrdiff_t s, int mode, int av, int mid) {
  P tb[2 * N + 1], l[N]; P* t = tb + 1;
  for (int i = 0; i < N; i++) { l[i] = av & 1 ? d[i * s - 1] : mid; t[i] = av & 2 ? d[i - s] : mid; }
  for (int i = N; i < 2 * N; i++) t[i] = av & 4 ? d[i - s] : t[N - 1];
  t[-1] = av & 8 ? d[-s - 1] : mid;
  if (N == 8) {  // the larger blocks smooth their border first
    P r[17], q[8]; memcpy(r, tb, sizeof r); memcpy(q, l, sizeof q); const P* a = r + 1;
    t[0] = av & 8 ? (a[-1] + 2 * a[0] + a[1] + 2) >> 2 : (3 * a[0] + a[1] + 2) >> 2;
    for (int i = 1; i < 15; i++) t[i] = (a[i - 1] + 2 * a[i] + a[i + 1] + 2) >> 2;
    t[15] = (a[14] + 3 * a[15] + 2) >> 2;
    t[-1] = (av & 3) == 3 ? (a[0] + 2 * a[-1] + q[0] + 2) >> 2 : av & 2 ? (3 * a[-1] + a[0] + 2) >> 2 : av & 1 ? (3 * a[-1] + q[0] + 2) >> 2 : a[-1];
    l[0] = av & 8 ? (a[-1] + 2 * q[0] + q[1] + 2) >> 2 : (3 * q[0] + q[1] + 2) >> 2;
    for (int i = 1; i < 7; i++) l[i] = (q[i - 1] + 2 * q[i] + q[i + 1] + 2) >> 2;
    l[7] = (q[6] + 3 * q[7] + 2) >> 2;
  }
  if (mode == 0) for (int y = 0; y < N; y++) memcpy(d + y * s, t, N * sizeof(P));
  else if (mode == 1) for (int y = 0; y < N; y++) std::fill_n(d + y * s, N, l[y]);
  else if (mode == 2) {
    int a = 0, b = 0; for (int i = 0; i < N; i++) { a += l[i]; b += t[i]; }
    fill(d, s, N, N, (av & 3) == 3 ? (a + b + N) / (2 * N) : av & 1 ? (a + N / 2) / N : av & 2 ? (b + N / 2) / N : mid);
  } else directional<N>(d, s, mode, t, l);
}
template <int N, int M, class P> void plane(P* d, ptrdiff_t s, int top) {
  const int half = N / 2, tall = M / 2; int H = 0, V = 0;
  for (int i = 1; i <= half; i++) H += i * (d[half - 1 + i - s] - d[half - 1 - i - s]);
  for (int i = 1; i <= tall; i++) V += i * (d[(tall - 1 + i) * s - 1] - d[(tall - 1 - i) * s - 1]);
  const int b = N == 16 ? (5 * H + 32) >> 6 : (34 * H + 32) >> 6, c = M == 16 ? (5 * V + 32) >> 6 : (34 * V + 32) >> 6, a = 16 * (d[(M - 1) * s - 1] + d[N - 1 - s]);
  for (int y = 0; y < M; y++) for (int x = 0; x < N; x++) d[y * s + x] = dsp::clip3(0, top, (a + b * (x - half + 1) + c * (y - tall + 1) + 16) >> 5);
}
template <class P> void intra16(P* d, ptrdiff_t s, int mode, bool L, bool T, int mid, int top) {
  if (mode == 0) { for (int y = 0; y < 16; y++) memcpy(d + y * s, d - s, 16 * sizeof(P)); return; }
  if (mode == 1) { for (int y = 0; y < 16; y++) std::fill_n(d + y * s, 16, d[y * s - 1]); return; }
  if (mode == 3) { plane<16, 16>(d, s, top); return; }
  int a = 0; if (L) for (int i = 0; i < 16; i++) a += d[i * s - 1]; if (T) for (int i = 0; i < 16; i++) a += d[i - s];
  fill(d, s, 16, 16, L && T ? (a + 16) >> 5 : L || T ? (a + 8) >> 4 : mid);
}
// `part`: is the left column there for each group of four lines? `H`: 8, or 16 for 4:2:2.
template <class P> void intraChroma(P* d, ptrdiff_t s, int H, int mode, const bool part[4], bool T, int mid, int top) {
  if (mode == 1) { for (int y = 0; y < H; y++) std::fill_n(d + y * s, 8, d[y * s - 1]); return; }
  if (mode == 2) { for (int y = 0; y < H; y++) memcpy(d + y * s, d - s, 8 * sizeof(P)); return; }
  if (mode == 3) { if (H == 8) plane<8, 8>(d, s, top); else plane<8, 16>(d, s, top); return; }
  int l[4] = {}, t[2] = {}, dc[8];
  for (int i = 0; i < H; i++) if (part[i >> 2]) l[i >> 2] += d[i * s - 1];
  if (T) for (int i = 0; i < 8; i++) t[i >> 2] += d[i - s];
  for (int k = 0; k < H / 2; k++) {
    const int x = k & 1, y = k >> 1; const bool L = part[y];
    if (!x == !y) dc[k] = L && T ? (l[y] + t[x] + 4) >> 3 : L ? (l[y] + 2) >> 2 : T ? (t[x] + 2) >> 2 : mid;
    else if (x) dc[k] = T ? (t[x] + 2) >> 2 : L ? (l[y] + 2) >> 2 : mid;
    else dc[k] = L ? (l[y] + 2) >> 2 : T ? (t[x] + 2) >> 2 : mid;
  }
  for (int k = 0; k < H / 2; k++) fill(d + (k >> 1) * 4 * s + (k & 1) * 4, s, 4, 4, dc[k]);
}
// Lossless blocks: the differences are the samples. `add`: 1 each builds on the one to its left, 2 on the one above.
template <class P> void rawBlock(P* d, ptrdiff_t s, int32_t* c, int stride, int w, int h, int add, int top) {
  for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
    int32_t& v = c[y * stride + x];
    if (add == 1 && x) v += c[y * stride + x - 1];
    if (add == 2 && y) v += c[(y - 1) * stride + x];
    d[y * s + x] = dsp::clip3(0, top, d[y * s + x] + v);
  }
}
inline void lumaMc(uint8_t* d, int ds, const uint8_t* r, ptrdiff_t rs, int w, int h, int fx, int fy, int) { dsp::lumaMc(d, ds, r, (int)rs, w, h, fx, fy); }
inline void lumaMc(uint16_t* d, int ds, const uint16_t* r, ptrdiff_t rs, int w, int h, int fx, int fy, int top) {
  auto six = [](int a, int b, int c, int e, int f, int g) { return a - 5 * b + 20 * c + 20 * e - 5 * f + g; };
  auto clip = [&](int v) { v = v < 0 ? 0 : v; return (uint16_t)(v > top ? top : v); };
  if (!(fx | fy)) { for (int y = 0; y < h; y++) memcpy(d + y * ds, r + y * rs, w * 2); return; }
  uint16_t A[256], B[256];
  auto line = [&](uint16_t* o, const uint16_t* p, ptrdiff_t dx) { for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { const uint16_t* q = p + y * rs + x; o[y * 16 + x] = clip((six(q[-2 * dx], q[-dx], q[0], q[dx], q[2 * dx], q[3 * dx]) + 16) >> 5); } };
  auto mid = [&](uint16_t* o) {
    int32_t t[21 * 16];
    for (int y = 0; y < h + 5; y++) for (int x = 0; x < w; x++) { const uint16_t* q = r + (y - 2) * rs + x; t[y * 16 + x] = six(q[-2], q[-1], q[0], q[1], q[2], q[3]); }
    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { const int32_t* q = t + y * 16 + x; o[y * 16 + x] = clip((six(q[0], q[16], q[32], q[48], q[64], q[80]) + 512) >> 10); }
  };
  auto put = [&](const uint16_t* a) { for (int y = 0; y < h; y++) memcpy(d + y * ds, a + y * 16, w * 2); };
  auto avg = [&](const uint16_t* a, const uint16_t* b, ptrdiff_t bs) { for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) d[y * ds + x] = (a[y * 16 + x] + b[y * bs + x] + 1) >> 1; };
  if (!fy) { line(A, r, 1); if (fx == 2) put(A); else avg(A, r + (fx == 3), rs); }
  else if (!fx) { line(A, r, rs); if (fy == 2) put(A); else avg(A, r + (fy == 3) * rs, rs); }
  else if (fx == 2 && fy == 2) { mid(A); put(A); }
  else if (fx == 2) { mid(A); line(B, r + (fy == 3) * rs, 1); avg(A, B, 16); }
  else if (fy == 2) { mid(A); line(B, r + (fx == 3), rs); avg(A, B, 16); }
  else { line(A, r + (fy == 3) * rs, 1); line(B, r + (fx == 3), rs); avg(A, B, 16); }
}
template <class P> void chromaMc(P* d, int ds, const P* r, ptrdiff_t rs, int w, int h, int fx, int fy) {
  const int a = (8 - fx) * (8 - fy), b = fx * (8 - fy), c = (8 - fx) * fy, e = fx * fy;
  for (int y = 0; y < h; y++, d += ds, r += rs) { const P* q = r + rs; for (int x = 0; x < w; x++) d[x] = (a * r[x] + b * r[x + 1] + c * q[x] + e * q[x + 1] + 32) >> 6; }
}
// One line across an edge. `a`, `b`, `tc`: thresholds for this bit depth.
template <class P> void smoothLuma(P* p, ptrdiff_t dx, int bs, int alpha, int beta, int tc0, int top) {
  const int p0 = p[-dx], p1 = p[-2 * dx], q0 = p[0], q1 = p[dx];
  if (abs(p0 - q0) >= alpha || abs(p1 - p0) >= beta || abs(q1 - q0) >= beta) return;
  const int p2 = p[-3 * dx], q2 = p[2 * dx];
  if (bs < 4) {
    const bool ap = abs(p2 - p0) < beta, aq = abs(q2 - q0) < beta; const int tc = tc0 + ap + aq, D = dsp::clip3(-tc, tc, ((q0 - p0) * 4 + (p1 - q1) + 4) >> 3);
    if (ap) p[-2 * dx] = p1 + dsp::clip3(-tc0, tc0, (p2 + ((p0 + q0 + 1) >> 1) - 2 * p1) >> 1);
    if (aq) p[dx] = q1 + dsp::clip3(-tc0, tc0, (q2 + ((p0 + q0 + 1) >> 1) - 2 * q1) >> 1);
    p[-dx] = dsp::clip3(0, top, p0 + D); p[0] = dsp::clip3(0, top, q0 - D);
    return;
  }
  const bool strong = abs(p0 - q0) < (alpha >> 2) + 2;
  if (strong && abs(p2 - p0) < beta) { const int p3 = p[-4 * dx]; p[-dx] = (p2 + 2 * p1 + 2 * p0 + 2 * q0 + q1 + 4) >> 3; p[-2 * dx] = (p2 + p1 + p0 + q0 + 2) >> 2; p[-3 * dx] = (2 * p3 + 3 * p2 + p1 + p0 + q0 + 4) >> 3; }
  else p[-dx] = (2 * p1 + p0 + q1 + 2) >> 2;
  if (strong && abs(q2 - q0) < beta) { const int q3 = p[3 * dx]; p[0] = (p1 + 2 * p0 + 2 * q0 + 2 * q1 + q2 + 4) >> 3; p[dx] = (p0 + q0 + q1 + q2 + 2) >> 2; p[2 * dx] = (2 * q3 + 3 * q2 + q1 + q0 + p0 + 4) >> 3; }
  else p[0] = (2 * q1 + q0 + p1 + 2) >> 2;
}
template <class P> void smoothChroma(P* p, ptrdiff_t dx, int bs, int alpha, int beta, int tc0, int top, int up) {
  const int p0 = p[-dx], p1 = p[-2 * dx], q0 = p[0], q1 = p[dx];
  if (abs(p0 - q0) >= alpha || abs(p1 - p0) >= beta || abs(q1 - q0) >= beta) return;
  if (bs < 4) { const int tc = tc0 + 1, D = dsp::clip3(-tc, tc, ((q0 - p0) * 4 + (p1 - q1) + 4) >> 3); (void)up; p[-dx] = dsp::clip3(0, top, p0 + D); p[0] = dsp::clip3(0, top, q0 - D); }
  else { p[-dx] = (2 * p1 + p0 + q1 + 2) >> 2; p[0] = (2 * q1 + q0 + p1 + 2) >> 2; }
}
}  // namespace px

template <class P>
class Drawer {
 public:
  Drawer(Picture& p, int w, int h, const Sps& s) : p_(p), st_(*p.store), w_(w), h_(h), up_(s.depth - 8), top_((1 << s.depth) - 1), mono_(s.mono), sx_(s.sx), sy_(s.sy), size_(s.cf == 3 ? 768 : s.cf == 2 ? 512 : 384), full_(s.cf == 3), mbaff_(p.mbaff), fieldPic_(p.par > 0), off_(6 * (s.depth - 8)) {}
  void picture(Workers& pool) {
    const int rows = mbaff_ || fieldPic_ ? h_ / 2 : h_;
    auto each = [&](int x, int r, auto&& fn) { if (mbaff_) { fn(x, r * 2); fn(x, r * 2 + 1); } else fn(x, fieldPic_ ? r * 2 + p_.par - 1 : r); };
    pool.wavefront(w_, rows, [&](int x, int r) { each(x, r, [&](int a, int b) { draw(a, b); }); });
    bool filter = false; for (auto& s : p_.slices) filter |= s.deblock != 1;
    if (filter && !p_.light) pool.wavefront(w_, rows, [&](int x, int r) { each(x, r, [&](int a, int b) { deblock(a, b); }); });
  }

 private:
  struct Spot { P* d[3]; ptrdiff_t s[3]; };
  Spot spot(const Mb& m, int x, int y) const {
    Spot r;
    for (int c = 0; c < 3; c++) {
      const int n = c ? 16 >> sy_ : 16, w = c ? 16 >> sx_ : 16; const ptrdiff_t st = st_.px->stride[c]; P* b = (P*)st_.px->p[c];
      if (m.field) { r.d[c] = b + ((y >> 1) * 2 * n + (y & 1)) * st + x * w; r.s[c] = 2 * st; } else { r.d[c] = b + (ptrdiff_t)y * n * st + x * w; r.s[c] = st; }
    }
    return r;
  }
  void draw(int x, int y) {
    const Mb& m = st_.mb[(size_t)y * w_ + x]; const Slice& s = p_.slices[m.slice];
    const Spot o = spot(m, x, y); const int planes = mono_ ? 1 : 3, mid = 128 << up_;
    int32_t* c = m.coef ? &p_.coef[(size_t)(m.coef - 1) * size_] : nullptr;
    if (m.kind == kPcm) {
      for (int j = 0; j < 16; j++) for (int i = 0; i < 16; i++) o.d[0][j * o.s[0] + i] = c[j * 16 + i];
      const int w = 16 >> sx_, h = 16 >> sy_;
      for (int k = 1; k < planes; k++) for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) o.d[k][j * o.s[k] + i] = c[256 + (k - 1) * w * h + j * w + i];
      return;
    }
    if (m.intra()) {
      Around n; n.set(st_.mb.data(), w_, x, y, mbaff_, fieldPic_, m.field, m.slice);
      const bool strict = s.pps->constrainedIntra;
      auto ok = [&](const Mb* q) { return q && !(strict && !q->intra()); };
      auto left = [&](int line) { int q; return ok(n.left(line, 16, &q)); };
      const bool T = ok(n.B), C = ok(n.C), D = ok(n.D);
      bool L4[4]; for (int k = 0; k < 4; k++) L4[k] = left(k * 4) && left(k * 4 + 1);
      const bool half[2] = {L4[0] && L4[1], L4[2] && L4[3]}, L = half[0] && half[1];
      if (m.kind == kI16) {
        int mode = m.i16;
        if ((mode == 0 && !T) || (mode == 1 && !L) || (mode == 3 && !(L && T && D))) mode = 2;
        for (int p = 0; p < (full_ ? 3 : 1); p++) px::intra16(o.d[p], o.s[p], mode, L, T, mid, top_);
      } else for (int p = 0; p < (full_ ? 3 : 1); p++) {
        int32_t* const e = c ? c + 256 * p : nullptr;
        const int sz = m.kind == kI8 ? 2 : 1, cnt = sz == 2 ? 4 : 16;
        for (int i = 0; i < cnt; i++) {
          const int k = sz == 2 ? i * 4 : i, bx = blkX(k), by = blkY(k);
          const bool l = bx || (sz == 2 ? half[by >> 1] : L4[by]), t = by || T, dg = bx && by ? true : bx ? T : by ? left(by * 4 - 1) : D;
          const bool r = !by ? (bx + sz < 4 ? T : C) : sz == 2 ? i == 2 : bx < 3 && (0x5757 >> k & 1) && k != 13;
          P* d = o.d[p] + by * 4 * o.s[p] + bx * 4; const ptrdiff_t st = o.s[p]; const bool some = m.nz[p] >> (by * 4 + bx) & 1; const int av = l | t << 1 | r << 2 | dg << 3, mode = m.ipred[by * 4 + bx];
          const int run = mode == 1 ? 1 : mode == 0 ? 2 : 0;
          if (sz == 2) { px::intraSmall<8>(d, st, mode, av, mid); if (some) { if (m.raw) px::rawBlock(d, st, e + i * 64, 8, 8, 8, run, top_); else px::idct8(d, st, e + i * 64, top_); } }
          else { px::intraSmall<4>(d, st, mode, av, mid); if (some) { if (m.raw) px::rawBlock(d, st, e + k * 16, 4, 4, 4, run, top_); else px::idct4(d, st, e + k * 16, top_); } }
        }
      }
      if (!mono_ && !full_) {
        int cm = m.chroma;
        if ((cm == 1 && !L) || (cm == 2 && !T) || (cm == 3 && !(L && T && D))) cm = 0;
        for (int k = 1; k < 3; k++) { const bool two[4] = {half[0], half[1]}; px::intraChroma(o.d[k], o.s[k], 16 >> sy_, cm, sy_ ? two : L4, T, mid, top_); }
      }
    } else inter(s, m, x, y, o);
    if (mono_) for (int k = 1; k < 3; k++) px::fill(o.d[k], o.s[k], 8, 8, mid);
    if (!c) return;
    // Lossless differences may build on each other across a whole plane of the macroblock.
    auto whole = [&](int p, const int32_t* from, int w, int h, int run) {
      int32_t all[256];
      for (int k = 0; k < w * h / 16; k++) { const int x = w == 16 ? blkX(k) : k & 1, y = w == 16 ? blkY(k) : k >> 1; for (int i = 0; i < 16; i++) all[(y * 4 + (i >> 2)) * w + x * 4 + (i & 3)] = from[k * 16 + i]; }
      px::rawBlock(o.d[p], o.s[p], all, w, w, h, run, top_);
    };
    for (int p = 0; p < (full_ ? 3 : 1); p++) {
      int32_t* const e = c + 256 * p; P* const d = o.d[p]; const ptrdiff_t st = o.s[p]; const int nz = m.nz[p];
      if (m.kind == kI16) {
        if (m.raw) whole(p, e, 16, 16, m.i16 == 1 ? 1 : m.i16 == 0 ? 2 : 0);
        else for (int k = 0; k < 16; k++) if (e[k * 16] || (nz >> (blkY(k) * 4 + blkX(k)) & 1)) px::idct4(d + blkY(k) * 4 * st + blkX(k) * 4, st, e + k * 16, top_);
      } else if (!m.intra() && nz) {
        if (m.t8) { for (int q = 0; q < 4; q++) { const int bx = (q & 1) * 2, by = (q >> 1) * 2; P* const z = d + by * 4 * st + bx * 4; if (nz >> (by * 4 + bx) & 1) { if (m.raw) px::rawBlock(z, st, e + q * 64, 8, 8, 8, 0, top_); else px::idct8(z, st, e + q * 64, top_); } } }
        else for (int k = 0; k < 16; k++) if (nz >> (blkY(k) * 4 + blkX(k)) & 1) { P* const z = d + blkY(k) * 4 * st + blkX(k) * 4; if (m.raw) px::rawBlock(z, st, e + k * 16, 4, 4, 4, 0, top_); else px::idct4(z, st, e + k * 16, top_); }
      }
    }
    if (m.cbp >> 4 && !full_) for (int p = 0; p < 2; p++) {
      const int blocks = sy_ ? 4 : 8;
      if (m.raw) { whole(1 + p, c + 256 + p * blocks * 16, 8, blocks * 2, m.intra() ? m.chroma == 1 ? 1 : m.chroma == 2 ? 2 : 0 : 0); continue; }
      for (int k = 0; k < blocks; k++) { int32_t* q = c + 256 + (p * blocks + k) * 16; if (q[0] || m.cnz[p][k]) px::idct4(o.d[1 + p] + (k >> 1) * 4 * o.s[1] + (k & 1) * 4, o.s[1], q, top_); }
    }
  }

  // ---- Motion compensation
  void fetch(P* t, const P* src, ptrdiff_t stride, int W, int H, int x, int y, int w, int h) const {
    for (int j = 0; j < h; j++) { const P* r = src + dsp::clip3(0, H - 1, y + j) * stride; for (int i = 0; i < w; i++) t[j * 32 + i] = r[dsp::clip3(0, W - 1, x + i)]; }
  }
  void part(const Ref& r, P* const d[3], int bx, int by, int w, int h, const int16_t* mv, int curPar) const {
    const Planes& q = *r.s->px; const int fields = r.par ? 2 : 1, low = r.par == 2, W = w_ * 16, H = h_ * 16 / fields;
    const P* b = (const P*)q.p[0] + (low ? q.stride[0] : 0); const ptrdiff_t st = (ptrdiff_t)q.stride[0] * fields;
    const int x = bx + (mv[0] >> 2), y = by + (mv[1] >> 2);
    P t[32 * 24]; const P* s = b + y * st + x; ptrdiff_t ss = st;
    if (x < 2 || y < 2 || x + w + 3 > W || y + h + 3 > H) { fetch(t, b, st, W, H, x - 2, y - 2, w + 5, h + 5); s = t + 2 * 32 + 2; ss = 32; }
    px::lumaMc(d[0], 16, s, ss, w, h, mv[0] & 3, mv[1] & 3, top_);
    if (mono_) return;
    if (full_) {
      for (int c = 1; c < 3; c++) {
        const P* cb = (const P*)q.p[c] + (low ? q.stride[c] : 0);
        s = cb + y * st + x; ss = st;
        if (x < 2 || y < 2 || x + w + 3 > W || y + h + 3 > H) { fetch(t, cb, st, W, H, x - 2, y - 2, w + 5, h + 5); s = t + 2 * 32 + 2; ss = 32; }
        px::lumaMc(d[c], 16, s, ss, w, h, mv[0] & 3, mv[1] & 3, top_);
      }
      return;
    }
    // Fields of different parity sit half a line apart.
    const int my = mv[1] + (sy_ && r.par && curPar && r.par != curPar ? (curPar == 2 ? 2 : -2) : 0), cx = bx / 2 + (mv[0] >> 3), cy = (by >> sy_) + (my >> (2 + sy_)), fy = sy_ ? my & 7 : (my & 3) * 2, HC = H >> sy_;
    w /= 2; h >>= sy_;
    for (int c = 1; c < 3; c++) {
      const P* cb = (const P*)q.p[c] + (low ? q.stride[c] : 0); const ptrdiff_t cs = (ptrdiff_t)q.stride[c] * fields;
      s = cb + cy * cs + cx; ss = cs;
      if (cx < 0 || cy < 0 || cx + w + 1 > W / 2 || cy + h + 1 > HC) { fetch(t, cb, cs, W / 2, HC, cx, cy, w + 1, h + 1); s = t; ss = 32; }
      px::chromaMc(d[c], 16, s, ss, w, h, mv[0] & 7, fy);
    }
  }
  void interPart(const Slice& s, const Mb& m, int mx, int my, const Spot& o, int x, int y, int w, int h) const {
    const int b = y / 4 * 4 + x / 4, q = y / 8 * 2 + x / 8, r[2] = {m.ref[0][q], m.ref[1][q]}, own = mbaff_ && m.field, low = my & 1;
    P buf[2][3][256]; const int by = (m.field ? my >> 1 : my) * 16 + y;
    for (int l = 0; l < 2; l++) if (r[l] >= 0) { P* d[3] = {buf[l][0], buf[l][1], buf[l][2]}; part(s.ref(l, r[l], own, low), d, mx * 16 + x, by, w, h, m.mv[l][b], m.field ? 1 + low : 0); }
    for (int c = 0; c < (mono_ ? 1 : 3); c++) {
      const int W = c ? w >> sx_ : w, H = c ? h >> sy_ : h; const ptrdiff_t st = o.s[c]; P* d = o.d[c] + (c ? y >> sy_ : y) * st + (c ? x >> sx_ : x);
      if (r[0] >= 0 && r[1] >= 0) {
        const P *a = buf[0][c], *e = buf[1][c]; int w0 = 1, w1 = 1, f = 0, lg = 0;
        const int e0 = r[0] >> own, e1 = r[1] >> own;
        if (s.wmode == 1) { w0 = s.w[0][e0][c]; w1 = s.w[1][e1][c]; f = ((s.o[0][e0][c] + s.o[1][e1][c]) * (1 << up_) + 1) >> 1; lg = s.wd[c > 0]; }
        else if (s.wmode == 2) { w1 = s.iw[own ? 1 + low : 0][r[0]][r[1]]; w0 = 64 - w1; lg = 5; }
        for (int j = 0; j < H; j++) for (int i = 0; i < W; i++) { const int v = ((a[j * 16 + i] * w0 + e[j * 16 + i] * w1 + (1 << lg)) >> (lg + 1)) + f; d[j * st + i] = v < 0 ? 0 : v > top_ ? top_ : v; }
      } else {
        const int l = r[0] < 0, k = r[l] >> own; const P* a = buf[l][c];
        if (s.wmode == 1) { const int g = s.w[l][k][c], f = s.o[l][k][c] * (1 << up_), lg = s.wd[c > 0], rnd = lg ? 1 << (lg - 1) : 0; for (int j = 0; j < H; j++) for (int i = 0; i < W; i++) d[j * st + i] = dsp::clip3(0, top_, ((a[j * 16 + i] * g + rnd) >> lg) + f); }
        else for (int j = 0; j < H; j++) memcpy(d + j * st, a + j * 16, W * sizeof(P));
      }
    }
  }
  void inter(const Slice& s, const Mb& m, int mx, int my, const Spot& o) const {
    if (m.part == 0) interPart(s, m, mx, my, o, 0, 0, 16, 16);
    else if (m.part == 1) for (int i = 0; i < 2; i++) interPart(s, m, mx, my, o, 0, i * 8, 16, 8);
    else if (m.part == 2) for (int i = 0; i < 2; i++) interPart(s, m, mx, my, o, i * 8, 0, 8, 16);
    else for (int q = 0; q < 4; q++) { const int w = m.sub[q] >= 2 ? 4 : 8, h = m.sub[q] & 1 ? 4 : 8; for (int j = 0; j < 8; j += h) for (int i = 0; i < 8; i += w) interPart(s, m, mx, my, o, (q & 1) * 8 + i, (q >> 1) * 8 + j, w, h); }
  }

  // ---- Smoothing of block edges
  static bool moves(const Mb& a, int i, const Mb& b, int j, int limit) {
    const int qa = (i >> 3) * 2 + (i >> 1 & 1), qb = (j >> 3) * 2 + (j >> 1 & 1), a0 = a.refId[0][qa], a1 = a.refId[1][qa], b0 = b.refId[0][qb], b1 = b.refId[1][qb];
    auto far = [&](int la, int lb) { return abs(a.mv[la][i][0] - b.mv[lb][j][0]) >= 4 || abs(a.mv[la][i][1] - b.mv[lb][j][1]) >= limit; };
    if (!((a0 == b0 && a1 == b1) || (a0 == b1 && a1 == b0))) return true;
    const bool straight = (a0 >= 0 && far(0, 0)) || (a1 >= 0 && far(1, 1)), cross = (a0 >= 0 && far(0, 1)) || (a1 >= 0 && far(1, 0));
    if (a0 == a1) return straight && cross;
    return a0 == b0 ? straight : cross;
  }
  struct Level { int alpha, beta, a; };
  Level level(const Slice& s, int qp) const { const int a = dsp::clip3(0, 51, qp + s.alphaOff), b = dsp::clip3(0, 51, qp + s.betaOff); return {kAlpha[a] << up_, kBeta[b] << up_, a}; }
  Level level(const Slice& s, const Mb& m, const Mb& n, int c) const {
    if (!c) return level(s, (m.qp + n.qp + 1) >> 1);
    return level(s, (Reader::chromaQp(*s.pps, m.qp, c - 1, off_) + Reader::chromaQp(*s.pps, n.qp, c - 1, off_) + 1) >> 1);
  }
  // `count` lines along an edge, all with the same strength.
  void run(P* d, ptrdiff_t dx, ptrdiff_t dy, int count, int bs, const Level& v, bool colour) const {
    if (!bs || !v.alpha || !v.beta) return;
    const int tc = bs < 4 ? kTc0[v.a][bs - 1] << up_ : 0;
    for (int i = 0; i < count; i++, d += dy) if (colour) chroma(d, dx, bs, v, tc); else px::smoothLuma(d, dx, bs, v.alpha, v.beta, tc, top_);
  }
  void chroma(P* d, ptrdiff_t dx, int bs, const Level& v, int tc) const { px::smoothChroma(d, dx, bs, v.alpha, v.beta, tc, top_, up_); }
  void deblock(int x, int y) {
    const Mb& m = st_.mb[(size_t)y * w_ + x]; const Slice& s = p_.slices[m.slice];
    if (s.deblock == 1) return;
    const Spot o = spot(m, x, y); const int planes = mono_ ? 1 : 3, limit = m.field ? 2 : 4;
    const Mb* all = st_.mb.data();
    auto usable = [&](const Mb* n) { return !(s.deblock == 2 && n->slice != m.slice); };
    auto coded = [&](const Mb& a, int b) { return (a.nz[0] >> b & 1) != 0; };
    // Left border next to a pair of the other kind: every line has its own neighbour.
    bool leftDone = false;
    if (mbaff_ && x) {
      const Mb* t = all + (size_t)(y & ~1) * w_ + x - 1;
      if (t->field != m.field) {
        leftDone = true;
        if (usable(t)) {
          Around n; n.pairs = true; n.field = m.field; n.bottom = y & 1; n.A[0] = t; n.A[1] = t + w_;
          for (int c = 0; c < planes; c++) for (int i = 0, lines = c ? 16 >> sy_ : 16, sh = c ? 2 - sy_ : 2; i < lines; i++) {
            int q; const Mb& a = *n.left(i, lines, &q); const int bq = (i >> sh) * 4, bp = (q >> sh) * 4 + 3;
            const int bs = m.intra() || a.intra() ? 4 : coded(m, bq) || coded(a, bp) ? 2 : 1;
            run(o.d[c] + i * o.s[c], 1, 0, 1, bs, level(s, m, a, c), c > 0 && !full_);
          }
        }
      }
    }
    for (int dir = 0; dir < 2; dir++) for (int e = 0; e < 4; e++) {
      const Mb* n = &m; bool other = false;
      if (!e) {
        if (!dir) { if (!x || leftDone) continue; n = &m - 1; }
        else if (fieldPic_) { if (y < 2) continue; n = &m - 2 * w_; }
        else if (!mbaff_) { if (!y) continue; n = &m - w_; }
        else if (!m.field && (y & 1)) n = &m - w_;
        else {
          if (y < 2) continue;
          const Mb* t = &m - ((y & 1) ? w_ : 0) - 2 * w_;  // upper macroblock of the pair above
          if (!m.field && t->field) {  // the two fields above are smoothed one after the other
            if (!usable(t)) continue;
            for (int f = 0; f < 2; f++) for (int c = 0; c < planes; c++) {
              const Mb& a = t[f ? w_ : 0]; const Level v = level(s, m, a, c); const int len = c ? 4 >> sx_ : 4;
              for (int k = 0; k < 4; k++) run(o.d[c] + f * o.s[c] + k * len, 2 * o.s[c], 1, len, m.intra() || a.intra() ? 3 : coded(m, k) || coded(a, 12 + k) ? 2 : 1, v, c > 0 && !full_);
            }
            continue;
          }
          n = m.field && !(y & 1) && t->field ? t : t + w_;
          other = m.field != n->field;
        }
        if (!usable(n)) continue;
      } else if ((e & 1) && m.t8 && !(dir && !sy_ && sx_ && !mono_)) continue;  // 4:2:2 colour has edges of its own there
      int bs[4], any = 0;
      const int most = !e && (!dir || (!m.field && !n->field)) ? 4 : 3;
      for (int k = 0; k < 4; k++) {
        const int q = dir ? e * 4 + k : k * 4 + e, r = dir ? ((e + 3) & 3) * 4 + k : k * 4 + ((e + 3) & 3);
        bs[k] = m.intra() || n->intra() ? most : coded(m, q) || coded(*n, r) ? 2 : other ? 1 : moves(m, q, *n, r, limit);
        any |= bs[k];
      }
      if (!any) continue;
      for (int c = 0; c < planes; c++) {
        // Colour planes of half size only have every second edge.
        if (c ? (e & 1) && (dir ? sy_ : sx_) : (e & 1) && m.t8) continue;
        if (c && full_ && (e & 1) && m.t8) continue;
        const int along = c ? 4 >> (dir ? sx_ : sy_) : 4, across = c ? 4 >> (dir ? sy_ : sx_) : 4; const ptrdiff_t st = o.s[c]; const Level v = level(s, m, *n, c);
        P* d = o.d[c] + e * across * (dir ? st : 1);
        for (int k = 0; k < 4; k++) run(d + k * along * (dir ? 1 : st), dir ? st : 1, dir ? 1 : st, along, bs[k], v, c > 0 && !full_);
      }
    }
  }

  Picture& p_; Store& st_; const int w_, h_, up_, top_; const bool mono_; const int sx_, sy_, size_; const bool full_, mbaff_, fieldPic_; const int off_;
};
