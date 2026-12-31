// AV1 on dav1d (VideoLAN, BSD 2-clause), behind AIDX's decoder interface. Its hand-written vector code needs about a
// third of the time of AIDX's own decoder in av1.cpp, which stays as a second opinion for the tests.
#ifdef AIDX_NO_DAV1D  // the damaged-file tests build only AIDX's own code
#include "aidx.h"
namespace aidx {
std::unique_ptr<VideoDecoder> createAv1(int threads);
std::unique_ptr<VideoDecoder> createAv1Fast(int threads) { return createAv1(threads); }
}
#else
#include <dirent.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>
#include <algorithm>
#include <cerrno>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <set>
#include <dav1d/dav1d.h>
#include "aidx.h"

namespace aidx {
namespace {

std::set<int> threadsNow() {
  std::set<int> r;
  if (DIR* d = opendir("/proc/self/task")) { while (dirent* e = readdir(d)) if (e->d_name[0] != '.') r.insert(atoi(e->d_name)); closedir(d); }
  return r;
}
// Processor time of a thread of this process, by its system id.
uint64_t cpuTime(int tid) {
  timespec t;
  const clockid_t c = (clockid_t)(~(unsigned)tid << 3 | 6);
  return clock_gettime(c, &t) ? 0 : (uint64_t)t.tv_sec * 1000000000u + t.tv_nsec;
}

class Av1Fast final : public VideoDecoder {
 public:
  explicit Av1Fast(int threads) {
    Dav1dSettings s; dav1d_default_settings(&s);
    s.n_threads = std::max(1, std::min(threads, 16));
    s.max_frame_delay = 0;  // as many pictures at once as suits the threads
    s.all_layers = 0;
    s.frame_size_limit = 8192 * 8192;
    const auto before = threadsNow();
    if (dav1d_open(&c_, &s) < 0) { c_ = nullptr; err_ = "AV1 decoder could not start"; return; }
    if (s.n_threads > 1) for (int t : threadsNow()) if (!before.count(t)) team_.push_back(t);
  }
  ~Av1Fast() override { out_.clear(); if (c_) dav1d_close(&c_); }

  bool configure(const uint8_t*, size_t) override { return c_ != nullptr; }  // key pictures repeat the header
  bool decode(const uint8_t* data, size_t size, int64_t pts) override {
    if (!c_) return false;
    if (!size) return true;
    const Own own(*this);
    drained_ = false;
    Dav1dData d = {};
    uint8_t* p = dav1d_data_create(&d, size);
    if (!p) return true;
    memcpy(p, data, size);
    d.m.timestamp = pts;
    int tries = 0;
    while (d.sz) {
      const int r = dav1d_send_data(c_, &d);
      if (r < 0 && r != DAV1D_ERR(EAGAIN)) { bad_ = true; dav1d_data_unref(&d); break; }
if (r < 0) {  // the piece before is still waiting inside: fetching a picture moves it on
        take();
        if (++tries > 64) { dav1d_data_unref(&d); bad_ = true; break; }
      }
    }
    // Exactly one look: a second one without new data would wait for pictures that are still being drawn.
    take();
    return true;
  }
  bool next(Frame* f) override {
    if (out_.empty() && draining_ && c_ && !drained_) { const Own own(*this); if (!take()) drained_ = true; }
    if (out_.empty()) return false;
    *f = out_.front(); out_.pop_front();
    return true;
  }
  void drain() override { draining_ = true; drained_ = false; }
  void flush() override { out_.clear(); bad_ = false; draining_ = false; if (c_) dav1d_flush(c_); }
  void work(uint64_t* nanos, uint64_t* pictures) const override {
    uint64_t n = own_;
    for (int t : team_) n += cpuTime(t);
    *nanos = n; *pictures = pictures_;
  }
  void crew(std::vector<int>*, std::vector<int>* painters) override { *painters = team_; }
  const std::string& error() const override { return err_; }

 private:
  // The caller's thread does part of the work, all of it with a single thread.
  struct Own {
    explicit Own(Av1Fast& a) : a_(a), t_(now()) {}
    ~Own() { a_.own_ += now() - t_; }
    static uint64_t now() { timespec t; clock_gettime(CLOCK_THREAD_CPUTIME_ID, &t); return (uint64_t)t.tv_sec * 1000000000u + t.tv_nsec; }
    Av1Fast& a_; uint64_t t_;
  };

  bool take() {
    Dav1dPicture p = {};
    const int r = dav1d_get_picture(c_, &p);
    if (r < 0) { if (r != DAV1D_ERR(EAGAIN)) { bad_ = true; return draining_; } return false; }
    std::shared_ptr<Dav1dPicture> own(new Dav1dPicture(p), [](Dav1dPicture* q) { dav1d_picture_unref(q); delete q; });
    Frame f;
    const int bytes = p.p.bpc > 8 ? 2 : 1;
    f.width = p.p.w; f.height = p.p.h; f.depth = p.p.bpc; f.pts = p.m.timestamp;
    f.ssx = p.p.layout != DAV1D_PIXEL_LAYOUT_I444; f.ssy = p.p.layout == DAV1D_PIXEL_LAYOUT_I420 || p.p.layout == DAV1D_PIXEL_LAYOUT_I400;
    f.plane[0] = (const uint8_t*)p.data[0]; f.stride[0] = (int)(p.stride[0] / bytes);
    f.owner = own;
    if (p.p.layout == DAV1D_PIXEL_LAYOUT_I400) {  // no colour: grey planes, shared by all pictures of this size
      const int w = (f.width + 1) / 2, h = (f.height + 1) / 2; const size_t n = (size_t)w * h;
      if (!grey_ || grey_->size() != n * bytes || greyDepth_ != f.depth) {
        grey_ = std::make_shared<std::vector<uint8_t>>(n * bytes, 128); greyDepth_ = f.depth;
        if (bytes == 2) std::fill_n((uint16_t*)grey_->data(), n, (uint16_t)(1 << (f.depth - 1)));
      }
      f.plane[1] = f.plane[2] = grey_->data(); f.stride[1] = f.stride[2] = w;
      f.owner = std::make_shared<std::pair<std::shared_ptr<Dav1dPicture>, std::shared_ptr<std::vector<uint8_t>>>>(own, grey_);
    } else for (int c = 1; c < 3; c++) { f.plane[c] = (const uint8_t*)p.data[c]; f.stride[c] = (int)(p.stride[1] / bytes); }
    if (p.seq_hdr) {
      const auto& s = *p.seq_hdr;
      f.transfer = s.trc; f.fullRange = s.color_range;
      f.colorspace = s.mtrx == DAV1D_MC_IDENTITY ? 4 : s.mtrx == DAV1D_MC_BT709 ? 2 : s.mtrx == DAV1D_MC_BT470BG || s.mtrx == DAV1D_MC_BT601 ? 1 : s.mtrx == DAV1D_MC_BT2020_NCL || s.mtrx == DAV1D_MC_BT2020_CL ? 3 : 0;
    }
    f.corrupt = bad_; bad_ = false;
    pictures_++;
    out_.push_back(f);
    return true;
  }

  Dav1dContext* c_ = nullptr; std::string err_;
  std::vector<int> team_; std::deque<Frame> out_;
  std::shared_ptr<std::vector<uint8_t>> grey_; int greyDepth_ = 0;
  bool bad_ = false, draining_ = false, drained_ = false;
  uint64_t own_ = 0, pictures_ = 0;
};

}  // namespace

std::unique_ptr<VideoDecoder> createAv1Fast(int threads) { return std::make_unique<Av1Fast>(threads); }

}  // namespace aidx
#endif
