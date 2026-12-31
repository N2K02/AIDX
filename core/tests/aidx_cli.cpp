// Test tool: aidx_cli h264|hevc|vp9|av1|av1own|mpeg2|mpeg4|mjpeg input [-o out.yuv] [-t threads] [-fuzz seed]
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iterator>
#include "../src/aidx.h"
using namespace aidx;

int main(int n, char** v) {
  if (n < 3) return 2;
  bool jpeg = !strcmp(v[1], "mjpeg"), hevc = !strcmp(v[1], "hevc"), own = !strcmp(v[1], "av1own"), av1 = own || !strcmp(v[1], "av1"), ivf = av1 || !strcmp(v[1], "vp9"), m2 = !strcmp(v[1], "mpeg2"), m4 = !strcmp(v[1], "mpeg4");
  std::ifstream in(v[2], std::ios::binary);
  std::vector<uint8_t> d((std::istreambuf_iterator<char>(in)), {});
  FILE* out = nullptr;
  int threads = 1, seed = 0, vary = 0, ease = 0;
  for (int i = 3; i + 1 < n; i += 2) {
    if (!strcmp(v[i], "-o")) out = fopen(v[i + 1], "wb");
    if (!strcmp(v[i], "-t")) threads = atoi(v[i + 1]);
    if (!strcmp(v[i], "-vary")) vary = atoi(v[i + 1]);  // change the thread count at every picture
    if (!strcmp(v[i], "-ease")) ease = atoi(v[i + 1]);
    if (!strcmp(v[i], "-fuzz")) seed = atoi(v[i + 1]);
  }
  if (seed) { srand(seed); for (size_t i = 0; i < d.size() / 2000 + 3; i++) d[(size_t)rand() * 7919u % d.size()] = rand(); }
  auto dec = createDecoder(m2 ? Codec::kMpeg2 : m4 ? Codec::kMpeg4 : jpeg ? Codec::kMjpeg : own ? Codec::kAv1Own : av1 ? Codec::kAv1 : ivf ? Codec::kVp9 : hevc ? Codec::kHevc : Codec::kH264, threads);
  dec->setEase(ease);
  // Split into access units: JPEG by SOI, H.264 before AUD/SPS/first slice.
  std::vector<size_t> cut, len;
  if (ivf) for (size_t i = 32; i + 12 <= d.size();) { size_t n = d[i] | d[i + 1] << 8 | d[i + 2] << 16 | (size_t)d[i + 3] << 24; i += 12; n = std::min(n, d.size() - i); cut.push_back(i); len.push_back(n); i += n; }
  bool vcl = false;
  for (size_t i = 0; !ivf && i + 4 < d.size(); i++) {
    if (jpeg) { if (d[i] == 0xFF && d[i + 1] == 0xD8 && d[i + 2] == 0xFF) cut.push_back(i); continue; }
    if (d[i] || d[i + 1] || d[i + 2] != 1) continue;
    if (m2 || m4) {  // pictures with the headers before them
      const int c = d[i + 3]; const bool pic = m2 ? c == 0 : c == 0xB6, head = m2 ? c == 0xB3 || c == 0xB8 : c <= 0x2F || c == 0xB0 || c == 0xB3 || c == 0xB5;
      if (cut.empty() || (vcl && (pic || head))) { cut.push_back(i); vcl = false; }
      vcl |= pic;
      continue;
    }
    int t = hevc ? d[i + 3] >> 1 & 63 : d[i + 3] & 31;
    bool slice = hevc ? t < 32 : t == 1 || t == 5;
    if (cut.empty() || (vcl && ((hevc ? t >= 32 && t <= 39 : t >= 6 && t <= 9) || (slice && d[i + (hevc ? 5 : 4)] & 0x80)))) { cut.push_back(i); vcl = false; }
    vcl |= slice;
  }
  cut.push_back(d.size());
  auto t0 = std::chrono::steady_clock::now();
  int frames = 0, corrupt = 0;
  int64_t last = -1;
  int space = 0, full = 0;
  auto pull = [&] {
    Frame f;
    while (dec->next(&f)) {
      frames++; corrupt += f.corrupt; last = f.pts; space = f.colorspace; full = f.fullRange;
      if (out) for (int c = 0; c < 3; c++) for (int y = 0; y < (c ? (f.height + f.ssy) >> f.ssy : f.height); y++) fwrite(f.plane[c] + (size_t)y * f.stride[c] * (f.depth > 8 ? 2 : 1), f.depth > 8 ? 2 : 1, c ? (f.width + f.ssx) >> f.ssx : f.width, out);
    }
  };
  bool ok = true;
  for (size_t i = 0; ok && i + 1 < cut.size(); i++) { if (vary) dec->setThreads(1 + i % threads); ok = dec->decode(&d[cut[i]], ivf ? len[i] : cut[i + 1] - cut[i], i); pull(); }
  dec->drain(); pull();
  double s = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
  if (out) fclose(out);
  uint64_t ns, pics;
  dec->work(&ns, &pics);
  uint64_t rd, dr;
  dec->pace(&rd, &dr);
  const double n1 = pics ? 1e6 * pics : 1e6;
  printf("frames=%d corrupt=%d colour=%d range=%d last=%lld fps=%.1f cpu=%.1fms read=%.1fms draw=%.1fms %s\n", frames, corrupt, space, full, (long long)last, frames / s, ns / n1, rd / n1, dr / n1, dec->error().c_str());
  return 0;
}
