#include "npu.h"
#include <dlfcn.h>
#include <chrono>
#include <cmath>
#include <cstring>
#include "clean_model.h"
#include "upscale_model.h"

namespace aidx {
namespace {

// Minimal NNAPI declarations (stable C ABI, API 29+). Loaded at run time, so the app still starts
// on a phone or a future Android version without it.
struct OperandType { int32_t type; uint32_t dimCount; const uint32_t* dims; float scale; int32_t zero; };
enum { kInt32 = 1, kTensorInt32 = 4, kTensorQuant8 = 5, kConv2d = 3, kDepthToSpace = 5, kRelu = 1, kAccelerator = 4, kSustainedSpeed = 2 };

struct Api {
  int (*deviceCount)(uint32_t*) = nullptr;
  int (*device)(uint32_t, void**) = nullptr;
  int (*deviceName)(const void*, const char**) = nullptr;
  int (*deviceType)(const void*, int32_t*) = nullptr;
  int (*modelCreate)(void**) = nullptr;
  void (*modelFree)(void*) = nullptr;
  int (*addOperand)(void*, const OperandType*) = nullptr;
  int (*setValue)(void*, int32_t, const void*, size_t) = nullptr;
  int (*addOperation)(void*, int32_t, uint32_t, const uint32_t*, uint32_t, const uint32_t*) = nullptr;
  int (*setIo)(void*, uint32_t, const uint32_t*, uint32_t, const uint32_t*) = nullptr;
  int (*modelFinish)(void*) = nullptr;
  int (*supported)(const void*, const void* const*, uint32_t, bool*) = nullptr;
  int (*compCreate)(void*, const void* const*, uint32_t, void**) = nullptr;
  int (*compPrefer)(void*, int32_t) = nullptr;
  int (*compFinish)(void*) = nullptr;
  void (*compFree)(void*) = nullptr;
  int (*execCreate)(void*, void**) = nullptr;
  int (*execInput)(void*, int32_t, const OperandType*, const void*, size_t) = nullptr;
  int (*execOutput)(void*, int32_t, const OperandType*, void*, size_t) = nullptr;
  int (*execCompute)(void*) = nullptr;
  void (*execFree)(void*) = nullptr;
  bool ok = false;
  Api() {
    void* lib = dlopen("libneuralnetworks.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) return;
    ok = true;
    auto get = [&](auto& f, const char* n) { f = reinterpret_cast<std::decay_t<decltype(f)>>(dlsym(lib, n)); ok &= f != nullptr; };
    get(deviceCount, "ANeuralNetworks_getDeviceCount");
    get(device, "ANeuralNetworks_getDevice");
    get(deviceName, "ANeuralNetworksDevice_getName");
    get(deviceType, "ANeuralNetworksDevice_getType");
    get(modelCreate, "ANeuralNetworksModel_create");
    get(modelFree, "ANeuralNetworksModel_free");
    get(addOperand, "ANeuralNetworksModel_addOperand");
    get(setValue, "ANeuralNetworksModel_setOperandValue");
    get(addOperation, "ANeuralNetworksModel_addOperation");
    get(setIo, "ANeuralNetworksModel_identifyInputsAndOutputs");
    get(modelFinish, "ANeuralNetworksModel_finish");
    get(supported, "ANeuralNetworksModel_getSupportedOperationsForDevices");
    get(compCreate, "ANeuralNetworksCompilation_createForDevices");
    get(compPrefer, "ANeuralNetworksCompilation_setPreference");
    get(compFinish, "ANeuralNetworksCompilation_finish");
    get(compFree, "ANeuralNetworksCompilation_free");
    get(execCreate, "ANeuralNetworksExecution_create");
    get(execInput, "ANeuralNetworksExecution_setInput");
    get(execOutput, "ANeuralNetworksExecution_setOutput");
    get(execCompute, "ANeuralNetworksExecution_compute");
    get(execFree, "ANeuralNetworksExecution_free");
  }
};
const Api& api() { static const Api a; return a; }

void* accelerator(std::string* name) {
  const Api& a = api();
  uint32_t n = 0;
  if (!a.ok || a.deviceCount(&n)) return nullptr;
  for (uint32_t i = 0; i < n; i++) {
    void* d = nullptr;
    int32_t type = 0;
    const char* s = nullptr;
    if (a.device(i, &d) || a.deviceType(d, &type) || type != kAccelerator || a.deviceName(d, &s)) continue;
    if (name) *name = s;
    return d;
  }
  return nullptr;
}

}  // namespace

void restoreBorder(const uint8_t* src, int stride, int w, int h, uint8_t* out) {
  memcpy(out, src, w);
  memcpy(out + (size_t)(h - 1) * w, src + (size_t)(h - 1) * stride, w);
  for (int y = 1; y < h - 1; y++) {
    out[(size_t)y * w] = src[(size_t)y * stride];
    out[(size_t)y * w + w - 1] = src[(size_t)y * stride + w - 1];
  }
}

void sharpenCpu(const uint8_t* src, int stride, int w, int h, uint8_t* out) {
  for (int y = 1; y < h - 1; y++) for (int x = 1; x < w - 1; x++) {
    int s = 0;
    for (int k = 0; k < 9; k++) s += (kSharpen[k] - 128) * src[(size_t)(y + k / 3 - 1) * stride + x + k % 3 - 1];
    int v = (s + kKernelScale / 2) >> 5;
    out[(size_t)y * w + x] = v < 0 ? 0 : v > 255 ? 255 : v;
  }
  restoreBorder(src, stride, w, h, out);
}

std::string Npu::find() {
  std::string n;
  return accelerator(&n) ? n : std::string();
}

namespace {
// Collects operands and operations in the order NNAPI wants them.
struct Builder {
  const Api& a; void* m; int e = 0; uint32_t next = 0;
  uint32_t operand(int32_t type, std::vector<uint32_t> d, float scale, int32_t zero) {
    const OperandType t{type, (uint32_t)d.size(), d.empty() ? nullptr : d.data(), scale, zero};
    e |= a.addOperand(m, &t);
    return next++;
  }
  uint32_t number(int32_t v) { const uint32_t i = operand(kInt32, {}, 0, 0); e |= a.setValue(m, i, &v, 4); return i; }
  uint32_t image(int w, int h, int c, float scale, int zero) { return operand(kTensorQuant8, {1, (uint32_t)h, (uint32_t)w, (uint32_t)c}, scale, zero); }
  void conv(uint32_t in, uint32_t out, const Layer& l, bool relu) {
    const uint32_t w = operand(kTensorQuant8, {(uint32_t)l.out, 3, 3, (uint32_t)l.in}, l.weightScale, 128), b = operand(kTensorInt32, {(uint32_t)l.out}, l.weightScale * l.inScale, 0);
    e |= a.setValue(m, w, l.weights, (size_t)l.out * 9 * l.in) | a.setValue(m, b, l.bias, (size_t)l.out * 4);
    const uint32_t i[7] = {in, w, b, number(1), number(1), number(1), number(relu ? kRelu : 0)};
    e |= a.addOperation(m, kConv2d, 7, i, 1, &out);
  }
  // Halves the size. One pixel of padding on every side, as in the training; Android's own choice would shift it.
  void half(uint32_t in, uint32_t out, const Layer& l, bool relu) {
    const uint32_t w = operand(kTensorQuant8, {(uint32_t)l.out, 3, 3, (uint32_t)l.in}, l.weightScale, 128), b = operand(kTensorInt32, {(uint32_t)l.out}, l.weightScale * l.inScale, 0);
    e |= a.setValue(m, w, l.weights, (size_t)l.out * 9 * l.in) | a.setValue(m, b, l.bias, (size_t)l.out * 4);
    const uint32_t i[10] = {in, w, b, number(1), number(1), number(1), number(1), number(2), number(2), number(relu ? kRelu : 0)};
    e |= a.addOperation(m, kConv2d, 10, i, 1, &out);
  }
};
const int32_t kNoBias[1] = {0};
const Layer kSharpenLayer = {1, 1, kSharpen, kNoBias, 1.0f / kKernelScale, 1.0f, 1.0f};
}  // namespace

std::unique_ptr<Npu> Npu::open(int w, int h, Kind kind, std::string* why) {
  const Api& a = api();
  void* dev = accelerator(nullptr);
  if (!dev) { *why = "no neural processor reported by Android"; return nullptr; }
  if (w < 16 || h < 16 || (kind == kJudgePicture && (w % 16 || h % 16))) { *why = "picture too small"; return nullptr; }
  std::unique_ptr<Npu> n(new Npu);
  n->w_ = w; n->h_ = h; n->kind_ = kind;
  if (a.modelCreate(&n->model_)) { *why = "could not create the network"; return nullptr; }
  void* m = n->model_;
  Builder g{a, m};
  uint32_t in, out, steps = 1;
  if (kind == kSharpenPicture) {
    in = g.image(w, h, 1, 1.0f, 0); out = g.image(w, h, 1, 1.0f, 0);
    g.conv(in, out, kSharpenLayer, false);
  } else if (kind == kJudgePicture) {
    out = in = g.image(w, h, 1, kClean[0].inScale, 0);
    for (int k = 0; k < 4; k++) { const uint32_t y = g.image(w >> (k + 1), h >> (k + 1), kClean[k].out, kClean[k].outScale, k == 3 ? 64 : 0); g.half(out, y, kClean[k], k < 3); out = y; }
    steps = 4;
  } else {
    uint32_t x = in = g.image(w, h, 1, kUpscale[0].inScale, 0);
    for (int k = 0; k < 4; k++) { const uint32_t y = g.image(w, h, kUpscale[k].out, kUpscale[k].outScale, k == 3 ? 128 : 0); g.conv(x, y, kUpscale[k], k < 3); x = y; }
    out = g.image(w * 2, h * 2, 1, kUpscale[3].outScale, 128);
    const uint32_t i[2] = {x, g.number(2)};
    g.e |= a.addOperation(m, kDepthToSpace, 2, i, 1, &out);
    steps = 5;
  }
  const int e = g.e | a.setIo(m, 1, &in, 1, &out) | a.modelFinish(m);
  if (e) { *why = "Android rejected the network"; return nullptr; }
  const void* devs[1] = {dev};
  bool can[5] = {};
  if (a.supported(m, devs, 1, can)) { *why = "the NPU did not answer"; return nullptr; }
  for (uint32_t i = 0; i < steps; i++) if (!can[i]) { *why = "the NPU does not accept this picture size"; return nullptr; }
  // createForDevices with one device never falls back to the CPU silently.
  if (a.compCreate(m, devs, 1, &n->comp_) || a.compPrefer(n->comp_, kSustainedSpeed) || a.compFinish(n->comp_)) {
    *why = "the NPU could not compile the filter";
    return nullptr;
  }
  n->in_.resize((size_t)w * h);
  return n;
}

Npu::~Npu() {
  if (comp_) api().compFree(comp_);
  if (model_) api().modelFree(model_);
}

bool Npu::run(const uint8_t* src, int stride, uint8_t* out) {
  const Api& a = api();
  if (kind_ == kJudgePicture) fine(src, stride, w_, h_, in_.data());
  else for (int y = 0; y < h_; y++) memcpy(&in_[(size_t)y * w_], src + (size_t)y * stride, w_);
  void* e = nullptr;
  if (a.execCreate(comp_, &e)) return false;
  bool ok = !a.execInput(e, 0, nullptr, in_.data(), in_.size()) && !a.execOutput(e, 0, nullptr, out, outSize()) && !a.execCompute(e);
  a.execFree(e);
  if (!ok || kind_ == kJudgePicture) return ok;
  if (kind_ == kSharpenPicture) { restoreBorder(src, stride, w_, h_, out); return true; }
  // The network sees black beyond the edge, so its opinion there does not count.
  const int W = w_ * 2, H = h_ * 2, r = 8;
  memset(out, 128, (size_t)W * r); memset(out + (size_t)W * (H - r), 128, (size_t)W * r);
  for (int y = r; y < H - r; y++) { memset(out + (size_t)y * W, 128, r); memset(out + (size_t)y * W + W - r, 128, r); }
  return ok;
}

void fine(const uint8_t* src, int stride, int w, int h, uint8_t* out) {
  for (int y = 0; y < h; y++) {
    const uint8_t *r = src + (size_t)y * stride, *a = y ? r - stride : r, *b = y < h - 1 ? r + stride : r;
    for (int x = 0; x < w; x++) {
      const int l = x ? x - 1 : x, n = x < w - 1 ? x + 1 : x;
      const int d = (9 * r[x] - (a[l] + a[x] + a[n] + r[l] + r[x] + r[n] + b[l] + b[x] + b[n])) * 8;
      const int v = (d >= 0 ? d / 9 : -((-d + 8) / 9)) + 128;  // rounds down, also below zero
      out[(size_t)y * w + x] = v < 0 ? 0 : v > 255 ? 255 : v;
    }
  }
}

void judgeCpu(const uint8_t* in, int w, int h, uint8_t* out) {
  std::vector<uint8_t> x(in, in + (size_t)w * h), y;
  for (int k = 0; k < 4; k++) {
    const Layer& l = kClean[k];
    const int W = w / 2, H = h / 2;
    const double f = (double)l.weightScale * l.inScale / l.outScale;
    y.assign((size_t)W * H * l.out, 0);
    for (int r = 0; r < H; r++) for (int c = 0; c < W; c++) for (int o = 0; o < l.out; o++) {
      int t = l.bias[o];
      for (int q = 0; q < 9; q++) {
        const int j = r * 2 + q / 3 - 1, i = c * 2 + q % 3 - 1;
        if (j < 0 || i < 0 || j >= h || i >= w) continue;
        const uint8_t *g = l.weights + (o * 9 + q) * l.in, *s = &x[((size_t)j * w + i) * l.in];
        for (int z = 0; z < l.in; z++) t += (g[z] - 128) * s[z];
      }
      const int v = (int)std::floor(t * f + .5) + (k == 3 ? 64 : 0);
      y[((size_t)r * W + c) * l.out + o] = v < 0 ? 0 : v > 255 ? 255 : v;
    }
    x.swap(y); w = W; h = H;
  }
  std::copy(x.begin(), x.end(), out);
}

float verdict(const uint8_t* out, size_t n) {
  double s = 0;
  for (size_t i = 0; i < n; i++) s += out[i];
  const float v = n ? (float)(s / n - 64) / 128 : 0;
  return v < 0 ? 0 : v > 1 ? 1 : v;
}

namespace {
float sinceMs(std::chrono::steady_clock::time_point t) { return std::chrono::duration<float, std::milli>(std::chrono::steady_clock::now() - t).count(); }
}

void Upscaler::test(const uint8_t* light, int stride, int w, int h) {
  if (!job_ || job_->w != w || job_->h != h) {
    const int before = tests();
    job_ = std::make_shared<Job>();
    job_->w = w; job_->h = h; job_->tests = before;
  }
  if (job_->state == 1 || job_->state == 3) return;
  std::vector<uint8_t> copy((size_t)w * h);
  for (int y = 0; y < h; y++) memcpy(&copy[(size_t)y * w], light + (size_t)y * stride, w);
  job_->state = 1;
  std::thread([job = job_, copy = std::move(copy), w, h] {
    std::string why;
    if (!job->npu) job->npu = Npu::open(w, h, Npu::kUpscalePicture, &why);
    if (!job->npu) { job->state = 3; return; }
    std::vector<uint8_t> out(job->npu->outSize());
    float sum = 0;
    for (int i = 0; i < 4; i++) {
      const auto t = std::chrono::steady_clock::now();
      if (!job->npu->run(copy.data(), w, out.data())) { job->state = 3; return; }
      if (i) sum += sinceMs(t);  // the first one wakes the NPU up
    }
    job->ms = sum / 3;
    job->tests++;
    job->state = 2;
  }).detach();
}

bool Upscaler::run(const uint8_t* light, int stride, int w, int h, uint8_t* detail) {
  if (!job_ || job_->state != 2 || job_->w != w || job_->h != h) return false;
  const auto t = std::chrono::steady_clock::now();
  if (!job_->npu->run(light, stride, detail)) { job_->state = 3; return false; }
  job_->ms = job_->ms * .9f + sinceMs(t) * .1f;
  return true;
}

Judge::~Judge() {
  { std::lock_guard<std::mutex> l(m_); stop_ = true; }
  cv_.notify_all();
  if (thread_.joinable()) thread_.join();
}

void Judge::submit(const std::vector<uint8_t>& piece, int size) {
  if (size < 16 || size % 16 || piece.size() != (size_t)size * size) return;
  std::lock_guard<std::mutex> l(m_);
  if (busy_) return;
  piece_ = piece; size_ = size; busy_ = true;
  if (!thread_.joinable()) thread_ = std::thread(&Judge::work, this);
  cv_.notify_all();
}

void Judge::work() {
  std::unique_ptr<Npu> npu;
  int tried = 0;
  std::vector<uint8_t> answer;
  for (;;) {
    std::unique_lock<std::mutex> l(m_);
    cv_.wait(l, [&] { return busy_ || stop_; });
    if (stop_) return;
    l.unlock();
    const int n = size_;
    if (tried != n) { std::string why; npu = Npu::open(n, n, Npu::kJudgePicture, &why); tried = n; }
    answer.resize((size_t)(n / 16) * (n / 16));
    const auto t = std::chrono::steady_clock::now();
    if (npu && !npu->run(piece_.data(), n, answer.data())) npu.reset();
    if (!npu) {
      std::vector<uint8_t> f((size_t)n * n);
      fine(piece_.data(), n, n, n, f.data());
      judgeCpu(f.data(), n, n, answer.data());
    }
    ms_ = std::chrono::duration<float, std::milli>(std::chrono::steady_clock::now() - t).count();
    npu_ = npu != nullptr;
    const float v = verdict(answer.data(), answer.size()), before = strength_;
    strength_ = before < 0 ? v : before * .8f + v * .2f;  // one piece says little, many say what the file is like
    count_++;
    l.lock();
    busy_ = false;
  }
}

}  // namespace aidx
