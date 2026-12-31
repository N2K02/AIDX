// AIDX: a video decoder core of its own. AV1 runs on dav1d; everything else is written for AIDX.
#pragma once
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace aidx {

enum class Codec { kH264, kMjpeg, kHevc, kVp9, kAv1, kMpeg2, kMpeg4, kAv1Own };

struct Frame {
  // Optional, twice the width and height: what a network adds to the brightness when enlarging. 128 is nothing.
  const uint8_t* detail = nullptr;
  int width = 0, height = 0;
  const uint8_t* plane[3] = {};  // Y U V; two bytes per sample when depth > 8
  int ssx = 1, ssy = 1;          // colour planes: 1 half, 0 full width and height
  int stride[3] = {};            // in samples
  int depth = 8;                 // bits per sample
  int transfer = 0;              // brightness curve as numbered by ITU-T H.273: 16 PQ, 18 HLG
  int64_t pts = 0;
  bool corrupt = false;
  int colorspace = 0;            // 0 unknown, 1 BT.601, 2 BT.709, 3 BT.2020, 4 no conversion: green, blue, red
  bool interlaced = false;       // two moments in alternating lines
  bool fullRange = false;        // brightness uses 0-255 instead of 16-235
  std::shared_ptr<void> owner;   // keeps the planes alive
};

struct Support { bool ok = false; std::string reason; int width = 0, height = 0; };

class VideoDecoder {
 public:
  virtual ~VideoDecoder() = default;
  // Codec configuration (Annex B SPS/PPS or an avcC box). May be empty.
  virtual bool configure(const uint8_t* data, size_t size) = 0;
  // One access unit. Returns false only for an unsupported stream.
  virtual bool decode(const uint8_t* data, size_t size, int64_t pts) = 0;
  // Next frame in display order, or false if none is ready.
  virtual bool next(Frame* out) = 0;
  virtual void drain() = 0;  // end of stream: release every delayed frame
  virtual void flush() = 0;  // seek: drop everything
  virtual void setThreads(int) {}  // may be called between pictures
  // How much work to save when time runs out: 0 none, 1 no smoothing on pictures nobody refers to,
  // 2 leave those pictures out. Neither damages the pictures that follow.
  virtual void setEase(int) {}
  // Processor time spent so far on all threads, and the pictures it was spent on.
  virtual void work(uint64_t* nanos, uint64_t* pictures) const { *nanos = *pictures = 0; }
  // Real time spent in the two stages, divided by the number of readers: tells which one holds the video up.
  virtual void pace(uint64_t* read, uint64_t* draw) const { *read = *draw = 0; }
  // System ids of the threads that read compressed data and of those that make pixels.
  virtual void crew(std::vector<int>*, std::vector<int>*) {}
  virtual const std::string& error() const = 0;
};

std::unique_ptr<VideoDecoder> createDecoder(Codec codec, int threads);
// Checks configuration data without decoding: is this stream inside AIDX's coverage?
Support probeH264(const uint8_t* config, size_t size);
// Empty when the configuration is covered (or tells nothing), otherwise the reason.
std::string probeHevc(const uint8_t* config, size_t size);
std::string probeAv1(const uint8_t* config, size_t size);

}  // namespace aidx
