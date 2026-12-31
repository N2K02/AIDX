// Tells Android how urgent the decoder's threads are and which cores may run them.
#pragma once
#include <cstdint>
#include <vector>

namespace aidx {

class Boost {
 public:
  Boost();
  ~Boost();
  // `placement`: 0 any core, 1 readers on fast cores, 2 all threads on fast cores. A picture should take
  // `target` nanoseconds and took `actual`; the system sets the clock speed from that (Android 13 and later).
  void update(const std::vector<int>& readers, const std::vector<int>& painters, int placement, int64_t target, int64_t actual);
  static int fastCount();
  bool hints() const { return session_ != nullptr; }

 private:
  void close();
  std::vector<int> ids_;
  int placement_ = -1, calls_ = 0;
  int64_t target_ = 0;
  void* session_ = nullptr;
  bool refused_ = false;
};

}  // namespace aidx
