#include "sound.h"
extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libavutil/mem.h>
}
#include <algorithm>
#include <cmath>
#include <cstring>

namespace aidx {
namespace {
int16_t whole(float v) { v *= 32768.f; return v >= 32767.f ? 32767 : v > -32768.f ? (int16_t)std::lrintf(v) : -32768; }  // also for what is not a number
int16_t whole(int32_t v) { return (int16_t)(std::min<int64_t>((int64_t)v + 0x8000, INT32_MAX) >> 16); }
int16_t whole(int16_t v) { return v; }

template <class T> void add(const AVFrame* f, bool planar, int n, std::vector<int16_t>* out) {
  const size_t at = out->size();
  out->resize(at + (size_t)f->nb_samples * n);
  int16_t* o = out->data() + at;
  for (int c = 0; c < n; c++) {
    const T* s = reinterpret_cast<const T*>(planar ? f->extended_data[c] : f->extended_data[0]) + (planar ? 0 : c);
    for (int i = 0; i < f->nb_samples; i++) o[(size_t)i * n + c] = whole(s[(size_t)i * (planar ? 1 : n)]);
  }
}
}  // namespace

std::unique_ptr<Sound> Sound::open(const std::string& name, const uint8_t* config, size_t size, int rate, int channels) {
  av_log_set_level(AV_LOG_QUIET);
  const AVCodec* codec = avcodec_find_decoder_by_name(name.c_str());
  if (!codec) return nullptr;
  std::unique_ptr<Sound> s(new Sound);
  s->c_ = avcodec_alloc_context3(codec);
  s->f_ = av_frame_alloc();
  s->p_ = av_packet_alloc();
  if (!s->c_ || !s->f_ || !s->p_) return nullptr;
  if (config && size) {
    s->c_->extradata = static_cast<uint8_t*>(av_mallocz(size + AV_INPUT_BUFFER_PADDING_SIZE));
    if (!s->c_->extradata) return nullptr;
    memcpy(s->c_->extradata, config, size);
    s->c_->extradata_size = (int)size;
  }
  s->c_->thread_count = 1;  // sound is light work, and it must not wait
  s->c_->request_sample_fmt = AV_SAMPLE_FMT_FLTP;
  if (rate > 0) s->c_->sample_rate = rate;
  if (channels > 0) av_channel_layout_default(&s->c_->ch_layout, channels);
  s->rate_ = rate; s->channels_ = channels;
  if (avcodec_open2(s->c_, codec, nullptr) < 0) return nullptr;
  return s;
}

Sound::~Sound() {
  avcodec_free_context(&c_);
  av_frame_free(&f_);
  av_packet_free(&p_);
}

void Sound::flush() { avcodec_flush_buffers(c_); }

bool Sound::decode(const uint8_t* data, size_t size, std::vector<int16_t>* out) {
  if (!size || size > (1u << 24) || av_new_packet(p_, (int)size) < 0) return false;
  memcpy(p_->data, data, size);
  bool any = false;
  int sent = avcodec_send_packet(c_, p_);
  av_packet_unref(p_);
  if (sent < 0 && sent != AVERROR(EAGAIN)) return false;
  for (;;) {
    const int r = avcodec_receive_frame(c_, f_);
    if (r == AVERROR(EAGAIN) || r == AVERROR_EOF) break;
    if (r < 0) { if (!any) return false; break; }
    const int n = f_->ch_layout.nb_channels;
    if (n < 1 || n > 8 || f_->sample_rate < 4000 || (any && (n != channels_ || f_->sample_rate != rate_))) { av_frame_unref(f_); continue; }
    channels_ = n; rate_ = f_->sample_rate;
    switch (f_->format) {
      case AV_SAMPLE_FMT_FLTP: add<float>(f_, true, n, out); break;
      case AV_SAMPLE_FMT_FLT: add<float>(f_, false, n, out); break;
      case AV_SAMPLE_FMT_S32P: add<int32_t>(f_, true, n, out); break;
      case AV_SAMPLE_FMT_S32: add<int32_t>(f_, false, n, out); break;
      case AV_SAMPLE_FMT_S16P: add<int16_t>(f_, true, n, out); break;
      case AV_SAMPLE_FMT_S16: add<int16_t>(f_, false, n, out); break;
      default: av_frame_unref(f_); continue;
    }
    any = true;
    av_frame_unref(f_);
  }
  return any;
}

}  // namespace aidx
