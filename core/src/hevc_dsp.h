// Pixel work for H.265, for 8-bit and deeper samples. P is uint8_t or uint16_t.
#pragma once
#include <algorithm>
#include <cstdint>
#include <cstdlib>
#include <cstring>

namespace aidx { namespace hevc {

static inline int clip3(int a, int b, int v) { return v < a ? a : v > b ? b : v; }
static inline int16_t sat16(int v) { return v < -32768 ? -32768 : v > 32767 ? 32767 : v; }

// First column block of the 32-point transform; smaller sizes take every 2nd, 4th or 8th row.
static const int8_t kCos[32][16] = {
  {64,64,64,64,64,64,64,64,64,64,64,64,64,64,64,64},
  {90,90,88,85,82,78,73,67,61,54,46,38,31,22,13,4},
  {90,87,80,70,57,43,25,9,-9,-25,-43,-57,-70,-80,-87,-90},
  {90,82,67,46,22,-4,-31,-54,-73,-85,-90,-88,-78,-61,-38,-13},
  {89,75,50,18,-18,-50,-75,-89,-89,-75,-50,-18,18,50,75,89},
  {88,67,31,-13,-54,-82,-90,-78,-46,-4,38,73,90,85,61,22},
  {87,57,9,-43,-80,-90,-70,-25,25,70,90,80,43,-9,-57,-87},
  {85,46,-13,-67,-90,-73,-22,38,82,88,54,-4,-61,-90,-78,-31},
  {83,36,-36,-83,-83,-36,36,83,83,36,-36,-83,-83,-36,36,83},
  {82,22,-54,-90,-61,13,78,85,31,-46,-90,-67,4,73,88,38},
  {80,9,-70,-87,-25,57,90,43,-43,-90,-57,25,87,70,-9,-80},
  {78,-4,-82,-73,13,85,67,-22,-88,-61,31,90,54,-38,-90,-46},
  {75,-18,-89,-50,50,89,18,-75,-75,18,89,50,-50,-89,-18,75},
  {73,-31,-90,-22,78,67,-38,-90,-13,82,61,-46,-88,-4,85,54},
  {70,-43,-87,9,90,25,-80,-57,57,80,-25,-90,-9,87,43,-70},
  {67,-54,-78,38,85,-22,-90,4,90,13,-88,-31,82,46,-73,-61},
  {64,-64,-64,64,64,-64,-64,64,64,-64,-64,64,64,-64,-64,64},
  {61,-73,-46,82,31,-88,-13,90,-4,-90,22,85,-38,-78,54,67},
  {57,-80,-25,90,-9,-87,43,70,-70,-43,87,9,-90,25,80,-57},
  {54,-85,-4,88,-46,-61,82,13,-90,38,67,-78,-22,90,-31,-73},
  {50,-89,18,75,-75,-18,89,-50,-50,89,-18,-75,75,18,-89,50},
  {46,-90,38,54,-90,31,61,-88,22,67,-85,13,73,-82,4,78},
  {43,-90,57,25,-87,70,9,-80,80,-9,-70,87,-25,-57,90,-43},
  {38,-88,73,-4,-67,90,-46,-31,85,-78,13,61,-90,54,22,-82},
  {36,-83,83,-36,-36,83,-83,36,36,-83,83,-36,-36,83,-83,36},
  {31,-78,90,-61,4,54,-88,82,-38,-22,73,-90,67,-13,-46,85},
  {25,-70,90,-80,43,9,-57,87,-87,57,-9,-43,80,-90,70,-25},
  {22,-61,85,-90,73,-38,-4,46,-78,90,-82,54,-13,-31,67,-88},
  {18,-50,75,-89,89,-75,50,-18,-18,50,-75,89,-89,75,-50,18},
  {13,-38,61,-78,88,-90,85,-73,54,-31,4,22,-46,67,-82,90},
  {9,-25,43,-57,70,-80,87,-90,90,-87,80,-70,57,-43,25,-9},
  {4,-13,22,-31,38,-46,54,-61,67,-73,78,-82,85,-88,90,-90}};

// One pass over `cols` columns of an N-point inverse transform. in[k * N + c] -> out[n * N + c].
template <int N>
inline void pass(const int16_t* in, int16_t* out, int rows, int cols, int shift) {
  constexpr int step = 32 / N, half = N / 2;
  int32_t even[16][32] = {}, odd[16][32] = {};
  for (int k = 0; k < rows; k++) {
    const int16_t* s = in + k * N;
    for (int n = 0; n < half; n++) {
      const int m = kCos[k * step][n];
      int32_t* o = k & 1 ? odd[n] : even[n];
      for (int c = 0; c < cols; c++) o[c] += m * s[c];
    }
  }
  const int r = 1 << (shift - 1);
  for (int n = 0; n < half; n++) for (int c = 0; c < N; c++) {
    int a = even[n][c] + r, b = odd[n][c];
    int x = (a + b) >> shift, y = (a - b) >> shift;
    x = x < -32768 ? -32768 : x; x = x > 32767 ? 32767 : x;
    y = y < -32768 ? -32768 : y; y = y > 32767 ? 32767 : y;
    out[n * N + c] = (int16_t)x; out[(N - 1 - n) * N + c] = (int16_t)y;
  }
}
template <int N> inline void turn(const int16_t* a, int16_t* b) { for (int y = 0; y < N; y++) for (int x = 0; x < N; x++) b[x * N + y] = a[y * N + x]; }

// `right` and `low`: position of the outermost coefficients.
template <int N>
inline void idct(int16_t* c, int16_t* out, int right, int low, int depth) {
  alignas(16) int16_t t[N * N], u[N * N];
  if (!right && !low) {
    int v = (sat16((c[0] * 64 + 64) >> 7) * 64 + (1 << (19 - depth))) >> (20 - depth);
    for (int i = 0; i < N * N; i++) out[i] = v;
    return;
  }
  pass<N>(c, t, low + 1, right + 1, 7);
  turn<N>(t, u);
  pass<N>(u, t, right + 1, N, 20 - depth);
  turn<N>(t, out);
}
inline void idst4(const int16_t* c, int16_t* out, int depth) {
  int16_t t[16];
  for (int p = 0; p < 2; p++) {
    const int16_t* s = p ? t : c; int16_t* d = p ? out : t;
    const int sh = p ? 20 - depth : 7, r = 1 << (sh - 1);
    for (int i = 0; i < 4; i++) {  // columns first, then rows
      auto in = [&](int k) { return (int)(p ? s[i * 4 + k] : s[k * 4 + i]); };
      int a = in(0) + in(2), b = in(2) + in(3), e = in(0) - in(3), f = 74 * in(1);
      int v[4] = {29 * a + 55 * b + f, 55 * e - 29 * b + f, 74 * (in(0) - in(2) + in(3)), 55 * a + 29 * e - f};
      for (int k = 0; k < 4; k++) (p ? d[i * 4 + k] : d[k * 4 + i]) = sat16((v[k] + r) >> sh);
    }
  }
}
template <class P>
inline void add(P* d, int s, const int16_t* r, int n, int depth) {
  const int top = (1 << depth) - 1;
  for (int y = 0; y < n; y++, d += s, r += n) for (int x = 0; x < n; x++) { int v = d[x] + r[x]; v = v < 0 ? 0 : v; d[x] = v > top ? top : v; }
}

// ---- Prediction inside a picture. `have`: one bit per `unit` samples, from the lowest left
// neighbour upwards, then the corner, then along the top.
template <class P>
void intra(P* d, int s, int n, int mode, uint64_t have, int unit, bool luma, bool smoothed, bool strong, int depth) {
  P mem[4 * 64 + 1 + 16], mem2[4 * 64 + 1 + 16];
  P* e = mem + 8;  // e[0] is the lowest left sample, e[2n] the corner, e[4n] the last on top
  const int u = 2 * n / unit, total = 2 * u + 1;
  const uint64_t all = total == 64 ? ~0ull : (1ull << total) - 1;
  have &= all;
  auto spot = [&](int i) { return i < 2 * n ? d + (2 * n - 1 - i) * s - 1 : i == 2 * n ? d - s - 1 : d - s + (i - 2 * n - 1); };
  if (!have) for (int i = 0; i <= 4 * n; i++) e[i] = 1 << (depth - 1);
  else {
    auto first = [&](int k) { return k < u ? k * unit : k == u ? 2 * n : 2 * n + 1 + (k - u - 1) * unit; };
    auto size = [&](int k) { return k == u ? 1 : unit; };
    int k0 = __builtin_ctzll(have);
    P last = *spot(first(k0));
    for (int k = 0; k < total; k++) {
      int f = first(k), c = size(k);
      if (have >> k & 1) {
        if (k > u) memcpy(e + f, spot(f), c * sizeof(P)); else for (int i = 0; i < c; i++) e[f + i] = *spot(f + i);
        last = e[f + c - 1];
      } else for (int i = 0; i < c; i++) e[f + i] = last;
    }
  }
  // Smoothing of the border samples
  if (smoothed && n > 4 && mode != 1) {
    int away = std::min(abs(mode - 26), abs(mode - 10));
    if (mode == 0 || away > (n == 8 ? 7 : n == 16 ? 1 : 0)) {
      P* f = mem2 + 8;
      const int c = e[2 * n], bl = e[0], tr = e[4 * n];
      if (strong && luma && n == 32 && abs(c + tr - 2 * e[3 * n]) < 1 << (depth - 5) && abs(c + bl - 2 * e[n]) < 1 << (depth - 5)) {
        for (int i = 0; i <= 64; i++) f[i] = (bl * (64 - i) + c * i + 32) >> 6;
        for (int i = 1; i <= 64; i++) f[64 + i] = (c * (64 - i) + tr * i + 32) >> 6;
        f[0] = bl; f[64] = c; f[128] = tr;
      } else {
        f[0] = bl; f[4 * n] = tr;
        for (int i = 1; i < 4 * n; i++) f[i] = (e[i - 1] + 2 * e[i] + e[i + 1] + 2) >> 2;
      }
      e = f;
    }
  }
  const P* top = e + 2 * n + 1;
  auto left = [&](int y) { return (int)e[2 * n - 1 - y]; };
  const int lg = __builtin_ctz(n), corner = e[2 * n], max = (1 << depth) - 1;
  if (mode == 0) {
    for (int y = 0; y < n; y++) for (int x = 0; x < n; x++)
      d[y * s + x] = ((n - 1 - x) * left(y) + (x + 1) * top[n] + (n - 1 - y) * top[x] + (y + 1) * left(n) + n) >> (lg + 1);
  } else if (mode == 1) {
    int v = n;
    for (int i = 0; i < n; i++) v += left(i) + top[i];
    v >>= lg + 1;
    for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) d[y * s + x] = v;
    if (luma && n < 32) {
      d[0] = (left(0) + 2 * v + top[0] + 2) >> 2;
      for (int x = 1; x < n; x++) d[x] = (top[x] + 3 * v + 2) >> 2;
      for (int y = 1; y < n; y++) d[y * s] = (left(y) + 3 * v + 2) >> 2;
    }
  } else {
    static const int8_t ang[33] = {32,26,21,17,13,9,5,2,0,-2,-5,-9,-13,-17,-21,-26,-32,-26,-21,-17,-13,-9,-5,-2,0,2,5,9,13,17,21,26,32};
    static const int16_t inv[15] = {-4096,-1638,-910,-630,-482,-390,-315,-256,-315,-390,-482,-630,-910,-1638,-4096};
    const bool up = mode >= 18;
    const int a = ang[mode - 2];
    P rm[3 * 32 + 8]; P* ref = rm + 32;
    for (int i = 0; i <= 2 * n; i++) ref[i] = up ? e[2 * n + i] : e[2 * n - i];
    if (a < 0) for (int i = -1; i > (n * a >> 5) - 1; i--) { int k = (i * inv[mode - 11] + 128) >> 8; ref[i] = up ? e[2 * n - k] : e[2 * n + k]; }
    P tmp[32 * 32];
    P* o = up ? d : tmp; const int os = up ? s : n;
    for (int y = 0; y < n; y++) {
      const int idx = (y + 1) * a >> 5, f = (y + 1) * a & 31;
      const P* r = ref + idx + 1;
      if (f) for (int x = 0; x < n; x++) o[y * os + x] = ((32 - f) * r[x] + f * r[x + 1] + 16) >> 5;
      else memcpy(o + y * os, r, n * sizeof(P));
    }
    if (!up) for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) d[y * s + x] = tmp[x * n + y];
    if (luma && n < 32 && a == 0) {
      if (up) for (int y = 0; y < n; y++) d[y * s] = clip3(0, max, top[0] + ((left(y) - corner) >> 1));
      else for (int x = 0; x < n; x++) d[x] = clip3(0, max, left(0) + ((top[x] - corner) >> 1));
    }
  }
}

