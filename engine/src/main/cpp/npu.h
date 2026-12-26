// AIDX NPU runtime: runs a picture filter on the phone's neural processor through NNAPI.
// No Google SDK and no model file: the networks are built here from plain numbers.
#pragma once
#include <cstdint>
#include <memory>
#include <string>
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
  enum Kind { kSharpenPicture, kUpscalePicture };
  // Compiles a network for one picture size. Null when the accelerator refuses it.
  static std::unique_ptr<Npu> open(int w, int h, Kind kind, std::string* why);
  ~Npu();
  bool run(const uint8_t* src, int stride, uint8_t* out);
  Kind kind() const { return kind_; }
  size_t outSize() const { return (size_t)w_ * h_ * (kind_ == kUpscalePicture ? 4 : 1); }
  int width() const { return w_; }
  int height() const { return h_; }

 private:
  Npu() = default;
  Kind kind_ = kSharpenPicture;
  int w_ = 0, h_ = 0;
  void *model_ = nullptr, *comp_ = nullptr;
  std::vector<uint8_t> in_;
};

}  // namespace aidx
