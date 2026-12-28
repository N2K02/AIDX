// AIDX NPU runtime: runs a picture filter on the phone's neural processor through NNAPI.
// No Google SDK and no model file: the networks are built here from plain numbers.
#pragma once
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace aidx {

// 3x3 sharpening kernel in 1/32 units, stored as uint8 with zero point 128.
constexpr int kKernelScale = 32;
constexpr uint8_t kSharpen[9] = {128, 124, 128, 124, 176, 124, 128, 124, 128};

// Same arithmetic on the CPU. Reference for tests; the border keeps its original pixels.
void sharpenCpu(const uint8_t* src, int stride, int w, int h, uint8_t* out);
// The network has no pixels beyond the edge, so the outer ring is restored from the source.
void restoreBorder(const uint8_t* src, int stride, int w, int h, uint8_t* out);

class Npu {
 public:
  // Name of the first accelerator NNAPI reports ("google-edgetpu" on Pixel), or empty.
  static std::string find();
  // Sharpen filters the picture itself. Upscale predicts the detail that is missing at twice the size;
  // 128 means no change, and the screen stage adds it while scaling.
  // Judge looks at a square piece and answers how strongly the screen stage should clean it, in many places.
  enum Kind { kSharpenPicture, kUpscalePicture, kJudgePicture };
  // Compiles a network for one picture size. Null when the accelerator refuses it.
  static std::unique_ptr<Npu> open(int w, int h, Kind kind, std::string* why);
  ~Npu();
  bool run(const uint8_t* src, int stride, uint8_t* out);
  Kind kind() const { return kind_; }
  size_t outSize() const { return kind_ == kJudgePicture ? (size_t)(w_ / 16) * (h_ / 16) : (size_t)w_ * h_ * (kind_ == kUpscalePicture ? 4 : 1); }
  int width() const { return w_; }
  int height() const { return h_; }

 private:
  Npu() = default;
  Kind kind_ = kSharpenPicture;
  int w_ = 0, h_ = 0;
  void *model_ = nullptr, *comp_ = nullptr;
  std::vector<uint8_t> in_;
};

// What the judging network sees: every pixel against the average around it, eight times stronger.
void fine(const uint8_t* src, int stride, int w, int h, uint8_t* out);
// The same network in the same whole numbers, for phones that offer no NPU. `out` holds w / 16 x h / 16 answers.
void judgeCpu(const uint8_t* fine, int w, int h, uint8_t* out);
// 0 to 1 from the network's answers.
float verdict(const uint8_t* out, size_t n);

// Enlarges pictures while they wait to be shown. The network is prepared and timed on another thread, so no picture is
// late because of that, and closing a video never waits for it.
class Upscaler {
 public:
  // Prepares the network for this size if needed and times it with this picture. Ignored while that is going on.
  void test(const uint8_t* light, int stride, int w, int h);
  // Detail for twice the size, w * h * 4 bytes. Only after a test of this size.
  bool run(const uint8_t* light, int stride, int w, int h, uint8_t* detail);
  float ms() const { return job_ ? (float)job_->ms : 0; }    // for one picture, lately
  int state() const { return job_ ? (int)job_->state : 0; }  // 0 idle, 1 preparing or testing, 2 ready, 3 refused
  int tests() const { return job_ ? (int)job_->tests : 0; }  // finished so far

 private:
  struct Job {
    std::unique_ptr<Npu> npu;
    int w = 0, h = 0;
    std::atomic<int> state{0}, tests{0};
    std::atomic<float> ms{0};
  };
  std::shared_ptr<Job> job_;
};

// Judges the video's compression damage on the NPU, beside the playback: it has its own thread, takes a piece of the
// picture now and then, and no picture ever waits for it.
class Judge {
 public:
  ~Judge();
  // Hands over a square piece, `size` a multiple of 16. Ignored while the last one is still being judged.
  void submit(const std::vector<uint8_t>& piece, int size);
  // -1 until the first answer.
  float strength() const { return strength_; }
  float ms() const { return ms_; }
  bool onNpu() const { return npu_; }
  long count() const { return count_; }

 private:
  void work();
  std::thread thread_;
  std::mutex m_;
  std::condition_variable cv_;
  std::vector<uint8_t> piece_;
  int size_ = 0;
  bool busy_ = false, stop_ = false;
  std::atomic<float> strength_{-1}, ms_{0};
  std::atomic<bool> npu_{false};
  std::atomic<long> count_{0};
};

}  // namespace aidx
