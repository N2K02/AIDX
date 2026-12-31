// The choice of fast cores, and a real decoder whose threads are moved between cores while it works.
#include <cstdio>
#include "../../engine/src/main/cpp/boost.h"
#include "../../engine/src/main/cpp/cores.h"
#include "../src/aidx.h"
using namespace aidx;
static int bad = 0;
static void check(bool ok, const char* what) { printf("%s %s\n", ok ? "ok  " : "FAIL", what); bad += !ok; }
int main() {
  check(fastCores({1704000, 1704000, 1704000, 1704000, 2367000, 2367000, 2367000, 2367000, 2914000}) == 0x1f0, "four slow, four medium, one fast");
  check(fastCores({3000, 3000, 2000, 2000}) == 3, "fast cores listed first");
  check(fastCores({2000, 2000, 2000}) == 0, "all the same");
  check(fastCores({2000, 0, 3000}) == 0, "a core that tells nothing");
  check(fastCores({}) == 0, "no cores known");
  for (Codec c : {Codec::kH264, Codec::kHevc, Codec::kVp9, Codec::kAv1Own, Codec::kAv1}) for (int n : {1, 2, 7}) {
    auto d = createDecoder(c, n);
    std::vector<int> r, p;
    d->crew(&r, &p);
    // dav1d has one team for everything, and none for a single thread.
    if (c == Codec::kAv1) { check(r.empty() && (int)p.size() == (n > 1 ? n : 0), "dav1d's threads are known"); if (p.empty()) continue; }
    else check(!r.empty() && (int)p.size() == n, "every thread is known");
    Boost b;
    for (int i = 0; i < 6; i++) b.update(r, p, i % 3, 10000000, 20000000);
  }
  printf(bad ? "boost test FAILED\n" : "boost test passed\n");
  return bad > 0;
}
