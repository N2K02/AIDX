// Pixel reconstruction for H.264: transforms, prediction, motion compensation, deblocking.
#pragma once
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <type_traits>

namespace aidx { namespace dsp {

static inline uint8_t clip(int v) { return v & ~255 ? (v < 0 ? 0 : 255) : v; }
static inline int clip3(int a, int b, int v) { return v < a ? a : v > b ? b : v; }

// Same result, but written the way compilers turn into minimum and maximum instructions.
static inline int16_t clipLane(int16_t v) { v = v < 0 ? 0 : v; return v > 255 ? 255 : v; }

// Eight 16-bit lanes: NEON on phones, SSE on PCs. Lanes are unsigned because damaged streams may wrap
// around; shifts to the right go through the signed type.
typedef uint16_t V8 __attribute__((vector_size(16)));
typedef int16_t S8 __attribute__((vector_size(16)));
typedef uint8_t B8 __attribute__((vector_size(8)));
static inline V8 sar(V8 v, int n) { return (V8)((S8)v >> n); }
static inline V8 load(const int16_t* p) { V8 v; memcpy(&v, p, 16); return v; }

// Adds residuals with 6 fraction bits to N pixels.
template <int N>
static inline void addRow(uint8_t* d, V8 r) {
  B8 b = {};
  memcpy(&b, d, N);
  S8 v = (S8)(__builtin_convertvector(b, V8) + sar(r + 32, 6));
  v &= ~(v >> 15);
  const S8 over = (S8)(v > 255);
  v = (v & ~over) | (over & 255);
  b = __builtin_convertvector(v, B8);
  memcpy(d, &b, N);
}
#define AIDX_LOW(a, b) __builtin_shufflevector(a, b, 0, 8, 1, 9, 2, 10, 3, 11)
#define AIDX_HIGH(a, b) __builtin_shufflevector(a, b, 4, 12, 5, 13, 6, 14, 7, 15)

inline void idct4(uint8_t* d, int s, int16_t* c) {
  // The four rows sit in the lower halves of r[0..3].
  V8 x = load(c), y = load(c + 8), r[4];
  auto spread = [&] { r[0] = x; r[1] = __builtin_shufflevector(x, x, 4, 5, 6, 7, 4, 5, 6, 7); r[2] = y; r[3] = __builtin_shufflevector(y, y, 4, 5, 6, 7, 4, 5, 6, 7); };
  auto turn = [&] {
    V8 p = AIDX_LOW(r[0], r[2]), q = AIDX_LOW(r[1], r[3]);
    x = AIDX_LOW(p, q); y = AIDX_HIGH(p, q);
    spread();
  };
  auto pass = [&] {
    V8 e = r[0] + r[2], f = r[0] - r[2], g = sar(r[1], 1) - r[3], h = r[1] + sar(r[3], 1);
    r[0] = e + h; r[1] = f + g; r[2] = f - g; r[3] = e - h;
  };
  spread(); turn(); pass(); turn(); pass();
  for (int i = 0; i < 4; i++) addRow<4>(d + i * s, r[i]);
  memset(c, 0, 32);
}

inline void turn8(V8* r) {
  V8 a[8], b[8];
  for (int i = 0; i < 4; i++) { a[i * 2] = AIDX_LOW(r[i], r[i + 4]); a[i * 2 + 1] = AIDX_HIGH(r[i], r[i + 4]); }
  for (int i = 0; i < 4; i++) { b[i * 2] = AIDX_LOW(a[i], a[i + 4]); b[i * 2 + 1] = AIDX_HIGH(a[i], a[i + 4]); }
  for (int i = 0; i < 4; i++) { r[i * 2] = AIDX_LOW(b[i], b[i + 4]); r[i * 2 + 1] = AIDX_HIGH(b[i], b[i + 4]); }
}
inline void pass8(V8* r) {
  V8 a0 = r[0] + r[4], a2 = r[0] - r[4], a4 = sar(r[2], 1) - r[6], a6 = r[2] + sar(r[6], 1);
  V8 b0 = a0 + a6, b2 = a2 + a4, b4 = a2 - a4, b6 = a0 - a6;
  V8 a1 = r[5] - r[3] - r[7] - sar(r[7], 1), a3 = r[1] + r[7] - r[3] - sar(r[3], 1);
  V8 a5 = r[7] - r[1] + r[5] + sar(r[5], 1), a7 = r[3] + r[5] + r[1] + sar(r[1], 1);
  V8 b1 = a1 + sar(a7, 2), b7 = a7 - sar(a1, 2), b3 = a3 + sar(a5, 2), b5 = sar(a3, 2) - a5;
  r[0] = b0 + b7; r[7] = b0 - b7; r[1] = b2 + b5; r[6] = b2 - b5;
  r[2] = b4 + b3; r[5] = b4 - b3; r[3] = b6 + b1; r[4] = b6 - b1;
}
inline void idct8(uint8_t* d, int s, int16_t* c) {
  V8 r[8];
  for (int i = 0; i < 8; i++) r[i] = load(c + i * 8);
  turn8(r); pass8(r); turn8(r); pass8(r);
  for (int i = 0; i < 8; i++) addRow<8>(d + i * s, r[i]);
  memset(c, 0, 128);
}
#undef AIDX_LOW
#undef AIDX_HIGH

// ---- Intra prediction. `av`: 1 left, 2 top, 4 top-right, 8 top-left.
inline void fill(uint8_t* d, int s, int w, int h, int v) { for (int y = 0; y < h; y++) memset(d + y * s, v, w); }

// Directional modes shared by 4x4 and 8x8. p[-1] is the corner, p[0..2N-1] top, l[0..N-1] left.
template <int N>
inline void directional(uint8_t* d, int s, int mode, const uint8_t* t, const uint8_t* l) {
  auto T = [&](int i) { return (int)t[i]; };                    // i >= -1
  auto L = [&](int i) { return i < 0 ? (int)t[-1] : (int)l[i]; };
  auto f2 = [](int a, int b) { return (a + b + 1) >> 1; };
  auto f3 = [](int a, int b, int c) { return (a + 2 * b + c + 2) >> 2; };
  for (int y = 0; y < N; y++) for (int x = 0; x < N; x++) {
    int v = 0;
    switch (mode) {
      case 3: v = x == N - 1 && y == N - 1 ? f3(T(2 * N - 2), T(2 * N - 1), T(2 * N - 1)) : f3(T(x + y), T(x + y + 1), T(x + y + 2)); break;
      case 4: v = x > y ? f3(x - y < 2 ? T(-1) : T(x - y - 2), T(x - y - 1), T(x - y))
                : x < y ? f3(L(y - x - 2), L(y - x - 1), L(y - x)) : f3(T(0), T(-1), L(0)); break;
      case 5: { int z = 2 * x - y, i = x - (y >> 1);
        if (z >= 0) v = z & 1 ? f3(i - 2 < -1 ? L(0) : T(i - 2), T(i - 1), T(i)) : f2(T(i - 1), T(i));
        else if (z == -1) v = f3(L(0), T(-1), T(0));
        else v = f3(L(y - 2 * x - 1), L(y - 2 * x - 2), L(y - 2 * x - 3)); } break;
      case 6: { int z = 2 * y - x, i = y - (x >> 1);
        if (z >= 0) v = z & 1 ? f3(i - 2 < -1 ? T(0) : L(i - 2), L(i - 1), L(i)) : f2(L(i - 1), L(i));
        else if (z == -1) v = f3(L(0), T(-1), T(0));
        else v = f3(T(x - 2 * y - 1), T(x - 2 * y - 2), T(x - 2 * y - 3)); } break;
      case 7: { int i = x + (y >> 1); v = y & 1 ? f3(T(i), T(i + 1), T(i + 2)) : f2(T(i), T(i + 1)); } break;
      case 8: { int z = x + 2 * y, i = y + (x >> 1);
        if (z > 2 * N - 3) v = L(N - 1);
        else if (z == 2 * N - 3) v = f3(L(N - 2), L(N - 1), L(N - 1));
        else v = z & 1 ? f3(L(i), L(i + 1), L(i + 2)) : f2(L(i), L(i + 1)); } break;
    }
    d[y * s + x] = v;
  }
}

template <int N>
inline void simpleModes(uint8_t* d, int s, int mode, int av, const uint8_t* t, const uint8_t* l) {
  constexpr int lg = N == 4 ? 2 : 3;
  if (mode == 0) for (int y = 0; y < N; y++) memcpy(d + y * s, t, N);
  else if (mode == 1) for (int y = 0; y < N; y++) memset(d + y * s, l[y], N);
  else {
    int a = 0, b = 0;
    for (int i = 0; i < N; i++) { a += l[i]; b += t[i]; }
    int v = (av & 3) == 3 ? (a + b + N) >> (lg + 1) : av & 1 ? (a + N / 2) >> lg : av & 2 ? (b + N / 2) >> lg : 128;
    fill(d, s, N, N, v);
  }
}

inline void intra4(uint8_t* d, int s, int mode, int av) {
  uint8_t tb[9], l[4];
  uint8_t* t = tb + 1;
  for (int i = 0; i < 4; i++) l[i] = av & 1 ? d[i * s - 1] : 128;
  if (av & 2) memcpy(t, d - s, 4); else memset(t, 128, 4);
  if (av & 4) memcpy(t + 4, d - s + 4, 4); else memset(t + 4, t[3], 4);
  t[-1] = av & 8 ? d[-s - 1] : 128;
  if (mode < 3) simpleModes<4>(d, s, mode, av, t, l); else directional<4>(d, s, mode, t, l);
}

inline void intra8(uint8_t* d, int s, int mode, int av) {
  int r[17], q[8];  // raw top (r[0] corner), raw left
  for (int i = 0; i < 8; i++) { q[i] = av & 1 ? d[i * s - 1] : 128; r[i + 1] = av & 2 ? d[i - s] : 128; }
  for (int i = 8; i < 16; i++) r[i + 1] = av & 4 ? d[i - s] : r[8];
  r[0] = av & 8 ? d[-s - 1] : 128;
  uint8_t tb[17], l[8];
  uint8_t* t = tb + 1;
  t[0] = av & 8 ? (r[0] + 2 * r[1] + r[2] + 2) >> 2 : (3 * r[1] + r[2] + 2) >> 2;
  for (int i = 1; i < 15; i++) t[i] = (r[i] + 2 * r[i + 1] + r[i + 2] + 2) >> 2;
  t[15] = (r[15] + 3 * r[16] + 2) >> 2;
  t[-1] = (av & 3) == 3 ? (r[1] + 2 * r[0] + q[0] + 2) >> 2 : av & 2 ? (3 * r[0] + r[1] + 2) >> 2
        : av & 1 ? (3 * r[0] + q[0] + 2) >> 2 : r[0];
  l[0] = av & 8 ? (r[0] + 2 * q[0] + q[1] + 2) >> 2 : (3 * q[0] + q[1] + 2) >> 2;
  for (int i = 1; i < 7; i++) l[i] = (q[i - 1] + 2 * q[i] + q[i + 1] + 2) >> 2;
  l[7] = (q[6] + 3 * q[7] + 2) >> 2;
  if (mode < 3) simpleModes<8>(d, s, mode, av, t, l); else directional<8>(d, s, mode, t, l);
}

template <int N>
inline void plane(uint8_t* d, int s) {
  const int half = N / 2;
  int H = 0, V = 0;
  for (int i = 1; i <= half; i++) {
    H += i * (d[half - 1 + i - s] - d[half - 1 - i - s]);
    V += i * (d[(half - 1 + i) * s - 1] - d[(half - 1 - i) * s - 1]);
  }
  int b = N == 16 ? (5 * H + 32) >> 6 : (34 * H + 32) >> 6, c = N == 16 ? (5 * V + 32) >> 6 : (34 * V + 32) >> 6;
  int a = 16 * (d[(N - 1) * s - 1] + d[N - 1 - s]);
  for (int y = 0; y < N; y++) for (int x = 0; x < N; x++)
    d[y * s + x] = clip((a + b * (x - half + 1) + c * (y - half + 1) + 16) >> 5);
}

inline void intra16(uint8_t* d, int s, int mode, int av) {
  if (mode == 0) { for (int y = 0; y < 16; y++) memcpy(d + y * s, d - s, 16); return; }
  if (mode == 1) { for (int y = 0; y < 16; y++) memset(d + y * s, d[y * s - 1], 16); return; }
  if (mode == 3) { plane<16>(d, s); return; }
  int a = 0, b = 0;
  if (av & 1) for (int i = 0; i < 16; i++) a += d[i * s - 1];
  if (av & 2) for (int i = 0; i < 16; i++) b += d[i - s];
  fill(d, s, 16, 16, (av & 3) == 3 ? (a + b + 16) >> 5 : av & 3 ? (a + b + 8) >> 4 : 128);
}

inline void intraChroma(uint8_t* d, int s, int mode, int av) {  // 0 DC, 1 H, 2 V, 3 plane
  if (mode == 1) { for (int y = 0; y < 8; y++) memset(d + y * s, d[y * s - 1], 8); return; }
  if (mode == 2) { for (int y = 0; y < 8; y++) memcpy(d + y * s, d - s, 8); return; }
  if (mode == 3) { plane<8>(d, s); return; }
  int l[2] = {}, t[2] = {}, dc[4];
  for (int i = 0; i < 8; i++) { if (av & 1) l[i >> 2] += d[i * s - 1]; if (av & 2) t[i >> 2] += d[i - s]; }
  for (int k = 0; k < 4; k++) {
    int x = k & 1, y = k >> 1;
    bool L = av & 1, T = av & 2;
    if (x == y) dc[k] = L && T ? (l[y] + t[x] + 4) >> 3 : L ? (l[y] + 2) >> 2 : T ? (t[x] + 2) >> 2 : 128;
    else if (x) dc[k] = T ? (t[x] + 2) >> 2 : L ? (l[y] + 2) >> 2 : 128;
    else dc[k] = L ? (l[y] + 2) >> 2 : T ? (t[x] + 2) >> 2 : 128;
  }
  for (int k = 0; k < 4; k++) fill(d + (k >> 1) * 4 * s + (k & 1) * 4, s, 4, 4, dc[k]);
}

// ---- Motion compensation. `r` points at the integer sample and has 2 px before and 3 px after.
template <int W>
inline void lumaMcW(uint8_t* d, int ds, const uint8_t* r, int rs, int h, int fx, int fy) {
  auto six = [](int a, int b, int c, int e, int f, int g) { return a - 5 * b + 20 * c + 20 * e - 5 * f + g; };
  auto px = [&](int a, int b, int c, int e, int f, int g) { return (uint8_t)clipLane((int16_t)(six(a, b, c, e, f, g) + 16) >> 5); };
  if (!(fx | fy)) { for (int y = 0; y < h; y++) memcpy(d + y * ds, r + y * rs, W); return; }
  uint8_t A[16 * 16], B[16 * 16];
  auto hor = [&](uint8_t* o, const uint8_t* p) {
    for (int y = 0; y < h; y++) for (int x = 0; x < W; x++) {
      const uint8_t* q = p + y * rs + x;
      o[y * 16 + x] = px(q[-2], q[-1], q[0], q[1], q[2], q[3]);
    }
  };
  auto ver = [&](uint8_t* o, const uint8_t* p) {
    for (int y = 0; y < h; y++) for (int x = 0; x < W; x++) {
      const uint8_t* q = p + y * rs + x;
      o[y * 16 + x] = px(q[-2 * rs], q[-rs], q[0], q[rs], q[2 * rs], q[3 * rs]);
    }
  };
  auto mid = [&](uint8_t* o) {
    int16_t t[21 * 16];
    for (int y = 0; y < h + 5; y++) for (int x = 0; x < W; x++) {
      const uint8_t* q = r + (y - 2) * rs + x;
      t[y * 16 + x] = six(q[-2], q[-1], q[0], q[1], q[2], q[3]);
    }
    for (int y = 0; y < h; y++) for (int x = 0; x < W; x++) {
      const int16_t* q = t + y * 16 + x;
      o[y * 16 + x] = clip((six(q[0], q[16], q[32], q[48], q[64], q[80]) + 512) >> 10);
    }
  };
  auto put = [&](const uint8_t* a) { for (int y = 0; y < h; y++) memcpy(d + y * ds, a + y * 16, W); };
  auto avg = [&](const uint8_t* a, const uint8_t* b, int bs) {
    for (int y = 0; y < h; y++) for (int x = 0; x < W; x++) d[y * ds + x] = (a[y * 16 + x] + b[y * bs + x] + 1) >> 1;
  };
  if (!fy) { hor(A, r); if (fx == 2) put(A); else avg(A, r + (fx == 3), rs); }
  else if (!fx) { ver(A, r); if (fy == 2) put(A); else avg(A, r + (fy == 3) * rs, rs); }
  else if (fx == 2 && fy == 2) { mid(A); put(A); }
  else if (fx == 2) { mid(A); hor(B, r + (fy == 3) * rs); avg(A, B, 16); }
  else if (fy == 2) { mid(A); ver(B, r + (fx == 3)); avg(A, B, 16); }
  else { hor(A, r + (fy == 3) * rs); ver(B, r + (fx == 3)); avg(A, B, 16); }
}

inline void lumaMc(uint8_t* d, int ds, const uint8_t* r, int rs, int w, int h, int fx, int fy) {
  if (w == 16) lumaMcW<16>(d, ds, r, rs, h, fx, fy);
  else if (w == 8) lumaMcW<8>(d, ds, r, rs, h, fx, fy);
  else lumaMcW<4>(d, ds, r, rs, h, fx, fy);
}

template <int W>
inline void chromaMcW(uint8_t* __restrict d, int ds, const uint8_t* __restrict r, int rs, int h, int fx, int fy) {
  if (!(fx | fy)) { for (int y = 0; y < h; y++) memcpy(d + y * ds, r + y * rs, W); return; }
  const uint16_t a = (8 - fx) * (8 - fy), b = fx * (8 - fy), c = (8 - fx) * fy, e = fx * fy;
  for (int y = 0; y < h; y++, d += ds, r += rs) {
    const uint8_t* q = r + rs;
    for (int x = 0; x < W; x++) d[x] = (uint16_t)(a * r[x] + b * r[x + 1] + c * q[x] + e * q[x + 1] + 32) >> 6;
  }
}
inline void chromaMc(uint8_t* d, int ds, const uint8_t* r, int rs, int w, int h, int fx, int fy) {
  if (w == 8) chromaMcW<8>(d, ds, r, rs, h, fx, fy);
  else if (w == 4) chromaMcW<4>(d, ds, r, rs, h, fx, fy);
  else chromaMcW<2>(d, ds, r, rs, h, fx, fy);
}
inline void average(uint8_t* __restrict d, int ds, const uint8_t* __restrict a, const uint8_t* __restrict b, int w, int h) {  // a, b: 16 per row
  auto run = [&](auto W) { for (int y = 0; y < h; y++) for (int x = 0; x < W.value; x++) d[y * ds + x] = (a[y * 16 + x] + b[y * 16 + x] + 1) >> 1; };
  if (w == 16) run(std::integral_constant<int, 16>()); else if (w == 8) run(std::integral_constant<int, 8>());
  else if (w == 4) run(std::integral_constant<int, 4>()); else run(std::integral_constant<int, 2>());
}

// ---- Deblocking. `dx` steps across the edge, `dy` along it.
// Normal smoothing (strength 1 to 3) for all 16 pixels at once, written so the compiler can vectorise it.
inline void edgeLumaNormal(uint8_t* p, int dx, int dy, int alpha, int beta, const uint8_t* tc0, const uint8_t* bs) {
  int16_t v[6][16], t0[16];
  for (int i = 0; i < 16; i++) t0[i] = bs[i >> 2] ? tc0[bs[i >> 2] - 1] : -1;
  if (dy == 1) for (int k = 0; k < 6; k++) { const uint8_t* s = p + (k - 3) * dx; for (int i = 0; i < 16; i++) v[k][i] = s[i]; }
  else for (int i = 0; i < 16; i++) { const uint8_t* s = p + i * dy - 3; for (int k = 0; k < 6; k++) v[k][i] = s[k]; }
  int16_t on[16], any = 0;
  const int16_t A = alpha, B = beta;
  for (int i = 0; i < 16; i++) {
    int16_t a = v[2][i] - v[3][i], b = v[1][i] - v[2][i], c = v[4][i] - v[3][i];
    a = a < 0 ? -a : a; b = b < 0 ? -b : b; c = c < 0 ? -c : c;
    on[i] = -(int16_t)((a < A) & (b < B) & (c < B) & (t0[i] >= 0));
    any |= on[i];
  }
  if (!any) return;
  int16_t o[4][16];
  for (int i = 0; i < 16; i++) {
    int16_t p2 = v[0][i], p1 = v[1][i], p0 = v[2][i], q0 = v[3][i], q1 = v[4][i], q2 = v[5][i], t = t0[i], n = -t0[i];
    int16_t dp = p2 - p0, dq = q2 - q0;
    dp = dp < 0 ? -dp : dp; dq = dq < 0 ? -dq : dq;
    int16_t ap = -(int16_t)(dp < B), aq = -(int16_t)(dq < B), tc = t - ap - aq, nc = -tc;
    int16_t D = ((q0 - p0) * 4 + p1 - q1 + 4) >> 3, m = (p0 + q0 + 1) >> 1;
    D = D < nc ? nc : D; D = D > tc ? tc : D;
    int16_t x = (p2 + m - 2 * p1) >> 1, y = (q2 + m - 2 * q1) >> 1;
    x = x < n ? n : x; x = x > t ? t : x; y = y < n ? n : y; y = y > t ? t : y;
    int16_t P = p0 + (D & on[i]), Q = q0 - (D & on[i]);
    P = P < 0 ? 0 : P; P = P > 255 ? 255 : P; Q = Q < 0 ? 0 : Q; Q = Q > 255 ? 255 : Q;
    o[0][i] = p1 + (x & ap & on[i]); o[1][i] = P; o[2][i] = Q; o[3][i] = q1 + (y & aq & on[i]);
  }
  if (dy == 1) for (int k = 0; k < 4; k++) { uint8_t* s = p + (k - 2) * dx; for (int i = 0; i < 16; i++) s[i] = (uint8_t)o[k][i]; }
  else for (int i = 0; i < 16; i++) { uint8_t* s = p + i * dy - 2; for (int k = 0; k < 4; k++) s[k] = (uint8_t)o[k][i]; }
}

// Strong smoothing (strength 4) at the borders of intra macroblocks.
inline void edgeLumaStrong(uint8_t* p, int dx, int dy, int alpha, int beta) {
  for (int i = 0; i < 16; i++, p += dy) {
    int p0 = p[-dx], p1 = p[-2 * dx], q0 = p[0], q1 = p[dx];
    if (abs(p0 - q0) >= alpha || abs(p1 - p0) >= beta || abs(q1 - q0) >= beta) continue;
    int p2 = p[-3 * dx], q2 = p[2 * dx];
    bool strong = abs(p0 - q0) < (alpha >> 2) + 2;
    if (strong && abs(p2 - p0) < beta) {
      int p3 = p[-4 * dx];
      p[-dx] = (p2 + 2 * p1 + 2 * p0 + 2 * q0 + q1 + 4) >> 3;
      p[-2 * dx] = (p2 + p1 + p0 + q0 + 2) >> 2;
      p[-3 * dx] = (2 * p3 + 3 * p2 + p1 + p0 + q0 + 4) >> 3;
    } else p[-dx] = (2 * p1 + p0 + q1 + 2) >> 2;
    if (strong && abs(q2 - q0) < beta) {
      int q3 = p[3 * dx];
      p[0] = (p1 + 2 * p0 + 2 * q0 + 2 * q1 + q2 + 4) >> 3;
      p[dx] = (p0 + q0 + q1 + q2 + 2) >> 2;
      p[2 * dx] = (2 * q3 + 3 * q2 + q1 + q0 + p0 + 4) >> 3;
    } else p[0] = (2 * q1 + q0 + p1 + 2) >> 2;
  }
}

inline void edgeLuma(uint8_t* p, int dx, int dy, int alpha, int beta, const uint8_t* tc0, const uint8_t* bs) {
  if (!alpha || !beta) return;
  if (bs[0] == 4) edgeLumaStrong(p, dx, dy, alpha, beta);  // strength 4 always covers a whole edge here
  else edgeLumaNormal(p, dx, dy, alpha, beta, tc0, bs);
}

inline void edgeChroma(uint8_t* p, int dx, int dy, int alpha, int beta, const uint8_t* tc0, const uint8_t* bs) {
  if (!alpha || !beta) return;
  for (int i = 0; i < 8; i++, p += dy) {
    int b = bs[i >> 1];
    if (!b) continue;
    int p0 = p[-dx], p1 = p[-2 * dx], q0 = p[0], q1 = p[dx];
    if (abs(p0 - q0) >= alpha || abs(p1 - p0) >= beta || abs(q1 - q0) >= beta) continue;
    if (b < 4) {
      int tc = tc0[b - 1] + 1, D = clip3(-tc, tc, (((q0 - p0) * 4) + (p1 - q1) + 4) >> 3);
      p[-dx] = clip(p0 + D); p[0] = clip(q0 - D);
    } else { p[-dx] = (2 * p1 + p0 + q1 + 2) >> 2; p[0] = (2 * q1 + q0 + p1 + 2) >> 2; }
  }
}

}}  // namespace aidx::dsp
