// Repairs faded colours the way colourists do: first black and white, then life for the dull colours. Also measures how
// sharp a video already is.
#pragma once
#include <algorithm>
#include <cmath>
#include <vector>
#include "aidx.h"

namespace aidx {

// y = (y - black) / (white - black) with soft ends, and colour by the same factor, because what lay over the picture
// weakened both alike. `life` then strengthens dull colours without changing their hue. `on` is 0 or 1.
struct Correction { float black = 0, white = 1, life = 0, on = 0; };

// Brightness at 1, 10, 50, 90 and 99 % of the pixels, its mean, mean and 90 % saturation, colour cast u and v
// of the nearly grey areas, and the share of those areas.
struct Features { float v[11] = {}; bool ok = false; };

// Measures one picture from a sparse grid. Cheap: about 1/256 of the pixels, more of small ones. Black bars do not count.
inline Features features(const Frame& f) {
  Features r;
  const int g = f.width >= 1000 ? 16 : f.width >= 600 ? 8 : 4, h = g / 2;  // distance between samples
  const int down = f.depth - 8;
  const bool direct = f.colorspace == 4;  // green, blue, red
  auto at = [&](int c, int x, int y) { const size_t i = (size_t)y * f.stride[c] + x; return down ? std::min(255, ((const uint16_t*)f.plane[c])[i] >> down) : f.plane[c][i]; };
  const int o = f.fullRange ? 0 : 16, bar = o + 5;
  const float s = f.fullRange ? 255 : 219, cs = f.fullRange ? 255 : 224;
  auto dark = [&](int y) { for (int x = h; x < f.width; x += g) if (at(0, x, y) > bar) return false; return true; };
  auto darkColumn = [&](int x, int a, int b) { for (int y = a; y < b; y += g) if (at(0, x, y) > bar) return false; return true; };
  int top = h, bottom = f.height, left = h, right = f.width;
  while (top < bottom && dark(top)) top += g;
  if (top >= bottom) return r;  // a black picture says nothing
  int last = top;
  for (int y = top; y < f.height; y += g) if (!dark(y)) last = y;
  bottom = last + 1;
  while (left < right && darkColumn(left, top, bottom)) left += g;
  last = left;
  for (int x = left; x < f.width; x += g) if (!darkColumn(x, top, bottom)) last = x;
  right = last + 1;
  // The line next to a bar is half bar. Its darkness is not the darkness of the film.
  if (bottom - top > 8 * g && right - left > 8 * g) {
    if (top > h) top += g;
    if (bottom + g <= f.height) bottom -= g;
    if (left > h) left += g;
    if (right + g <= f.width) right -= g;
  }
  int light[256] = {}, vivid[256] = {}, n = 0, grey = 0;
  double sy = 0, ss = 0, su = 0, sv = 0;
  for (int y = top; y < bottom; y += g) for (int x = left; x < right; x += g) {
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

// Only asked for a video the user wants repaired, so it need not guess whether something is wrong, just how much.
inline Correction judge(const Features& f) {
  Correction r;
  r.on = 1;
  if (!f.ok) return r;
  auto in = [](float v, float a, float b) { return std::max(a, std::min(b, v)); };
  // White is raised only as far as black is lifted: a night scene has a low white as well, and stays night.
  // A picture of sky or snow alone has no black to find: without any contrast nothing says that it is faded.
  const float lifted = in((f.v[0] - .02f) / .08f, 0, 1) * in((f.v[4] - f.v[0]) / .3f, 0, 1);
  r.black = in(f.v[0] * .9f - .01f, 0, .35f) * lifted;
  r.white = 1 - (1 - in(f.v[4] * 1.03f, .5f, 1)) * lifted * 0.6f;
  const float range = r.white - r.black, least = .56f;  // never more than 1.8 times the contrast: that is where noise and steps show
  if (range < least) { const float k = (1 - least) / (1 - range); r.black *= k; r.white = 1 - (1 - r.white) * k; }
  // Good photos have a mean colourfulness near 0.09. Black-and-white films have none and stay that way.
  const float colour = f.v[6] / (r.white - r.black);
  r.life = f.v[6] < .006f ? 0 : in((.09f - colour) / .075f, 0, .6f);
  return r;
}

// How sharp the edges of a piece of video are: the steepest step of an edge against its height over five pixels.
// About 0.48 in good videos, 0.38 when soft or enlarged from half the size, 0.25 at worst. 0 when there are too few edges.
inline float edges(const uint8_t* p, int n) {
  int count[101] = {}, all = 0;
  for (int way = 0; way < 2; way++) for (int y = 0; y < n; y++) for (int x = 0; x + 4 < n; x++) {
    const uint8_t* q = way ? p + x * n + y : p + y * n + x;
    const int s = way ? n : 1, d[4] = {q[s] - q[0], q[2 * s] - q[s], q[3 * s] - q[2 * s], q[4 * s] - q[3 * s]};
    const int total = std::abs(q[4 * s] - q[0]);
    if (total <= 24) continue;
    int most = 0, sum = 0;
    for (int v : d) { most = std::max(most, std::abs(v)); sum += std::abs(v); }
    if (sum != total) continue;  // texture, not one edge
    count[most * 100 / total]++; all++;
  }
  if (all < 200) return 0;
  int i = 0;
  for (int seen = 0; (seen += count[i]) * 2 < all;) i++;
  return (i + .5f) / 100;
}
// How much sharpening such a video can take: none when it is sharp already, or when nobody knows.
inline float softness(float edges) { return edges <= 0 ? 0 : std::max(0.f, std::min(1.f, (.43f - edges) / .1f)); }

// Follows the film slowly inside a scene and jumps at a cut, so corrections never pump.
class AutoGrade {
 public:
  Correction update(const Frame& f) {
    if (f.transfer == 16 || f.transfer == 18) return {};  // only for ordinary video
    if (count_++ % 6 == 0) look(f);
    return step();
  }
  /** Examines a picture. */
  void look(const Frame& f) {
    const Features x = features(f);
    if (!x.ok) return;
    float d = 0;
    for (int i = 0; i < 8; i++) d += std::fabs(x.v[i] - seen_.v[i]);
    goal_ = judge(x);
    if (!seen_.ok || d > .6f) now_ = goal_;
    seen_ = x;
  }
  /** Moves a little towards what the last picture needed. Once per picture shown. */
  Correction step() {
    float *n = &now_.black, *g = &goal_.black;
    for (int i = 0; i < 4; i++) n[i] += (g[i] - n[i]) * .03f;
    return now_;
  }
  const Features& seen() const { return seen_; }
  const Correction& now() const { return now_; }
 private:
  static_assert(sizeof(Correction) == 4 * sizeof(float));
  Correction now_, goal_;
  Features seen_;
  long count_ = 0;
};

}  // namespace aidx
