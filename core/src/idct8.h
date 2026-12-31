// The 8x8 inverse transform and half-sample copies shared by the MPEG decoders.
#pragma once
#include <algorithm>
#include <cstdint>
#include <cstring>

namespace aidx {

// Coefficients in raster order. Adds to `d`, or replaces it. `flat`: only the average is there.
// Works in 32 bits with 11 fraction bits (rows) and 17 (columns), well inside the accuracy the standards ask for.
inline void idct8(const int16_t* in, uint8_t* d, int s, bool add, bool flat = false) {
  if (flat) {
    const int v = (in[0] + 4) >> 3;
    for (int y = 0; y < 8; y++, d += s) for (int x = 0; x < 8; x++) { const int q = (add ? d[x] : 0) + v; d[x] = q < 0 ? 0 : q > 255 ? 255 : q; }
    return;
  }
  typedef int32_t V __attribute__((vector_size(32)));
  // round(cos(k * pi / 16) * sqrt(2) * 2048)
  constexpr int c1 = 2841, c2 = 2676, c3 = 2408, c5 = 1609, c6 = 1108, c7 = 565;
  V v[8];
  for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) v[y][x] = in[y * 8 + x];
  for (int pass = 0; pass < 2; pass++) {
    // Columns of v are transformed eight at a time, then rows and columns change places.
    const int up = pass ? 8 : 11, keep = pass ? 3 : 0, half = pass ? 8192 : 128, down = pass ? 14 : 8;
    const int r = pass ? 4 : 0;
    V x0 = (v[0] << up) + half, x1 = v[4] << up, x2 = v[6], x3 = v[2], x4 = v[1], x5 = v[7], x6 = v[5], x7 = v[3], x8;
    x8 = c7 * (x4 + x5) + r; x4 = (x8 + (c1 - c7) * x4) >> keep; x5 = (x8 - (c1 + c7) * x5) >> keep;
    x8 = c3 * (x6 + x7) + r; x6 = (x8 - (c3 - c5) * x6) >> keep; x7 = (x8 - (c3 + c5) * x7) >> keep;
    x8 = x0 + x1; x0 -= x1;
    x1 = c6 * (x3 + x2) + r; x2 = (x1 - (c2 + c6) * x2) >> keep; x3 = (x1 + (c2 - c6) * x3) >> keep;
    x1 = x4 + x6; x4 -= x6; x6 = x5 + x7; x5 -= x7;
    x7 = x8 + x3; x8 -= x3; x3 = x0 + x2; x0 -= x2;
    x2 = (181 * (x4 + x5) + 128) >> 8; x4 = (181 * (x4 - x5) + 128) >> 8;
    const V o[8] = {(x7 + x1) >> down, (x3 + x2) >> down, (x0 + x4) >> down, (x8 + x6) >> down, (x8 - x6) >> down, (x0 - x4) >> down, (x3 - x2) >> down, (x7 - x1) >> down};
    for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) v[y][x] = o[x][y];
  }
  for (int y = 0; y < 8; y++, d += s) for (int x = 0; x < 8; x++) { const int q = (add ? d[x] : 0) + v[y][x]; d[x] = q < 0 ? 0 : q > 255 ? 255 : q; }
}

// Copies w x h samples from a half-sample position. `mix` averages with what is there already.
// `round`: 1 rounds halves up, 0 down (only MPEG-4 changes it).
inline void halfPel(uint8_t* d, int ds, const uint8_t* a, int as, int w, int h, int fx, int fy, bool mix, int round = 1) {
  uint8_t t[16 * 16]; uint8_t* o = mix ? t : d; const int os = mix ? 16 : ds;
  for (int y = 0; y < h; y++, a += as) {
    uint8_t* z = o + y * os; const uint8_t* b = a + as;
    if (!fx && !fy) memcpy(z, a, w);
    else if (!fy) for (int x = 0; x < w; x++) z[x] = (a[x] + a[x + 1] + round) >> 1;
    else if (!fx) for (int x = 0; x < w; x++) z[x] = (a[x] + b[x] + round) >> 1;
    else for (int x = 0; x < w; x++) z[x] = (a[x] + a[x + 1] + b[x] + b[x + 1] + 1 + round) >> 2;
  }
  if (mix) for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) d[y * ds + x] = (d[y * ds + x] + t[y * 16 + x] + 1) >> 1;
}

}  // namespace aidx
