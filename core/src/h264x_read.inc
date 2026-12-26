// Bitstream -> macroblock records for special formats (included by h264x.cpp).
static const uint8_t kField4[16] = {0,4,1,8,12,5,9,13,2,6,10,14,3,7,11,15};
static const uint8_t kField8[64] = {0,8,16,1,9,24,32,17,2,25,40,48,56,33,10,3,18,41,49,57,26,11,4,19,34,42,50,58,27,12,5,20,
  35,43,51,59,28,13,6,21,36,44,52,60,29,14,22,37,45,53,61,30,7,15,38,46,54,62,23,31,39,47,55,63};
static const uint8_t kSig8Field[63] = {0,1,1,2,2,3,3,4,5,6,7,7,7,8,4,5,6,9,10,10,8,11,12,11,9,9,10,10,8,11,12,11,9,9,10,10,8,11,12,11,9,9,10,10,8,13,13,9,9,10,10,8,13,13,9,9,10,10,14,14,14,14,14};
static const uint8_t kCbpIntraMono[16] = {15,0,7,11,13,14,3,5,10,12,1,2,4,8,6,9}, kCbpInterMono[16] = {0,1,2,4,8,3,5,10,12,15,7,11,13,14,6,9};

// The macroblocks next to one, for every mix of frame and field coding (ITU-T H.264, 6.4.12).
struct Around {
  const Mb *A[2] = {}, *B = nullptr, *C = nullptr, *D = nullptr;
  int dLine = 15; bool field = false, bottom = false, pairs = false;
  void set(const Mb* all, int w, int x, int y, bool pairs_, bool fieldPic, bool field_, int sid) {
    const Mb* m = all + (size_t)y * w + x;
    A[0] = A[1] = B = C = D = nullptr; dLine = 15; field = field_; bottom = y & 1; pairs = pairs_;
    auto ok = [&](bool in, const Mb* p) { return in && p->slice == sid ? p : nullptr; };
    if (!pairs) {
      const int up = fieldPic ? 2 * w : w, top = fieldPic ? 2 : 1;
      A[0] = A[1] = ok(x > 0, m - (x > 0)); B = y >= top ? ok(true, m - up) : nullptr;
      C = y >= top && x < w - 1 ? ok(true, m - up + 1) : nullptr; D = y >= top && x > 0 ? ok(true, m - up - 1) : nullptr;
      return;
    }
    const Mb* t = m - (bottom ? w : 0);  // upper macroblock of this pair
    if (x > 0 && t[-1].slice == sid) { A[0] = t - 1; A[1] = t - 1 + w; }
    auto pair = [&](int dx) -> const Mb* { return y >= 2 && x + dx >= 0 && x + dx < w && t[dx - 2 * w].slice == sid ? t + dx - 2 * w : nullptr; };
    const Mb *b = pair(0), *c = pair(1), *d = pair(-1);
    if (!field) {
      if (!bottom) { B = b ? b + w : nullptr; C = c ? c + w : nullptr; D = d ? d + w : nullptr; }
      else { B = t; D = A[0]; if (A[0] && A[0]->field) { D = A[1]; dLine = 7; } }
    } else {
      auto pick = [&](const Mb* p) -> const Mb* { return !p ? nullptr : bottom || !p->field ? p + w : p; };
      B = pick(b); C = pick(c); D = pick(d);
    }
  }
  // Left neighbour of line y in a macroblock with H lines, and the line inside it.
  const Mb* left(int y, int H, int* at) const {
    *at = y;
    if (!A[0]) return nullptr;
    if (!pairs) return A[0];
    if (!field) {
      if (!A[0]->field) return A[bottom];
      *at = (y + (bottom ? H : 0)) >> 1;
      return A[y & 1];
    }
    if (A[0]->field) return A[bottom];
    *at = (y << 1) + bottom;
    if (y < H / 2) return A[0];
    *at -= H;
    return A[1];
  }
};

class Reader {
 public:
  Reader(Picture& p, int w, int h, const Sps& s) : p_(p), st_(*p.store), w_(w), h_(h), depth_(s.depth), off_(6 * (s.depth - 8)), cf_(s.cf), size_(s.cf == 3 ? 768 : s.cf == 2 ? 512 : 384), plain_(s.cf == 0 || s.cf == 3), lossless_(s.lossless), direct8_(s.direct8), mbaff_(p.mbaff), fieldPic_(p.par > 0) {}
  void picture() {
    p_.coef.clear();
    const int rows = fieldPic_ ? h_ / 2 : h_;
    for (int r = 0; r < rows; r++) for (int x = 0; x < w_; x++) st_.mb[(size_t)row(r) * w_ + x].slice = -1;
    for (auto& d : p_.data) {
      b_ = d.at; sl_ = d.slice; pps_ = d.slice->pps; sid_ = d.id; qp_ = d.qp; lastDqp_ = false;
      try {
        if (pps_->cabac) {
          c_.init(b_.data(), b_.size() / 8, (b_.pos() + 7) / 8);
          for (int i = 0; i < 460; i++) { const int8_t* t = kCtxInit + i * 8 + (d.cabacIdc + 1) * 2; const int v = dsp::clip3(1, 126, ((t[0] * std::max(0, d.qp)) >> 4) + t[1]); c_.set(i, v);
            // Full-size colour is coded like brightness, with its own copy of the statistics.
            if (cf_ == 3) { c_.set(460 + i, v); c_.set(920 + i, v); if (i >= 93 && i < 97) for (int k = 0; k < 3; k++) c_.set(1380 + k * 4 + i - 93, v); }
          }
          slice<true>(d.first);
        } else slice<false>(d.first);
      } catch (const Bad&) {
        st_.corrupt = true; m_->bad = true;
        if (mbaff_ && !(y_ & 1) && m_[w_].slice == sid_) m_[w_].bad = true;  // looked at ahead, never read
      }
    }
    conceal();
    p_.data.clear();
  }
  static int chromaQp(const Pps& p, int qp, int c, int off) { const int i = dsp::clip3(-off, 51, qp + p.cqp[c]); return i < 0 ? i : kChromaQp[i]; }

