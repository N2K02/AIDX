#include <cstdio>
#include <cstdlib>
#include "../../engine/src/main/cpp/npu.h"
#include "../../engine/src/main/cpp/grade.h"
#include "../../engine/src/main/cpp/view.h"
using namespace aidx;
#define CHECK(c) do { if (!(c)) { printf("FAILED line %d: %s\n", __LINE__, #c); return 1; } } while (0)
int main() {
  int sum = 0;
  for (uint8_t k : kSharpen) sum += k - 128;
  CHECK(sum == kKernelScale);  // flat areas keep their brightness
  CHECK(Npu::find() == "fake-npu");
  const int w = 53, h = 31, stride = 64;
  std::vector<uint8_t> src(stride * h), a(w * h), b(w * h);
  for (auto& v : src) v = rand();
  std::string why;
  auto n = Npu::open(w, h, &why);
  CHECK(n);
  CHECK(n->run(src.data(), stride, a.data()));
  sharpenCpu(src.data(), stride, w, h, b.data());
  CHECK(a == b);
  for (auto& v : src) v = 90;
  CHECK(n->run(src.data(), stride, a.data()));
  for (auto v : a) CHECK(v == 90);
  CHECK(!Npu::open(7, 16, &why) && !why.empty());  // refused size is reported, not run on the CPU
  // Screen top-left must show the right corner of the stored picture for each turn.
  auto corner = [](int deg, float& u, float& v) { Turn t = turn(deg); u = t.m[0] * -.5f + t.m[2] * -.5f + .5f; v = t.m[1] * -.5f + t.m[3] * -.5f + .5f; };
  float u, v;
  corner(0, u, v); CHECK(u == 0 && v == 0);
  corner(90, u, v); CHECK(u == 0 && v == 1);    // clockwise turn: bottom-left moves to the top-left
  corner(180, u, v); CHECK(u == 1 && v == 1);
  corner(270, u, v); CHECK(u == 1 && v == 0);
  corner(-90, u, v); CHECK(u == 1 && v == 0);
  CHECK(range(true).luma == 1 && std::fabs((235 / 255.f - range(false).offset) * range(false).luma - 1) < 1e-5);
  CHECK(matrix(0, 1920, 1080).rv == matrix(2, 0, 0).rv && matrix(0, 640, 480).rv == matrix(1, 0, 0).rv);
  CHECK(matrix(0, 1080, 1920).rv == matrix(2, 0, 0).rv);
  // Automatic colour: a washed-out bluish picture is corrected, a good one is left alone, limits hold.
  auto picture = [](int lo, int hi, int cu, int cv, std::vector<uint8_t>& y, std::vector<uint8_t>& u, std::vector<uint8_t>& v) {
    y.assign(320 * 240, 0); u.assign(160 * 120, 128 + cu); v.assign(160 * 120, 128 + cv);
    for (int i = 0; i < 320 * 240; i++) y[i] = lo + (i % 320) * (hi - lo) / 319;
    Frame f; f.width = 320; f.height = 240; f.plane[0] = y.data(); f.plane[1] = u.data(); f.plane[2] = v.data(); f.stride[0] = 320; f.stride[1] = f.stride[2] = 160;
    return f;
  };
  std::vector<uint8_t> y1, u1, v1, y2, u2, v2;
  Frame good = picture(16, 235, 0, 0, y1, u1, v1), pale = picture(36, 205, 10, 0, y2, u2, v2);
  Correction g = measure(good), wash = measure(pale);
  CHECK(g.black < .03f && g.white > .97f && g.u == 0 && g.v == 0);
  CHECK(wash.black > .06f && wash.white < .9f && wash.u > .02f && wash.v == 0);
  Frame dark = picture(16, 40, 0, 0, y1, u1, v1);
  CHECK(measure(dark).white >= .78f);
  good = picture(16, 235, 0, 0, y1, u1, v1);
  AutoGrade ag;
  ag.update(good);
  Correction step = ag.update(good);
  for (int i = 0; i < 6; i++) { Correction n2 = ag.update(pale); CHECK(n2.black - step.black <= .1f); step = n2; }
  for (int i = 0; i < 300; i++) step = ag.update(pale);
  CHECK(std::fabs(step.black - wash.black) < .005f);
  puts("engine native tests passed");
}
