// Inverse transforms of AV1, eight lanes at a time.
#pragma once
#include <cstdint>
#include <cstring>

namespace aidx {
namespace av1 {

typedef int32_t L8 __attribute__((vector_size(32)));

struct Txfm {
  static constexpr int16_t kCos[65] = {4096,4095,4091,4085,4076,4065,4052,4036,4017,3996,3973,3948,3920,3889,3857,3822,3784,3745,3703,3659,3612,3564,3513,3461,3406,3349,3290,3229,3166,3102,3035,2967,2896,2824,2751,2675,2598,2520,2440,2359,2276,2191,2106,2019,1931,1842,1751,1660,1567,1474,1380,1285,1189,1092,995,897,799,700,601,501,401,301,201,101,0};
  static constexpr int cosine(int a) { a &= 255; return a <= 64 ? kCos[a] : a <= 128 ? -kCos[128 - a] : a <= 192 ? -kCos[a - 128] : kCos[256 - a]; }
  static constexpr int brev(int n, int x) { int t = 0; for (int i = 0; i < n; i++) t |= (x >> i & 1) << (n - 1 - i); return t; }
  static inline L8 limit(L8 v, int lo, int hi) { L8 l = v - v + lo, h = l - lo + hi; L8 a = v < l; v = (l & a) | (v & ~a); a = v > h; return (h & a) | (v & ~a); }
  static inline L8 r12(L8 v) { return (v + 2048) >> 12; }