 private:
  int row(int r) const { return fieldPic_ ? r * 2 + p_.par - 1 : r; }
  void conceal() {
    bool any = false; const int rows = fieldPic_ ? h_ / 2 : h_;
    for (int pass = 0; pass < 2; pass++) {
      if (pass) {
        if (!any) return;
        st_.corrupt = true;
        p_.slices.emplace_back();
        Slice& s = p_.slices.back();
        s.hold = std::make_shared<Pps>(); s.pps = s.hold.get(); s.deblock = 1;
        if (p_.before.s) { s.num[0] = 1; s.list[0] = {p_.before}; }
      }
      for (int r = 0; r < rows; r++) for (int x = 0; x < w_; x++) {
        Mb& m = st_.mb[(size_t)row(r) * w_ + x];
        if (m.slice >= 0 && !m.bad) continue;
        any = true;
        if (!pass) continue;
        m = Mb(); m.slice = (int)p_.slices.size() - 1; m.skip = true; m.field = fieldPic_;
        memset(m.mv, 0, sizeof m.mv); memset(m.ref, -1, sizeof m.ref); memset(m.refId, -1, sizeof m.refId);
        if (p_.before.s) for (int k = 0; k < 4; k++) { m.ref[0][k] = 0; m.refId[0][k] = p_.before.id(); }
        else { m.kind = kI16; m.i16 = 2; }
      }
    }
  }

  static int at(int x, int y) { return (y + 1) * 8 + x + 1; }
  void place(int x, int y, bool field) {
    x_ = x; y_ = y;
    m_ = &st_.mb[(size_t)y * w_ + x];
    *m_ = Mb(); m_->slice = sid_; m_->qp = qp_; m_->field = field || fieldPic_;
    n_.set(st_.mb.data(), w_, x, y, mbaff_, fieldPic_, field, sid_);
    int l; A_ = n_.left(0, 16, &l); B_ = n_.B;
  }
  template <bool CB>
  void slice(int first) {
    const int total = w_ * h_ / (fieldPic_ ? 2 : 1);
    int run = -1; bool field = false, topSkip = false, known = false, next = false;
    for (int a = first;; a++) {
      if (a >= total) throw Bad{"too many macroblocks"};
      const bool top = mbaff_ && !(a & 1), low = mbaff_ && (a & 1);
      const int x = mbaff_ ? (a >> 1) % w_ : a % w_, y = mbaff_ ? (a >> 1) / w_ * 2 + (a & 1) : row(a / w_);
      if (top) {
        // Until it is read, a pair is coded like the one to the left or above.
        const Mb* t = &st_.mb[(size_t)y * w_ + x];
        field = x && t[-1].slice == sid_ ? t[-1].field : y >= 2 && t[-2 * w_].slice == sid_ ? t[-2 * w_].field : false;
        known = false;
      }
      place(x, y, field);
      bool skip = false;
      auto skipFlag = [&] { return c_.get((sl_->type ? 24 : 11) + (A_ && !A_->skip) + (B_ && !B_->skip)) != 0; };
      if (sl_->type != 2) {
        if (CB) {
          skip = low && topSkip ? next : skipFlag();
          if (top && skip) {
            m_->skip = true;
            place(x, y + 1, field);
            next = skipFlag();
            if (!next) { field = fieldFlag(x, y); known = true; }
            place(x, y, field);
          }
        } else {
          if (run < 0) run = b_.ue();
          skip = run > 0;
          run--;
          if (top && skip && !run) { field = b_.bit(); known = true; place(x, y, field); }
        }
      }
      if (!skip && mbaff_ && (top || (topSkip && !known))) { field = CB ? fieldFlag(x, y & ~1) : b_.bit(); place(x, y, field); }
      topSkip = skip;
      if (skip) skipMb(); else macroblock<CB>();
      if (CB) {
        if (c_.overrun()) throw Bad{"slice data"};
        if (!top && c_.terminate()) return;
      } else {
        if (b_.overrun()) throw Bad{"slice data"};
        if (run > 0 || top) continue;
        if (!b_.more()) return;
      }
    }
  }
  bool fieldFlag(int x, int y) {
    const Mb* t = &st_.mb[(size_t)y * w_ + x];
    return c_.get(70 + (x && t[-1].slice == sid_ && t[-1].field) + (y >= 2 && t[-2 * w_].slice == sid_ && t[-2 * w_].field));
  }

