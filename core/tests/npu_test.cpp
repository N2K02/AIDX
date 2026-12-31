#include <cstdio>
#include <cstdlib>
#include <chrono>
#include <thread>
#include "../../engine/src/main/cpp/npu.h"
#include "../../engine/src/main/cpp/grade.h"
#include "../../engine/src/main/cpp/view.h"
#include "clean_check.h"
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
  // The network that judges compression damage: NPU, processor and training script agree.
  auto examiner = Npu::open(64, 64, Npu::kJudgePicture, &why);
  CHECK(examiner && examiner->outSize() == 16);
  uint8_t said[16], same[16];
  CHECK(examiner->run(kCleanIn, 64, said));
  std::vector<uint8_t> seen(64 * 64);
  fine(kCleanIn, 64, 64, 64, seen.data());
  judgeCpu(seen.data(), 64, 64, same);
  for (int i = 0; i < 16; i++) CHECK(std::abs(said[i] - kCleanOut[i]) <= 1 && said[i] == same[i]);
  CHECK(!Npu::open(40, 40, Npu::kJudgePicture, &why));
  {  // The upscaler: prepares and times itself beside the playback, then gives what the network gives.
    Upscaler u;
    std::vector<uint8_t> d(128 * 128), light(kCleanIn, kCleanIn + 64 * 64), want(128 * 128);
    auto wait = [&] { for (int i = 0; i < 500 && u.state() == 1; i++) std::this_thread::sleep_for(std::chrono::milliseconds(10)); };
    CHECK(u.state() == 0 && !u.run(light.data(), 64, 64, 64, d.data()));
    u.test(light.data(), 64, 64, 64); wait();
    CHECK(u.state() == 2 && u.tests() == 1 && u.ms() > 0 && u.run(light.data(), 64, 64, 64, d.data()));
    auto plain = Npu::open(64, 64, Npu::kUpscalePicture, &why);
    CHECK(plain && plain->run(light.data(), 64, want.data()) && d == want);
    u.test(light.data(), 64, 64, 64); wait();
    CHECK(u.state() == 2 && u.tests() == 2);  // timed again
    CHECK(!u.run(light.data(), 64, 32, 32, d.data()));  // another size needs its own test
    u.test(light.data(), 64, 32, 32); wait();
    CHECK(u.state() == 2 && u.tests() == 3 && u.run(light.data(), 64, 32, 32, d.data()));
    u.test(light.data(), 8, 8, 8); wait();
    CHECK(u.state() == 3 && !u.run(light.data(), 8, 8, 8, d.data()));  // too small: refused
    Upscaler{}.test(light.data(), 64, 64, 64);  // closing in the middle of it
    std::this_thread::sleep_for(std::chrono::milliseconds(300));
  }
  {  // On its own thread. A flat picture needs no cleaning, and nobody waits.
    Judge j;
    CHECK(j.strength() == -1);
    j.submit(std::vector<uint8_t>(100), 64);  // wrong size: ignored
    std::vector<uint8_t> piece(256 * 256);
    for (int i = 0; i < 256 * 256; i++) piece[i] = kCleanIn[i / 256 % 64 * 64 + i % 64];
    const auto t = std::chrono::steady_clock::now();
    j.submit(piece, 256);
    CHECK(std::chrono::steady_clock::now() - t < std::chrono::milliseconds(20));
    for (int i = 0; i < 500 && j.count() == 0; i++) std::this_thread::sleep_for(std::chrono::milliseconds(10));
    CHECK(j.count() == 1 && j.onNpu() && j.strength() >= 0 && j.strength() <= 1 && j.ms() > 0);
    printf("judge: strength %.2f\n", j.strength());
  }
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
  // Repair of faded colours: a washed-out picture gets its range back, a good one keeps it, night stays night.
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
  printf("good: %.3f %.3f %.3f\nwashed out: %.3f %.3f %.3f\n", g.black, g.white, g.life, wash.black, wash.white, wash.life);
  CHECK(g.black < .01f && g.white > .98f);
  CHECK(wash.black > .08f && wash.black < .13f && wash.white < .93f && wash.white > .82f);
  const Correction dark = judge(features(picture(0, .11, 1, 1, 0)));
  CHECK(dark.white > .98f && dark.black < .01f);
  const Correction flat = judge(features(picture(.4, .55, 1, 1, 0)));
  CHECK(flat.white - flat.black > .55f);  // never blown up beyond what the video can bear
  CHECK(judge(features(picture(.12, .8, 1, 0, 0))).life == 0);  // black-and-white films stay that way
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
