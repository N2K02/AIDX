// Shared by both H.264 decoders: errors, parameter sets and code tables. Included inside a namespace.
struct Bad { const char* why; };          // damaged data: conceal and carry on
struct Unsupported { const char* why; };  // outside coverage: hand over to another decoder
struct Extended {};                       // covered, but by the decoder for special formats

struct Sps {
  int profile = 0, level = 0, frameNumBits = 4, pocType = 0, pocLsbBits = 4;
  bool deltaPicZero = false, gaps = false, frameOnly = true, direct8 = false;
  int offNonRef = 0, offTopBottom = 0;
  std::vector<int> offRef;
  int refs = 0, mbW = 0, mbH = 0, crop[4] = {}, reorder = -1, matrix = 0, colorspace = 0;
  int depth = 8, cf = 1, sx = 1, sy = 1; bool mono = false, mbaff = false, lossless = false;  // cf: colour format as numbered by the standard
  bool fullRange = false;
  uint8_t s4[6][16], s8[6][64];
};
struct Pps {
  int sps = 0, refs[2] = {1, 1}, bipred = 0, qp = 26, cqp[2] = {};
  bool cabac = false, picOrder = false, weighted = false, deblockCtl = false, constrainedIntra = false, redundant = false, t8 = false;
  int32_t l4[6][64][16], l8[6][64][64];  // level scale << (qp / 6), raster order; qp counts from the lowest of the bit depth
};

// ---- CAVLC lookup tables, built once from the length/bits form.
struct Vlc {
  int bits = 0;
  std::vector<int16_t> t;  // value << 5 | length
  void build(const uint8_t* len, const uint8_t* code, int n) {
    for (int i = 0; i < n; i++) bits = std::max<int>(bits, len[i]);
    t.assign(1 << bits, 0);
    for (int i = 0; i < n; i++) if (len[i])
      for (int k = 0; k < 1 << (bits - len[i]); k++) t[(code[i] << (bits - len[i])) + k] = i << 5 | len[i];
  }
  int read(Bits& b) const {
    int v = t[b.peek(bits)];
    if (!v) throw Bad{"invalid VLC code"};
    b.skip(v & 31);
    return v >> 5;
  }
};
struct Vlcs {
  Vlc tok[4], tokDc, tokDc2, tz[15], tzDc[3], tzDc2[7], run[7];
  Vlcs() {
    for (int i = 0; i < 4; i++) tok[i].build(kTokLen[i], kTokBits[i], 68);
    tokDc.build(kTokDcLen, kTokDcBits, 20);
    // Averages of 4:2:2 colour: eight instead of four.
    static const uint8_t tl[36] = {1,0,0,0, 7,2,0,0, 7,7,3,0, 9,7,7,5, 9,9,7,6, 10,10,9,7, 11,11,10,7, 12,12,11,10, 13,12,12,11};
    static const uint8_t tb[36] = {1,0,0,0, 15,1,0,0, 14,13,1,0, 7,12,11,1, 6,5,10,1, 7,6,4,9, 7,6,5,8, 7,6,5,4, 7,5,4,4};
    static const uint8_t zl[7][8] = {{1,3,3,4,4,4,5,5},{3,2,3,3,3,3,3},{3,3,2,2,3,3},{3,2,2,2,3},{2,2,2,2},{2,2,1},{1,1}};
    static const uint8_t zb[7][8] = {{1,2,3,2,3,1,1,0},{0,1,1,4,5,6,7},{0,1,1,2,6,7},{6,0,1,2,7},{0,1,2,3},{0,1,1},{0,1}};
    tokDc2.build(tl, tb, 36);
    for (int i = 0; i < 7; i++) tzDc2[i].build(zl[i], zb[i], 8);
    for (int i = 0; i < 15; i++) tz[i].build(kTzLen[i], kTzBits[i], 16);
    for (int i = 0; i < 3; i++) tzDc[i].build(kTzDcLen[i], kTzDcBits[i], 4);
    for (int i = 0; i < 7; i++) run[i].build(kRunLen[i], kRunBits[i], 15);
  }
};
const Vlcs& vlcs() { static const Vlcs v; return v; }

inline int blkX(int b) { return (b & 1) | (b >> 1 & 2); }
inline int blkY(int b) { return (b >> 1 & 1) | (b >> 2 & 2); }
inline int median(int a, int b, int c) { return std::max(std::min(a, b), std::min(std::max(a, b), c)); }