  // ---- Motion of the neighbours, in units of this macroblock
  bool mixed(const Mb* n) const { return mbaff_ && n->field != m_->field; }
  void adapt(const Mb* n, int8_t& r, int16_t* v) const {
    if (!mixed(n)) return;
    if (m_->field) { if (r >= 0) r *= 2; v[1] /= 2; } else { if (r >= 0) r >>= 1; v[1] *= 2; }
  }
  void take(int l, const Mb* n, int b, int8_t& r, int16_t* v) const {
    r = -2; v[0] = v[1] = 0;
    if (!n) return;
    r = n->intra() ? -1 : n->ref[l][(b >> 3) * 2 + (b >> 1 & 1)];
    if (r >= 0) { v[0] = n->mv[l][b][0]; v[1] = n->mv[l][b][1]; adapt(n, r, v); }
  }
  void fillCache() {
    for (int l = 0; l <= sl_->type; l++) {
      memset(rc_[l], -2, 40); memset(vc_[l], 0, sizeof vc_[l]);
      auto put = [&](const Mb* n, int x, int y, int b) { const int i = at(x, y); take(l, n, b, rc_[l][i], vc_[l][i]); };
      for (int k = 0; k < 4; k++) { int q; const Mb* n = n_.left(k * 4, 16, &q); put(n, -1, k, (q >> 2) * 4 + 3); put(n_.B, k, -1, 12 + k); }
      put(n_.C, 4, -1, 12); put(n_.D, -1, -1, (n_.dLine >> 2) * 4 + 3);
    }
  }
  void setBlock(int l, int x, int y, int w, int h, int ref, int mx, int my) {
    for (int j = y; j < y + h; j++) for (int i = x; i < x + w; i++) { const int k = at(i, j); rc_[l][k] = ref; vc_[l][k][0] = mx; vc_[l][k][1] = my; }
  }
  void predict(int l, int x, int y, int w, int ref, int* o) const {
    const int a = at(x - 1, y), b = at(x, y - 1), c = at(x + w, y - 1);
    int8_t rd = rc_[l][c]; int16_t vd[2] = {vc_[l][c][0], vc_[l][c][1]};
    if (rd == -2) {
      if (!x && y && mbaff_) { int q; const Mb* n = n_.left(y * 4 - 1, 16, &q); take(l, n, (q >> 2) * 4 + 3, rd, vd); }
      else { const int d = at(x - 1, y - 1); rd = rc_[l][d]; vd[0] = vc_[l][d][0]; vd[1] = vc_[l][d][1]; }
    }
    const int ra = rc_[l][a], rb = rc_[l][b], n = (ra == ref) + (rb == ref) + (rd == ref);
    const int16_t* pick = n == 1 ? (ra == ref ? vc_[l][a] : rb == ref ? vc_[l][b] : vd) : rb == -2 && rd == -2 && ra != -2 ? vc_[l][a] : nullptr;
    for (int k = 0; k < 2; k++) o[k] = pick ? pick[k] : median(vc_[l][a][k], vc_[l][b][k], vd[k]);
  }
  Ref ref(int l, int i) const { return sl_->ref(l, i, mbaff_ && m_->field, y_ & 1); }
  void storeMotion() {
    Mb& m = *m_;
    for (int l = 0; l < 2; l++) {
      if (l > sl_->type) { memset(m.ref[l], -1, 4); memset(m.refId[l], -1, 16); memset(m.mv[l], 0, 64); continue; }
      for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) { m.mv[l][y * 4 + x][0] = vc_[l][at(x, y)][0]; m.mv[l][y * 4 + x][1] = vc_[l][at(x, y)][1]; }
      for (int k = 0; k < 4; k++) { const int r = rc_[l][at((k & 1) * 2, (k >> 1) * 2)]; m.ref[l][k] = r; m.refId[l][k] = r >= 0 ? ref(l, r).id() : -1; }
    }
  }

  // ---- Direct prediction
  void direct(int8_t ref_[2][4], int16_t mv[2][16][2]) {
    const bool curField = m_->field, own = mbaff_ && curField; const int ctx = own ? 1 + (y_ & 1) : 0;
    const Ref r1 = ref(1, 0); const Store& cs = *r1.s;
    const Mb* here = &cs.mb[(size_t)y_ * w_ + x_];
    int shift = 0;  // vertical vectors: 1 the other picture was a frame, -1 it was fields
    const Mb* col[2]; int line[2] = {0, 0}; bool corners = direct8_;
    if (curField == here->field) {
      const int y = fieldPic_ && !cs.mbaff ? (y_ & ~1) + r1.par - 1 : y_;
      col[0] = col[1] = &cs.mb[(size_t)y * w_ + x_]; line[1] = 3;
    } else if (curField) {
      col[0] = &cs.mb[(size_t)(y_ & ~1) * w_ + x_]; col[1] = col[0] + w_; line[1] = 2; shift = 1;
    } else {
      const int cur = st_.pocOf(0), low = abs(cs.poc[0] - cur) >= abs(cs.poc[1] - cur);
      col[0] = col[1] = &cs.mb[(size_t)((y_ & ~1) + low) * w_ + x_]; line[0] = (y_ & 1) * 2; line[1] = line[0] + 1; shift = -1;
    }
    auto source = [&](int b, const Mb** c, int* k) {  // the 4x4 block that lends its motion
      const int yq = b >> 3;
      *c = col[yq];
      *k = corners ? line[yq] * 4 + (b & 2 ? 3 : 0) : b;
    };
    if (sl_->spatial) {
      int r[2], p[2][2] = {};
      for (int l = 0; l < 2; l++) {
        int c = rc_[l][at(4, -1)];
        if (c == -2) c = rc_[l][at(-1, -1)];
        auto pos = [](int v) { return v < 0 ? 99u : (unsigned)v; };
        const unsigned best = std::min(std::min(pos(rc_[l][at(-1, 0)]), pos(rc_[l][at(0, -1)])), pos(c));
        r[l] = best == 99 ? -1 : (int)best;
        if (r[l] >= 0) predict(l, 0, 0, 4, r[l], p[l]);
      }
      const bool none = r[0] < 0 && r[1] < 0;
      if (none) r[0] = r[1] = 0;
      for (int b = 0; b < 16; b++) {
        const int q = (b >> 3) * 2 + (b >> 1 & 1);
        bool zero = false;
        const Mb* c; int k; source(b, &c, &k);
        if (!sl_->colLong && !c->intra()) {
          const int qc = (k >> 3) * 2 + (k >> 1 & 1), cl = c->ref[0][qc] >= 0 ? 0 : 1; const int16_t* v = c->mv[cl][k];
          zero = c->ref[cl][qc] == 0 && v[0] >= -1 && v[0] <= 1 && v[1] >= -1 && v[1] <= 1;
        }
        for (int l = 0; l < 2; l++) { ref_[l][q] = r[l]; const bool z = none || r[l] < 0 || (r[l] == 0 && zero); mv[l][b][0] = z ? 0 : p[l][0]; mv[l][b][1] = z ? 0 : p[l][1]; }
      }
      return;
    }
    for (int b = 0; b < 16; b++) {
      const int q = (b >> 3) * 2 + (b >> 1 & 1); int r = 0, v[2] = {};
      const Mb* c; int k; source(b, &c, &k);
      if (!c->intra()) {
        const int qc = (k >> 3) * 2 + (k >> 1 & 1), cl = c->ref[0][qc] >= 0 ? 0 : 1; int id = c->refId[cl][qc];
        v[0] = c->mv[cl][k][0]; v[1] = c->mv[cl][k][1];
        if (shift > 0) { v[1] /= 2; id = (id & ~3) | (1 + (y_ & 1)); }
        if (shift < 0) { v[1] *= 2; id &= ~3; }
        const int n = sl_->num[0] << own;
        for (int i = 0; i < n; i++) if (ref(0, i).id() == id) { r = i; break; }
      }
      ref_[0][q] = r; ref_[1][q] = 0;
      const int f = sl_->scale[ctx][r];
      for (int e = 0; e < 2; e++) {
        if (f == INT_MAX) { mv[0][b][e] = v[e]; mv[1][b][e] = 0; }
        else { mv[0][b][e] = (f * v[e] + 128) >> 8; mv[1][b][e] = mv[0][b][e] - v[e]; }
      }
    }
  }
  void applyDirect(int8_t r[2][4], int16_t mv[2][16][2], int l, int q) {
    for (int k = 0; k < 4; k++) { const int x = (q & 1) * 2 + (k & 1), y = (q >> 1) * 2 + (k >> 1), b = y * 4 + x; setBlock(l, x, y, 1, 1, r[l][q], mv[l][b][0], mv[l][b][1]); }
  }
  void directMb() {
    int8_t r[2][4]; int16_t v[2][16][2];
    direct(r, v);
    for (int l = 0; l < 2; l++) for (int q = 0; q < 4; q++) applyDirect(r, v, l, q);
    m_->direct = true; m_->part = 3;
    for (auto& s : m_->sub) s = direct8_ ? 0 : 3;
    storeMotion();
  }
  void skipMb() {
    m_->skip = true; lastDqp_ = false;
    fillCache();
    if (sl_->type == 1) { directMb(); return; }
    int v[2] = {}; const int a = at(-1, 0), b = at(0, -1);
    auto still = [&](int i) { return rc_[0][i] == 0 && !vc_[0][i][0] && !vc_[0][i][1]; };
    if (A_ && B_ && !still(a) && !still(b)) predict(0, 0, 0, 4, 0, v);
    setBlock(0, 0, 0, 4, 4, 0, v[0], v[1]);
    storeMotion();
  }

  // ---- Syntax elements
  int intraTypeCabac(int base, bool islice) {
    int s = base;
    if (islice) {
      const int inc = (A_ && A_->kind != kI4 && A_->kind != kI8) + (B_ && B_->kind != kI4 && B_->kind != kI8);
      if (!c_.get(s + inc)) return 0;
      s += 2;
    } else if (!c_.get(s)) return 0;
    if (c_.terminate()) return 25;
    int t = 1 + 12 * c_.get(s + 1);
    if (c_.get(s + 2)) t += 4 + 4 * c_.get(s + 2 + islice);
    t += 2 * c_.get(s + 3 + islice);
    return t + c_.get(s + 3 + 2 * islice);
  }
  template <bool CB> int mbType() {  // inter type >= 0, or -1 - intra type
    const int ty = sl_->type;
    if (!CB) { const int t = b_.ue(), off = ty == 2 ? 0 : ty ? 23 : 5; if (t < 0 || t - off > 25) throw Bad{"mb_type"}; return t >= off ? -1 - (t - off) : t; }
    if (ty == 2) return -1 - intraTypeCabac(3, true);
    if (ty == 0) { if (c_.get(14)) return -1 - intraTypeCabac(17, false); return c_.get(15) ? 2 - c_.get(17) : 3 * c_.get(16); }
    const int inc = (A_ && !A_->skip && !A_->direct) + (B_ && !B_->skip && !B_->direct);
    if (!c_.get(27 + inc)) return 0;
    if (!c_.get(30)) return 1 + c_.get(32);
    int b = c_.get(31) << 3; b |= c_.get(32) << 2; b |= c_.get(32) << 1; b |= c_.get(32);
    if (b < 8) return b + 3;
    if (b == 13) return -1 - intraTypeCabac(32, false);
    if (b == 14) return 11;
    if (b == 15) return 22;
    return (b << 1 | c_.get(32)) - 4;
  }
  template <bool CB> int subType() {
    if (!CB) { const unsigned t = b_.ue(); if (t > (sl_->type ? 12u : 3u)) throw Bad{"sub_mb_type"}; return t; }
    if (!sl_->type) return c_.get(21) ? 0 : !c_.get(22) ? 1 : c_.get(23) ? 2 : 3;
    if (!c_.get(36)) return 0;
    if (!c_.get(37)) return 1 + c_.get(39);
    int t = 3;
    if (c_.get(38)) { if (c_.get(39)) return 11 + c_.get(39); t += 4; }
    t += 2 * c_.get(39);
    return t + c_.get(39);
  }
  template <bool CB> int refIdx(int l, int q) {
    const int n = sl_->num[l] << (mbaff_ && m_->field); int r = 0;
    if (n == 1) return 0;
    if (CB) {
      auto gt = [&](const Mb* m, int k) { return m ? (mbaff_ && !m_->field && m->field ? m->refGt1[l] : m->refGt0[l]) >> k & 1 : 0; };
      int a, b;
      if (q & 1) a = gt(m_, q ^ 1); else { int y; const Mb* m = n_.left((q >> 1) * 8, 16, &y); a = gt(m, (y >> 3) * 2 + 1); }
      b = gt(q & 2 ? m_ : B_, q ^ 2);
      int c = a + 2 * b;
      while (c_.get(54 + c)) { c = (c >> 2) + 4; if (++r > 32) break; }
    } else r = n == 2 ? !b_.bit() : (int)b_.ue();
    if (r < 0 || r >= n) throw Bad{"reference index"};
    return r;
  }
  void noteRef(int l, int mask, int r) { if (r > 0) m_->refGt0[l] |= mask; if (r > 1) m_->refGt1[l] |= mask; }
  int mvdCabac(int base, int sum) {
    if (!c_.get(base + (sum > 2) + (sum > 32))) return 0;
    int v = 1, c = 3;
    while (v < 9 && c_.get(base + c)) { if (v < 4) c++; v++; }
    if (v >= 9) { int k = 3; while (c_.bypass()) { v += 1 << k; if (++k > 24) throw Bad{"mvd"}; } while (k--) v += c_.bypass() << k; }
    return c_.bypass() ? -v : v;
  }
  template <bool CB> void readMv(int l, int x, int y, int w, int h, int r, const int* pred) {
    int d[2];
    if (CB) {
      int s[2] = {};
      auto sum = [&](const Mb* n, int b) {
        if (!n) return;
        s[0] += n->mvd[l][b][0];
        s[1] += !mixed(n) ? n->mvd[l][b][1] : m_->field ? n->mvd[l][b][1] >> 1 : n->mvd[l][b][1] << 1;
      };
      if (x) sum(m_, y * 4 + x - 1); else { int q; const Mb* n = n_.left(y * 4, 16, &q); sum(n, (q >> 2) * 4 + 3); }
      if (y) sum(m_, y * 4 - 4 + x); else sum(B_, 12 + x);
      for (int k = 0; k < 2; k++) d[k] = mvdCabac(k ? 47 : 40, s[k]);
      const uint8_t e[2] = {(uint8_t)std::min(255, abs(d[0])), (uint8_t)std::min(255, abs(d[1]))};
      for (int j = y; j < y + h; j++) for (int i = x; i < x + w; i++) memcpy(m_->mvd[l][j * 4 + i], e, 2);
    } else { d[0] = b_.se(); d[1] = b_.se(); }
    setBlock(l, x, y, w, h, r, (int16_t)(pred[0] + d[0]), (int16_t)(pred[1] + d[1]));
  }
  template <bool CB> void interMotion(int t, bool* t8ok) {
    static const uint8_t pairs[9][2] = {{1,1},{2,2},{1,2},{2,1},{1,3},{2,3},{3,1},{3,2},{3,3}};
    static const uint8_t bsub[13][2] = {{0,0},{1,0},{2,0},{3,0},{1,1},{1,2},{2,1},{2,2},{3,1},{3,2},{1,3},{2,3},{3,3}};
    Mb& m = *m_; const bool B = sl_->type == 1;
    fillCache();
    if (B && t == 0) { directMb(); *t8ok = direct8_; return; }
    if (t == (B ? 22 : 3) || (!B && t == 4)) {
      m.part = 3;
      int st[4], use[4], r[2][4]; bool any = false;
      for (int q = 0; q < 4; q++) {
        st[q] = subType<CB>(); use[q] = B ? bsub[st[q]][0] : 1; m.sub[q] = B ? bsub[st[q]][1] : st[q];
        if (B && !st[q]) { any = true; m.sub[q] = direct8_ ? 0 : 3; if (!direct8_) *t8ok = false; } else if (m.sub[q]) *t8ok = false;
      }
      int8_t dr[2][4]; int16_t dv[2][16][2];
      if (any) direct(dr, dv);
      for (int l = 0; l <= B; l++) for (int q = 0; q < 4; q++) { r[l][q] = -1; if (use[q] >> l & 1) { r[l][q] = !B && t == 4 ? 0 : refIdx<CB>(l, q); noteRef(l, 1 << q, r[l][q]); } }
      for (int l = 0; l <= B; l++) for (int q = 0; q < 4; q++) {
        const int x = (q & 1) * 2, y = (q >> 1) * 2;
        if (B && !st[q]) { applyDirect(dr, dv, l, q); continue; }
        if (r[l][q] < 0) { setBlock(l, x, y, 2, 2, -1, 0, 0); continue; }
        const int w = m.sub[q] >= 2 ? 1 : 2, h = m.sub[q] & 1 ? 1 : 2; int p[2];
        for (int j = 0; j < 2; j += h) for (int i = 0; i < 2; i += w) { predict(l, x + i, y + j, w, r[l][q], p); readMv<CB>(l, x + i, y + j, w, h, r[l][q], p); }
      }
      storeMotion();
      return;
    }
    int use[2] = {1, 1};
    if (!B) m.part = t;
    else if (t <= 3) { m.part = 0; use[0] = t; }
    else { m.part = t & 1 ? 2 : 1; use[0] = pairs[(t - 4) >> 1][0]; use[1] = pairs[(t - 4) >> 1][1]; }
    const int n = m.part ? 2 : 1; int r[2][2];
    static const uint8_t cover[3][2] = {{15, 0}, {3, 12}, {5, 10}};
    for (int l = 0; l <= B; l++) for (int i = 0; i < n; i++) { r[l][i] = -1; if (use[i] >> l & 1) { r[l][i] = refIdx<CB>(l, m.part == 1 ? i * 2 : i); noteRef(l, cover[m.part][i], r[l][i]); } }
    const int w = m.part == 2 ? 2 : 4, h = m.part == 1 ? 2 : 4;
    for (int l = 0; l <= B; l++) for (int i = 0; i < n; i++) {
      const int x = m.part == 2 ? i * 2 : 0, y = m.part == 1 ? i * 2 : 0, q = r[l][i]; int p[2];
      if (q < 0) { setBlock(l, x, y, w, h, -1, 0, 0); continue; }
      int hint = -1; const int16_t* hv = nullptr; int8_t hr = -2; int16_t dv[2];
      if (m.part == 1) hint = i ? at(-1, 2) : at(0, -1);
      if (m.part == 2) { hint = i ? at(4, -1) : at(-1, 0); if (i && rc_[l][hint] == -2) hint = at(1, -1); }
      if (hint >= 0) { hr = rc_[l][hint]; hv = vc_[l][hint]; }
      (void)dv;
      if (hv && hr == q) { p[0] = hv[0]; p[1] = hv[1]; } else predict(l, x, y, w, q, p);
      readMv<CB>(l, x, y, w, h, q, p);
    }
    storeMotion();
  }

  // ---- Residual blocks: fill pos_/lev_ with scan positions and levels, return the count.
  int blockCavlc(const Vlc& tok, int max) {
    Bits& b = b_;
    const int v = tok.read(b), n = v >> 2, t1 = v & 3;
    if (!n) return 0;
    if (n > max) throw Bad{"coefficient count"};
    int sl = n > 10 && t1 < 3;
    for (int i = 0; i < n; i++) {
      if (i < t1) { lev_[i] = b.bit() ? -1 : 1; continue; }
      int pre = 0;
      while (!b.bit()) if (++pre > 25) throw Bad{"level prefix"};
      int code = std::min(15, pre) << sl; const int size = pre == 14 && !sl ? 4 : pre >= 15 ? pre - 3 : sl;
      if (size) code += b.get(size);
      if (pre >= 15 && !sl) code += 15;
      if (pre >= 16) code += (1 << (pre - 3)) - 4096;
      if (i == t1 && t1 < 3) code += 2;
      lev_[i] = code & 1 ? (-code - 1) >> 1 : (code + 2) >> 1;
      if (!sl) sl = 1;
      if (abs(lev_[i]) > 3 << (sl - 1) && sl < 6) sl++;
    }
    const Vlcs& V = vlcs();
    int zeros = n < max ? (max == 4 ? V.tzDc[n - 1] : max == 8 ? V.tzDc2[n - 1] : V.tz[n - 1]).read(b) : 0, p = zeros + n - 1;
    if (p >= max) throw Bad{"zero run"};
    for (int i = 0; i < n; i++) {
      pos_[i] = p;
      const int run = zeros > 0 && i < n - 1 ? V.run[std::min(zeros, 7) - 1].read(b) : 0;
      zeros -= run; p -= run + 1;
      if (zeros < 0) throw Bad{"zero run"};
    }
    return n;
  }
  int blockCabac(int cat, int max, int cbfInc, int comp = 0) {
    static const int sig[2][6] = {{105, 120, 134, 149, 152, 402}, {277, 292, 306, 321, 324, 436}}, last[2][6] = {{166, 181, 195, 210, 213, 417}, {338, 353, 367, 382, 385, 451}}, lev[6] = {227, 237, 247, 257, 266, 426};
    const int own = cf_ == 3 ? 460 * comp : 0;
    if (cbfInc >= 0 && !c_.get(cat == 5 ? 1380 + comp * 4 + cbfInc : own + 85 + cat * 4 + cbfInc)) return 0;
    const int f = m_->field; const uint8_t* s8 = f ? kSig8Field : kSig8;
    Cabac::Fast c_(this->c_);
    int n = 0, i = 0;
    const bool two = cat == 3 && max == 8;  // averages of 4:2:2 colour
    for (; i < max - 1; i++) if (c_.get(own + sig[f][cat] + (cat == 5 ? s8[i] : two ? std::min(i / 2, 2) : i))) { scan_[n++] = i; if (c_.get(own + last[f][cat] + (cat == 5 ? kLast8[i] : two ? std::min(i / 2, 2) : i))) break; }
    if (i == max - 1) scan_[n++] = i;
    int one = 0, gt = 0;
    for (int k = 0; k < n; k++) {
      int v = 1; const int base = own + lev[cat];
      if (c_.get(base + (gt ? 0 : std::min(4, 1 + one)))) {
        const int c = base + 5 + std::min(4 - (cat == 3), gt);
        v = 2;
        while (v < 15 && c_.get(c)) v++;
        if (v == 15) { int e = 0; while (c_.bypass()) { v += 1 << e; if (++e > 24) throw Bad{"level"}; } while (e--) v += c_.bypass() << e; }
        gt++;
      } else one++;
      pos_[k] = scan_[n - 1 - k];
      lev_[k] = c_.bypass() ? -v : v;
    }
    return n;
  }
  const Vlc& token(int na, int nb) const { const int n = na >= 0 && nb >= 0 ? (na + nb + 1) >> 1 : na >= 0 ? na : nb >= 0 ? nb : 0; return vlcs().tok[n < 2 ? 0 : n < 4 ? 1 : n < 8 ? 2 : 3]; }
  template <bool CB> int lumaBlock(int x, int y, int cat, int max, int comp) {
    int na = -1, nb = -1;
    // A whole 8x8 block only looks at neighbours that are whole too.
    auto count = [&](const Mb* n, int b) { return cat == 5 && !n->t8 && n->kind != kPcm ? 0 : n->nnz[comp][b]; };
    if (x) na = m_->nnz[comp][y * 4 + x - 1]; else { int q; const Mb* a = n_.left(y * 4, 16, &q); if (a) na = count(a, (q >> 2) * 4 + 3); }
    if (y) nb = m_->nnz[comp][y * 4 - 4 + x]; else if (B_) nb = count(B_, 12 + x);
    if (CB) { const int d = m_->intra(); return blockCabac(cat, max, (na < 0 ? d : !!na) + 2 * (nb < 0 ? d : !!nb), comp); }
    return blockCavlc(token(na, nb), max);
  }
  template <bool CB> int dcBlock(int bit, int cat, int max) {
    if (CB) {
      auto f = [&](const Mb* m) { return m ? m->dcFlags >> bit & 1 : (int)m_->intra(); };
      const int n = blockCabac(cat, max, f(A_) + 2 * f(B_), cat ? 0 : bit);
      if (n) m_->dcFlags |= 1 << bit;
      return n;
    }
    if (cat == 3) return blockCavlc(max == 8 ? vlcs().tokDc2 : vlcs().tokDc, max);
    int q; const Mb* a = n_.left(0, 16, &q);
    return blockCavlc(token(a ? a->nnz[bit][(q >> 2) * 4 + 3] : -1, B_ ? B_->nnz[bit][12] : -1), 16);
  }
  template <bool CB> void residual() {
    room();
    m_->raw = lossless_ && m_->qp + off_ == 0;
    for (int c = 0; c < (cf_ == 3 ? 3 : 1); c++) fullPlane<CB>(c);
    if (m_->cbp >> 4) colour<CB>();
  }
  template <bool CB> void fullPlane(int comp) {
    Mb& m = *m_; const int inter = !m.intra(), qp = (comp ? chromaQp(*pps_, m.qp, comp - 1, off_) : m.qp) + off_; const bool raw = m.raw;
    const uint8_t *z4 = m.field ? kField4 : kZig4, *z8 = m.field ? kField8 : kZig8;
    int32_t* const o0 = &p_.coef[(size_t)(m.coef - 1) * size_ + comp * 256]; uint8_t* const nnz = m.nnz[comp]; uint16_t& nz = m.nz[comp];
    if (m.kind == kI16) {
      const int n = dcBlock<CB>(comp, 0, 16); int c[16] = {}, t[16];
      const int32_t* L = pps_->l4[comp][qp];
      if (n && raw) for (int i = 0; i < n; i++) { const int r = z4[pos_[i]]; o0[blkOf(r & 3, r >> 2) * 16] = lev_[i]; }
      else if (n) {
        for (int i = 0; i < n; i++) c[z4[pos_[i]]] = lev_[i];
        for (int i = 0; i < 4; i++) { const int *r = c + i * 4, a = r[0] + r[1], b = r[0] - r[1], d = r[2] + r[3], e = r[2] - r[3]; t[i * 4] = a + d; t[i * 4 + 1] = a - d; t[i * 4 + 2] = b - e; t[i * 4 + 3] = b + e; }
        for (int i = 0; i < 4; i++) { const int a = t[i] + t[4 + i], b = t[i] - t[4 + i], d = t[8 + i] + t[12 + i], e = t[8 + i] - t[12 + i]; c[i] = a + d; c[4 + i] = a - d; c[8 + i] = b - e; c[12 + i] = b + e; }
        for (int k = 0; k < 16; k++) o0[k * 16] = sat(((int64_t)c[blkY(k) * 4 + blkX(k)] * L[0] + 32) >> 6);
      }
    }
    for (int q = 0; q < 4; q++) {
      if (!(m.cbp >> q & 1)) continue;
      const int x0 = (q & 1) * 2, y0 = (q >> 1) * 2;
      if (m.t8 && CB) {
        const int32_t* L = pps_->l8[comp * 2 + inter][qp];
        const int n = cf_ == 3 ? lumaBlock<CB>(x0, y0, 5, 64, comp) : blockCabac(5, 64, -1);
        for (int i = 0; i < n; i++) { const int r = z8[pos_[i]]; o0[q * 64 + r] = raw ? lev_[i] : sat(((int64_t)lev_[i] * L[r] + 32) >> 6); }
        for (int k = 0; k < 4; k++) nnz[(y0 + (k >> 1)) * 4 + x0 + (k & 1)] = std::min(n, 16);
        if (n) nz |= 0x33 << (y0 * 4 + x0);
        continue;
      }
      for (int k = 0; k < 4; k++) {
        const int x = x0 + (k & 1), y = y0 + (k >> 1), r4 = y * 4 + x; int n;
        if (m.t8) {
          const int32_t* L = pps_->l8[comp * 2 + inter][qp];
          n = lumaBlock<CB>(x, y, 2, 16, comp);
          for (int i = 0; i < n; i++) { const int r = z8[pos_[i] * 4 + k]; o0[q * 64 + r] = raw ? lev_[i] : sat(((int64_t)lev_[i] * L[r] + 32) >> 6); }
          if (n) nz |= 0x33 << (y0 * 4 + x0);
        } else {
          const int ac = m.kind == kI16; const int32_t* L = pps_->l4[inter * 3 + comp][qp]; int32_t* o = o0 + (q * 4 + k) * 16;
          n = lumaBlock<CB>(x, y, ac ? 1 : 2, 16 - ac, comp);
          for (int i = 0; i < n; i++) { const int r = z4[pos_[i] + ac]; o[r] = raw ? lev_[i] : sat(((int64_t)lev_[i] * L[r] + 8) >> 4); }
          if (n) nz |= 1 << r4;
        }
        nnz[r4] = n;
      }
    }
  }
  static int blkOf(int x, int y) { return (x & 1) | (y & 1) << 1 | (x & 2) << 1 | (y & 2) << 2; }
  template <bool CB> void colour() {
    Mb& m = *m_; const int inter = !m.intra(), blocks = cf_ == 2 ? 8 : 4, lines = blocks * 2; const bool raw = m.raw;
    const uint8_t* z4 = m.field ? kField4 : kZig4;
    int32_t* const o0 = &p_.coef[(size_t)(m.coef - 1) * size_];
    for (int c = 0; c < 2; c++) {
      const int n = dcBlock<CB>(1 + c, 3, blocks); int v[8] = {};
      if (!n) continue;
      static const uint8_t tall[8] = {0, 2, 1, 4, 6, 3, 5, 7};  // order of the eight averages, as rows of two
      for (int i = 0; i < n; i++) v[blocks == 8 ? tall[pos_[i]] : pos_[i]] = lev_[i];
      if (raw) { for (int k = 0; k < blocks; k++) o0[256 + (c * blocks + k) * 16] = v[k]; continue; }
      if (blocks == 8) {
        const int L = pps_->l4[inter * 3 + 1 + c][chromaQp(*pps_, m.qp, c, off_) + off_ + 3][0];
        int t[8];
        for (int k = 0; k < 2; k++) {
          const int a = v[k], b = v[2 + k], d = v[4 + k], e = v[6 + k];
          t[k] = a + b + d + e; t[2 + k] = a + b - d - e; t[4 + k] = a - b - d + e; t[6 + k] = a - b + d - e;
        }
        for (int k = 0; k < 8; k++) { const int a = t[k & ~1], b = t[k | 1]; o0[256 + (c * 8 + k) * 16] = sat(((int64_t)(k & 1 ? a - b : a + b) * L + 32) >> 6); }
        continue;
      }
      const int L = pps_->l4[inter * 3 + 1 + c][chromaQp(*pps_, m.qp, c, off_) + off_][0];
      const int f[4] = {v[0] + v[1] + v[2] + v[3], v[0] - v[1] + v[2] - v[3], v[0] + v[1] - v[2] - v[3], v[0] - v[1] - v[2] + v[3]};
      for (int k = 0; k < 4; k++) o0[256 + c * 64 + k * 16] = sat((int64_t)f[k] * L >> 5);
    }
    if (m.cbp >> 4 < 2) return;
    for (int c = 0; c < 2; c++) for (int k = 0; k < blocks; k++) {
      int na = -1, nb = -1; const int d = m.intra(); int n;
      if (k & 1) na = m.cnz[c][k ^ 1]; else { int q; const Mb* a = n_.left((k >> 1) * 4, lines, &q); if (a) na = a->cnz[c][(q >> 2) * 2 + 1]; }
      if (k > 1) nb = m.cnz[c][k - 2]; else if (B_) nb = B_->cnz[c][blocks - 2 + k];
      if (CB) n = blockCabac(4, 15, (na < 0 ? d : !!na) + 2 * (nb < 0 ? d : !!nb)); else n = blockCavlc(token(na, nb), 15);
      const int32_t* L = pps_->l4[inter * 3 + 1 + c][chromaQp(*pps_, m.qp, c, off_) + off_]; int32_t* o = o0 + 256 + (c * blocks + k) * 16;
      for (int i = 0; i < n; i++) { const int r = z4[pos_[i] + 1]; o[r] = raw ? lev_[i] : sat(((int64_t)lev_[i] * L[r] + 8) >> 4); }
      m.cnz[c][k] = n;
    }
  }
  int32_t sat(int64_t v) const { const int64_t l = 1ll << (depth_ + 14); return (int32_t)(v < -l ? -l : v > l - 1 ? l - 1 : v); }
  int32_t* room() { const size_t at = p_.coef.size(); p_.coef.resize(at + size_); m_->coef = (uint32_t)(at / size_) + 1; return &p_.coef[at]; }

  template <bool CB> void macroblock() {
    Mb& m = *m_;
    int t = mbType<CB>(); bool t8ok = true;
    if (t < 0) {
      t = -1 - t;
      memset(m.ref, -1, sizeof m.ref); memset(m.refId, -1, sizeof m.refId); memset(m.mv, 0, sizeof m.mv);
      if (t == 25) { pcm<CB>(); return; }
      if (t) { m.kind = kI16; m.i16 = (t - 1) & 3; m.cbp = ((t - 1) / 4 % 3) << 4 | (t >= 13 ? 15 : 0); }
      else { m.kind = kI4; if (pps_->t8 && transform8<CB>()) { m.kind = kI8; m.t8 = true; } intraModes<CB>(); }
      if (!plain_) m.chroma = chromaMode<CB>();
    } else interMotion<CB>(t, &t8ok);
    if (m.kind != kI16) {
      if (CB) {
        int c = 0;
        for (int q = 0; q < 4; q++) {
          auto z = [&](const Mb* n, int k) { return n ? !(n->cbp >> k & 1) : 0; };
          int a, b;
          if (q & 1) a = !(c >> (q ^ 1) & 1); else { int y; const Mb* n = n_.left((q >> 1) * 8, 16, &y); a = z(n, (y >> 3) * 2 + 1); }
          b = q & 2 ? !(c >> (q ^ 2) & 1) : z(B_, q ^ 2);
          c |= c_.get(73 + a + 2 * b) << q;
        }
        if (!plain_) { const int a = A_ ? A_->cbp >> 4 : 0, b = B_ ? B_->cbp >> 4 : 0; if (c_.get(77 + !!a + 2 * !!b)) c |= (1 + c_.get(81 + (a == 2) + 2 * (b == 2))) << 4; }
        m.cbp = c;
      } else {
        const unsigned v = b_.ue();
        if (v > (plain_ ? 15u : 47u)) throw Bad{"coded_block_pattern"};
        m.cbp = plain_ ? (m.intra() ? kCbpIntraMono[v] : kCbpInterMono[v]) : m.intra() ? kCbpIntra[v] : kCbpInter[v];
      }
      if (!m.intra() && (m.cbp & 15) && pps_->t8 && t8ok) m.t8 = transform8<CB>();
    }
    if (m.cbp || m.kind == kI16) {
      int d;
      if (CB) { int c = lastDqp_, v = 0; while (c_.get(60 + c)) { c = 2 + (c >> 1); if (++v > 130) throw Bad{"mb_qp_delta"}; } d = v & 1 ? (v + 1) >> 1 : -(v >> 1); } else d = b_.se();
      if (abs(d) > 26 + off_ / 2) throw Bad{"mb_qp_delta"};
      lastDqp_ = d != 0;
      qp_ = (qp_ + d + 52 + 2 * off_) % (52 + off_) - off_;
      m.qp = qp_;
      residual<CB>();
    } else lastDqp_ = false;
  }
  template <bool CB> bool transform8() { return CB ? c_.get(399 + (A_ && A_->t8) + (B_ && B_->t8)) : b_.bit(); }
  template <bool CB> int chromaMode() {
    if (!CB) { const unsigned v = b_.ue(); if (v > 3) throw Bad{"chroma mode"}; return v; }
    if (!c_.get(64 + (A_ && A_->chroma) + (B_ && B_->chroma))) return 0;
    if (!c_.get(67)) return 1;
    return 2 + c_.get(67);
  }
  template <bool CB> void intraModes() {
    Mb& m = *m_; const int n = m.t8 ? 4 : 16;
    auto mode = [&](const Mb* p, int b) { if (!p || (!p->intra() && pps_->constrainedIntra)) return -1; return p->kind == kI4 || p->kind == kI8 ? (int)p->ipred[b] : 2; };
    for (int i = 0; i < n; i++) {
      const int k = m.t8 ? i * 4 : i, x = blkX(k), y = blkY(k); int a;
      if (x) a = mode(&m, y * 4 + x - 1); else { int q; const Mb* p = n_.left(y * 4, 16, &q); a = mode(p, (q >> 2) * 4 + 3); }
      const int b = y ? mode(&m, y * 4 - 4 + x) : mode(B_, 12 + x);
      int p = a < 0 || b < 0 ? 2 : std::min(a, b);
      if (CB ? !c_.get(68) : !b_.bit()) { int r; if (CB) { r = c_.get(69); r |= c_.get(69) << 1; r |= c_.get(69) << 2; } else r = b_.get(3); p = r + (r >= p); }
      for (int j = 0; j < (m.t8 ? 2 : 1); j++) for (int l = 0; l < (m.t8 ? 2 : 1); l++) m.ipred[(y + j) * 4 + x + l] = p;
    }
  }
  template <bool CB> void pcm() {
    Mb& m = *m_; const int n = cf_ ? size_ : 256;
    Bits b(b_.data(), b_.size() / 8);
    b.skip((CB ? c_.rawPos() : (b_.pos() + 7) / 8) * 8);
    int32_t* o = room();
    for (int i = 0; i < n; i++) o[i] = b.get(depth_);
    if (b.overrun()) throw Bad{"PCM data"};
    if (CB) c_.init(b_.data(), b_.size() / 8, (b.pos() + 7) / 8); else b_ = b;
    m.kind = kPcm; m.qp = 0; m.cbp = plain_ ? 15 : 0x2f; m.dcFlags = 7;
    memset(m.nnz, 16, sizeof m.nnz); memset(m.cnz, 16, sizeof m.cnz);
    lastDqp_ = false;
  }

  Picture& p_; Store& st_;
  const int w_, h_, depth_, off_; const int cf_, size_; const bool plain_, lossless_, direct8_, mbaff_, fieldPic_;
  Slice* sl_ = nullptr; const Pps* pps_ = nullptr; Bits b_; Cabac c_;
  int x_ = 0, y_ = 0, sid_ = 0, qp_ = 0; bool lastDqp_ = false;
  Mb* m_ = nullptr; const Mb *A_ = nullptr, *B_ = nullptr; Around n_;
  int8_t rc_[2][40]; int16_t vc_[2][40][2]; uint8_t pos_[64], scan_[64]; int lev_[64];
};
