#include <cstdio>
#include <cstdlib>
#include "../../engine/src/main/cpp/npu.h"
#include "../../engine/src/main/cpp/grade.h"
#include "../../engine/src/main/cpp/view.h"
#include "upscale_check.h"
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
  auto n = Npu::open(w, h, Npu::kSharpenPicture, &why);
  CHECK(n);
  CHECK(n->run(src.data(), stride, a.data()));
  sharpenCpu(src.data(), stride, w, h, b.data());
  CHECK(a == b);
  for (auto& v : src) v = 90;
  CHECK(n->run(src.data(), stride, a.data()));
  for (auto v : a) CHECK(v == 90);
  CHECK(!Npu::open(17, 16, Npu::kSharpenPicture, &why) && !why.empty());  // refused size is reported, not run on the CPU
  // The enlarging network in the app must give what the training script measured.
  auto up = Npu::open(32, 24, Npu::kUpscalePicture, &why);
  CHECK(up && up->outSize() == 48 * 64);
  std::vector<uint8_t> wide(40 * 24), detail(48 * 64);
  for (int i = 0; i < 24 * 32; i++) wide[i / 32 * 40 + i % 32] = kCheckIn[i];
  CHECK(up->run(wide.data(), 40, detail.data()));
  int off = 0, changed = 0;
  for (int i = 0; i < 48 * 64; i++) { off = std::max(off, std::abs(detail[i] - kCheckOut[i])); changed += detail[i] != 128; }
  CHECK(off <= 1 && changed > 500);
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
  // AI colour: a washed-out bluish picture is corrected, a good one is left nearly alone, limits hold.
  std::vector<uint8_t> y1, u1, v1;
  auto picture = [&](double lo, double hi, double power, double colour, int cast, int bars = 0) {
    y1.assign(640 * 480, 16); u1.assign(320 * 240, 128); v1.assign(320 * 240, 128);
    for (int y = bars; y < 480 - bars; y++) for (int x = 0; x < 640; x++) {
      const double t = std::pow((x * 7 % 640) / 639.0, 1.6);
      y1[y * 640 + x] = (uint8_t)std::lround(16 + 219 * (lo + (hi - lo) * std::pow(t, power)));
      const double a = y * .05 + x * .01, c = (y / 40 % 3 == 0) ? 26 * colour : 5 * colour;
      u1[y / 2 * 320 + x / 2] = (uint8_t)std::lround(128 + c * std::cos(a) + cast); v1[y / 2 * 320 + x / 2] = (uint8_t)std::lround(128 + c * std::sin(a));
    }
    Frame f; f.width = 640; f.height = 480; f.plane[0] = y1.data(); f.plane[1] = u1.data(); f.plane[2] = v1.data(); f.stride[0] = 640; f.stride[1] = f.stride[2] = 320;
    return f;
  };
  const Correction g = judge(features(picture(0, 1, 1, 1, 0)));
  const Correction wash = judge(features(picture(.12, .8, 1, .7, 9)));
  printf("good: %.3f %.3f %.3f %.3f %.3f %.3f\nwashed out: %.3f %.3f %.3f %.3f %.3f %.3f\n", g.black, g.white, g.u, g.v, g.gamma, g.saturation, wash.black, wash.white, wash.u, wash.v, wash.gamma, wash.saturation);
  CHECK(g.black < .03f && g.white > .95f && std::fabs(g.u) < .01f && std::fabs(g.v) < .01f && std::fabs(g.gamma - 1) < .15f && std::fabs(g.saturation - 1) < .15f);
  CHECK(wash.black > .05f && wash.white < .95f && wash.u > .005f && wash.saturation > g.saturation);
  const Correction dark = judge(features(picture(0, .11, 1, 1, 0)));
  CHECK(dark.white >= .78f && dark.gamma >= .75f);
  // Black bars do not make a washed-out picture look right.
  const Correction barred = judge(features(picture(.12, .8, 1, .7, 9, 64)));
  CHECK(std::fabs(barred.black - wash.black) < .01f && std::fabs(barred.white - wash.white) < .02f);
  CHECK(!features(picture(0, 0, 1, 0, 0)).ok);  // a black picture says nothing
  AutoGrade ag;
  ag.update(picture(0, 1, 1, 1, 0));
  Correction step = ag.update(picture(0, 1, 1, 1, 0));
  for (int i = 0; i < 6; i++) { const Correction n2 = ag.update(picture(.04, .95, 1, .9, 3)); CHECK(std::fabs(n2.black - step.black) <= .02f); step = n2; }
  for (int i = 0; i < 300; i++) step = ag.update(picture(.12, .8, 1, .7, 9));
  CHECK(std::fabs(step.black - wash.black) < .005f);
  for (int i = 0; i < 12; i++) step = ag.update(picture(0, 0, 1, 0, 0));
  CHECK(std::fabs(step.black - wash.black) < .005f);  // a fade to black keeps the scene's correction
  Frame hdr = picture(.12, .8, 1, .7, 9); hdr.transfer = 16;
  CHECK(ag.update(hdr).black == 0);
  puts("engine native tests passed");
}