// ---- Parameter sets
bool scalingList(Bits& b, uint8_t* out, int n) {  // false: use the default
  int last = 8, next = 8;
  for (int i = 0; i < n; i++) {
    if (next) {
      next = (last + b.se()) & 255;
      if (!i && !next) return false;
    }
    out[i] = next ? next : last;
    last = out[i];
  }
  return true;
}
void scalingMatrix(Bits& b, uint8_t s4[6][16], uint8_t s8[6][64], int n, const uint8_t (*f4)[16], const uint8_t (*f8)[64]) {
  for (int i = 0; i < n; i++) {
    bool present = b.bit();
    if (i < 6) {
      if (present) { if (!scalingList(b, s4[i], 16)) memcpy(s4[i], kDef4[i / 3], 16); }
      else memcpy(s4[i], i % 3 ? s4[i - 1] : f4[i / 3], 16);
    } else {
      if (present) { if (!scalingList(b, s8[i - 6], 64)) memcpy(s8[i - 6], kDef8[i & 1], 64); }
      else memcpy(s8[i - 6], i < 8 ? f8[i - 6] : s8[i - 8], 64);
    }
  }
}

// `wide`: also accept 10-bit, interlaced and lossless video and every colour format.
Sps parseSps(Bits& b, int* id, bool wide) {
  Sps s;
  s.profile = b.get(8);
  int cons = b.get(8);
  s.level = b.get(8);
  *id = b.ue();
  if (*id > 31) throw Bad{"SPS id"};
  memset(s.s4, 16, sizeof s.s4); memset(s.s8, 16, sizeof s.s8);
  static const int high[] = {100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135};
  if (std::find(std::begin(high), std::end(high), s.profile) != std::end(high)) {
    const uint32_t format = b.ue();
    if (format > 3) throw Bad{"SPS colour format"};
    if (format == 3 && b.bit()) throw Unsupported{"separate colour planes are not covered"};
    s.cf = format; s.sx = s.cf < 3; s.sy = s.cf < 2; s.mono = !format;
    const uint32_t luma = b.ue(), chroma = b.ue();
    if (!s.mono && luma != chroma) throw Unsupported{"different depths for brightness and colour are not covered"};
    if (luma > 2) throw Unsupported{"more than 10 bits per sample are not covered"};
    s.depth = 8 + luma;
    s.lossless = b.bit();
    if (!wide && (s.cf != 1 || luma || s.lossless)) throw Extended{};
    if (b.bit()) { s.matrix = 1; scalingMatrix(b, s.s4, s.s8, s.cf == 3 ? 12 : 8, kDef4, kDef8); }
  } else if (s.profile == 88) throw Unsupported{"Extended profile is not covered"};
  s.frameNumBits = b.ue() + 4;
  s.pocType = b.ue();
  if (s.pocType == 0) s.pocLsbBits = b.ue() + 4;
  else if (s.pocType == 1) {
    s.deltaPicZero = b.bit(); s.offNonRef = b.se(); s.offTopBottom = b.se();
    int n = b.ue();
    if (n > 255) throw Bad{"POC cycle"};
    for (int i = 0; i < n; i++) s.offRef.push_back(b.se());
  }
  if (s.frameNumBits > 16 || s.pocLsbBits > 16 || s.pocType > 2) throw Bad{"SPS fields"};
  s.refs = b.ue(); s.gaps = b.bit();
  uint32_t w = b.ue() + 1, h = b.ue() + 1;
  s.frameOnly = b.bit();
  if (!s.frameOnly) { s.mbaff = b.bit(); if (!wide) throw Extended{}; }
  s.direct8 = b.bit();
  if (w > 512 || h > 512 || w * h > 36864 || s.refs > 16 || b.overrun()) throw Bad{"SPS size"};
  if (!s.frameOnly) h *= 2;
  if (h > 512 || w * h > 36864) throw Bad{"SPS size"};
  s.mbW = w; s.mbH = h;
  if (b.bit()) for (int i = 0; i < 4; i++) s.crop[i] = b.ue() * (i < 2 || s.frameOnly ? 1 : 2) << (s.cf && (i < 2 ? s.sx : s.sy));
  if ((unsigned)s.crop[0] + s.crop[1] >= w * 16 || (unsigned)s.crop[2] + s.crop[3] >= h * 16 ||
      *std::min_element(s.crop, s.crop + 4) < 0) memset(s.crop, 0, sizeof s.crop);
  if (b.bit()) {  // VUI: only the reorder depth matters here
    if (b.bit() && b.get(8) == 255) b.get(32);
    if (b.bit()) b.bit();
    if (b.bit()) {
      b.get(3); s.fullRange = b.bit();
      if (b.bit()) {
        b.get(16);
        int m = b.get(8);  // matrix_coefficients
        s.colorspace = m == 0 && s.cf == 3 ? 4 : m == 1 ? 2 : m == 5 || m == 6 ? 1 : m == 9 || m == 10 ? 3 : 0;
      }
    }
    if (b.bit()) { b.ue(); b.ue(); }
    if (b.bit()) { b.get(32); b.get(32); b.bit(); }
    auto hrd = [&] { int n = b.ue() + 1; b.get(8); for (int i = 0; i < n && i < 32; i++) { b.ue(); b.ue(); b.bit(); } b.get(20); };
    bool n = b.bit(); if (n) hrd();
    bool v = b.bit(); if (v) hrd();
    if (n || v) b.bit();
    b.bit();
    if (b.bit()) { b.bit(); b.ue(); b.ue(); b.ue(); b.ue(); int r = b.ue(); b.ue(); if (!b.overrun() && r <= 16) s.reorder = r; }
  }
  if (s.reorder < 0) {
    static const int lim[][2] = {{10,396},{11,900},{12,2376},{13,2376},{20,2376},{21,4752},{22,8100},{30,8100},{31,18000},{32,20480},
      {40,32768},{41,32768},{42,34816},{50,110400},{51,184320},{52,184320},{60,696320},{61,696320},{62,696320}};
    int mbs = 696320;
    for (auto& l : lim) if (s.level <= l[0]) { mbs = l[1]; break; }
    s.reorder = s.pocType == 2 || s.profile == 66 || ((s.profile == 44 || s.profile == 100 || s.profile == 110) && (cons & 16))
      ? 0 : std::min(16, mbs / (int)(w * h));
  }
  return s;
}

