  // ---- Stage 1: bitstream -> macroblock records (included inside class H264)
  static int at(int x, int y) { return (y + 1) * 8 + x + 1; }

  template <bool CB>
  void sliceData(int first) {
    mbi_ = first;
    try {
      const int total = w_ * h_;
      int run = -1;
      for (;; mbi_++) {
        if (mbi_ >= total) throw Bad{"too many macroblocks"};
        beginMb();
        bool skip = false;
        if (sl_->type != 2) {
          if (CB) skip = c_.get((sl_->type ? 24 : 11) + (A_ && !A_->skip) + (B_ && !B_->skip));
          else {
            if (run < 0) run = b_.ue();
            skip = run > 0;
            run--;
          }
        }
        if (skip) skipMb(); else macroblock<CB>();
        if (CB) {
          if (c_.overrun()) throw Bad{"slice data"};
          if (c_.terminate()) return;
        } else {
          if (b_.overrun()) throw Bad{"slice data"};
          if (run > 0) continue;
          if (!b_.more()) return;
        }
      }
    } catch (const Bad&) {
      if (mbi_ < w_ * h_) cur_->mb[mbi_].bad = true;
      throw;
    }
  }

  void beginMb() {
    Mb& m = cur_->mb[mbi_];
    if (m.slice >= 0) memset(&cur_->coef[(size_t)mbi_ * 384], 0, 768);
    m = Mb();
    m_c_ = &m;
    m.slice = sid_;
    m.qp = qp_;
    coef_ = &cur_->coef[(size_t)mbi_ * 384];
    int x = mbi_ % w_;
    auto nb = [&](bool ok, int d) -> Mb* { Mb* p = ok && mbi_ >= d ? &m - d : nullptr; return p && p->slice == sid_ ? p : nullptr; };
    A_ = nb(x > 0, 1); B_ = nb(true, w_); C_ = nb(x < w_ - 1, w_ - 1); D_ = nb(x > 0, w_ + 1);
  }

  void fillCache() {
    for (int l = 0; l <= sl_->type; l++) {
      memset(rc_[l], -2, 40);
      memset(vc_[l], 0, sizeof vc_[l]);
      auto put = [&](const Mb* n, int x, int y, int b) {
        if (!n) return;
        int i = at(x, y), r = n->ref[l][(b >> 3) * 2 + (b >> 1 & 1)];
        rc_[l][i] = n->intra() ? -1 : r;
        if (rc_[l][i] >= 0) { vc_[l][i][0] = n->mv[l][b][0]; vc_[l][i][1] = n->mv[l][b][1]; }
      };
      for (int k = 0; k < 4; k++) { put(A_, -1, k, k * 4 + 3); put(B_, k, -1, 12 + k); }
      put(C_, 4, -1, 12); put(D_, -1, -1, 15);
    }
  }
  void setBlock(int l, int x, int y, int w, int h, int ref, int mx, int my) {
    for (int j = y; j < y + h; j++) for (int i = x; i < x + w; i++) {
      int k = at(i, j);
      rc_[l][k] = ref; vc_[l][k][0] = mx; vc_[l][k][1] = my;
    }
  }
  void predict(int l, int x, int y, int w, int ref, int* o) const {
    int a = at(x - 1, y), b = at(x, y - 1), c = at(x + w, y - 1);
    if (rc_[l][c] == -2) c = at(x - 1, y - 1);
    int ra = rc_[l][a], rb = rc_[l][b], rd = rc_[l][c], n = (ra == ref) + (rb == ref) + (rd == ref);
    int pick = n == 1 ? (ra == ref ? a : rb == ref ? b : c) : rb == -2 && rd == -2 && ra != -2 ? a : -1;
    for (int k = 0; k < 2; k++) o[k] = pick >= 0 ? vc_[l][pick][k] : median(vc_[l][a][k], vc_[l][b][k], vc_[l][c][k]);
  }
  void storeMotion() {
    Mb& m = *m_c_;
    for (int l = 0; l < 2; l++) {
      if (l > sl_->type) { memset(m.ref[l], -1, 4); memset(m.refId[l], -1, 16); memset(m.mv[l], 0, 64); continue; }
      for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) { m.mv[l][y * 4 + x][0] = vc_[l][at(x, y)][0]; m.mv[l][y * 4 + x][1] = vc_[l][at(x, y)][1]; }
      for (int k = 0; k < 4; k++) {
        int r = rc_[l][at((k & 1) * 2, (k >> 1) * 2)];
        m.ref[l][k] = r; m.refId[l][k] = r >= 0 ? sl_->list[l][r]->id : -1;
      }
    }
  }

  // ---- Direct prediction
  void setupDirect(Slice& sl) {
    for (int i = 0; i < sl.num[0]; i++) {
      const Pic &a = *sl.list[0][i], &b = *sl.list[1][0];
      scale_[i] = a.longIdx >= 0 || a.poc == b.poc ? INT_MAX : distScale(a.poc, b.poc);
    }
  }
  void direct(int8_t ref[2][4], int16_t mv[2][16][2]) {
    const Pic& cp = *sl_->list[1][0];
    const Mb& col = cp.mb[mbi_];
    bool d8 = active_->direct8;
    auto corner = [&](int b) { return d8 ? (b & 8 ? 12 : 0) + (b & 2 ? 3 : 0) : b; };
    if (sl_->spatial) {
      int r[2], p[2][2] = {};
      for (int l = 0; l < 2; l++) {
        int c = rc_[l][at(4, -1)];
        if (c == -2) c = rc_[l][at(-1, -1)];
        unsigned best = std::min<unsigned>(rc_[l][at(-1, 0)] < 0 ? 99 : rc_[l][at(-1, 0)], rc_[l][at(0, -1)] < 0 ? 99 : rc_[l][at(0, -1)]);
        best = std::min<unsigned>(best, c < 0 ? 99 : c);
        r[l] = best == 99 ? -1 : (int)best;
        if (r[l] >= 0) predict(l, 0, 0, 4, r[l], p[l]);
      }
      bool none = r[0] < 0 && r[1] < 0;
      if (none) r[0] = r[1] = 0;
      for (int b = 0; b < 16; b++) {
        int k = corner(b), q = (b >> 3) * 2 + (b >> 1 & 1);
        bool zero = false;
        if (cp.longIdx < 0 && !col.intra()) {
          int cl = col.ref[0][q] >= 0 ? 0 : 1;
          const int16_t* v = col.mv[cl][k];
          zero = col.ref[cl][q] == 0 && v[0] >= -1 && v[0] <= 1 && v[1] >= -1 && v[1] <= 1;
        }
        for (int l = 0; l < 2; l++) {
          ref[l][q] = r[l];
          bool z = none || r[l] < 0 || (r[l] == 0 && zero);
          mv[l][b][0] = z ? 0 : p[l][0]; mv[l][b][1] = z ? 0 : p[l][1];
        }
      }
    } else {
      for (int b = 0; b < 16; b++) {
        int k = corner(b), q = (b >> 3) * 2 + (b >> 1 & 1), r = 0;
        int v[2] = {};
        if (!col.intra()) {
          int cl = col.ref[0][q] >= 0 ? 0 : 1, id = col.refId[cl][q];
          v[0] = col.mv[cl][k][0]; v[1] = col.mv[cl][k][1];
          for (int i = 0; i < sl_->num[0]; i++) if (sl_->list[0][i]->id == id) { r = i; break; }
        }
        ref[0][q] = r; ref[1][q] = 0;
        for (int c = 0; c < 2; c++) {
          if (scale_[r] == INT_MAX) { mv[0][b][c] = v[c]; mv[1][b][c] = 0; }
          else { mv[0][b][c] = (scale_[r] * v[c] + 128) >> 8; mv[1][b][c] = mv[0][b][c] - v[c]; }
        }
      }
    }
  }
  void applyDirect(int8_t ref[2][4], int16_t mv[2][16][2], int l, int q) {
    for (int k = 0; k < 4; k++) {
      int x = (q & 1) * 2 + (k & 1), y = (q >> 1) * 2 + (k >> 1), b = y * 4 + x;
      setBlock(l, x, y, 1, 1, ref[l][q], mv[l][b][0], mv[l][b][1]);
    }
  }
  void directMb() {
    int8_t r[2][4]; int16_t v[2][16][2];
    direct(r, v);
    bool same = true;
    for (int l = 0; l < 2; l++) {
      for (int q = 0; q < 4; q++) { applyDirect(r, v, l, q); same &= r[l][q] == r[l][0]; }
      for (int b = 1; b < 16; b++) same &= v[l][b][0] == v[l][0][0] && v[l][b][1] == v[l][0][1];
    }
    Mb& m = *m_c_;
    m.direct = true;
    m.part = same ? 0 : 3;
    for (auto& s : m.sub) s = active_->direct8 ? 0 : 3;
    storeMotion();
  }

  void skipMb() {
    Mb& m = *m_c_;
    m.skip = true; lastDqp_ = false;
    fillCache();
    if (sl_->type == 1) { directMb(); return; }
    int v[2] = {}, a = at(-1, 0), b = at(0, -1);
    auto still = [&](int i) { return rc_[0][i] == 0 && !vc_[0][i][0] && !vc_[0][i][1]; };
    if (A_ && B_ && !still(a) && !still(b)) predict(0, 0, 0, 4, 0, v);
    setBlock(0, 0, 0, 4, 4, 0, v[0], v[1]);
    storeMotion();
  }

  // ---- Syntax elements
  int intraTypeCabac(int base, bool islice) {
    int s = base;
    if (islice) {
      int inc = (A_ && A_->kind != kI4 && A_->kind != kI8) + (B_ && B_->kind != kI4 && B_->kind != kI8);
      if (!c_.get(s + inc)) return 0;
      s += 2;
    } else if (!c_.get(s)) return 0;
    if (c_.terminate()) return 25;
    int t = 1 + 12 * c_.get(s + 1);
    if (c_.get(s + 2)) t += 4 + 4 * c_.get(s + 2 + islice);
    t += 2 * c_.get(s + 3 + islice);
    return t + c_.get(s + 3 + 2 * islice);
  }
  // Returns inter type >= 0, or -1 - intraType.
  template <bool CB>
  int mbType() {
    int ty = sl_->type;
    if (!CB) {
      int t = b_.ue(), off = ty == 2 ? 0 : ty ? 23 : 5;
      if (t - off > 25) throw Bad{"mb_type"};
      return t >= off ? -1 - (t - off) : t;
    }
    if (ty == 2) return -1 - intraTypeCabac(3, true);
    if (ty == 0) {
      if (c_.get(14)) return -1 - intraTypeCabac(17, false);
      return c_.get(15) ? 2 - c_.get(17) : 3 * c_.get(16);
    }
    int inc = (A_ && !A_->skip && !A_->direct) + (B_ && !B_->skip && !B_->direct);
    if (!c_.get(27 + inc)) return 0;
    if (!c_.get(30)) return 1 + c_.get(32);
    int b = c_.get(31) << 3; b |= c_.get(32) << 2; b |= c_.get(32) << 1; b |= c_.get(32);
    if (b < 8) return b + 3;
    if (b == 13) return -1 - intraTypeCabac(32, false);
    if (b == 14) return 11;
    if (b == 15) return 22;
    return (b << 1 | c_.get(32)) - 4;
  }
  template <bool CB>
  int subType() {
    if (!CB) { unsigned t = b_.ue(); if (t > (sl_->type ? 12u : 3u)) throw Bad{"sub_mb_type"}; return t; }
    if (!sl_->type) return c_.get(21) ? 0 : !c_.get(22) ? 1 : c_.get(23) ? 2 : 3;
    if (!c_.get(36)) return 0;
    if (!c_.get(37)) return 1 + c_.get(39);
    int t = 3;
    if (c_.get(38)) { if (c_.get(39)) return 11 + c_.get(39); t += 4; }
    t += 2 * c_.get(39);
    return t + c_.get(39);
  }
  template <bool CB>
  int refIdx(int l, int q) {
    int n = sl_->num[l], r = 0;
    if (n == 1) return 0;
    if (CB) {
      auto gt = [&](const Mb* m, int k) { return m ? m->refGt0[l] >> k & 1 : 0; };
      int c = gt(q & 1 ? m_c_ : A_, q ^ 1) + 2 * gt(q & 2 ? m_c_ : B_, q ^ 2);
      while (c_.get(54 + c)) { c = (c >> 2) + 4; if (++r > 32) break; }
    } else r = n == 2 ? !b_.bit() : (int)b_.ue();
    if (r < 0 || r >= n) throw Bad{"reference index"};
    return r;
  }
  int mvdCabac(int base, int sum) {
    if (!c_.get(base + (sum > 2) + (sum > 32))) return 0;
    int v = 1, c = 3;
    while (v < 9 && c_.get(base + c)) { if (v < 4) c++; v++; }
    if (v >= 9) {
      int k = 3;
      while (c_.bypass()) { v += 1 << k; if (++k > 24) throw Bad{"mvd"}; }
      while (k--) v += c_.bypass() << k;
    }
    return c_.bypass() ? -v : v;
  }
  template <bool CB>
  void readMv(int l, int x, int y, int w, int h, int ref, const int* pred) {
    int d[2];
    if (CB) {
      const Mb* a = x ? m_c_ : A_; const Mb* b = y ? m_c_ : B_;
      const uint8_t* pa = a ? a->mvd[l][y * 4 + (x + 3) % 4] : nullptr; const uint8_t* pb = b ? b->mvd[l][(y + 3) % 4 * 4 + x] : nullptr;
      for (int k = 0; k < 2; k++) d[k] = mvdCabac(k ? 47 : 40, (pa ? pa[k] : 0) + (pb ? pb[k] : 0));
      uint8_t e[2] = {(uint8_t)std::min(255, abs(d[0])), (uint8_t)std::min(255, abs(d[1]))};
      for (int j = y; j < y + h; j++) for (int i = x; i < x + w; i++) memcpy(m_c_->mvd[l][j * 4 + i], e, 2);
    } else { d[0] = b_.se(); d[1] = b_.se(); }
    setBlock(l, x, y, w, h, ref, (int16_t)(pred[0] + d[0]), (int16_t)(pred[1] + d[1]));
  }

  template <bool CB>
  void interMotion(int t, bool* t8ok) {
    static const uint8_t pairs[9][2] = {{1,1},{2,2},{1,2},{2,1},{1,3},{2,3},{3,1},{3,2},{3,3}};
    static const uint8_t bsub[13][2] = {{0,0},{1,0},{2,0},{3,0},{1,1},{1,2},{2,1},{2,2},{3,1},{3,2},{1,3},{2,3},{3,3}};
    Mb& m = *m_c_;
    const bool B = sl_->type == 1;
    fillCache();
    if (B && t == 0) { directMb(); *t8ok = active_->direct8; return; }
    if (t == (B ? 22 : 3) || (!B && t == 4)) {
      m.part = 3;
      int st[4], use[4], ref[2][4];
      bool anyDirect = false;
      for (int q = 0; q < 4; q++) {
        st[q] = subType<CB>();
        use[q] = B ? bsub[st[q]][0] : 1;
        m.sub[q] = B ? bsub[st[q]][1] : st[q];
        if (B && !st[q]) { anyDirect = true; m.sub[q] = active_->direct8 ? 0 : 3; if (!active_->direct8) *t8ok = false; }
        else if (m.sub[q]) *t8ok = false;
      }
      int8_t dr[2][4]; int16_t dv[2][16][2];
      if (anyDirect) direct(dr, dv);
      for (int l = 0; l <= B; l++) for (int q = 0; q < 4; q++) {
        ref[l][q] = -1;
        if (use[q] >> l & 1) { ref[l][q] = !B && t == 4 ? 0 : refIdx<CB>(l, q); m.refGt0[l] |= (ref[l][q] > 0) << q; }
      }
      for (int l = 0; l <= B; l++) for (int q = 0; q < 4; q++) {
        int x = (q & 1) * 2, y = (q >> 1) * 2;
        if (B && !st[q]) { applyDirect(dr, dv, l, q); continue; }
        if (ref[l][q] < 0) { setBlock(l, x, y, 2, 2, -1, 0, 0); continue; }
        int w = m.sub[q] >= 2 ? 1 : 2, h = m.sub[q] & 1 ? 1 : 2, p[2];
        for (int j = 0; j < 2; j += h) for (int i = 0; i < 2; i += w) {
          predict(l, x + i, y + j, w, ref[l][q], p);
          readMv<CB>(l, x + i, y + j, w, h, ref[l][q], p);
        }
      }
      storeMotion();
      return;
    }
    int use[2] = {1, 1};
    if (!B) m.part = t;
    else if (t <= 3) { m.part = 0; use[0] = t; }
    else { m.part = t & 1 ? 2 : 1; use[0] = pairs[(t - 4) >> 1][0]; use[1] = pairs[(t - 4) >> 1][1]; }
    int n = m.part ? 2 : 1, ref[2][2];
    static const uint8_t cover[3][2] = {{15, 0}, {3, 12}, {5, 10}};
    for (int l = 0; l <= B; l++) for (int i = 0; i < n; i++) {
      ref[l][i] = -1;
      if (use[i] >> l & 1) { ref[l][i] = refIdx<CB>(l, m.part == 1 ? i * 2 : i); if (ref[l][i] > 0) m.refGt0[l] |= cover[m.part][i]; }
    }
    int w = m.part == 2 ? 2 : 4, h = m.part == 1 ? 2 : 4;
    for (int l = 0; l <= B; l++) for (int i = 0; i < n; i++) {
      int x = m.part == 2 ? i * 2 : 0, y = m.part == 1 ? i * 2 : 0, r = ref[l][i], p[2];
      if (r < 0) { setBlock(l, x, y, w, h, -1, 0, 0); continue; }
      int hint = -1;
      if (m.part == 1) hint = i ? at(-1, 2) : at(0, -1);
      if (m.part == 2) { hint = i ? at(4, -1) : at(-1, 0); if (i && rc_[l][hint] == -2) hint = at(1, -1); }
      if (hint >= 0 && rc_[l][hint] == r) { p[0] = vc_[l][hint][0]; p[1] = vc_[l][hint][1]; }
      else predict(l, x, y, w, r, p);
      readMv<CB>(l, x, y, w, h, r, p);
    }
    storeMotion();
  }

  // ---- Residual blocks: fill pos_/lev_ with scan positions and levels, return the count.
  int blockCavlc(const Vlc& tok, int max) {
    Bits& b = b_;
    int v = tok.read(b), n = v >> 2, t1 = v & 3;
    if (!n) return 0;
    if (n > max) throw Bad{"coefficient count"};
    int sl = n > 10 && t1 < 3;
    for (int i = 0; i < n; i++) {
      if (i < t1) { lev_[i] = b.bit() ? -1 : 1; continue; }
      int pre = 0;
      while (!b.bit()) if (++pre > 25) throw Bad{"level prefix"};
      int code = std::min(15, pre) << sl, size = pre == 14 && !sl ? 4 : pre >= 15 ? pre - 3 : sl;
      if (size) code += b.get(size);
      if (pre >= 15 && !sl) code += 15;
      if (pre >= 16) code += (1 << (pre - 3)) - 4096;
      if (i == t1 && t1 < 3) code += 2;
      lev_[i] = code & 1 ? (-code - 1) >> 1 : (code + 2) >> 1;
      if (!sl) sl = 1;
      if (abs(lev_[i]) > 3 << (sl - 1) && sl < 6) sl++;
    }
    const Vlcs& V = vlcs();
    int zeros = n < max ? (max == 4 ? V.tzDc[n - 1] : V.tz[n - 1]).read(b) : 0;
    int p = zeros + n - 1;
    if (p >= max) throw Bad{"zero run"};
    for (int i = 0; i < n; i++) {
      pos_[i] = p;
      int run = zeros > 0 && i < n - 1 ? V.run[std::min(zeros, 7) - 1].read(b) : 0;
      zeros -= run; p -= run + 1;
      if (zeros < 0) throw Bad{"zero run"};
    }
    return n;
  }
  int blockCabac(int cat, int max, int cbfInc) {
    static const int sig[6] = {105, 120, 134, 149, 152, 402}, last[6] = {166, 181, 195, 210, 213, 417}, lev[6] = {227, 237, 247, 257, 266, 426};
    if (cbfInc >= 0 && !c_.get(85 + cat * 4 + cbfInc)) return 0;
    int n = 0, i = 0;
    for (; i < max - 1; i++)
      if (c_.get(sig[cat] + (cat == 5 ? kSig8[i] : i))) {
        scan_[n++] = i;
        if (c_.get(last[cat] + (cat == 5 ? kLast8[i] : i))) break;
      }
    if (i == max - 1) scan_[n++] = i;
    int one = 0, gt = 0;
    for (int k = 0; k < n; k++) {
      int v = 1, base = lev[cat];
      if (c_.get(base + (gt ? 0 : std::min(4, 1 + one)))) {
        int c = base + 5 + std::min(4 - (cat == 3), gt);
        v = 2;
        while (v < 15 && c_.get(c)) v++;
        if (v == 15) {
          int e = 0;
          while (c_.bypass()) { v += 1 << e; if (++e > 20) throw Bad{"level"}; }
          while (e--) v += c_.bypass() << e;
        }
        gt++;
      } else one++;
      pos_[k] = scan_[n - 1 - k];
      lev_[k] = c_.bypass() ? -v : v;
    }
    return n;
  }
  static int nzL(const Mb* m, int b, int none) { return m ? m->nnz[b] : none; }
  template <bool CB>
  int lumaBlock(int x, int y, int cat, int max) {
    const Mb* a = x ? m_c_ : A_; const Mb* b = y ? m_c_ : B_;
    int ia = y * 4 + (x + 3) % 4, ib = (y + 3) % 4 * 4 + x;
    if (CB) { int d = m_c_->intra(); return blockCabac(cat, max, !!nzL(a, ia, d) + 2 * !!nzL(b, ib, d)); }
    return blockCavlc(token(a ? a->nnz[ia] : -1, b ? b->nnz[ib] : -1), max);
  }
  const Vlc& token(int na, int nb) const {
    int n = na >= 0 && nb >= 0 ? (na + nb + 1) >> 1 : na >= 0 ? na : nb >= 0 ? nb : 0;
    return vlcs().tok[n < 2 ? 0 : n < 4 ? 1 : n < 8 ? 2 : 3];
  }
  template <bool CB>
  int dcBlock(int bit, int cat, int max) {
    if (CB) {
      auto f = [&](const Mb* m) { return m ? m->dcFlags >> bit & 1 : (int)m_c_->intra(); };
      int n = blockCabac(cat, max, f(A_) + 2 * f(B_));
      if (n) m_c_->dcFlags |= 1 << bit;
      return n;
    }
    if (cat == 3) return blockCavlc(vlcs().tokDc, 4);
    return blockCavlc(token(A_ ? A_->nnz[3] : -1, B_ ? B_->nnz[12] : -1), 16);
  }
  static int16_t sat(int64_t v) { return v < -32768 ? -32768 : v > 32767 ? 32767 : (int16_t)v; }

  template <bool CB>
  void residual() {
    Mb& m = *m_c_;
    const int inter = !m.intra();
    if (m.kind == kI16) {
      int n = dcBlock<CB>(0, 0, 16), c[16] = {}, t[16];
      const int32_t* L = pps_c_->l4[0][m.qp];
      if (n) {
        for (int i = 0; i < n; i++) c[kZig4[pos_[i]]] = lev_[i];
        for (int i = 0; i < 4; i++) {
          int *r = c + i * 4, a = r[0] + r[1], b = r[0] - r[1], d = r[2] + r[3], e = r[2] - r[3];
          t[i * 4] = a + d; t[i * 4 + 1] = a - d; t[i * 4 + 2] = b - e; t[i * 4 + 3] = b + e;
        }
        for (int i = 0; i < 4; i++) {
          int a = t[i] + t[4 + i], b = t[i] - t[4 + i], d = t[8 + i] + t[12 + i], e = t[8 + i] - t[12 + i];
          c[i] = a + d; c[4 + i] = a - d; c[8 + i] = b - e; c[12 + i] = b + e;
        }
        for (int k = 0; k < 16; k++) coef_[k * 16] = sat(((int64_t)c[blkY(k) * 4 + blkX(k)] * L[0] + 32) >> 6);
      }
    }
    for (int q = 0; q < 4; q++) {
      if (!(m.cbp >> q & 1)) continue;
      int x0 = (q & 1) * 2, y0 = (q >> 1) * 2;
      if (m.t8 && CB) {
        const int32_t* L = pps_c_->l8[inter][m.qp];
        int n = blockCabac(5, 64, -1);
        for (int i = 0; i < n; i++) { int r = kZig8[pos_[i]]; coef_[q * 64 + r] = sat(((int64_t)lev_[i] * L[r] + 32) >> 6); }
        for (int k = 0; k < 4; k++) m.nnz[(y0 + (k >> 1)) * 4 + x0 + (k & 1)] = std::min(n, 16);
        if (n) m.nz |= 0x33 << (y0 * 4 + x0);
        continue;
      }
      for (int k = 0; k < 4; k++) {
        int x = x0 + (k & 1), y = y0 + (k >> 1), r4 = y * 4 + x, n;
        if (m.t8) {
          const int32_t* L = pps_c_->l8[inter][m.qp];
          n = lumaBlock<CB>(x, y, 2, 16);
          for (int i = 0; i < n; i++) { int r = kZig8[pos_[i] * 4 + k]; coef_[q * 64 + r] = sat(((int64_t)lev_[i] * L[r] + 32) >> 6); }
          if (n) m.nz |= 0x33 << (y0 * 4 + x0);
        } else {
          int ac = m.kind == kI16;
          const int32_t* L = pps_c_->l4[inter * 3][m.qp];
          int16_t* o = coef_ + (q * 4 + k) * 16;
          n = lumaBlock<CB>(x, y, ac ? 1 : 2, 16 - ac);
          for (int i = 0; i < n; i++) { int r = kZig4[pos_[i] + ac]; o[r] = sat(((int64_t)lev_[i] * L[r] + 8) >> 4); }
          if (n) m.nz |= 1 << r4;
        }
        m.nnz[r4] = n;
      }
    }
    if (!(m.cbp >> 4)) return;
    for (int c = 0; c < 2; c++) {
      int n = dcBlock<CB>(1 + c, 3, 4), v[4] = {};
      if (!n) continue;
      for (int i = 0; i < n; i++) v[pos_[i]] = lev_[i];
      int L = pps_c_->l4[inter * 3 + 1 + c][chromaQp(*pps_c_, m.qp, c)][0];
      int f[4] = {v[0] + v[1] + v[2] + v[3], v[0] - v[1] + v[2] - v[3], v[0] + v[1] - v[2] - v[3], v[0] - v[1] - v[2] + v[3]};
      for (int k = 0; k < 4; k++) coef_[256 + c * 64 + k * 16] = sat((int64_t)f[k] * L >> 5);
    }
    if (m.cbp >> 4 < 2) return;
    for (int c = 0; c < 2; c++) for (int k = 0; k < 4; k++) {
      const Mb* a = k & 1 ? m_c_ : A_; const Mb* b = k & 2 ? m_c_ : B_;
      int na = a ? a->cnz[c][k ^ 1] : -1, nb = b ? b->cnz[c][k ^ 2] : -1, d = m.intra(), n;
      if (CB) n = blockCabac(4, 15, (na < 0 ? d : !!na) + 2 * (nb < 0 ? d : !!nb));
      else n = blockCavlc(token(na, nb), 15);
      const int32_t* L = pps_c_->l4[inter * 3 + 1 + c][chromaQp(*pps_c_, m.qp, c)];
      int16_t* o = coef_ + 256 + c * 64 + k * 16;
      for (int i = 0; i < n; i++) { int r = kZig4[pos_[i] + 1]; o[r] = sat(((int64_t)lev_[i] * L[r] + 8) >> 4); }
      m.cnz[c][k] = n;
    }
  }
  static int chromaQp(const Pps& p, int qp, int c) { return kChromaQp[dsp::clip3(0, 51, qp + p.cqp[c])]; }

  template <bool CB>
  void macroblock() {
    Mb& m = *m_c_;
    int t = mbType<CB>();
    bool t8ok = true;
    if (t < 0) {
      t = -1 - t;
      memset(m.ref, -1, sizeof m.ref); memset(m.refId, -1, sizeof m.refId); memset(m.mv, 0, sizeof m.mv);
      if (t == 25) { pcm<CB>(); return; }
      if (t) { m.kind = kI16; m.i16 = (t - 1) & 3; m.cbp = ((t - 1) / 4 % 3) << 4 | (t >= 13 ? 15 : 0); }
      else {
        m.kind = kI4;
        if (pps_c_->t8 && transform8<CB>()) { m.kind = kI8; m.t8 = true; }
        intraModes<CB>();
      }
      m.chroma = chromaMode<CB>();
    } else interMotion<CB>(t, &t8ok);

    if (m.kind != kI16) {
      if (CB) {
        int c = 0;
        for (int q = 0; q < 4; q++) {
          auto z = [&](const Mb* n, int k) { return n ? !(n->cbp >> k & 1) : 0; };
          int a = q & 1 ? !(c >> (q ^ 1) & 1) : z(A_, q ^ 1), b = q & 2 ? !(c >> (q ^ 2) & 1) : z(B_, q ^ 2);
          c |= c_.get(73 + a + 2 * b) << q;
        }
        int a = A_ ? A_->cbp >> 4 : 0, b = B_ ? B_->cbp >> 4 : 0;
        if (c_.get(77 + !!a + 2 * !!b)) c |= (1 + c_.get(81 + (a == 2) + 2 * (b == 2))) << 4;
        m.cbp = c;
      } else {
        unsigned v = b_.ue();
        if (v > 47) throw Bad{"coded_block_pattern"};
        m.cbp = m.intra() ? kCbpIntra[v] : kCbpInter[v];
      }
      if (!m.intra() && (m.cbp & 15) && pps_c_->t8 && t8ok) m.t8 = transform8<CB>();
    }
    if (m.cbp || m.kind == kI16) {
      int d;
      if (CB) {
        int c = lastDqp_, v = 0;
        while (c_.get(60 + c)) { c = 2 + (c >> 1); if (++v > 104) throw Bad{"mb_qp_delta"}; }
        d = v & 1 ? (v + 1) >> 1 : -(v >> 1);
      } else d = b_.se();
      if (d < -26 || d > 26) throw Bad{"mb_qp_delta"};
      lastDqp_ = d != 0;
      qp_ = (qp_ + d + 52) % 52;
      m.qp = qp_;
      residual<CB>();
    } else lastDqp_ = false;
  }
  template <bool CB>
  bool transform8() { return CB ? c_.get(399 + (A_ && A_->t8) + (B_ && B_->t8)) : b_.bit(); }
  template <bool CB>
  int chromaMode() {
    if (!CB) { unsigned v = b_.ue(); if (v > 3) throw Bad{"chroma mode"}; return v; }
    if (!c_.get(64 + (A_ && A_->chroma) + (B_ && B_->chroma))) return 0;
    if (!c_.get(67)) return 1;
    return 2 + c_.get(67);
  }
  template <bool CB>
  void intraModes() {
    Mb& m = *m_c_;
    int n = m.t8 ? 4 : 16;
    auto mode = [&](const Mb* p, int b) {
      if (!p || (!p->intra() && pps_c_->constrainedIntra)) return -1;
      return p->kind == kI4 || p->kind == kI8 ? (int)p->ipred[b] : 2;
    };
    for (int i = 0; i < n; i++) {
      int k = m.t8 ? i * 4 : i, x = blkX(k), y = blkY(k);
      int a = mode(x ? &m : A_, y * 4 + (x + 3) % 4), b = mode(y ? &m : B_, (y + 3) % 4 * 4 + x);
      int p = a < 0 || b < 0 ? 2 : std::min(a, b);
      if (CB ? !c_.get(68) : !b_.bit()) {
        int r;
        if (CB) { r = c_.get(69); r |= c_.get(69) << 1; r |= c_.get(69) << 2; } else r = b_.get(3);
        p = r + (r >= p);
      }
      for (int j = 0; j < (m.t8 ? 2 : 1); j++) for (int l = 0; l < (m.t8 ? 2 : 1); l++) m.ipred[(y + j) * 4 + x + l] = p;
    }
  }
  template <bool CB>
  void pcm() {
    Mb& m = *m_c_;
    size_t p = CB ? c_.rawPos() : (b_.pos() + 7) / 8;
    if (p + 384 > b_.size() / 8) throw Bad{"PCM data"};
    for (int i = 0; i < 384; i++) coef_[i] = b_.data()[p + i];
    if (CB) c_.init(b_.data(), b_.size() / 8, p + 384); else b_.skip((p + 384) * 8 - b_.pos());
    m.kind = kPcm; m.qp = 0; m.cbp = 0x2f; m.dcFlags = 7;
    memset(m.nnz, 16, 16); memset(m.cnz, 16, 8);
    lastDqp_ = false;
  }

  int mbi_ = 0, sid_ = 0, qp_ = 0;
  bool lastDqp_ = false;
  Mb *m_c_ = nullptr, *A_ = nullptr, *B_ = nullptr, *C_ = nullptr, *D_ = nullptr;
  int16_t* coef_ = nullptr;
  int8_t rc_[2][40];
  int16_t vc_[2][40][2];
  int scale_[32];
  uint8_t pos_[64], scan_[64];
  int lev_[64];