// ---- Motion compensation: 14-bit intermediate samples, 64 per row.
static const int8_t kLuma[4][8] = {{0,0,0,64,0,0,0,0}, {-1,4,-10,58,17,-5,1,0}, {-1,4,-11,40,40,-11,4,-1}, {0,1,-5,17,58,-10,4,-1}};
static const int8_t kChroma[8][4] = {{0,64,0,0}, {-2,58,10,-2}, {-4,54,16,-2}, {-6,46,28,-4}, {-4,36,36,-4}, {-4,28,46,-6}, {-2,16,54,-4}, {-2,10,58,-2}};
// Every sample and coefficient fits 16 signed bits. Multiplying them as such, eight at a time, lets the compiler use
// the widening multiply-add that both ARM and x86 have.
typedef int16_t Short8 __attribute__((vector_size(16)));
typedef int Int8 __attribute__((vector_size(32)));
typedef uint8_t Byte8 __attribute__((vector_size(8)));
inline Short8 eight(const uint8_t* p) { Byte8 b; memcpy(&b, p, 8); return __builtin_convertvector(b, Short8); }
inline Short8 eight(const uint16_t* p) { Short8 b; memcpy(&b, p, 16); return b; }
inline Short8 eight(const int16_t* p) { Short8 b; memcpy(&b, p, 16); return b; }
template <int T, class S>
inline void fir(int16_t* o, int os, const S* r, int rs, int step, int w, int h, const int8_t* f, int shift) {
  for (int y = 0; y < h; y++, o += os, r += rs) {
    int x = 0;
    for (; x + 8 <= w; x += 8) {
      const S* q = r + x - (T / 2 - 1) * step;
      Int8 v = {};
      for (int k = 0; k < T; k++) v += __builtin_convertvector(eight(q + k * step), Int8) * (int)f[k];
      const Short8 n = __builtin_convertvector(v >> shift, Short8);
      memcpy(o + x, &n, 16);
    }
    for (; x < w; x++) {
      const S* q = r + x - (T / 2 - 1) * step;
      int v = 0;
      for (int k = 0; k < T; k++) v += f[k] * q[k * step];
      o[x] = v >> shift;
    }
  }
}
template <int T, class P>
inline void sample(int16_t* o, const P* r, int rs, int w, int h, const int8_t* fx, const int8_t* fy, int depth) {
  if (!fx && !fy) { for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) o[y * 64 + x] = r[y * rs + x] * (1 << (14 - depth)); return; }
  if (!fy) { fir<T>(o, 64, r, rs, 1, w, h, fx, depth - 8); return; }
  if (!fx) { fir<T>(o, 64, r, rs, rs, w, h, fy, depth - 8); return; }
  alignas(16) int16_t t[(64 + 8) * 64];
  fir<T>(t, 64, r - (T / 2 - 1) * rs, rs, 1, w, h + T - 1, fx, depth - 8);
  fir<T>(o, 64, t + (T / 2 - 1) * 64, 64, 64, w, h, fy, 6);
}
struct Weight { int w, o; };
template <class P>
inline void store(P* d, int s, const int16_t* a, const int16_t* b, int w, int h, int depth) {
  const int sh = b ? 15 - depth : 14 - depth, r = sh ? 1 << (sh - 1) : 0, top = (1 << depth) - 1;
  for (int y = 0; y < h; y++, d += s, a += 64) {
    if (b) { for (int x = 0; x < w; x++) { int v = (a[x] + b[x] + r) >> sh; v = v < 0 ? 0 : v; d[x] = v > top ? top : v; } b += 64; }
    else for (int x = 0; x < w; x++) { int v = (a[x] + r) >> sh; v = v < 0 ? 0 : v; d[x] = v > top ? top : v; }
  }
}
template <class P>
inline void storeWeighted(P* d, int s, const int16_t* a, const int16_t* b, int w, int h, int depth, int lg, Weight wa, Weight wb) {
  const int top = (1 << depth) - 1, sh = lg + 14 - depth;
  for (int y = 0; y < h; y++, d += s, a += 64) {
    if (b) { for (int x = 0; x < w; x++) d[x] = clip3(0, top, (a[x] * wa.w + b[x] * wb.w + (wa.o + wb.o + 1) * (1 << sh)) >> (sh + 1)); b += 64; }
    else for (int x = 0; x < w; x++) d[x] = clip3(0, top, (sh >= 1 ? (a[x] * wa.w + (1 << (sh - 1))) >> sh : a[x] * wa.w) + wa.o);
  }
}

