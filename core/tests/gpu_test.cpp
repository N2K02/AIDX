// Draws small pictures with the real screen shader on a software GPU and checks the colours.
#include <cstdio>
#include <cstdlib>
#include <cmath>
#include <vector>
#include "../../engine/src/main/cpp/gpu.h"
using namespace aidx;
static int bad = 0;
struct Picture {
  std::vector<uint8_t> mem; Frame f;
  Picture(int depth, int y, int u, int v, int space, int transfer) {
    const int n = 64, bytes = depth > 8 ? 2 : 1;
    mem.resize(n * n * 3 / 2 * bytes);
    f.width = f.height = n; f.depth = depth; f.colorspace = space; f.transfer = transfer;
    uint8_t* p = mem.data();
    const int value[3] = {y, u, v};
    for (int c = 0; c < 3; c++) {
      const int m = c ? n / 2 : n;
      f.plane[c] = p; f.stride[c] = m;
      for (int i = 0; i < m * m; i++) if (depth > 8) ((uint16_t*)p)[i] = value[c]; else p[i] = value[c];
      p += m * m * bytes;
    }
  }
};
static void expect(Gpu& g, const char* name, const Picture& p, int r, int gr, int b, int tolerance) {
  Look look;
  if (!g.draw(p.f, 0, 0, 0, look)) { printf("FAIL %s: %s\n", name, g.error().c_str()); bad++; return; }
  uint8_t px[4];
  glReadPixels(32, 32, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
  const bool ok = std::abs(px[0] - r) <= tolerance && std::abs(px[1] - gr) <= tolerance && std::abs(px[2] - b) <= tolerance;
  printf("%s %s: %d %d %d, wanted %d %d %d\n", ok ? "ok  " : "FAIL", name, px[0], px[1], px[2], r, gr, b);
  bad += !ok;
}
int main() {
  Gpu g(64);
  expect(g, "8-bit white", Picture(8, 235, 128, 128, 2, 1), 255, 255, 255, 1);
  expect(g, "8-bit grey", Picture(8, 126, 128, 128, 2, 1), 128, 128, 128, 1);
  expect(g, "10-bit white", Picture(10, 940, 512, 512, 2, 1), 255, 255, 255, 1);
  expect(g, "10-bit grey", Picture(10, 504, 512, 512, 2, 1), 128, 128, 128, 1);
  expect(g, "8-bit red", Picture(8, 63, 102, 240, 2, 1), 255, 0, 0, 3);
  expect(g, "10-bit red", Picture(10, 252, 408, 960, 2, 1), 255, 0, 0, 3);
  // 203 candela is code 0.5807 in PQ and 0.75 in HLG. Both must give the same bright, not clipped, white.
  const int pq = 64 + (int)std::lround(0.5807 * 876), hlg = 64 + (int)std::lround(0.75 * 876);
  const double paper = 255 * std::pow(0.6 + 0.4 * (1 - std::exp(-1.0)), 1 / 2.2);
  expect(g, "HDR10 paper white", Picture(10, pq, 512, 512, 3, 16), paper, paper, paper, 3);
  expect(g, "HLG paper white", Picture(10, hlg, 512, 512, 3, 18), paper, paper, paper, 3);
  expect(g, "HDR10 black", Picture(10, 64, 512, 512, 3, 16), 0, 0, 0, 1);
  expect(g, "HDR10 highlight", Picture(10, 800, 512, 512, 3, 16), 255, 255, 255, 3);
  expect(g, "back to 8-bit", Picture(8, 126, 128, 128, 2, 1), 128, 128, 128, 1);
  // Detail from the enlarging network is added; the comparison leaves the left half alone.
  Picture grey(8, 126, 128, 128, 2, 1);
  std::vector<uint8_t> detail(128 * 128, 138);
  grey.f.detail = detail.data();
  expect(g, "detail added", grey, 140, 140, 140, 1);
  Look bright; bright.brightness = .2f; bright.compare = 1;
  uint8_t l[4] = {}, r[4] = {};
  if (g.draw(Picture(8, 126, 128, 128, 2, 1).f, 0, 0, 0, bright)) { glReadPixels(8, 32, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, l); glReadPixels(56, 32, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, r); }
  const bool half = std::abs(l[0] - 128) <= 1 && std::abs(r[0] - 179) <= 2;
  printf("%s comparison: %d and %d, wanted 128 and 179\n", half ? "ok  " : "FAIL", l[0], r[0]);
  bad += !half;
  // Interlaced: movement between the fields is repaired, real thin lines stay, other video is untouched.
  auto lines = [&](const char* name, bool interlaced, bool comb, int want0, int want1) {
    Picture p(8, 63, 128, 128, 2, 1);
    for (int y = 0; y < 64; y++) if (comb ? y & 1 : y == 31) for (int x = 0; x < 64; x++) p.mem[y * 64 + x] = 189;
    p.f.interlaced = interlaced;
    uint8_t a[4] = {}, b[4] = {};
    if (g.draw(p.f, 0, 0, 0, Look())) { glReadPixels(32, 63 - 30, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, a); glReadPixels(32, 63 - 31, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, b); }
    const bool ok = std::abs(a[0] - want0) <= 2 && std::abs(b[0] - want1) <= 2;
    printf("%s %s: %d and %d, wanted %d and %d\n", ok ? "ok  " : "FAIL", name, a[0], b[0], want0, want1);
    bad += !ok;
  };
  lines("interlaced movement", true, true, 55, 55);
  lines("interlaced thin line", true, false, 55, 201);
  lines("progressive stripes", false, true, 55, 201);
  printf(bad ? "gpu test FAILED\n" : "gpu test passed\n");
  return bad > 0;
}
