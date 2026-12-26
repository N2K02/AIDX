// Which processor cores are the fast ones. Kept apart from boost.cpp so it can be tested anywhere.
#pragma once
#include <algorithm>
#include <cstdint>
#include <vector>

namespace aidx {

// One bit per core. `speeds` holds the highest clock of every core, 0 when unknown. Phones combine slow, medium
// and fast cores; everything above the slowest kind counts as fast. 0 when there is no useful difference.
inline uint64_t fastCores(const std::vector<long>& speeds) {
  long low = 0, high = 0;
  for (long s : speeds) { if (s <= 0) return 0; low = low ? std::min(low, s) : s; high = std::max(high, s); }
  if (speeds.size() > 64 || high * 10 < low * 12) return 0;
  uint64_t mask = 0;
  for (size_t i = 0; i < speeds.size(); i++) if (speeds[i] * 10 >= low * 11) mask |= 1ull << i;
  return mask;
}

}  // namespace aidx
