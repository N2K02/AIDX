// Runs pictures through two stages: reading compressed data (possibly several pictures at once) and
// drawing pixels (one picture at a time, rows spread over the workers). Order is kept.
#pragma once
#include <climits>
#include <deque>
#include <memory>
#include "workers.h"

namespace aidx {

struct PipeJob {
  virtual ~PipeJob() = default;
  virtual void read() = 0;
  virtual void draw(Workers& pool) = 0;
  bool taken = false, ready = false;     // guarded by Pipe::m_
  bool done = false;
};
using PipeJobP = std::shared_ptr<PipeJob>;

// Lets one thread follow another. Values only grow.
class Progress {
 public:
  void publish(std::atomic<int>& at, int v) {
    at.store(v);
    if (sleepers_.load() > 0) { { std::lock_guard<std::mutex> l(m_); } cv_.notify_all(); }
  }
  void wait(const std::atomic<int>& at, int v) {
    if (at.load() >= v) return;
    std::unique_lock<std::mutex> l(m_);
    sleepers_++;
    cv_.wait(l, [&] { return at.load() >= v; });
    sleepers_--;
  }
 private:
  std::mutex m_;
  std::condition_variable cv_;
  std::atomic<int> sleepers_{0};
};

class Pipe {
 public:
  // `readers`: how many pictures may be read at the same time.
  Pipe(int threads, int readers) : most_(std::max(1, threads)), count_(std::min(readers, most_ >= 6 ? 4 : most_ >= 4 ? 3 : most_ >= 2 ? 2 : 1)), crew_(most_ + count_), pool_(most_, &crew_), drawer_([this] { drawLoop(); }) {
    for (int i = 0; i < count_; i++) readers_.emplace_back([this, i] { readLoop(i); });
    setThreads(threads);
  }
  ~Pipe() {
    { std::lock_guard<std::mutex> l(m_); stop_ = true; }
    cv_.notify_all();
    for (auto& t : readers_) t.join();
    drawer_.join();
  }
  void submit(PipeJobP j) {
    {
      std::unique_lock<std::mutex> l(m_);
      cv_.wait(l, [this] { return (int)jobs_.size() < 2 + active_; });  // bounds memory
      jobs_.push_back(std::move(j));
    }
    cv_.notify_all();
  }
  void wait(PipeJob& j) { std::unique_lock<std::mutex> l(m_); cv_.wait(l, [&] { return j.done; }); }
  void waitRead(PipeJob& j) { std::unique_lock<std::mutex> l(m_); cv_.wait(l, [&] { return j.ready; }); }
  bool done(PipeJob& j) { std::lock_guard<std::mutex> l(m_); return j.done; }
  // The split between reading and drawing follows what this video really needs.
  void setThreads(int n) {
    n = std::min(std::max(1, n), most_);
    const double r = (double)readNanos_, d = (double)pool_.nanos();
    const int most = std::min((int)readers_.size(), std::max(1, n - 1));
    int read = r + d > 0 ? (int)(n * r / (r + d) + 0.5) : (n + 1) / 3;
    read = std::min(std::max(1, read), most);
    { std::lock_guard<std::mutex> l(m_); active_ = read; }
    cv_.notify_all();
    pool_.setActive(std::max(1, n - read));
  }
  void crew(std::vector<int>* readers, std::vector<int>* painters) { crew_.list(readers, painters); }
  void pace(uint64_t* read, uint64_t* draw) const { *read = readWall_; *draw = drawWall_; }
  void work(uint64_t* nanos, uint64_t* pictures) const { *nanos = readNanos_ + pool_.nanos(); *pictures = drawn_; }

 private:
  // Taken in order, so whatever a reader waits for is already being read.
  void readLoop(int index) {
    crew_.join(true);
    for (;;) {
      PipeJob* j = nullptr;
      {
        std::unique_lock<std::mutex> l(m_);
        auto open = [&] {
          j = nullptr;
          for (auto& q : jobs_) if (!q->taken) { j = q.get(); break; }
          return j && index < active_;
        };
        cv_.wait(l, [&] { return open() || (stop_ && !j); });
        if (!j) return;
        j->taken = true;
      }
      const uint64_t t = threadNanos(), w = wallNanos();
      j->read();
      readNanos_ += threadNanos() - t; readWall_ += (wallNanos() - w) / std::max(1, active_.load());  // readers share the pictures
      { std::lock_guard<std::mutex> l(m_); j->ready = true; }
      cv_.notify_all();
    }
  }
  void drawLoop() {
    crew_.join(false);
    for (;;) {
      PipeJobP j;
      {
        std::unique_lock<std::mutex> l(m_);
        cv_.wait(l, [this] { return jobs_.empty() ? stop_ : jobs_.front()->ready; });
        if (jobs_.empty()) return;
        j = jobs_.front();
      }
      const uint64_t w = wallNanos();
      j->draw(pool_);
      drawWall_ += wallNanos() - w;
      drawn_++;
      { std::lock_guard<std::mutex> l(m_); j->done = true; jobs_.pop_front(); }
      cv_.notify_all();
    }
  }
  std::mutex m_;
  std::condition_variable cv_;
  std::deque<PipeJobP> jobs_;
  std::atomic<int> active_{1};
  bool stop_ = false;
  std::atomic<uint64_t> readNanos_{0}, drawn_{0}, readWall_{0}, drawWall_{0};
  const int most_, count_;
  Crew crew_;
  Workers pool_;
  std::thread drawer_;  // last: these start after everything above exists
  std::vector<std::thread> readers_;
};

}  // namespace aidx