  L8* t; int lo, hi;
  inline __attribute__((always_inline)) void B(int a, int b, int angle, int flip) {
    const int c = cosine(angle), s = cosine(angle - 64);
    const L8 x = r12(t[a] * c - t[b] * s), y = r12(t[a] * s + t[b] * c);
    t[a] = flip ? y : x; t[b] = flip ? x : y;
  }
  inline __attribute__((always_inline)) void H(int a, int b, int flip) {
    if (flip) { const int c = a; a = b; b = c; }
    const L8 x = t[a], y = t[b];
    t[a] = limit(x + y, lo, hi); t[b] = limit(x - y, lo, hi);
  }
  template <int n> void dct() {
    { L8 c[64]; for (int i = 0; i < 1 << n; i++) c[i] = t[i]; for (int i = 0; i < 1 << n; i++) t[i] = c[brev(n, i)]; }
    if (n == 6) for (int i = 0; i < 16; i++) B(32 + i, 63 - i, 63 - 4 * brev(4, i), 0);
    if (n >= 5) for (int i = 0; i < 8; i++) B(16 + i, 31 - i, 6 + (brev(3, 7 - i) << 3), 0);
    if (n == 6) for (int i = 0; i < 16; i++) H(32 + i * 2, 33 + i * 2, i & 1);
    if (n >= 4) for (int i = 0; i < 4; i++) B(8 + i, 15 - i, 12 + (brev(2, 3 - i) << 4), 0);
    if (n >= 5) for (int i = 0; i < 8; i++) H(16 + 2 * i, 17 + 2 * i, i & 1);
    if (n == 6) for (int i = 0; i < 4; i++) for (int j = 0; j < 2; j++) B(62 - i * 4 - j, 33 + i * 4 + j, 60 - 16 * brev(2, i) + 64 * j, 1);
    if (n >= 3) for (int i = 0; i < 2; i++) B(4 + i, 7 - i, 56 - 32 * i, 0);
    if (n >= 4) for (int i = 0; i < 4; i++) H(8 + 2 * i, 9 + 2 * i, i & 1);
    if (n >= 5) for (int i = 0; i < 2; i++) for (int j = 0; j < 2; j++) B(30 - 4 * i - j, 17 + 4 * i + j, 24 + (j << 6) + ((1 - i) << 5), 1);
    if (n == 6) for (int i = 0; i < 8; i++) for (int j = 0; j < 2; j++) H(32 + i * 4 + j, 35 + i * 4 - j, i & 1);
    B(0, 1, 32, 1); B(2, 3, 48, 0);
    if (n >= 3) { H(4, 5, 0); H(6, 7, 1); }
    if (n >= 4) { B(14, 9, 48, 1); B(13, 10, 112, 1); }
    if (n >= 5) for (int i = 0; i < 4; i++) for (int j = 0; j < 2; j++) H(16 + 4 * i + j, 19 + 4 * i - j, i & 1);
    if (n == 6) for (int i = 0; i < 2; i++) for (int j = 0; j < 4; j++) B(61 - i * 8 - j, 34 + i * 8 + j, 56 - i * 32 + (j >> 1) * 64, 1);
    H(0, 3, 0); H(1, 2, 0);
    if (n >= 3) B(6, 5, 32, 1);
    if (n >= 4) for (int i = 0; i < 2; i++) for (int j = 0; j < 2; j++) H(8 + 4 * i + j, 11 + 4 * i - j, i);
    if (n >= 5) for (int i = 0; i < 4; i++) B(29 - i, 18 + i, 48 + (i >> 1) * 64, 1);
    if (n == 6) for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) H(32 + 8 * i + j, 39 + 8 * i - j, i & 1);
    if (n >= 3) for (int i = 0; i < 4; i++) H(i, 7 - i, 0);
    if (n >= 4) for (int i = 0; i < 2; i++) B(13 - i, 10 + i, 32, 1);
    if (n >= 5) for (int i = 0; i < 2; i++) for (int j = 0; j < 4; j++) H(16 + i * 8 + j, 23 + i * 8 - j, i);
    if (n == 6) for (int i = 0; i < 8; i++) B(59 - i, 36 + i, i < 4 ? 48 : 112, 1);
    if (n >= 4) for (int i = 0; i < 8; i++) H(i, 15 - i, 0);
    if (n >= 5) for (int i = 0; i < 4; i++) B(27 - i, 20 + i, 32, 1);
    if (n == 6) for (int i = 0; i < 8; i++) { H(32 + i, 47 - i, 0); H(48 + i, 63 - i, 1); }
    if (n >= 5) for (int i = 0; i < 16; i++) H(i, 31 - i, 0);
    if (n == 6) for (int i = 0; i < 8; i++) B(55 - i, 40 + i, 32, 1);
    if (n == 6) for (int i = 0; i < 32; i++) H(i, 63 - i, 0);
  }
  void adst4() {
    const L8 a = t[0], b = t[1], c = t[2], d = t[3];
    const L8 s0 = a * 1321 + c * 3803 + d * 2482, s1 = a * 2482 - c * 1321 - d * 3803, s3 = b * 3344, s2 = (a - c + d) * 3344;
    t[0] = r12(s0 + s3); t[1] = r12(s1 + s3); t[2] = r12(s2); t[3] = r12(s0 + s1 - s3);
  }
  template <int n> void shuffleIn() { constexpr int N = 1 << n; L8 c[N]; for (int i = 0; i < N; i++) c[i] = t[i]; for (int i = 0; i < N; i++) t[i] = c[i & 1 ? i - 1 : N - i - 1]; }
  template <int n> void shuffleOut() {
    constexpr int N = 1 << n; L8 q[N];
    for (int i = 0; i < N; i++) q[i] = t[i];
    for (int i = 0; i < N; i++) {
      const int a = i >> 3 & 1, b = (i >> 2 & 1) ^ a, c = (i >> 1 & 1) ^ (i >> 2 & 1), d = (i & 1) ^ (i >> 1 & 1), k = (d << 3 | c << 2 | b << 1 | a) >> (4 - n);
      t[i] = i & 1 ? -q[k] : q[k];
    }
  }
  void adst8() {
    shuffleIn<3>();
    for (int i = 0; i < 4; i++) B(2 * i, 2 * i + 1, 60 - 16 * i, 1);
    for (int i = 0; i < 4; i++) H(i, 4 + i, 0);
    for (int i = 0; i < 2; i++) B(4 + 3 * i, 5 + i, 48 - 32 * i, 1);
    for (int i = 0; i < 2; i++) for (int j = 0; j < 2; j++) H(4 * j + i, 2 + 4 * j + i, 0);
    for (int i = 0; i < 2; i++) B(2 + 4 * i, 3 + 4 * i, 32, 1);
    shuffleOut<3>();
  }
  void adst16() {
    shuffleIn<4>();
    for (int i = 0; i < 8; i++) B(2 * i, 2 * i + 1, 62 - 8 * i, 1);
    for (int i = 0; i < 8; i++) H(i, 8 + i, 0);
    for (int i = 0; i < 2; i++) { B(8 + 2 * i, 9 + 2 * i, 56 - 32 * i, 1); B(13 + 2 * i, 12 + 2 * i, 8 + 32 * i, 1); }
    for (int i = 0; i < 4; i++) for (int j = 0; j < 2; j++) H(8 * j + i, 4 + 8 * j + i, 0);
    for (int i = 0; i < 2; i++) for (int j = 0; j < 2; j++) B(4 + 8 * j + 3 * i, 5 + 8 * j + i, 48 - 32 * i, 1);
    for (int i = 0; i < 2; i++) for (int j = 0; j < 4; j++) H(4 * j + i, 2 + 4 * j + i, 0);
    for (int i = 0; i < 4; i++) B(2 + 4 * i, 3 + 4 * i, 32, 1);
    shuffleOut<4>();
  }
  // kind: 0 cosine, 1 sine (also flipped), 2 none
  void run(int kind, int log2) {
    if (kind == 2) {
      const int n = 1 << log2;
      for (int i = 0; i < n; i++) t[i] = log2 == 2 ? r12(t[i] * 5793) : log2 == 3 ? t[i] * 2 : log2 == 4 ? r12(t[i] * 11586) : t[i] * 4;
    } else if (kind == 1) { log2 == 2 ? adst4() : log2 == 3 ? adst8() : adst16(); }
    else switch (log2) { case 2: dct<2>(); break; case 3: dct<3>(); break; case 4: dct<4>(); break; case 5: dct<5>(); break; default: dct<6>(); }
  }
};
constexpr int16_t Txfm::kCos[65];

}  // namespace av1
}  // namespace aidx
