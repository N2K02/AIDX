// Row-parallel "wavefront" scheduler. Row y may process column x only after row y-1 is past x+1.
#pragma once
#include <time.h>
#if defined(__linux__)
#include <pthread.h>
#include <sys/syscall.h>
#include <unistd.h>
#endif
#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <functional>
#include <mutex>
#include <thread>
#include <vector>

namespace aidx {

inline uint64_t threadNanos() {
  timespec t;
  clock_gettime(CLOCK_THREAD_CPUTIME_ID, &t);
  return (uint64_t)t.tv_sec * 1000000000u + t.tv_nsec;
}

// Who works for a decoder, so the system can be told which threads are urgent. Readers handle compressed data
// one picture after the other; painters share the pixels.
class Crew {
 public:
  explicit Crew(int size) : size_(size) {}
  void join(bool reader) {
#if defined(__linux__)
    pthread_setname_np(pthread_self(), reader ? "aidx read" : "aidx paint");
    std::lock_guard<std::mutex> l(m_);
    (reader ? readers_ : painters_).push_back((int)syscall(SYS_gettid));
    cv_.notify_all();
#endif
  }
  // Waits for threads that are still starting.
  void list(std::vector<int>* readers, std::vector<int>* painters) {
#if defined(__linux__)
    std::unique_lock<std::mutex> l(m_);
    cv_.wait(l, [&] { return (int)(readers_.size() + painters_.size()) >= size_; });
    *readers = readers_; *painters = painters_;
#endif
  }
 private:
  std::mutex m_; std::condition_variable cv_;
  std::vector<int> readers_, painters_;
  const int size_;
};

inline uint64_t wallNanos() {
  timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (uint64_t)t.tv_sec * 1000000000u + t.tv_nsec;
}

class Workers {
 public:
  explicit Workers(int n, Crew* crew = nullptr) : active_(n) {
    for (int i = 1; i < n; i++) threads_.emplace_back([this, i, crew] { if (crew) crew->join(false); loop(i); });
  }
  ~Workers() {
    { std::lock_guard<std::mutex> l(m_); stop_ = true; }
    cv_.notify_all();
    for (auto& t : threads_) t.join();
  }
  // How many workers may help from the next picture on. The rest stay asleep on their cores.
  void setActive(int n) { active_ = n; }
  uint64_t nanos() const { return nanos_; }
  // fn(y) for rows that do not depend on each other.
  void rows(int h, const std::function<void(int)>& fn) { wavefront(1, h, [&](int, int y) { fn(y); }, true); }
  // fn(x, y) for each cell. One caller at a time.
  void wavefront(int w, int h, const std::function<void(int, int)>& fn, bool free = false) {
    const int helpers = std::min((int)threads_.size(), std::max(0, active_.load() - 1));
    if (!helpers) {
      const uint64_t t = threadNanos();
      for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) fn(x, y);
      nanos_ += threadNanos() - t;
      return;
    }
    if ((int)progress_.size() < h) progress_ = std::vector<std::atomic<int>>(h);
    for (int y = 0; y < h; y++) progress_[y].store(0, std::memory_order_relaxed);
    {
      std::lock_guard<std::mutex> l(m_);
      w_ = w; h_ = h; step_ = 1; while (step_ < 16 && step_ * 16 <= w) step_ *= 2;
      fn_ = &fn; free_ = free; row_ = 0; busy_ = helpers; helpers_ = helpers; gen_++;
    }
    cv_.notify_all();
    run();
    std::unique_lock<std::mutex> l(m_);
    done_.wait(l, [this] { return busy_ == 0; });
  }

 private:
  void run() {
    const uint64_t t = threadNanos();
    share();
    nanos_ += threadNanos() - t;
  }
  void share() {
    for (int y; (y = row_.fetch_add(1)) < h_;) {
      int above = 0;
      for (int x = 0; x < w_; x++) {
        if (y > 0 && !free_) {
          int need = x + 2 < w_ ? x + 2 : w_;
          if (above < need) above = waitFor(y - 1, need);
        }
        (*fn_)(x, y);
        progress_[y].store(x + 1);
        // Wake sleepers in batches: a wake-up costs more than decoding a few macroblocks.
        Bed& bed = beds_[y & 15];
        if (((x & (step_ - 1)) == step_ - 1 || x + 1 == w_) && bed.sleepers.load() > 0) {
          { std::lock_guard<std::mutex> l(bed.m); }
          bed.cv.notify_all();
        }
      }
    }
  }
  // Short spin, then sleep. Sleeping threads free their core instead of burning battery.
  int waitFor(int row, int need) {
    for (int i = 0; i < 200; i++) {
      int v = progress_[row].load(std::memory_order_acquire);
      if (v >= need) return v;
#if defined(__aarch64__)
      __asm__ __volatile__("yield");
#endif
    }
    int target = need + step_ < w_ ? need + step_ : w_;  // let a useful amount of work build up
    Bed& bed = beds_[row & 15];
    std::unique_lock<std::mutex> l(bed.m);
    bed.sleepers++;
    bed.cv.wait(l, [&] { return progress_[row].load() >= target; });
    bed.sleepers--;
    return progress_[row].load();
  }
  void loop(int index) {
    uint64_t seen = 0;
    for (;;) {
      {
        std::unique_lock<std::mutex> l(m_);
        cv_.wait(l, [&] { return stop_ || (gen_ != seen && index <= helpers_); });
        if (stop_) return;
        seen = gen_;
      }
      run();
      std::lock_guard<std::mutex> l(m_);
      if (--busy_ == 0) done_.notify_all();
    }
  }
  std::vector<std::thread> threads_;
  std::vector<std::atomic<int>> progress_;
  std::mutex m_;
  std::condition_variable cv_, done_;
  struct Bed { std::mutex m; std::condition_variable cv; std::atomic<int> sleepers{0}; };  // one per waiting row
  Bed beds_[16];
  std::atomic<int> row_{0};
  const std::function<void(int, int)>* fn_ = nullptr;
  std::atomic<int> active_;
  std::atomic<uint64_t> nanos_{0};
  int step_ = 16, w_ = 0, h_ = 0, busy_ = 0, helpers_ = 0;
  uint64_t gen_ = 0;
  bool stop_ = false, free_ = false;
};

}  // namespace aidx
