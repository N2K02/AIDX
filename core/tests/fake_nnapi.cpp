// Stand-in for Android's libneuralnetworks.so: checks call order and sizes, then runs the convolution.
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>
struct T { int32_t type; uint32_t n; const uint32_t* d; float scale; int32_t zero; };
struct Op { int32_t type; std::vector<uint32_t> d; float scale; int32_t zero; std::vector<uint8_t> v; };
struct M { std::vector<Op> op; std::vector<uint32_t> in, out; bool io = false, done = false; };
struct C { M* m; bool done = false; };
struct X { C* c; const uint8_t* i = nullptr; uint8_t* o = nullptr; };
static int dev[2];
static size_t bytes(const Op& o) { size_t n = o.type == 5 ? 1 : 4; for (auto d : o.d) n *= d; return n; }
extern "C" {
int ANeuralNetworks_getDeviceCount(uint32_t* n) { *n = 2; return 0; }
int ANeuralNetworks_getDevice(uint32_t i, void** d) { *d = &dev[i]; return 0; }
int ANeuralNetworksDevice_getName(const void* d, const char** s) { *s = d == &dev[1] ? "fake-npu" : "cpu"; return 0; }
int ANeuralNetworksDevice_getType(const void* d, int32_t* t) { *t = d == &dev[1] ? 4 : 2; return 0; }
int ANeuralNetworksModel_create(void** m) { *m = new M; return 0; }
void ANeuralNetworksModel_free(void* m) { delete (M*)m; }
int ANeuralNetworksModel_addOperand(void* m, const T* t) { ((M*)m)->op.push_back({t->type, {t->d, t->d + t->n}, t->scale, t->zero, {}}); return 0; }
int ANeuralNetworksModel_setOperandValue(void* m, int32_t i, const void* v, size_t n) {
  Op& o = ((M*)m)->op.at(i);
  if (bytes(o) != n) return 4;
  o.v.assign((const uint8_t*)v, (const uint8_t*)v + n); return 0;
}
int ANeuralNetworksModel_addOperation(void* m, int32_t t, uint32_t n, const uint32_t* i, uint32_t k, const uint32_t* o) {
  if (t != 3 || n != 7 || k != 1) return 4;
  ((M*)m)->in.assign(i, i + n); ((M*)m)->out.assign(o, o + 1); return 0;
}
int ANeuralNetworksModel_identifyInputsAndOutputs(void* m, uint32_t n, const uint32_t*, uint32_t k, const uint32_t*) { ((M*)m)->io = n == 1 && k == 1; return 0; }
int ANeuralNetworksModel_finish(void* p) {
  M* m = (M*)p;
  if (!m->io || m->op.size() != 8) return 4;
  for (int i = 1; i < 7; i++) if (m->op[i].v.empty()) return 4;
  const Op &a = m->op[0], &w = m->op[1], &b = m->op[2], &o = m->op[7];
  if (std::fabs(b.scale - a.scale * w.scale) > 1e-9 || b.zero || o.scale <= a.scale * w.scale || a.d != o.d) return 4;
  m->done = true; return 0;
}
int ANeuralNetworksModel_getSupportedOperationsForDevices(const void* m, const void* const* d, uint32_t n, bool* ok) { *ok = n == 1 && d[0] == &dev[1] && ((M*)m)->done && ((M*)m)->op[0].d[2] != 7; return 0; }
int ANeuralNetworksCompilation_createForDevices(void* m, const void* const*, uint32_t, void** c) { *c = new C{(M*)m}; return 0; }
int ANeuralNetworksCompilation_setPreference(void*, int32_t) { return 0; }
int ANeuralNetworksCompilation_finish(void* c) { ((C*)c)->done = true; return 0; }
void ANeuralNetworksCompilation_free(void* c) { delete (C*)c; }
int ANeuralNetworksExecution_create(void* c, void** e) { if (!((C*)c)->done) return 4; *e = new X{(C*)c}; return 0; }
int ANeuralNetworksExecution_setInput(void* e, int32_t, const T*, const void* b, size_t n) { ((X*)e)->i = (const uint8_t*)b; return n == bytes(((X*)e)->c->m->op[0]) ? 0 : 4; }
int ANeuralNetworksExecution_setOutput(void* e, int32_t, const T*, void* b, size_t n) { ((X*)e)->o = (uint8_t*)b; return n == bytes(((X*)e)->c->m->op[7]) ? 0 : 4; }
int ANeuralNetworksExecution_compute(void* e) {
  X* x = (X*)e; const auto& op = x->c->m->op; const Op &a = op[0], &w = op[1], &o = op[7];
  int H = a.d[1], W = a.d[2];
  for (int y = 0; y < H; y++) for (int c = 0; c < W; c++) {
    int s = 0;
    for (int k = 0; k < 9; k++) { int j = y + k / 3 - 1, i = c + k % 3 - 1; if (j >= 0 && i >= 0 && j < H && i < W) s += (w.v[k] - w.zero) * (x->i[j * W + i] - a.zero); }
    int v = (int)std::floor(s * (a.scale * w.scale / o.scale) + .5f) + o.zero;
    x->o[y * W + c] = v < 0 ? 0 : v > 255 ? 255 : v;
  }
  return 0;
}
void ANeuralNetworksExecution_free(void* e) { delete (X*)e; }
}
