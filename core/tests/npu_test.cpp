#include <cstdio>
#include <cstdlib>
#include "../../engine/src/main/cpp/npu.h"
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
  puts("npu tests passed");
}
