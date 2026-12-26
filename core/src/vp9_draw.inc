// Block records -> pixels (included by vp9.cpp).

// ---- Inverse transforms. L holds one lane per row or column; products are rounded back to integers.
template <class T, class L>
struct Txfm {
  static constexpr int K = 8;
  static L r(L v) { return (v + (T)8192) >> 14; }
  static void rot(L a, L b, int c, int s, L& x, L& y) { L p = r(a * (T)c - b * (T)s), q = r(a * (T)s + b * (T)c); x = p; y = q; }
  static constexpr int c[32] = {16384, 16364, 16305, 16207, 16069, 15893, 15679, 15426, 15137, 14811, 14449, 14053, 13623, 13160, 12665, 12140, 11585, 11003, 10394, 9760, 9102, 8423, 7723, 7005, 6270, 5520, 4756, 3981, 3196, 2404, 1606, 804};
  static void both(L* v, int a, int b) { L p = v[a], q = v[b]; v[a] = p + q; v[b] = p - q; }          // a = a + b, b = a - b
  static void half(L* v, int a, int b) { L p = v[a], q = v[b]; v[a] = r((q - p) * (T)c[16]); v[b] = r((p + q) * (T)c[16]); }

  static void dct4(L* v, int s) {
    L a = v[0], b = v[s], d = v[2 * s], e = v[3 * s], p = r((a + d) * (T)c[16]), q = r((a - d) * (T)c[16]), x, y;
    rot(b, e, c[24], c[8], x, y);
    v[0] = p + y; v[s] = q + x; v[2 * s] = q - x; v[3 * s] = p - y;
  }
  static void dct8(L* v, int s) {
    L e[4] = {v[0], v[2 * s], v[4 * s], v[6 * s]}, o[4];
    rot(v[s], v[7 * s], c[28], c[4], o[0], o[3]); rot(v[5 * s], v[3 * s], c[12], c[20], o[1], o[2]);
    dct4(e, 1);
    both(o, 0, 1); { L p = o[2], q = o[3]; o[2] = q - p; o[3] = p + q; }
    half(o, 1, 2);
    for (int i = 0; i < 4; i++) { v[i * s] = e[i] + o[3 - i]; v[(7 - i) * s] = e[i] - o[3 - i]; }
  }
  static void dct16(L* v, int s) {
    L e[8], o[8];
    for (int i = 0; i < 8; i++) e[i] = v[2 * i * s];
    rot(v[s], v[15 * s], c[30], c[2], o[0], o[7]); rot(v[9 * s], v[7 * s], c[14], c[18], o[1], o[6]);
    rot(v[5 * s], v[11 * s], c[22], c[10], o[2], o[5]); rot(v[13 * s], v[3 * s], c[6], c[26], o[3], o[4]);
    dct8(e, 1);
    auto swap = [&](int a, int b) { L p = o[a], q = o[b]; o[a] = q - p; o[b] = p + q; };  // a = b - a, b = a + b
    both(o, 0, 1); swap(2, 3); both(o, 4, 5); swap(6, 7);
    { L a = o[1], b = o[6]; o[1] = r(b * (T)c[24] - a * (T)c[8]); o[6] = r(a * (T)c[24] + b * (T)c[8]); }
    { L a = o[2], b = o[5]; o[2] = r(-a * (T)c[24] - b * (T)c[8]); o[5] = r(b * (T)c[24] - a * (T)c[8]); }
    both(o, 0, 3); both(o, 1, 2); swap(4, 7); swap(5, 6);
    half(o, 2, 5); half(o, 3, 4);
    for (int i = 0; i < 8; i++) { v[i * s] = e[i] + o[7 - i]; v[(15 - i) * s] = e[i] - o[7 - i]; }
  }
  static void dct32(L* v, int s) {
    L e[16], o[16];
    for (int i = 0; i < 16; i++) e[i] = v[2 * i * s];
    static const uint8_t in[8] = {1, 17, 9, 25, 5, 21, 13, 29};
    for (int i = 0; i < 8; i++) { const int k = in[i]; rot(v[k * s], v[(32 - k) * s], c[32 - k], c[k], o[i], o[15 - i]); }
    dct16(e, 1);
    auto swap = [&](int a, int b) { L p = o[a], q = o[b]; o[a] = q - p; o[b] = p + q; };
    auto turn = [&](int i, int j, int cc, int ss) { L a = o[i], b = o[j]; o[i] = r(b * (T)ss - a * (T)cc); o[j] = r(a * (T)ss + b * (T)cc); };
    auto back = [&](int i, int j, int cc, int ss) { L a = o[i], b = o[j]; o[i] = r(-a * (T)ss - b * (T)cc); o[j] = r(b * (T)ss - a * (T)cc); };
    for (int i = 0; i < 16; i += 4) { both(o, i, i + 1); swap(i + 2, i + 3); }
    turn(1, 14, c[4], c[28]); back(2, 13, c[4], c[28]); turn(5, 10, c[20], c[12]); back(6, 9, c[20], c[12]);
    both(o, 0, 3); both(o, 1, 2); swap(4, 7); swap(5, 6); both(o, 8, 11); both(o, 9, 10); swap(12, 15); swap(13, 14);
    turn(2, 13, c[8], c[24]); turn(3, 12, c[8], c[24]); back(4, 11, c[8], c[24]); back(5, 10, c[8], c[24]);
    for (int i = 0; i < 4; i++) { both(o, i, 7 - i); swap(8 + i, 15 - i); }
    for (int i = 4; i < 8; i++) half(o, i, 15 - i);
    for (int i = 0; i < 16; i++) { v[i * s] = e[i] + o[15 - i]; v[(31 - i) * s] = e[i] - o[15 - i]; }
  }
  static void adst4(L* v) {
    L a = v[0], b = v[1], d = v[2], e = v[3];
    const T s1 = 5283, s2 = 9929, s3 = 13377, s4 = 15212;
    L p = a * s1 + d * s4 + e * s2, q = a * s2 - d * s1 - e * s4, t = b * s3;
    v[0] = r(p + t); v[1] = r(q + t); v[2] = r((a - d + e) * s3); v[3] = r(p + q - t);
  }
  static void adst8(L* v) {
    L x0 = v[7], x1 = v[0], x2 = v[5], x3 = v[2], x4 = v[3], x5 = v[4], x6 = v[1], x7 = v[6];
    auto m = [](L a, int p, L b, int q) { return a * (T)p + b * (T)q; };
    L s0 = m(x0, c[2], x1, c[30]), s1 = m(x0, c[30], x1, -c[2]), s2 = m(x2, c[10], x3, c[22]), s3 = m(x2, c[22], x3, -c[10]);
    L s4 = m(x4, c[18], x5, c[14]), s5 = m(x4, c[14], x5, -c[18]), s6 = m(x6, c[26], x7, c[6]), s7 = m(x6, c[6], x7, -c[26]);
    x0 = r(s0 + s4); x1 = r(s1 + s5); x2 = r(s2 + s6); x3 = r(s3 + s7); x4 = r(s0 - s4); x5 = r(s1 - s5); x6 = r(s2 - s6); x7 = r(s3 - s7);
    s4 = m(x4, c[8], x5, c[24]); s5 = m(x4, c[24], x5, -c[8]); s6 = m(x7, c[8], x6, -c[24]); s7 = m(x6, c[8], x7, c[24]);
    s0 = x0; s1 = x1; s2 = x2; s3 = x3;
    x0 = s0 + s2; x1 = s1 + s3; x2 = s0 - s2; x3 = s1 - s3; x4 = r(s4 + s6); x5 = r(s5 + s7); x6 = r(s4 - s6); x7 = r(s5 - s7);
    const T h = c[16];
    s2 = r((x2 + x3) * h); s3 = r((x2 - x3) * h); s6 = r((x6 + x7) * h); s7 = r((x6 - x7) * h);
    v[0] = x0; v[1] = -x4; v[2] = s6; v[3] = -s2; v[4] = s3; v[5] = -s7; v[6] = x5; v[7] = -x1;
  }
  static void adst16(L* v) {
    static const uint8_t in[16] = {15, 0, 13, 2, 11, 4, 9, 6, 7, 8, 5, 10, 3, 12, 1, 14};
    L x[16], s[16];
    for (int i = 0; i < 16; i++) x[i] = v[in[i]];
    for (int i = 0; i < 8; i++) { const int k = 4 * i + 1; s[2 * i] = x[2 * i] * (T)c[k] + x[2 * i + 1] * (T)c[32 - k]; s[2 * i + 1] = x[2 * i] * (T)c[32 - k] - x[2 * i + 1] * (T)c[k]; }
    for (int i = 0; i < 8; i++) { x[i] = r(s[i] + s[i + 8]); x[i + 8] = r(s[i] - s[i + 8]); }
    auto turn = [&](int i, int a, int b) { s[i] = x[i] * (T)a + x[i + 1] * (T)b; s[i + 1] = x[i] * (T)b - x[i + 1] * (T)a; };   // a, b
    auto flip = [&](int i, int a, int b) { s[i] = x[i + 1] * (T)a - x[i] * (T)b; s[i + 1] = x[i] * (T)a + x[i + 1] * (T)b; };
    turn(8, c[4], c[28]); turn(10, c[20], c[12]); flip(12, c[4], c[28]); flip(14, c[20], c[12]);
    for (int i = 0; i < 8; i++) s[i] = x[i];
    for (int i = 0; i < 4; i++) { x[i] = s[i] + s[i + 4]; x[i + 4] = s[i] - s[i + 4]; x[i + 8] = r(s[i + 8] + s[i + 12]); x[i + 12] = r(s[i + 8] - s[i + 12]); }
    turn(4, c[8], c[24]); flip(6, c[8], c[24]); turn(12, c[8], c[24]); flip(14, c[8], c[24]);
    for (int g = 0; g < 16; g += 8) {
      for (int i = g; i < g + 4; i++) s[i] = x[i];
      for (int i = g; i < g + 2; i++) { x[i] = s[i] + s[i + 2]; x[i + 2] = s[i] - s[i + 2]; x[i + 4] = r(s[i + 4] + s[i + 6]); x[i + 6] = r(s[i + 4] - s[i + 6]); }
    }
    const T h = c[16];
    auto last = [&](int a, int b, bool n) { L p = x[a], q = x[b]; x[a] = r((p + q) * (n ? -h : h)); x[b] = r((n ? p - q : q - p) * h); };
    last(2, 3, true); last(6, 7, false); last(10, 11, false); last(14, 15, true);
    v[0] = x[0]; v[1] = -x[8]; v[2] = x[12]; v[3] = -x[4]; v[4] = x[6]; v[5] = x[14]; v[6] = x[10]; v[7] = x[2];
    v[8] = x[3]; v[9] = x[11]; v[10] = x[15]; v[11] = x[7]; v[12] = x[5]; v[13] = -x[13]; v[14] = x[9]; v[15] = -x[1];
  }
};
template <class T, class L> constexpr int Txfm<T, L>::c[32];
typedef int32_t I8 __attribute__((vector_size(32)));
typedef int64_t Q8 __attribute__((vector_size(64)));
template <class T> struct Lanes; template <> struct Lanes<int32_t> { typedef I8 V; }; template <> struct Lanes<int64_t> { typedef Q8 V; };

