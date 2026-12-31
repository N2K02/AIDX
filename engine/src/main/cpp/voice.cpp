#include "voice.h"
#include <algorithm>
#include <cmath>
#include <complex>
#include <cstring>
#include "voice_model.h"

namespace aidx {
namespace {
constexpr int kN = 512, kBins = 257, kLow = 65, kHigh = 64, kBands = kLow + kHigh, kF = 33;
constexpr double kPi = 3.14159265358979323846;

inline float sigmoid(float x) { return 1 / (1 + std::exp(-x)); }

struct Weights {  // hands out the numbers in the order in which voice_export.py wrote them
  const float* at = kVoice;
  const float* take(int n) { const float* p = at; at += n; return p; }
};

struct Conv {  // over frequency, 5 wide
  const float *w, *b, *slope;
  int in, out, groups;
  void load(Weights& s, int i, int o, int g, bool last) { in = i; out = o; groups = g; w = s.take(o * (i / g) * 5); b = s.take(o); slope = last ? nullptr : s.take(1); }
  void act(float* y, int n) const { for (int i = 0; i < n; i++) y[i] = slope ? (y[i] < 0 ? y[i] * *slope : y[i]) : std::tanh(y[i]); }
  // Every second band: n bands become (n + 1) / 2.
  void half(const float* x, int n, float* y) const {
    const int m = (n + 1) / 2, ig = in / groups, og = out / groups;
    for (int o = 0; o < out; o++) {
      const float* k = w + o * ig * 5; const float* from = x + o / og * ig * n;
      for (int f = 0; f < m; f++) {
        float s = b[o];
        for (int i = 0; i < ig; i++) for (int j = 0; j < 5; j++) { const int at = f * 2 + j - 2; if (at >= 0 && at < n) s += from[i * n + at] * k[i * 5 + j]; }
        y[o * m + f] = s;
      }
    }
    act(y, out * m);
  }
  // The way back: n bands become 2 n - 1. The kernel is stored turned around.
  void twice(const float* x, int n, float* y) const {
    const int m = 2 * n - 1, ig = in / groups, og = out / groups;
    for (int o = 0; o < out; o++) {
      const float* k = w + o * ig * 5; const float* from = x + o / og * ig * n;
      for (int f = 0; f < m; f++) {
        float s = b[o];
        for (int j = f & 1; j < 5; j += 2) { const int at = (f + j - 2) / 2; if (f + j - 2 >= 0 && at < n) for (int i = 0; i < ig; i++) s += from[i * n + at] * k[i * 5 + j]; }
        y[o * m + f] = s;
      }
    }
    act(y, out * m);
  }
};

struct Gru {
  const float *wi, *wh, *bi, *bh;
  int in, n;
  void load(Weights& s, int i, int h) { in = i; n = h; wi = s.take(3 * h * i); wh = s.take(3 * h * h); bi = s.take(3 * h); bh = s.take(3 * h); }
  void step(const float* x, float* h) const {
    float a[48], c[48], next[16];
    for (int r = 0; r < 3 * n; r++) {
      float s = bi[r]; for (int i = 0; i < in; i++) s += wi[r * in + i] * x[i]; a[r] = s;
      s = bh[r]; for (int i = 0; i < n; i++) s += wh[r * n + i] * h[i]; c[r] = s;
    }
    for (int i = 0; i < n; i++) {
      const float r = sigmoid(a[i] + c[i]), z = sigmoid(a[n + i] + c[n + i]);
      next[i] = (1 - z) * std::tanh(a[2 * n + i] + r * c[2 * n + i]) + z * h[i];
    }
    std::copy_n(next, n, h);
  }
};

struct Temporal {  // GTConvBlock: half of the channels go through a convolution that remembers earlier moments
  const float *w1, *b1, *s1, *wd, *bd, *sd, *w2, *b2, *wf, *bf;
  Gru gru;
  int gap;
  std::vector<float> past;  // 2 * gap moments of 16 x 33
  int at = 0;
  float h[16] = {};
  void load(Weights& s, int g) {
    gap = g; w1 = s.take(16 * 24); b1 = s.take(16); s1 = s.take(1); wd = s.take(16 * 9); bd = s.take(16); sd = s.take(1);
    w2 = s.take(8 * 16); b2 = s.take(8); gru.load(s, 8, 16); wf = s.take(8 * 16); bf = s.take(8); reset();
  }
  void reset() { past.assign((size_t)2 * gap * 16 * kF, 0); at = 0; std::fill_n(h, 16, 0.f); }
  void run(const float* x, float* y) {
    float p[16 * kF], q[16 * kF], r[8 * kF];
    for (int o = 0; o < 16; o++) for (int f = 0; f < kF; f++) {
      float s = b1[o];
      for (int i = 0; i < 8; i++) {
        const float* v = x + i * kF; const float* k = w1 + o * 24 + i * 3;
        s += (f ? v[f - 1] * k[0] : 0) + v[f] * k[1] + (f + 1 < kF ? v[f + 1] * k[2] : 0);
      }
      p[o * kF + f] = s < 0 ? s * *s1 : s;
    }
    const float* line[3] = {&past[(size_t)at * 16 * kF], &past[(size_t)((at + gap) % (2 * gap)) * 16 * kF], p};  // oldest first
    for (int o = 0; o < 16; o++) for (int f = 0; f < kF; f++) {
      float s = bd[o];
      for (int t = 0; t < 3; t++) { const float* v = line[t] + o * kF; const float* k = wd + o * 9 + t * 3; s += (f ? v[f - 1] * k[0] : 0) + v[f] * k[1] + (f + 1 < kF ? v[f + 1] * k[2] : 0); }
      q[o * kF + f] = s < 0 ? s * *sd : s;
    }
    std::copy_n(p, 16 * kF, &past[(size_t)at * 16 * kF]);
    at = (at + 1) % (2 * gap);
    float power[8];
    for (int o = 0; o < 8; o++) {
      power[o] = 0;
      for (int f = 0; f < kF; f++) { float s = b2[o]; for (int i = 0; i < 16; i++) s += q[i * kF + f] * w2[o * 16 + i]; r[o * kF + f] = s; power[o] += s * s; }
      power[o] /= kF;
    }
    gru.step(power, h);
    for (int o = 0; o < 8; o++) {
      float s = bf[o]; for (int i = 0; i < 16; i++) s += h[i] * wf[o * 16 + i];
      s = sigmoid(s);
      for (int f = 0; f < kF; f++) { y[o * 2 * kF + f] = r[o * kF + f] * s; y[(o * 2 + 1) * kF + f] = x[(o + 8) * kF + f]; }
    }
  }
};

struct Dual {  // DPGRNN: along the frequencies in both directions, then along time for each frequency
  Gru across[4], along[2];
  const float *w1, *b1, *g1, *m1, *w2, *b2, *g2, *m2;
  float h[kF][16];
  void load(Weights& s) {
    for (auto& g : across) g.load(s, 8, 4);
    w1 = s.take(256); b1 = s.take(16); g1 = s.take(kF * 16); m1 = s.take(kF * 16);
    for (auto& g : along) g.load(s, 8, 8);
    w2 = s.take(256); b2 = s.take(16); g2 = s.take(kF * 16); m2 = s.take(kF * 16); reset();
  }
  void reset() { std::memset(h, 0, sizeof h); }
  static void join(float (*x)[16], float (*y)[16], const float* w, const float* b, const float* g, const float* m) {
    float z[kF][16]; double sum = 0, sq = 0;
    for (int f = 0; f < kF; f++) for (int o = 0; o < 16; o++) { float s = b[o]; for (int i = 0; i < 16; i++) s += y[f][i] * w[o * 16 + i]; z[f][o] = s; sum += s; sq += (double)s * s; }
    const double mean = sum / (kF * 16), scale = 1 / std::sqrt(std::max(0., sq / (kF * 16) - mean * mean) + 1e-8);
    for (int f = 0; f < kF; f++) for (int o = 0; o < 16; o++) x[f][o] += (float)((z[f][o] - mean) * scale) * g[f * 16 + o] + m[f * 16 + o];
  }
  void run(float* v) {
    float x[kF][16], y[kF][16];
    for (int f = 0; f < kF; f++) for (int c = 0; c < 16; c++) x[f][c] = v[c * kF + f];
    for (int half = 0; half < 2; half++) {
      float a[4] = {}, b[4] = {};
      for (int f = 0; f < kF; f++) { across[half * 2].step(x[f] + half * 8, a); std::copy_n(a, 4, y[f] + half * 8); }
      for (int f = kF - 1; f >= 0; f--) { across[half * 2 + 1].step(x[f] + half * 8, b); std::copy_n(b, 4, y[f] + half * 8 + 4); }
    }
    join(x, y, w1, b1, g1, m1);
    for (int f = 0; f < kF; f++) { along[0].step(x[f], h[f]); along[1].step(x[f] + 8, h[f] + 8); std::copy_n(h[f], 16, y[f]); }
    join(x, y, w2, b2, g2, m2);
    for (int f = 0; f < kF; f++) for (int c = 0; c < 16; c++) v[c * kF + f] = x[f][c];
  }
};

void fft(std::complex<float>* a, bool back) {
  static const std::vector<std::complex<float>> turn = [] { std::vector<std::complex<float>> t(kN / 2); for (int i = 0; i < kN / 2; i++) t[i] = std::polar(1.f, (float)(-2 * kPi * i / kN)); return t; }();
  for (int i = 1, j = 0; i < kN; i++) { int bit = kN >> 1; for (; j & bit; bit >>= 1) j ^= bit; j ^= bit; if (i < j) std::swap(a[i], a[j]); }
  for (int len = 2; len <= kN; len <<= 1) for (int i = 0; i < kN; i += len) for (int k = 0; k < len / 2; k++) {
    const std::complex<float> w = back ? std::conj(turn[k * (kN / len)]) : turn[k * (kN / len)], u = a[i + k], q = a[i + k + len / 2];
    const std::complex<float> v(q.real() * w.real() - q.imag() * w.imag(), q.real() * w.imag() + q.imag() * w.real());
    a[i + k] = u + v; a[i + k + len / 2] = u - v;
  }
}
}  // namespace

struct VoiceNet::State {
  Conv in1, in2, out1, out2;
  Temporal enc[3], dec[3];
  Dual dual[2];
  float erb[kHigh][kBins - kLow] = {}, window[kN], past[kHop] = {}, tail[kHop] = {};
  State() {
    Weights s;
    in1.load(s, 9, 16, 1, false); in2.load(s, 16, 16, 2, false);
    const int gaps[3] = {1, 2, 5};
    for (int i = 0; i < 3; i++) enc[i].load(s, gaps[i]);
    for (auto& d : dual) d.load(s);
    for (int i = 0; i < 3; i++) dec[i].load(s, gaps[2 - i]);
    out1.load(s, 16, 16, 2, false); out2.load(s, 16, 2, 1, true);
    for (int i = 0; i < kN; i++) window[i] = (float)std::sqrt(.5 - .5 * std::cos(2 * kPi * i / kN));
    // High sounds are heard in wider and wider bands.
    auto toErb = [](double hz) { return 21.4 * std::log10(.00437 * hz + 1); };
    const double lo = toErb(kLow / 512. * 16000), hi = toErb(8000);
    int bin[kHigh];
    for (int i = 0; i < kHigh; i++) bin[i] = (int)std::nearbyint((std::pow(10, (lo + (hi - lo) * i / (kHigh - 1)) / 21.4) - 1) / .00437 / 16000 * 512);
    double e[kHigh][kBins] = {};
    for (int f = bin[0]; f < bin[1]; f++) e[0][f] = (bin[1] - f + 1e-12) / (bin[1] - bin[0] + 1e-12);
    for (int i = 0; i < kHigh - 2; i++) {
      for (int f = bin[i]; f < bin[i + 1]; f++) e[i + 1][f] = (f - bin[i] + 1e-12) / (bin[i + 1] - bin[i] + 1e-12);
      for (int f = bin[i + 1]; f < bin[i + 2]; f++) e[i + 1][f] = (bin[i + 2] - f + 1e-12) / (bin[i + 2] - bin[i + 1] + 1e-12);
    }
    for (int f = bin[kHigh - 2]; f <= bin[kHigh - 1] && f < kBins; f++) e[kHigh - 1][f] = 1 - e[kHigh - 2][f];
    for (int i = 0; i < kHigh; i++) for (int f = kLow; f < kBins; f++) erb[i][f - kLow] = (float)std::fabs(e[i][f]);
  }
  void reset() { for (auto& t : enc) t.reset(); for (auto& t : dec) t.reset(); for (auto& d : dual) d.reset(); std::fill_n(past, kHop, 0.f); std::fill_n(tail, kHop, 0.f); }
};

VoiceNet::VoiceNet() : s_(new State) {}
VoiceNet::~VoiceNet() = default;
void VoiceNet::reset() { s_->reset(); }

void VoiceNet::run(const float* in, float* out) {
  State& s = *s_;
  std::complex<float> z[kN];
  for (int i = 0; i < kHop; i++) { z[i] = s.past[i] * s.window[i]; z[i + kHop] = in[i] * s.window[i + kHop]; }
  std::copy_n(in, kHop, s.past);
  fft(z, false);
  float bands[3][kBands];
  for (int c = 0; c < 3; c++) {
    float v[kBins];
    for (int f = 0; f < kBins; f++) v[f] = c == 0 ? std::sqrt(std::norm(z[f]) + 1e-12f) : c == 1 ? z[f].real() : z[f].imag();
    std::copy_n(v, kLow, bands[c]);
    for (int i = 0; i < kHigh; i++) { float t = 0; for (int f = 0; f < kBins - kLow; f++) t += s.erb[i][f] * v[f + kLow]; bands[c][kLow + i] = t; }
  }
  float x[9 * kBands], e0[16 * kLow], e[4][16 * kF], y[16 * kBands], t[16 * kBands];
  for (int c = 0; c < 3; c++) for (int k = 0; k < 3; k++) for (int f = 0; f < kBands; f++) { const int at = f + k - 1; x[(c * 3 + k) * kBands + f] = at < 0 || at >= kBands ? 0 : bands[c][at]; }
  s.in1.half(x, kBands, e0);
  s.in2.half(e0, kLow, e[0]);
  for (int i = 0; i < 3; i++) s.enc[i].run(e[i], e[i + 1]);
  std::copy_n(e[3], 16 * kF, y);
  for (auto& d : s.dual) d.run(y);
  for (int i = 0; i < 3; i++) { for (int j = 0; j < 16 * kF; j++) y[j] += e[3 - i][j]; s.dec[i].run(y, t); std::copy_n(t, 16 * kF, y); }
  for (int j = 0; j < 16 * kF; j++) y[j] += e[0][j];
  s.out1.twice(y, kF, t);
  for (int j = 0; j < 16 * kLow; j++) t[j] += e0[j];
  s.out2.twice(t, kLow, y);
  std::complex<float> m[kBins];
  for (int f = 0; f < kLow; f++) m[f] = {y[f], y[kBands + f]};
  for (int f = kLow; f < kBins; f++) { float a = 0, b = 0; for (int i = 0; i < kHigh; i++) { a += s.erb[i][f - kLow] * y[kLow + i]; b += s.erb[i][f - kLow] * y[kBands + kLow + i]; } m[f] = {a, b}; }
  for (int f = 0; f < kBins; f++) z[f] = {z[f].real() * m[f].real() - z[f].imag() * m[f].imag(), z[f].imag() * m[f].real() + z[f].real() * m[f].imag()};
  z[0] = z[0].real(); z[kN / 2] = z[kN / 2].real();
  for (int f = 1; f < kN / 2; f++) z[kN - f] = std::conj(z[f]);
  fft(z, true);
  for (int i = 0; i < kHop; i++) { out[i] = s.tail[i] + z[i].real() * s.window[i] / kN; s.tail[i] = z[i + kHop].real() * s.window[i + kHop] / kN; }
}

constexpr int kFine = 256, kWide = 12;
Resampler::Resampler(int from, int to) : step_((double)from / to), cut_(std::min(1., (double)to / from) * (from == to ? 1 : .95)), half_((int)std::ceil(kWide / std::min(1., (double)to / from))) {
  table_.resize((size_t)(half_ + 2) * kFine);
  for (size_t i = 0; i < table_.size(); i++) {
    const double x = (double)i / kFine, a = x / half_;
    table_[i] = a >= 1 ? 0 : (float)((x == 0 ? cut_ : std::sin(kPi * x * cut_) / (kPi * x)) * (.42 + .5 * std::cos(kPi * a) + .08 * std::cos(2 * kPi * a)));
  }
  reset();
}
void Resampler::reset() { keep_.assign(half_, 0.f); first_ = -half_; next_ = 0; }
void Resampler::push(const float* in, int n, std::vector<float>* out) {
  keep_.insert(keep_.end(), in, in + n);
  const int64_t end = first_ + (int64_t)keep_.size();
  for (;; next_++) {
    const double at = next_ * step_;
    const int64_t mid = (int64_t)at;
    if (mid + half_ >= end) break;
    float s = 0;
    for (int64_t i = mid - half_ + 1; i <= mid + half_; i++) {
      const double d = std::fabs(at - (double)i) * kFine; const int k = (int)d; const float p = (float)(d - k);
      s += keep_[(size_t)(i - first_)] * (table_[k] * (1 - p) + table_[k + 1] * p);
    }
    out->push_back(s);
  }
  const int64_t need = std::min<int64_t>((int64_t)(next_ * step_) - half_ + 1, end);
  if (need > first_) { keep_.erase(keep_.begin(), keep_.begin() + (size_t)(need - first_)); first_ = need; }
}

VoiceLift::VoiceLift(int rate) : rate_(rate), down_(rate, 16000), up_(16000, rate) {}
void VoiceLift::reset() {
  net_.reset(); down_.reset(); up_.reset(); low_.clear(); voice_.clear(); main_.clear();
  hops_ = shown_ = total_ = 0; talk_ = lift_ = share_ = speech_ = 0; slept_ = false;
}

void VoiceLift::hop(bool listen) {
  float v[VoiceNet::kHop] = {};
  if (listen) { if (slept_) net_.reset(); net_.run(low_.data(), v); }
  slept_ = !listen;
  if (hops_++ == 0) return;  // what lies before the beginning
  up_.push(v, VoiceNet::kHop, &voice_);
}

void VoiceLift::process(const int16_t* in, int frames, float strength, bool automatic, bool listen, std::vector<int16_t>* out) {
  main_.insert(main_.end(), in, in + (size_t)frames * 2);
  total_ += frames;
  std::vector<float> m(frames);
  for (int i = 0; i < frames; i++) m[i] = (in[i * 2] + in[i * 2 + 1]) / 65536.f;
  down_.push(m.data(), frames, &low_);
  while (low_.size() >= VoiceNet::kHop) { hop(listen); low_.erase(low_.begin(), low_.begin() + VoiceNet::kHop); }
  emit(strength, automatic, out);
}

void VoiceLift::finish(float strength, bool automatic, bool listen, std::vector<int16_t>* out) {
  const std::vector<int16_t> quiet(2048);
  const int64_t end = total_;
  const size_t before = out->size();
  const int64_t shown = shown_;
  while (shown_ < end) process(quiet.data(), 1024, strength, automatic, listen, out);
  out->resize(before + (size_t)(end - shown) * 2);
  reset();
}

void VoiceLift::emit(float strength, bool automatic, std::vector<int16_t>* out) {
  const size_t n = std::min(voice_.size(), main_.size() / 2);
  const float quick = 1 - std::exp(-1.f / (rate_ * .05f)), slow = 1 - std::exp(-1.f / (rate_ * .5f)), mean = 1 - std::exp(-1.f / (rate_ * .15f));
  for (size_t i = 0; i < n; i++) {
    const float l = main_[i * 2] / 32768.f, r = main_[i * 2 + 1] / 32768.f, v = voice_[i], m = (l + r) * .5f;
    speech_ += mean * (v * v - speech_);
    share_ += mean * (m * m - share_);
    // Somebody speaks when the voice is loud enough to be heard and more than a trace of the sound.
    const float part = speech_ / (share_ + 1e-9f);
    const float now = std::min(1.f, std::max(0.f, (part - .06f) / .14f)) * (speech_ > 3e-6f ? 1.f : 0.f);
    talk_ += (now > talk_ ? quick : slow) * (now - talk_);
    const float buried = std::min(1.f, std::max(0.f, (.75f - part) / .4f));
    const float want = std::max(strength, automatic ? .35f * buried : 0.f) * talk_;
    lift_ += quick * (want - lift_);
    const float rest = 1 - .35f * lift_, add = 1.0f * lift_ * v;
    for (float x : {l * rest + add, r * rest + add}) {
      const float a = std::fabs(x), y = a <= .8f ? a : .8f + .2f * std::tanh((a - .8f) / .2f);
      out->push_back((int16_t)std::lrint(std::min(32767.f, y * 32768.f) * (x < 0 ? -1 : 1)));
    }
  }
  shown_ += (int64_t)n;
  voice_.erase(voice_.begin(), voice_.begin() + n);
  main_.erase(main_.begin(), main_.begin() + n * 2);
}
}  // namespace aidx
