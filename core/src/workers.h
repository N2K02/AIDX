// Row-parallel "wavefront" scheduler. Row y may process column x only after row y-1 is past x+1.
#pragma once
#include <atomic>
#include <condition_variable>
#include <functional>
#include <mutex>
#include <thread>
#include <vector>

namespace aidx {

class Workers {
 public:
  explicit Workers(int n) {
    for (int i = 1; i < n; i++) threads_.emplace_back([this] { loop(); });
  }
  ~Workers() {
    { std::lock_guard<std::mutex> l(m_); stop_ = true; }
    cv_.notify_all();
    for (auto& t : threads_) t.join();
  }
  // fn(x, y) for each cell. One caller at a time.
  void wavefront(int w, int h, const std::function<void(int, int)>& fn) {
    if (threads_.empty()) {
      for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) fn(x, y);
      return;
    }
    if ((int)progress_.size() < h) progress_ = std::vector<std::atomic<int>>(h);
    for (int y = 0; y < h; y++) progress_[y].store(0, std::memory_order_relaxed);
    {
      std::lock_guard<std::mutex> l(m_);
      w_ = w; h_ = h; fn_ = &fn; row_ = 0; busy_ = (int)threads_.size(); gen_++;
    }
    cv_.notify_all();
    run();
    std::unique_lock<std::mutex> l(m_);
    done_.wait(l, [this] { return busy_ == 0; });
  }

 private:
  void run() {
    for (int y; (y = row_.fetch_add(1)) < h_;) {
      for (int x = 0; x < w_; x++) {
        if (y > 0) {
          int need = x + 2 < w_ ? x + 2 : w_, spins = 0;
          while (progress_[y - 1].load(std::memory_order_acquire) < need)
            if (++spins > 64) std::this_thread::yield();
        }
        (*fn_)(x, y);
        progress_[y].store(x + 1, std::memory_order_release);
      }
    }
  }
  void loop() {
    uint64_t seen = 0;
    for (;;) {
      {
        std::unique_lock<std::mutex> l(m_);
        cv_.wait(l, [&] { return stop_ || gen_ != seen; });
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
  std::atomic<int> row_{0};
  const std::function<void(int, int)>* fn_ = nullptr;
  int w_ = 0, h_ = 0, busy_ = 0;
  uint64_t gen_ = 0;
  bool stop_ = false;
};

}  // namespace aidx
