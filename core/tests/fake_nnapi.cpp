// Stand-in for Android's libneuralnetworks.so: checks call order, sizes and scales, then runs the network.
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>
struct T { int32_t type; uint32_t n; const uint32_t* d; float scale; int32_t zero; };
struct Operand { int32_t type; std::vector<uint32_t> d; float scale; int32_t zero; std::vector<uint8_t> v; bool constant = false; };
struct Step { int32_t type; std::vector<uint32_t> in; uint32_t out; };
struct M { std::vector<Operand> op; std::vector<Step> steps; uint32_t in = 0, out = 0; bool io = false, done = false; };
struct C { M* m; bool done = false; };
struct X { C* c; const uint8_t* i = nullptr; uint8_t* o = nullptr; };
static int dev[2];
static size_t bytes(const Operand& o) { size_t n = o.type == 5 ? 1 : 4; for (auto d : o.d) n *= d; return n; }
static int number(const Operand& o) { int32_t v; memcpy(&v, o.v.data(), 4); return v; }
static uint8_t clamp(double v) { return v < 0 ? 0 : v > 255 ? 255 : (uint8_t)v; }
extern "C" {
int ANeuralNetworks_getDeviceCount(uint32_t* n) { *n = 2; return 0; }
int ANeuralNetworks_getDevice(uint32_t i, void** d) { *d = &dev[i]; return 0; }
int ANeuralNetworksDevice_getName(const void* d, const char** s) { *s = d == &dev[1] ? "fake-npu" : "cpu"; return 0; }
int ANeuralNetworksDevice_getType(const void* d, int32_t* t) { *t = d == &dev[1] ? 4 : 2; return 0; }
int ANeuralNetworksModel_create(void** m) { *m = new M; return 0; }
void ANeuralNetworksModel_free(void* m) { delete (M*)m; }
int ANeuralNetworksModel_addOperand(void* m, const T* t) { ((M*)m)->op.push_back({t->type, {t->d, t->d + t->n}, t->scale, t->zero, {}}); return 0; }
int ANeuralNetworksModel_setOperandValue(void* m, int32_t i, const void* v, size_t n) {
  Operand& o = ((M*)m)->op.at(i);
  if (bytes(o) != n) return 4;
  o.v.assign((const uint8_t*)v, (const uint8_t*)v + n); o.constant = true; return 0;
}
int ANeuralNetworksModel_addOperation(void* m, int32_t t, uint32_t n, const uint32_t* i, uint32_t k, const uint32_t* o) {
  if (k != 1 || !((t == 3 && (n == 7 || n == 10)) || (t == 5 && n == 2))) return 4;
  ((M*)m)->steps.push_back({t, {i, i + n}, *o}); return 0;
}
int ANeuralNetworksModel_identifyInputsAndOutputs(void* m, uint32_t n, const uint32_t* i, uint32_t k, const uint32_t* o) { M& q = *(M*)m; q.io = n == 1 && k == 1; q.in = *i; q.out = *o; return 0; }
int ANeuralNetworksModel_finish(void* p) {
  M* m = (M*)p;
  if (!m->io || m->steps.empty()) return 4;
  for (auto& s : m->steps) {
    for (size_t i = 1; i < s.in.size(); i++) if (!m->op.at(s.in[i]).constant) return 4;
    const Operand &a = m->op.at(s.in[0]), &o = m->op.at(s.out);
    if (s.type == 3) {
      const Operand &w = m->op.at(s.in[1]), &b = m->op.at(s.in[2]);
      if (std::fabs(b.scale - a.scale * w.scale) > 1e-6 * b.scale || b.zero || o.scale <= a.scale * w.scale) return 4;
      if (w.d[3] != a.d[3] || w.d[0] != o.d[3] || b.d[0] != w.d[0]) return 4;
      if (s.in.size() == 10) {
        for (int i = 3; i < 7; i++) if (number(m->op.at(s.in[i])) != 1) return 4;
        const uint32_t step = number(m->op.at(s.in[7]));
        if (!step || step != (uint32_t)number(m->op.at(s.in[8])) || o.d[1] != (a.d[1] - 1) / step + 1 || o.d[2] != (a.d[2] - 1) / step + 1) return 4;
      } else if (a.d[1] != o.d[1] || a.d[2] != o.d[2] || number(m->op.at(s.in[3])) != 1) return 4;
    } else if (a.d[3] != 4 || o.d[1] != a.d[1] * 2 || o.d[2] != a.d[2] * 2 || o.d[3] != 1 || a.scale != o.scale || a.zero != o.zero) return 4;
  }
  m->done = true; return 0;
}
int ANeuralNetworksModel_getSupportedOperationsForDevices(const void* p, const void* const* d, uint32_t n, bool* ok) {
  const M* m = (const M*)p;
  for (size_t i = 0; i < m->steps.size(); i++) ok[i] = n == 1 && d[0] == &dev[1] && m->done && m->op[m->in].d[2] != 17;
  return 0;
}
int ANeuralNetworksCompilation_createForDevices(void* m, const void* const*, uint32_t, void** c) { *c = new C{(M*)m}; return 0; }
int ANeuralNetworksCompilation_setPreference(void*, int32_t) { return 0; }
int ANeuralNetworksCompilation_finish(void* c) { ((C*)c)->done = true; return 0; }
void ANeuralNetworksCompilation_free(void* c) { delete (C*)c; }
int ANeuralNetworksExecution_create(void* c, void** e) { if (!((C*)c)->done) return 4; *e = new X{(C*)c}; return 0; }
int ANeuralNetworksExecution_setInput(void* e, int32_t, const T*, const void* b, size_t n) { X* x = (X*)e; x->i = (const uint8_t*)b; return n == bytes(x->c->m->op[x->c->m->in]) ? 0 : 4; }
int ANeuralNetworksExecution_setOutput(void* e, int32_t, const T*, void* b, size_t n) { X* x = (X*)e; x->o = (uint8_t*)b; return n == bytes(x->c->m->op[x->c->m->out]) ? 0 : 4; }
int ANeuralNetworksExecution_compute(void* e) {
  X* x = (X*)e; auto& op = x->c->m->op;
  op[x->c->m->in].v.assign(x->i, x->i + bytes(op[x->c->m->in]));
  for (auto& s : x->c->m->steps) {
    const Operand& a = op[s.in[0]]; Operand& o = op[s.out];
    o.v.assign(bytes(o), 0);
    const int H = a.d[1], W = a.d[2], I = a.d[3], O = o.d[3];
    if (s.type == 5) { for (int y = 0; y < H * 2; y++) for (int c = 0; c < W * 2; c++) o.v[y * W * 2 + c] = a.v[(y / 2 * W + c / 2) * 4 + (y & 1) * 2 + (c & 1)]; continue; }
    const Operand &w = op[s.in[1]], &b = op[s.in[2]];
    const bool relu = number(op[s.in.back()]) == 1;
    const int step = s.in.size() == 10 ? number(op[s.in[7]]) : 1, h = o.d[1], w2 = o.d[2];
    const double f = (double)a.scale * w.scale / o.scale;
    for (int y = 0; y < h; y++) for (int c = 0; c < w2; c++) for (int k = 0; k < O; k++) {
      int32_t t; memcpy(&t, &b.v[k * 4], 4);
      for (int q = 0; q < 9; q++) { const int j = y * step + q / 3 - 1, i = c * step + q % 3 - 1; if (j >= 0 && i >= 0 && j < H && i < W) for (int z = 0; z < I; z++) t += (w.v[(k * 9 + q) * I + z] - w.zero) * (a.v[(j * W + i) * I + z] - a.zero); }
      const uint8_t v = clamp(std::floor(t * f + .5) + o.zero);
      o.v[(y * w2 + c) * O + k] = relu && v < o.zero ? o.zero : v;
    }
  }
  memcpy(x->o, op[x->c->m->out].v.data(), bytes(op[x->c->m->out])); return 0;
}
void ANeuralNetworksExecution_free(void* e) { delete (X*)e; }
}
