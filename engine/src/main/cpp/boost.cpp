#include "boost.h"
#include <dlfcn.h>
#include <sched.h>
#include <unistd.h>
#include <cstdio>
#include "cores.h"

namespace aidx {
namespace {
// Looked up at run time: the functions exist since Android 13, the app also runs on older versions.
struct Hints {
  void* (*manager)() = nullptr;
  void* (*create)(void*, const int32_t*, size_t, int64_t) = nullptr;
  int (*target)(void*, int64_t) = nullptr;
  int (*report)(void*, int64_t) = nullptr;
  void (*close)(void*) = nullptr;
  bool ok = false;
  Hints() {
    void* lib = dlopen("libandroid.so", RTLD_NOW);
    if (!lib) return;
    manager = (decltype(manager))dlsym(lib, "APerformanceHint_getManager");
    create = (decltype(create))dlsym(lib, "APerformanceHint_createSession");
    target = (decltype(target))dlsym(lib, "APerformanceHint_updateTargetWorkDuration");
    report = (decltype(report))dlsym(lib, "APerformanceHint_reportActualWorkDuration");
    close = (decltype(close))dlsym(lib, "APerformanceHint_closeSession");
    ok = manager && create && target && report && close;
  }
};
const Hints& hintsApi() { static const Hints h; return h; }

int coreCount() { return (int)std::min(64l, std::max(1l, sysconf(_SC_NPROCESSORS_CONF))); }
uint64_t fastMask() {
  static const uint64_t mask = [] {
    std::vector<long> speeds;
    for (int i = 0; i < coreCount(); i++) {
      char path[96]; long v = 0;
      snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", i);
      if (FILE* f = fopen(path, "r")) { if (fscanf(f, "%ld", &v) != 1) v = 0; fclose(f); }
      speeds.push_back(v);
    }
    return fastCores(speeds);
  }();
  return mask;
}
void place(const std::vector<int>& ids, bool fast) {
  cpu_set_t set;
  CPU_ZERO(&set);
  const uint64_t mask = fastMask();
  for (int i = 0; i < coreCount(); i++) if (!fast || (mask >> i & 1)) CPU_SET(i, &set);
  for (int id : ids) sched_setaffinity(id, sizeof set, &set);  // a refusal leaves the choice to the system
}
}  // namespace

Boost::Boost() = default;
Boost::~Boost() { close(); }
void Boost::close() { if (session_) hintsApi().close(session_); session_ = nullptr; }
int Boost::fastCount() { return __builtin_popcountll(fastMask()); }

void Boost::update(const std::vector<int>& readers, const std::vector<int>& painters, int placement, int64_t target, int64_t actual) {
  std::vector<int> all = readers;
  all.insert(all.end(), painters.begin(), painters.end());
  if (all.empty()) return;
  const bool fresh = all != ids_;
  if (fresh) { close(); ids_ = all; refused_ = false; }
  // Android may reset the cores when the app moves between background and foreground, so repeat it now and then.
  if (fastMask() && (fresh || placement != placement_ || ++calls_ >= 100)) {
    calls_ = 0; placement_ = placement;
    place(readers, placement >= 1);
    place(painters, placement >= 2);
  }
  const Hints& h = hintsApi();
  if (!h.ok || refused_ || target <= 0) return;
  if (!session_) {
    void* m = h.manager();
    session_ = m ? h.create(m, all.data(), all.size(), target) : nullptr;
    if (!session_) { refused_ = true; return; }
    target_ = target;
  }
  if (target != target_) { h.target(session_, target); target_ = target; }
  if (actual > 0) h.report(session_, actual);
}

}  // namespace aidx