Pps parsePps(Bits& b, int* id, const std::map<int, std::shared_ptr<Sps>>& sps) {
  Pps p;
  *id = b.ue(); p.sps = b.ue();
  if (*id > 255) throw Bad{"PPS id"};
  auto it = sps.find(p.sps);
  if (it == sps.end()) throw Bad{"PPS without SPS"};
  const Sps& s = *it->second;
  p.cabac = b.bit(); p.picOrder = b.bit();
  if (b.ue()) throw Unsupported{"slice groups (FMO) are not covered"};
  p.refs[0] = b.ue() + 1; p.refs[1] = b.ue() + 1;
  p.weighted = b.bit(); p.bipred = b.get(2);
  p.qp = 26 + b.se(); b.se();
  p.cqp[0] = p.cqp[1] = b.se();
  p.deblockCtl = b.bit(); p.constrainedIntra = b.bit(); p.redundant = b.bit();
  uint8_t s4[6][16], s8[6][64];
  memcpy(s4, s.s4, sizeof s4); memcpy(s8, s.s8, sizeof s8);
  if (b.more()) {
    p.t8 = b.bit();
    if (b.bit()) {
      uint8_t a4[2][16], a8[2][64];
      for (int i = 0; i < 2; i++) { memcpy(a4[i], s.matrix ? s.s4[i * 3] : kDef4[i], 16); memcpy(a8[i], s.matrix ? s.s8[i] : kDef8[i], 64); }
      scalingMatrix(b, s4, s8, 6 + (s.cf == 3 ? 6 : 2) * p.t8, a4, a8);
    }
    p.cqp[1] = b.se();
  }
  if (p.refs[0] > 32 || p.refs[1] > 32 || p.bipred > 2 || abs(p.cqp[0]) > 12 || abs(p.cqp[1]) > 12 || p.qp < -6 * (s.depth - 8) || p.qp > 51) throw Bad{"PPS fields"};
  for (int q = 0; q < 64; q++) {
    for (int l = 0; l < 6; l++) for (int i = 0; i < 16; i++) {
      int r = kZig4[i], x = r & 1, y = r >> 2 & 1;
      p.l4[l][q][r] = s4[l][i] * kNorm4[q % 6][x && y ? 1 : x || y ? 2 : 0] << (q / 6);
    }
    for (int l = 0; l < 6; l++) for (int i = 0; i < 64; i++) {
      int r = kZig8[i], x = r & 3, y = r >> 3 & 3;
      int k = (x & 1) && (y & 1) ? 1 : (x & 1) || (y & 1) ? ((x | y) & 1 && (x == 2 || y == 2) ? 5 : 3) : x == 2 && y == 2 ? 2 : x == 2 || y == 2 ? 4 : 0;
      p.l8[l][q][r] = s8[l][i] * kNorm8[q % 6][k] << (q / 6);
    }
  }
  // Positions are classified as: 0 both multiples of 4, 1 both odd, 2 both 2 mod 4, 3 odd/0, 4 2/0, 5 odd/2.
  return p;
}

