#include <cstdio>
#include <cstdlib>
#include "../../engine/src/main/cpp/npu.h"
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
  puts("engine native tests passed");
}
