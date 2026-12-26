#include "npu.h"
#include <dlfcn.h>
#include <cstring>

namespace aidx {
namespace {

// Minimal NNAPI declarations (stable C ABI, API 29+). Loaded at run time, so the app still starts
// on a phone or a future Android version without it.
struct OperandType { int32_t type; uint32_t dimCount; const uint32_t* dims; float scale; int32_t zero; };
enum { kInt32 = 1, kTensorInt32 = 4, kTensorQuant8 = 5, kConv2d = 3, kAccelerator = 4, kSustainedSpeed = 2 };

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

std::unique_ptr<Npu> Npu::open(int w, int h, std::string* why) {
  const Api& a = api();
  void* dev = accelerator(nullptr);
  if (!dev) { *why = "no neural processor reported by Android"; return nullptr; }
  if (w < 3 || h < 3) { *why = "picture too small"; return nullptr; }
  std::unique_ptr<Npu> n(new Npu);
  n->w_ = w; n->h_ = h;
  if (a.modelCreate(&n->model_)) { *why = "could not create the network"; return nullptr; }
  void* m = n->model_;
  const uint32_t image[4] = {1, (uint32_t)h, (uint32_t)w, 1}, filter[4] = {1, 3, 3, 1}, one[1] = {1};
  const OperandType pixels{kTensorQuant8, 4, image, 1.0f, 0}, weights{kTensorQuant8, 4, filter, 1.0f / kKernelScale, 128},
      bias{kTensorInt32, 1, one, 1.0f / kKernelScale, 0}, scalar{kInt32, 0, nullptr, 0, 0};
  static const int32_t zero = 0, same = 1, stride = 1, none = 0;
  // Operands: 0 input, 1 weights, 2 bias, 3 padding, 4-5 strides, 6 activation, 7 output
  int e = a.addOperand(m, &pixels) | a.addOperand(m, &weights) | a.addOperand(m, &bias);
  for (int i = 0; i < 4; i++) e |= a.addOperand(m, &scalar);
  e |= a.addOperand(m, &pixels);
  e |= a.setValue(m, 1, kSharpen, 9) | a.setValue(m, 2, &zero, 4) | a.setValue(m, 3, &same, 4) | a.setValue(m, 4, &stride, 4) |
       a.setValue(m, 5, &stride, 4) | a.setValue(m, 6, &none, 4);
  const uint32_t in[7] = {0, 1, 2, 3, 4, 5, 6}, out[1] = {7};
  e |= a.addOperation(m, kConv2d, 7, in, 1, out) | a.setIo(m, 1, in, 1, out) | a.modelFinish(m);
  if (e) { *why = "Android rejected the network"; return nullptr; }
  const void* devs[1] = {dev};
  bool can = false;
  if (a.supported(m, devs, 1, &can) || !can) { *why = "the NPU does not accept this picture size"; return nullptr; }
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
  for (int y = 0; y < h_; y++) memcpy(&in_[(size_t)y * w_], src + (size_t)y * stride, w_);
  void* e = nullptr;
  if (a.execCreate(comp_, &e)) return false;
  bool ok = !a.execInput(e, 0, nullptr, in_.data(), in_.size()) && !a.execOutput(e, 0, nullptr, out, in_.size()) && !a.execCompute(e);
  a.execFree(e);
  if (ok) restoreBorder(src, stride, w_, h_, out);
  return ok;
}

}  // namespace aidx
