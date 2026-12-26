// Automatic colour correction: finds the picture's real black and white points and its colour cast.
#pragma once
#include <algorithm>
#include <cmath>
#include "aidx.h"

namespace aidx {

struct Correction { float black = 0, white = 1, u = 0, v = 0; };  // in 0..1 after range expansion; u, v around 0

// Measures one picture from a sparse grid. Cheap: about 1/256 of the pixels.
inline Correction measure(const Frame& f) {
  int hist[256] = {}, n = 0;
  const int down = f.depth - 8;
  auto at = [&](int c, int x, int y) { const size_t i = (size_t)y * f.stride[c] + x; return down ? std::min(255, ((const uint16_t*)f.plane[c])[i] >> down) : f.plane[c][i]; };
  long su = 0, sv = 0, m = 0;
  for (int y = 8; y < f.height; y += 16) for (int x = 8; x < f.width; x += 16) {
    int l = at(0, x, y), a = at(1, x / 2, y / 2) - 128, b = at(2, x / 2, y / 2) - 128;
    hist[l]++; n++;
    if (std::abs(a) < 24 && std::abs(b) < 24) { su += a; sv += b; m++; }  // near-neutral areas reveal the cast
  }
  if (n < 32) return {};
  int lo = 0, hi = 255, c = 0;
  while (lo < 255 && (c += hist[lo]) < n / 100 + 1) lo++;
  c = 0;
  while (hi > 0 && (c += hist[hi]) < n / 100 + 1) hi--;
  float o = f.fullRange ? 0 : 16, s = f.fullRange ? 255 : 219;
  Correction r;
  // Never push hard: dark films must stay dark and flat fog must stay fog.
  r.black = std::min(0.10f, std::max(0.f, (lo - o) / s));
  r.white = std::max(0.78f, std::min(1.f, (hi - o) / s));
  if (m > n / 8) { r.u = std::max(-.04f, std::min(.04f, su / (float)m / 224)) * .7f; r.v = std::max(-.04f, std::min(.04f, sv / (float)m / 224)) * .7f; }
  return r;
}

// Follows the film slowly inside a scene and jumps at a cut, so corrections never pump.
class AutoGrade {
 public:
  Correction update(const Frame& f) {
    if (count_++ % 6 == 0) {
      Correction t = measure(f);
      float d = std::fabs(t.black - goal_.black) + std::fabs(t.white - goal_.white) + 4 * std::fabs(t.u - goal_.u) + 4 * std::fabs(t.v - goal_.v);
      if (count_ == 1 || d > .25f) now_ = t;
      goal_ = t;
    }
    const float k = .04f;
    now_.black += (goal_.black - now_.black) * k; now_.white += (goal_.white - now_.white) * k;
    now_.u += (goal_.u - now_.u) * k; now_.v += (goal_.v - now_.v) * k;
    return now_;
  }
  void reset() { *this = AutoGrade(); }
 private:
  Correction now_, goal_;
  long count_ = 0;
};

}  // namespace aidx