// ---- Deblocking of 4 samples along an edge. dx steps across, dy along.
template <class P>
inline void edgeLuma(P* p, int dx, int dy, int beta, int tc, bool keepP, bool keepQ, int depth) {
  auto P_ = [&](int i, int k) -> P& { return p[k * dy - (i + 1) * dx]; };
  auto Q_ = [&](int i, int k) -> P& { return p[k * dy + i * dx]; };
  int dp0 = abs(P_(2, 0) - 2 * P_(1, 0) + P_(0, 0)), dp3 = abs(P_(2, 3) - 2 * P_(1, 3) + P_(0, 3));
  int dq0 = abs(Q_(2, 0) - 2 * Q_(1, 0) + Q_(0, 0)), dq3 = abs(Q_(2, 3) - 2 * Q_(1, 3) + Q_(0, 3));
  if (dp0 + dq0 + dp3 + dq3 >= beta) return;
  auto flat = [&](int k, int dpq) { return 2 * dpq < beta >> 2 && abs(P_(3, k) - P_(0, k)) + abs(Q_(0, k) - Q_(3, k)) < beta >> 3 && abs(P_(0, k) - Q_(0, k)) < (5 * tc + 1) >> 1; };
  const int top = (1 << depth) - 1;
  if (flat(0, dp0 + dq0) && flat(3, dp3 + dq3)) {
    for (int k = 0; k < 4; k++) {
      int p0 = P_(0, k), p1 = P_(1, k), p2 = P_(2, k), p3 = P_(3, k), q0 = Q_(0, k), q1 = Q_(1, k), q2 = Q_(2, k), q3 = Q_(3, k);
      if (!keepP) {
        P_(0, k) = clip3(p0 - 2 * tc, p0 + 2 * tc, (p2 + 2 * p1 + 2 * p0 + 2 * q0 + q1 + 4) >> 3);
        P_(1, k) = clip3(p1 - 2 * tc, p1 + 2 * tc, (p2 + p1 + p0 + q0 + 2) >> 2);
        P_(2, k) = clip3(p2 - 2 * tc, p2 + 2 * tc, (2 * p3 + 3 * p2 + p1 + p0 + q0 + 4) >> 3);
      }
      if (!keepQ) {
        Q_(0, k) = clip3(q0 - 2 * tc, q0 + 2 * tc, (p1 + 2 * p0 + 2 * q0 + 2 * q1 + q2 + 4) >> 3);
        Q_(1, k) = clip3(q1 - 2 * tc, q1 + 2 * tc, (p0 + q0 + q1 + q2 + 2) >> 2);
        Q_(2, k) = clip3(q2 - 2 * tc, q2 + 2 * tc, (p0 + q0 + q1 + 3 * q2 + 2 * q3 + 4) >> 3);
      }
    }
    return;
  }
  const int side = (beta + (beta >> 1)) >> 3;
  const bool ep = dp0 + dp3 < side, eq = dq0 + dq3 < side;
  for (int k = 0; k < 4; k++) {
    int p0 = P_(0, k), p1 = P_(1, k), p2 = P_(2, k), q0 = Q_(0, k), q1 = Q_(1, k), q2 = Q_(2, k);
    int D = (9 * (q0 - p0) - 3 * (q1 - p1) + 8) >> 4;
    if (abs(D) >= tc * 10) continue;
    D = clip3(-tc, tc, D);
    if (!keepP) {
      P_(0, k) = clip3(0, top, p0 + D);
      if (ep) P_(1, k) = clip3(0, top, p1 + clip3(-(tc >> 1), tc >> 1, (((p2 + p0 + 1) >> 1) - p1 + D) >> 1));
    }
    if (!keepQ) {
      Q_(0, k) = clip3(0, top, q0 - D);
      if (eq) Q_(1, k) = clip3(0, top, q1 + clip3(-(tc >> 1), tc >> 1, (((q2 + q0 + 1) >> 1) - q1 - D) >> 1));
    }
  }
}
template <class P>
inline void edgeChroma(P* p, int dx, int dy, int n, int tc, bool keepP, bool keepQ, int depth) {
  const int top = (1 << depth) - 1;
  for (int k = 0; k < n; k++, p += dy) {
    int p0 = p[-dx], p1 = p[-2 * dx], q0 = p[0], q1 = p[dx];
    int D = clip3(-tc, tc, (((q0 - p0) * 4) + p1 - q1 + 4) >> 3);
    if (!keepP) p[-dx] = clip3(0, top, p0 + D);
    if (!keepQ) p[0] = clip3(0, top, q0 - D);
  }
}

}}  // namespace aidx::hevc