template <class P, class T>
class Drawer {
  typedef typename Lanes<T>::V L; typedef Txfm<T, L> X;
 public:
  Drawer(const Header& h, Pic& p, const Pic* const* refs, Work& w, bool light) : h_(h), pic_(p), k_(w), light_(light), cols_((h.cols + 7) >> 3), rows_((h.rows + 7) >> 3) { for (int i = 0; i < 3; i++) ref_[i] = refs[i]; }

  void picture(Workers& pool) {
    pool.wavefront(cols_, rows_, [&](int x, int y) {
      const auto g = k_.range[(size_t)y * cols_ + x];
      for (uint32_t i = g.first; i < g.second; i++) block(k_.blocks[i]);
    });
    if (!h_.level || light_) return;
    levels();
    pool.wavefront(cols_, rows_, [&](int x, int y) { smooth(x, y); });
  }

 private:
  P* plane(int c) const { return (P*)pic_.px->p[c]; }

  void block(const Block& b) {
    if (b.inter()) predict(b);
    if (b.inter() && !b.draw) return;
    size_t e = b.eob, at = b.coef;
    const int edge0 = b.inter() ? 0 : tileLeft(b.col);
    for (int c = 0; c < 3; c++) {
      const int s = c > 0, tx = s ? b.uvTx : b.tx, step = 1 << tx, st = pic_.px->stride[c];
      const int w = std::max(1, kW8[b.size] * 2 >> s), h = std::max(1, kH8[b.size] * 2 >> s);
      const int maxW = std::min(w, ((h_.cols - b.col) * 2 + s) >> s), maxH = std::min(h, ((h_.rows - b.row) * 2 + s) >> s);
      const int x0 = b.col * 8 >> s, y0 = b.row * 8 >> s;
      const bool n4 = !tx;  // only the smallest blocks look to the upper right
      for (int j = 0; j < maxH; j += step) for (int i = 0; i < maxW; i += step) {
        P* d = plane(c) + (size_t)(y0 + j * 4) * st + x0 + i * 4;
        const int mode = s ? b.uvMode : b.sub[b.size < B8x8 ? j * 2 + i : 0];
        if (!b.inter()) intra(d, st, 4 << tx, mode, x0 + i * 4, y0 + j * 4, i || b.col > edge0, n4 && i + step < w, s);
        if (!b.draw) continue;
        const int n = k_.eobs[e++];
        if (!n) continue;
        static const uint8_t t[10] = {0, 1, 2, 0, 3, 1, 2, 2, 1, 3};
        add(d, st, &k_.coef[at], tx, s || b.inter() || h_.lossless || tx == 3 ? 0 : t[mode], n);
        at += 16 << (2 * tx);
      }
    }
  }
  int tileLeft(int col) const {
    int v = 0;
    for (int i = 0; i < 1 << h_.tileCols; i++) { const int a = std::min(((i * cols_) >> h_.tileCols) << 3, h_.cols); if (a <= col) v = a; }
    return v;
  }

