// Finds voices in the sound of a film, as it plays, and lifts them out of music and noise. The network is GTCRN
// (Rong Xiaobin, MIT licence), 23 000 numbers; this is AIDX's own implementation of it, which needs no library.
#pragma once
#include <cstdint>
#include <memory>
#include <vector>

namespace aidx {

// Takes 256 samples at 16 kHz and gives the voice in the 256 samples before them.
class VoiceNet {
 public:
  static constexpr int kHop = 256;
  VoiceNet();
  ~VoiceNet();
  void reset();
  void run(const float* in, float* out);
 private:
  struct State;
  std::unique_ptr<State> s_;
};

// Another sampling rate for one channel. Output n is the input at the same moment, so nothing shifts in time.
class Resampler {
 public:
  Resampler(int from, int to);
  void reset();
  void push(const float* in, int n, std::vector<float>* out);
 private:
  double step_, cut_;
  int half_;
  std::vector<float> keep_, table_;
  int64_t first_ = 0, next_ = 0;
};

// Stereo in, stereo out. It looks about 35 ms ahead: that much comes out later in one piece, never late or shifted.
class VoiceLift {
 public:
  explicit VoiceLift(int rate);
  void reset();
  // strength 0 to 1 as asked for; automatic: help only where talk is buried. listen false: pass everything on.
  void process(const int16_t* in, int frames, float strength, bool automatic, bool listen, std::vector<int16_t>* out);
  void finish(float strength, bool automatic, bool listen, std::vector<int16_t>* out);  // the rest at the end
  float talk() const { return talk_; }  // 0 nobody speaks, 1 somebody does
 private:
  void hop(bool listen);
  void emit(float strength, bool automatic, std::vector<int16_t>* out);
  int rate_;
  VoiceNet net_;
  Resampler down_, up_;
  std::vector<float> low_, voice_;
  std::vector<int16_t> main_;
  int64_t hops_ = 0, shown_ = 0, total_ = 0;
  bool slept_ = false;
  float talk_ = 0, lift_ = 0, share_ = 0, speech_ = 0;
};

}  // namespace aidx
