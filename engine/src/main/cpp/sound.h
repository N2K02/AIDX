// Sound formats Android phones often cannot play: Dolby Digital (Plus), DTS, TrueHD, MPEG layer 1 and 2, ALAC.
#pragma once
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

struct AVCodecContext;
struct AVFrame;
struct AVPacket;

namespace aidx {

class Sound {
 public:
  // `name` as FFmpeg calls the decoder. Null when it is unknown or refuses the setup data.
  static std::unique_ptr<Sound> open(const std::string& name, const uint8_t* config, size_t size, int rate, int channels);
  ~Sound();
  // Appends the decoded sound to `out` as 16-bit samples, channels side by side in Android's order. False when nothing
  // in the packet could be decoded; the next packet may be fine again.
  bool decode(const uint8_t* data, size_t size, std::vector<int16_t>* out);
  void flush();  // after a jump
  int rate() const { return rate_; }
  int channels() const { return channels_; }

 private:
  Sound() = default;
  AVCodecContext* c_ = nullptr;
  AVFrame* f_ = nullptr;
  AVPacket* p_ = nullptr;
  int rate_ = 0, channels_ = 0;
};

}  // namespace aidx
