// AI colour: a small trained network looks at the statistics of a picture and says what is wrong with it.
#pragma once
#include <algorithm>
#include <cmath>
#include "aidx.h"
#include "colour_model.h"

namespace aidx {

// Undoes the faults: y = ((y - black) / (white - black)) ^ gamma, colour = (colour - cast) * saturation.
struct Correction { float black = 0, white = 1, u = 0, v = 0, gamma = 1, saturation = 1; };

// Brightness at 1, 10, 50, 90 and 99 % of the pixels, its mean, mean and 90 % saturation, colour cast u and v
// of the nearly grey areas, and the share of those areas.
struct Features { float v[11] = {}; bool ok = false; };

// Measures one picture from a sparse grid. Cheap: about 1/256 of the pixels. Black bars do not count.
inline Features features(const Frame& f) {
  Features r;
  const int down = f.depth - 8;
  const bool direct = f.colorspace == 4;  // green, blue, red
  auto at = [&](int c, int x, int y) { const size_t i = (size_t)y * f.stride[c] + x; return down ? std::min(255, ((const uint16_t*)f.plane[c])[i] >> down) : f.plane[c][i]; };
  const int o = f.fullRange ? 0 : 16, bar = o + 5;
  const float s = f.fullRange ? 255 : 219, cs = f.fullRange ? 255 : 224;
  auto dark = [&](int y) { for (int x = 8; x < f.width; x += 16) if (at(0, x, y) > bar) return false; return true; };
  auto darkColumn = [&](int x, int a, int b) { for (int y = a; y < b; y += 16) if (at(0, x, y) > bar) return false; return true; };
  int top = 8, bottom = f.height, left = 8, right = f.width;
  while (top < bottom && dark(top)) top += 16;
  if (top >= bottom) return r;  // a black picture says nothing
  int last = top;
  for (int y = top; y < f.height; y += 16) if (!dark(y)) last = y;
  bottom = last + 1;
  while (left < right && darkColumn(left, top, bottom)) left += 16;
  last = left;
  for (int x = left; x < f.width; x += 16) if (!darkColumn(x, top, bottom)) last = x;
  right = last + 1;
  int light[256] = {}, vivid[256] = {}, n = 0, grey = 0;
  double sy = 0, ss = 0, su = 0, sv = 0;
  for (int y = top; y < bottom; y += 16) for (int x = left; x < right; x += 16) {
    float l = (at(0, x, y) - o) / s, u = at(1, x >> f.ssx, y >> f.ssy), v = at(2, x >> f.ssx, y >> f.ssy);
    if (direct) { u = (u - o) / s; v = (v - o) / s; l = .7152f * l + .0722f * u + .2126f * v; u = (u - l) / 1.8556f; v = (v - l) / 1.5748f; }
    else { u = (u - 128) / cs; v = (v - 128) / cs; }
    l = std::max(0.f, std::min(1.f, l));
    const float c = std::sqrt(u * u + v * v);
    light[(int)(l * 255)]++; vivid[std::min(255, (int)(c * 255))]++; n++;
    sy += l; ss += c;
    if (c < .095f) { su += u; sv += v; grey++; }  // nearly grey areas reveal the cast
  }
  if (n < 32) return r;
  auto quantile = [&](const int* h, float q) { int c = 0, i = 0; while (i < 255 && (c += h[i]) <= q * n) i++; return (i + .5f) / 255; };
  const float share = (float)grey / n, trust = share > .02f ? 8 * std::min(1.f, share * 4) / grey : 0;
  const float x[11] = {quantile(light, .01f), quantile(light, .1f), quantile(light, .5f), quantile(light, .9f), quantile(light, .99f), (float)sy / n, (float)ss / n, quantile(vivid, .9f), (float)su * trust, (float)sv * trust, share};
  std::copy(x, x + 11, r.v);
  r.ok = r.v[5] > .03f;  // fades to black say nothing either
  return r;
}

// Black bars that are part of the picture, as shares of its size. Not ok: the picture is too dark to tell.
struct Borders { float left = 0, top = 0, right = 0, bottom = 0; bool ok = false; };
inline Borders borders(const Frame& f) {
  Borders r;
  const int down = f.depth - 8, bar = (f.fullRange ? 0 : 16) + 10, w = f.width, h = f.height;
  auto lit = [&](int x, int y) { const size_t i = (size_t)y * f.stride[0] + x; return (down ? ((const uint16_t*)f.plane[0])[i] >> down : f.plane[0][i]) > bar; };
  // A few single bright samples are noise, not picture.
  auto row = [&](int y) { int n = 0; for (int x = 4; x < w; x += 8) n += lit(x, y); return n > 2; };
  auto column = [&](int x, int a, int b) { int n = 0; for (int y = a; y < b; y += 8) n += lit(x, y); return n > 2; };
  int top = 0, bottom = h, left = 0, right = w;
  while (top < h && !row(top)) top++;
  if (top > h * 2 / 5) return r;
  while (bottom > top && !row(bottom - 1)) bottom--;
  while (left < w && !column(left, top, bottom)) left++;
  while (right > left && !column(right - 1, top, bottom)) right--;
  if (bottom - top < h / 3 || right - left < w / 3) return r;
  r.left = (float)left / w; r.right = (float)(w - right) / w; r.top = (float)top / h; r.bottom = (float)(h - bottom) / h; r.ok = true;
  return r;
}

inline Correction judge(const Features& f) {
  if (!f.ok) return {};
  float x[16], y[16], o[6];
  for (int i = 0; i < 11; i++) x[i] = std::max(-3.f, std::min(3.f, (f.v[i] - kColourMean[i]) / kColourSpread[i]));
  for (int j = 0; j < 16; j++) { float t = kColourB0[j]; for (int i = 0; i < 11; i++) t += x[i] * kColourW0[i][j]; y[j] = std::tanh(t); }
  for (int j = 0; j < 16; j++) { float t = kColourB1[j]; for (int i = 0; i < 16; i++) t += y[i] * kColourW1[i][j]; x[j] = std::tanh(t); }
  for (int j = 0; j < 6; j++) { float t = kColourB2[j]; for (int i = 0; i < 16; i++) t += x[i] * kColourW2[i][j]; o[j] = t * kColourTrust[j]; }
  auto in = [](float v, float a, float b) { return std::max(a, std::min(b, v)); };
  Correction r;
  // Never push hard: dark films must stay dark and flat fog must stay fog.
  r.black = in(o[0] * .14f, 0, .1f);
  r.white = in(1 - o[1] * .3f, .78f, 1);
  r.gamma = in(std::exp(-o[2] * .55f), .75f, 1.35f);
  r.saturation = in(std::exp(o[3] * .7f), .85f, 1.4f);
  r.u = in(o[4] * .06f, -.04f, .04f);
  r.v = in(o[5] * .06f, -.04f, .04f);
  // Small doubts are noise; a good picture stays exactly as it is.
  if (r.black < .008f) r.black = 0;
  if (r.white > .985f) r.white = 1;
  if (std::fabs(r.gamma - 1) < .03f) r.gamma = 1;
  if (std::fabs(r.saturation - 1) < .03f) r.saturation = 1;
  return r;
}

// Follows the film slowly inside a scene and jumps at a cut, so corrections never pump.
class AutoGrade {
 public:
  Correction update(const Frame& f) {
    if (f.transfer == 16 || f.transfer == 18) return {};  // the network only knows ordinary video
    if (count_ % 6 == 0) {
      const Features x = features(f);
      if (x.ok) {
        float d = 0;
        for (int i = 0; i < 8; i++) d += std::fabs(x.v[i] - seen_.v[i]);
        goal_ = judge(x);
        if (!seen_.ok || d > .6f) now_ = goal_;
        seen_ = x;
      }
    }
    count_++;
    float *n = &now_.black, *g = &goal_.black;
    for (int i = 0; i < 6; i++) n[i] += (g[i] - n[i]) * .04f;
    return now_;
  }
  const Features& seen() const { return seen_; }
 private:
  static_assert(sizeof(Correction) == 6 * sizeof(float));
  Correction now_, goal_;
  Features seen_;
  long count_ = 0;
};

}  // namespace aidx
