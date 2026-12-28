// sound_cli <decoder> <packets> <out.raw> [config file] [seed]: decodes packets, each after its 4-byte length. A seed damages them.
#include <cstdio>
#include <cstdlib>
#include <random>
#include "../../engine/src/main/cpp/sound.h"
static std::vector<uint8_t> load(const char* p) {
  std::vector<uint8_t> v; FILE* f = fopen(p, "rb");
  if (f) { int c; while ((c = fgetc(f)) != EOF) v.push_back((uint8_t)c); fclose(f); }
  return v;
}
int main(int n, char** a) {
  if (n < 4) return 2;
  const auto d = load(a[2]), c = n > 4 ? load(a[4]) : std::vector<uint8_t>();
  std::mt19937 r(n > 5 ? atoi(a[5]) : 0);
  auto s = aidx::Sound::open(a[1], c.data(), c.size(), 48000, 2);
  if (!s) { puts("not opened"); return 1; }
  std::vector<int16_t> out;
  int good = 0, bad = 0;
  for (size_t at = 0; at + 4 <= d.size();) {
    const size_t k = d[at] | d[at + 1] << 8 | d[at + 2] << 16 | (size_t)d[at + 3] << 24;
    at += 4;
    if (at + k > d.size()) break;
    std::vector<uint8_t> p(d.begin() + at, d.begin() + at + k);
    if (n > 5) { for (int i = r() % 8; i > 0 && !p.empty(); i--) p[r() % p.size()] = (uint8_t)r(); if (r() % 9 == 0) p.resize(r() % (p.size() + 1)); if (r() % 30 == 0) s->flush(); }
    (s->decode(p.data(), p.size(), &out) ? good : bad)++;
    at += k;
  }
  if (FILE* f = fopen(a[3], "wb")) { fwrite(out.data(), 2, out.size(), f); fclose(f); }
  printf("packets %d damaged %d rate %d channels %d samples %zu\n", good, bad, s->rate(), s->channels(), out.size());
}