  void intra(P* d, int s, int n, int mode, int x, int y, bool left, bool right, int sub) {
    const int base = 128 << (h_.depth - 8), W = h_.cols * 8 >> sub, H_ = h_.rows * 8 >> sub, top = (1 << h_.depth) - 1;
    P mem[80], l[32]; P* a = mem + 16;
    if (y > 0) {
      const P* r = d - s;
      const int have = std::max(1, std::min(right ? 2 * n : n, W - x));
      memcpy(a, r, have * sizeof(P));
      std::fill(a + have, a + 2 * n, a[have - 1]);
      a[-1] = left ? r[-1] : base + 1;
    } else std::fill(a - 1, a + 2 * n, (P)(base - 1));
    if (left) { const int have = std::max(1, std::min(n, H_ - y)); for (int i = 0; i < n; i++) l[i] = d[(ptrdiff_t)std::min(i, have - 1) * s - 1]; }
    else std::fill(l, l + n, (P)(base + 1));
    auto a2 = [](int p, int q) { return (p + q + 1) >> 1; };
    auto a3 = [](int p, int q, int r) { return (p + 2 * q + r + 2) >> 2; };
    // One line around the block: B(0) is the corner, B(k) along the top, B(-k) down the left.
    auto B = [&](int k) { return k >= 0 ? (int)a[k - 1] : (int)l[-k - 1]; };
    switch (mode) {
      case DC: {
        int v = 0;
        if (y > 0) for (int i = 0; i < n; i++) v += a[i];
        if (left) for (int i = 0; i < n; i++) v += l[i];
        const int k = y > 0 && left ? 2 * n : n;
        v = y > 0 || left ? (v + k / 2) / k : base;
        for (int j = 0; j < n; j++) std::fill_n(d + j * s, n, (P)v);
        break;
      }
      case V: for (int j = 0; j < n; j++) memcpy(d + j * s, a, n * sizeof(P)); break;
      case H: for (int j = 0; j < n; j++) std::fill_n(d + j * s, n, l[j]); break;
      case TM: for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) d[j * s + i] = clip3(0, top, l[j] + a[i] - a[-1]); break;
      case D45: for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) d[j * s + i] = i + j + 2 < 2 * n ? a3(a[i + j], a[i + j + 1], a[i + j + 2]) : a[2 * n - 1]; break;
      case D63: for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) { const int k = j / 2 + i; d[j * s + i] = j & 1 ? a3(a[k], a[k + 1], a[k + 2]) : a2(a[k], a[k + 1]); } break;
      case D207: for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
        const int k = j + i / 2;
        d[j * s + i] = k >= n - 1 ? l[n - 1] : i & 1 ? a3(l[k], l[k + 1], l[(k + 2 < n ? k + 2 : n - 1) & 31]) : a2(l[k], l[k + 1]);
      } break;
      case D135: for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) { const int k = i - j; d[j * s + i] = a3(B(k - 1), B(k), B(k + 1)); } break;
      case D117: for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {
        const int k = i - j / 2;
        d[j * s + i] = k >= 0 ? (j & 1 ? a3(B(k - 1), B(k), B(k + 1)) : a2(B(k), B(k + 1))) : a3(B(2 * i - j), B(2 * i - j + 1), B(2 * i - j + 2));
      } break;
      default: for (int j = 0; j < n; j++) for (int i = 0; i < n; i++) {  // D153
        const int k = j - i / 2;
        d[j * s + i] = k >= 0 ? (i & 1 ? a3(B(-k + 1), B(-k), B(-k - 1)) : a2(B(-k), B(-k - 1))) : a3(B(i - 2 * j), B(i - 2 * j - 1), B(i - 2 * j - 2));
      }
    }
  }

  void add(P* d, int s, const int32_t* c, int tx, int type, int eob) {
    const int n = 4 << tx, top = (1 << h_.depth) - 1;
    if (h_.lossless) { walsh(d, s, c); return; }
    alignas(64) T t[32 * 32];
    const bool rowAdst = type & 2, colAdst = type & 1;
    auto run = [&](L* v, bool adst) {
      if (n == 4) adst ? X::adst4(v) : X::dct4(v, 1); else if (n == 8) adst ? X::adst8(v) : X::dct8(v, 1);
      else if (n == 16) adst ? X::adst16(v) : X::dct16(v, 1); else X::dct32(v, 1);
    };
    const int lanes = std::min(8, n);
    for (int y = 0; y < n; y += 8) {
      L v[32]; int32_t any = 0;
      for (int x = 0; x < n; x++) { v[x] = L{}; for (int i = 0; i < lanes; i++) { v[x][i] = c[(y + i) * n + x]; any |= c[(y + i) * n + x]; } }
      if (any) run(v, rowAdst);
      for (int x = 0; x < n; x++) for (int i = 0; i < lanes; i++) t[(y + i) * n + x] = v[x][i];
    }
    const int sh = tx == 0 ? 4 : tx == 1 ? 5 : 6;
    for (int x = 0; x < n; x += 8) {
      L v[32];
      for (int y = 0; y < n; y++) { if (n == 4) { v[y] = L{}; for (int i = 0; i < 4; i++) v[y][i] = t[y * 4 + i]; } else memcpy(&v[y], &t[y * n + x], sizeof(L)); }
      run(v, colAdst);
      for (int y = 0; y < n; y++) { const L q = (v[y] + (T)(1 << (sh - 1))) >> sh; P* o = d + y * s + x; for (int i = 0; i < lanes; i++) { T p = o[i] + q[i]; p = p < 0 ? 0 : p; o[i] = p > top ? top : p; } }
    }
    (void)eob;
  }
  void walsh(P* d, int s, const int32_t* c) {
    const int top = (1 << h_.depth) - 1;
    int t[16];
    for (int k = 0; k < 2; k++) for (int i = 0; i < 4; i++) {
      auto in = [&](int j) { return k ? t[j * 4 + i] : c[i * 4 + j] >> 2; };
      int a = in(0), q = in(1), e = in(2), b = in(3);
      a += q; e -= b;
      const int m = (a - e) >> 1;
      b = m - b; q = m - q; a -= b; e += q;
      const int o[4] = {a, b, q, e};
      for (int j = 0; j < 4; j++) if (k) d[j * s + i] = clip3(0, top, d[j * s + i] + o[j]); else t[i * 4 + j] = o[j];
    }
  }

  // ---- Motion compensation
  void predict(const Block& b) {
    for (int c = 0; c < 3; c++) {
      const int s = c > 0, bw = std::max(4, kW8[b.size] * 8 >> s), bh = std::max(4, kH8[b.size] * 8 >> s), st = pic_.px->stride[c];
      P* d = plane(c) + (size_t)(b.row * 8 >> s) * st + (b.col * 8 >> s);
      for (int k = 0; k < (b.ref[1] > 0 ? 2 : 1); k++) {
        if (b.size >= B8x8) { copy(d, st, b, c, k, 0, 0, bw, bh, bw, bh, b.mv[3][k]); continue; }
        if (!s) for (int i = 0; i < 4; i++) copy(d + (i >> 1) * 4 * st + (i & 1) * 4, st, b, c, k, (i & 1) * 4, (i >> 1) * 4, 4, 4, bw, bh, b.mv[i][k]);
        else {
          int x = 0, y = 0;
          for (auto& m : b.mv) { x += m[k].x; y += m[k].y; }
          Mv v; v.x = (x < 0 ? x - 2 : x + 2) / 4; v.y = (y < 0 ? y - 2 : y + 2) / 4;
          copy(d, st, b, c, k, 0, 0, 4, 4, bw, bh, v);
        }
      }
    }
  }
  void copy(P* d, int ds, const Block& b, int c, int k, int ox, int oy, int w, int h, int bw, int bh, Mv v) {
    const int s = c > 0, up = 1 - s;
    const Pic& r = *ref_[b.ref[k] - 1];
    const int st = r.px->stride[c], W = (r.w + s) >> s, H_ = (r.h + s) >> s, top = (1 << h_.depth) - 1;
    // Vectors far outside the picture are pulled back.
    const int my = clip3(-(b.row * 64) * (1 << up) - ((4 + bh) << 4), (h_.rows - kH8[b.size] - b.row) * 64 * (1 << up) + ((4 + bh) << 4) - 16, v.y * (1 << up));
    const int mx = clip3(-(b.col * 64) * (1 << up) - ((4 + bw) << 4), (h_.cols - kW8[b.size] - b.col) * 64 * (1 << up) + ((4 + bw) << 4) - 16, v.x * (1 << up));
    const int fx = mx & 15, fy = my & 15, x = (b.col * 8 >> s) + ox + (mx >> 4), y = (b.row * 8 >> s) + oy + (my >> 4);
    const P* q = (const P*)r.px->p[c] + (ptrdiff_t)y * st + x; int qs = st;
    P edge[80 * 72];
    if (x < 3 || y < 3 || x + w + 4 > W || y + h + 4 > H_) {
      for (int j = 0; j < h + 7; j++) { const P* e = (const P*)r.px->p[c] + (size_t)clip3(0, H_ - 1, y - 3 + j) * st; for (int i = 0; i < w + 7; i++) edge[j * 80 + i] = e[clip3(0, W - 1, x - 3 + i)]; }
      q = edge + 3 * 80 + 3; qs = 80;
    }
    P tmp[64 * 72], out[64 * 64];
    P* o = k ? out : d; const int os = k ? 64 : ds;
    const int16_t *gx = kFilter[b.filter][fx], *gy = kFilter[b.filter][fy];
    auto fir = [&](P* z, int zs, const P* a, int as, int step, int hh, const int16_t* g) {
      for (int j = 0; j < hh; j++, z += zs, a += as) for (int i = 0; i < w; i++) {
        const P* e = a + i;
        int t = e[-3 * step] * g[0] + e[-2 * step] * g[1] + e[-step] * g[2] + e[0] * g[3] + e[step] * g[4] + e[2 * step] * g[5] + e[3 * step] * g[6] + e[4 * step] * g[7];
        t = (t + 64) >> 7; t = t < 0 ? 0 : t; z[i] = t > top ? top : t;
      }
    };
    if (fx && fy) { fir(tmp, 64, q - 3 * qs, qs, 1, h + 7, gx); fir(o, os, tmp + 3 * 64, 64, 64, h, gy); }
    else if (fx) fir(o, os, q, qs, 1, h, gx);
    else if (fy) fir(o, os, q, qs, qs, h, gy);
    else for (int j = 0; j < h; j++) memcpy(o + j * os, q + j * qs, w * sizeof(P));
    if (k) for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) d[j * ds + i] = (d[j * ds + i] + out[j * 64 + i] + 1) >> 1;
  }

  // ---- Smoothing of block edges, one 64x64 area at a time
  void levels() {
    const int scale = 1 << (h_.level >> 5);
    for (int i = 0; i < 8; i++) {
      int l = h_.level;
      if (h_.seg && h_.segOn[i][1]) l = clip3(0, 63, h_.segAbs ? h_.segData[i][1] : l + h_.segData[i][1]);
      for (int r = 0; r < 4; r++) for (int m = 0; m < 2; m++) level_[i][r][m] = !h_.deltas ? l : clip3(0, 63, l + h_.refDelta[r] * scale + (r ? h_.modeDelta[m] * scale : 0));
    }
  }
  // One bit per 8x8 (brightness) or 16x16 (colour) position; index: filter width.
  struct Mask { uint8_t left[3][8] = {}, up[3][8] = {}, inside[8] = {}; };
  void smooth(int sx, int sy) {
    Mask m[2]; uint8_t lvl[8][8] = {};
    const int r0 = sy * 8, c0 = sx * 8, rows = std::min(8, h_.rows - r0), cols = std::min(8, h_.cols - c0);
    const auto g = k_.range[(size_t)sy * cols_ + sx];
    for (uint32_t k = g.first; k < g.second; k++) {
      const Block& b = k_.blocks[k];
      const int l = level_[b.seg][b.ref[0] > 0 ? b.ref[0] : 0][b.inter() && b.mode != ZERO], y = b.row - r0, x = b.col - c0, w = kW8[b.size], h = kH8[b.size];
      if (!l) continue;
      for (int j = y; j < std::min(8, y + h); j++) for (int i = x; i < std::min(8, x + w); i++) lvl[j][i] = l;
      for (int s = 0; s < 2; s++) {
        if (s && ((y | x) & 1)) continue;
        const int t = s ? b.uvTx : b.tx, f = std::min(t, 2), Y = y >> s, XX = x >> s, ww = (w + s) >> s, hh = (h + s) >> s, step = std::max(1, (1 << t) >> 1);
        Mask& q = m[s];
        const int bits = ((1 << ww) - 1) << XX;
        q.up[f][Y] |= bits;
        for (int j = 0; j < hh; j++) q.left[f][Y + j] |= 1 << XX;
        if (b.skip && b.inter()) continue;
        for (int j = 0; j < hh; j++) {
          if (!((Y + j) % step)) q.up[f][Y + j] |= bits;
          for (int i = 0; i < ww; i++) if (!((XX + i) % step)) q.left[f][Y + j] |= 1 << (XX + i);
          if (!t) q.inside[Y + j] |= bits;
        }
      }
    }
    for (int s = 0; s < 2; s++) {
      Mask& q = m[s];
      const int size = 8 >> s, R = (rows + s) >> s, C = (cols + s) >> s, all = (1 << C) - 1, border = s ? 1 : 0x11;
      for (int j = 0; j < size; j++) {
        q.left[1][j] |= q.left[0][j] & border; q.left[0][j] &= ~border;
        if (!(j & 3) && (!s || !j)) { q.up[1][j] |= q.up[0][j]; q.up[0][j] = 0; }
        for (int f = 0; f < 3; f++) { q.left[f][j] &= j < R ? all : 0; q.up[f][j] &= j < R ? all : 0; }
        q.inside[j] &= j < R ? (s ? (1 << (cols >> 1)) - 1 : all) : 0;
        if (s && ((rows == 1 && j == 0) || (rows == 5 && j == 2))) { q.up[1][j] |= q.up[2][j]; q.up[2][j] = 0; }
        const int wide = s ? (cols == 1 ? 0xff : cols == 5 ? 0xcc : 0) & q.left[2][j] : 0;
        q.left[1][j] |= wide; q.left[2][j] &= ~wide;
        if (!sx) for (int f = 0; f < 3; f++) q.left[f][j] &= ~1;
      }
    }
    for (int c = 0; c < 3; c++) {
      const int s = c > 0, st = pic_.px->stride[c], size = 8 >> s;
      const Mask& q = m[s];
      P* d = plane(c) + (size_t)(r0 * 8 >> s) * st + (c0 * 8 >> s);
      auto L_ = [&](int j, int i) { return lvl[j << s][i << s]; };
      for (int j = 0; j < size && (j << s) < rows; j++) for (int i = 0; i < size; i++) {
        P* e = d + j * 8 * st + i * 8;
        for (int f = 2; f >= 0; f--) if (q.left[f][j] >> i & 1) edge(e, 1, st, f, L_(j, i));
        if (q.inside[j] >> i & 1) edge(e + 4, 1, st, 0, L_(j, i));
      }
      for (int j = 0; j < size && (j << s) < rows; j++) for (int i = 0; i < size; i++) {
        P* e = d + j * 8 * st + i * 8;
        if (r0 + j) for (int f = 2; f >= 0; f--) if (q.up[f][j] >> i & 1) edge(e, st, 1, f, L_(j, i));
        if (q.inside[j] >> i & 1 && !(s && r0 + (j << 1) == h_.rows - 1)) edge(e + 4 * st, st, 1, 0, L_(j, i));
      }
    }
  }
  // Eight samples along an edge; `dx` steps across it. width 0: 4 samples, 1: 8, 2: 16.
  void edge(P* p, ptrdiff_t dx, ptrdiff_t dy, int width, int lvl) {
    const int up = h_.depth - 8, sh = h_.sharp > 4 ? 2 : h_.sharp > 0 ? 1 : 0;
    int lim = lvl >> sh;
    if (h_.sharp > 0) lim = std::min(lim, 9 - h_.sharp);
    lim = std::max(lim, 1);
    const int blim = (2 * (lvl + 2) + lim) << up, thr = (lvl >> 4) << up, one = 1 << up;
    lim <<= up;
    const int lo = -(128 << up), hi = (128 << up) - 1;
    for (int n = 0; n < 8; n++, p += dy) {
      const int p3 = p[-4 * dx], p2 = p[-3 * dx], p1 = p[-2 * dx], p0 = p[-dx], q0 = p[0], q1 = p[dx], q2 = p[2 * dx], q3 = p[3 * dx];
      if (abs(p3 - p2) > lim || abs(p2 - p1) > lim || abs(p1 - p0) > lim || abs(q1 - q0) > lim || abs(q2 - q1) > lim || abs(q3 - q2) > lim || abs(p0 - q0) * 2 + abs(p1 - q1) / 2 > blim) continue;
      const bool flat = width && abs(p1 - p0) <= one && abs(q1 - q0) <= one && abs(p2 - p0) <= one && abs(q2 - q0) <= one && abs(p3 - p0) <= one && abs(q3 - q0) <= one;
      if (flat && width == 2) {
        bool wide = true;
        for (int k = 4; k < 8 && wide; k++) wide = abs(p[-(k + 1) * dx] - p0) <= one && abs(p[k * dx] - q0) <= one;
        if (wide) {
          int v[16];
          for (int k = 0; k < 16; k++) v[k] = p[(k - 8) * dx];
          int sum = v[0] * 7 + v[1] * 2 + v[2] + v[3] + v[4] + v[5] + v[6] + v[7] + v[8];
          for (int k = 1; k < 15; k++) {  // a running sum over 15 samples plus the middle one
            p[(k - 8) * dx] = (sum + 8) >> 4;
            sum += v[std::min(15, k + 8)] - v[std::max(0, k - 7)] + v[std::min(15, k + 1)] - v[k];
          }
          continue;
        }
      }
      if (flat) {
        p[-3 * dx] = (p3 * 3 + 2 * p2 + p1 + p0 + q0 + 4) >> 3; p[-2 * dx] = (p3 * 2 + p2 + 2 * p1 + p0 + q0 + q1 + 4) >> 3; p[-dx] = (p3 + p2 + p1 + 2 * p0 + q0 + q1 + q2 + 4) >> 3;
        p[0] = (p2 + p1 + p0 + 2 * q0 + q1 + q2 + q3 + 4) >> 3; p[dx] = (p1 + p0 + q0 + 2 * q1 + q2 + q3 * 2 + 4) >> 3; p[2 * dx] = (p0 + q0 + q1 + 2 * q2 + q3 * 3 + 4) >> 3;
        continue;
      }
      const bool steep = abs(p1 - p0) > thr || abs(q1 - q0) > thr;
      const int mid = 128 << up;
      int f = steep ? clip3(lo, hi, p1 - q1) : 0;
      f = clip3(lo, hi, f + 3 * (q0 - p0));
      const int f1 = clip3(lo, hi, f + 4) >> 3, f2 = clip3(lo, hi, f + 3) >> 3;
      p[0] = clip3(lo, hi, q0 - mid - f1) + mid; p[-dx] = clip3(lo, hi, p0 - mid + f2) + mid;
      if (!steep) { const int g = (f1 + 1) >> 1; p[dx] = clip3(lo, hi, q1 - mid - g) + mid; p[-2 * dx] = clip3(lo, hi, p1 - mid + g) + mid; }
    }
  }

  const Header& h_; Pic& pic_; Work& k_;
  const bool light_;
  const int cols_, rows_;
  const Pic* ref_[3];
  uint8_t level_[8][4][2];
};
