// AI colour: a small trained network looks at the statistics of a picture and says what is wrong with it.
#pragma once
#include <algorithm>
#include <cmath>
#include <vector>
#include "aidx.h"
#include "colour_model.h"

namespace aidx {

// Undoes the faults: y = ((y - black) / (white - black)) ^ gamma, colour = (colour - cast) * saturation.
// `clarity` lifts the haze by strengthening each area against its surroundings, `vivid` gives dull colours more life
// and leaves strong ones alone. `haze` clears each area by how veiled it is, so a pale background gains more than the
// people in front of it. `care` keeps skin natural. `most` is how much stronger any colour may get in the end, whatever the others add up to.
struct Correction { float black = 0, white = 1, u = 0, v = 0, gamma = 1, saturation = 1, clarity = 0, vivid = 0, haze = 0, care = 0, most = 1; };

// Brightness at 1, 10, 50, 90 and 99 % of the pixels, its mean, mean and 90 % saturation, colour cast u and v
// of the nearly grey areas, and the share of those areas.
// `local` is how much brightness differs from its surroundings, on average: low in hazy, flat pictures.
struct Features { float v[11] = {}; float local = 0; bool ok = false; };

// Mean distance of each sample from the average of its surroundings, an eighth of the picture's width across.
inline float local(const std::vector<float>& g, int cols) {
  const int rows = cols > 0 ? (int)g.size() / cols : 0, r = std::max(1, cols / 16);
  if (rows < 3 || cols < 3) return 0;
  std::vector<double> sum((size_t)(cols + 1) * (rows + 1));
  for (int y = 0; y < rows; y++) for (int x = 0; x < cols; x++)
    sum[(size_t)(y + 1) * (cols + 1) + x + 1] = g[(size_t)y * cols + x] + sum[(size_t)y * (cols + 1) + x + 1] + sum[(size_t)(y + 1) * (cols + 1) + x] - sum[(size_t)y * (cols + 1) + x];
  double all = 0;
  for (int y = 0; y < rows; y++) for (int x = 0; x < cols; x++) {
    const int a = std::max(0, y - r), b = std::min(rows, y + r + 1), c = std::max(0, x - r), d = std::min(cols, x + r + 1);
    const double m = (sum[(size_t)b * (cols + 1) + d] - sum[(size_t)a * (cols + 1) + d] - sum[(size_t)b * (cols + 1) + c] + sum[(size_t)a * (cols + 1) + c]) / ((b - a) * (d - c));
    all += std::fabs(g[(size_t)y * cols + x] - m);
  }
  return (float)(all / g.size());
}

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
  const int cols = (right - left + g - 1) / g;
  std::vector<float> grid;
  for (int y = top; y < bottom; y += g) for (int x = left; x < right; x += g) {
    float l = (at(0, x, y) - o) / s, u = at(1, x >> f.ssx, y >> f.ssy), v = at(2, x >> f.ssx, y >> f.ssy);
    if (direct) { u = (u - o) / s; v = (v - o) / s; l = .7152f * l + .0722f * u + .2126f * v; u = (u - l) / 1.8556f; v = (v - l) / 1.5748f; }
    else { u = (u - 128) / cs; v = (v - 128) / cs; }
    l = std::max(0.f, std::min(1.f, l));
    grid.push_back(l);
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
  r.local = local(grid, cols);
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
  // What good photos show: brightness 5 to 6 % away from its surroundings, and a mean colourfulness near 0.09.
  const float stretch = 1 / (r.white - r.black), flat = 1 - f.local * stretch / .055f, light = in(f.v[5] / .15f, 0, 1);
  // The film's own colours and light are the natural ones. They change visibly only where something is clearly wrong:
  // a veil lifts the darkest parts as well, and a colour cast is there when even the greys are far from grey.
  // Pale fur, lamps of different colours or a dim room are no faults.
  // Strong colours prove that nothing lies in front of them.
  const float veil = in((f.v[0] - .09f) / .05f, 0, 1) * in((.3f - f.v[7]) / .1f, 0, 1);
  const float cast = std::max(.4f * veil, in((std::sqrt(r.u * r.u + r.v * r.v) - .018f) / .015f, 0, 1));  // faded film often has a tint, but guessing it is risky
  const float much = .12f + .88f * veil;
  r.black *= veil;
  r.white = 1 - (1 - r.white) * much;
  r.gamma = 1 + (r.gamma - 1) * much;
  r.saturation = 1 + (std::min(r.saturation, 1.4f) - 1) * veil;
  r.u *= cast; r.v *= cast;
  r.clarity = in(.04f + (.2f + .55f * flat) * veil, .04f, .5f) * light;
  r.haze = in((.55f + .5f * flat) * veil, 0, 1) * light;
  r.care = std::max(veil, cast);
  const float colour = f.v[6] * r.saturation;
  r.vivid = f.v[6] < .008f ? 0 : in((.12f - colour) / .1f, 0, .75f) * veil * light;  // black-and-white films stay that way
  r.most = 1 + .75f * veil;
  return r;
}

// Follows the film slowly inside a scene and jumps at a cut, so corrections never pump.
class AutoGrade {
 public:
  Correction update(const Frame& f) {
    if (f.transfer == 16 || f.transfer == 18) return {};  // the network only knows ordinary video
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
    for (int i = 0; i < 11; i++) n[i] += (g[i] - n[i]) * .04f;
    return now_;
  }
  const Features& seen() const { return seen_; }
  const Correction& now() const { return now_; }
 private:
  static_assert(sizeof(Correction) == 11 * sizeof(float));
  Correction now_, goal_;
  Features seen_;
  long count_ = 0;
};

}  // namespace aidx
