  // ---- Inter pictures (part of Reader)
  static bool backward(int r) { return r >= 5; }
  void interFrame() {
    Block& b = *b_;
    segmentInter(true);
    const bool noSkipMode = !h_.skipMode || feature(S_SKIP) || feature(S_REF) || feature(S_GLOBAL) || w4_ < 2 || h4_ < 2;
    b.skipMode = !noSkipMode && s_.get(cdf_->skipMode[(a_ && a_->skipMode) + (l_ && l_->skipMode)]);
    if (b.skipMode) b.skip = true; else readSkip();
    if (!h_.segPreSkip) segmentInter(false);
    b.lossless = h_.lossless[b.seg];
    cdefAndDeltas();
    const bool ai = !a_ || a_->ref[0] <= 0, li = !l_ || l_->ref[0] <= 0;
    if (b.skipMode) b.inter = true;
    else if (feature(S_REF)) b.inter = h_.segData[b.seg][S_REF] != 0;
    else if (feature(S_GLOBAL)) b.inter = true;
    else b.inter = s_.get(cdf_->isInter[a_ && l_ ? (li && ai ? 3 : li || ai) : a_ || l_ ? 2 * (a_ ? ai : li) : 0]);
    if (b.inter) { interBlock(); return; }
    b.ref[0] = 0; b.ref[1] = -1;
    b.mode = s_.get(cdf_->yMode[kSizeGroup[b.size]]);
    intraRest();
  }
  void segmentInter(bool pre) {
    Block& b = *b_;
    if (!h_.segOn) { b.seg = 0; return; }
    int guess = 7;
    if (!before_) guess = 0;
    else for (int y = b.row; y < std::min(rows_, b.row + h4_); y++) for (int x = b.col; x < std::min(cols_, b.col + w4_); x++) guess = std::min<int>(guess, before_[(size_t)y * stride_ + x]);
    if (!h_.segUpdate) { b.seg = guess; return; }
    if (pre && !h_.segPreSkip) { b.seg = 0; return; }
    auto note = [&](int v) { memset(&aboveSeg_[b.col], v, w4_); memset(&leftSeg_[b.row & 31], v, h4_); };
    if (!pre && b.skip) { note(0); b.seg = readSegment(true); return; }
    if (h_.segTime) {
      const int v = s_.get(cdf_->segmentIdPredicted[leftSeg_[b.row & 31] + aboveSeg_[b.col]]);
      b.seg = v ? guess : readSegment(false);
      note(v);
    } else b.seg = readSegment(false);
  }

  int count(int f) const { return (a_ ? (a_->ref[0] == f) + (a_->ref[1] == f) : 0) + (l_ ? (l_->ref[0] == f) + (l_->ref[1] == f) : 0); }
  static int versus(int a, int b) { return a < b ? 0 : a == b ? 1 : 2; }
  int refCtx(int k) const {  // numbered like single_ref_p1 to p6
    switch (k) {
      case 0: return versus(count(1) + count(2) + count(3) + count(4), count(5) + count(6) + count(7));
      case 1: return versus(count(5) + count(6), count(7));
      case 2: return versus(count(1) + count(2), count(3) + count(4));
      case 3: return versus(count(1), count(2));
      case 4: return versus(count(3), count(4));
      default: return versus(count(5), count(6));
    }
  }
  void refs() {
    Block& b = *b_;
    b.ref[1] = -1;
    if (b.skipMode) { b.ref[0] = h_.skipRef[0]; b.ref[1] = h_.skipRef[1]; return; }
    if (feature(S_REF)) { b.ref[0] = h_.segData[b.seg][S_REF]; return; }
    if (feature(S_SKIP) || feature(S_GLOBAL)) { b.ref[0] = 1; return; }
    const bool ai = !a_ || a_->ref[0] <= 0, li = !l_ || l_->ref[0] <= 0, as = !a_ || a_->ref[1] <= 0, ls = !l_ || l_->ref[1] <= 0;
    const int a0 = a_ ? a_->ref[0] : 0, l0 = l_ ? l_->ref[0] : 0, a1 = a_ ? a_->ref[1] : -1, l1 = l_ ? l_->ref[1] : -1;
    bool comp = false;
    if (h_.refSelect && std::min(w4_, h4_) >= 2) {
      int ctx;
      if (a_ && l_) ctx = as && ls ? backward(a0) ^ backward(l0) : as ? 2 + (backward(a0) || ai) : ls ? 2 + (backward(l0) || li) : 4;
      else ctx = a_ ? (as ? backward(a0) : 3) : l_ ? (ls ? backward(l0) : 3) : 1;
      comp = s_.get(cdf_->compMode[ctx]);
    }
    if (!comp) {
      auto one = [&](int k) { return s_.get(cdf_->singleRef[refCtx(k)][k]); };
      if (one(0)) b.ref[0] = one(1) ? 7 : one(5) ? 6 : 5;
      else if (one(2)) b.ref[0] = one(4) ? 4 : 3;
      else b.ref[0] = one(3) ? 2 : 1;
      return;
    }
    auto same = [](int p, int q) { return (p >= 5) == (q >= 5); };
    const bool ac = a_ && !ai && !as, lc = l_ && !li && !ls, au = ac && same(a0, a1), lu = lc && same(l0, l1);
    int ctx;
    if (a_ && !ai && l_ && !li) {
      const int sd = same(a0, l0);
      if (!ac && !lc) ctx = 1 + 2 * sd;
      else if (!ac) ctx = !lu ? 1 : 3 + sd;
      else if (!lc) ctx = !au ? 1 : 3 + sd;
      else ctx = !au && !lu ? 0 : !au || !lu ? 2 : 3 + ((a0 == 5) == (l0 == 5));
    } else if (a_ && l_) ctx = ac ? 1 + 2 * au : lc ? 1 + 2 * lu : 2;
    else ctx = ac ? 4 * au : lc ? 4 * lu : 2;
    if (!s_.get(cdf_->compRefType[ctx])) {  // both from the same side
      if (s_.get(cdf_->uniCompRef[refCtx(0)][0])) { b.ref[0] = 5; b.ref[1] = 7; return; }
      b.ref[0] = 1;
      if (!s_.get(cdf_->uniCompRef[versus(count(2), count(3) + count(4))][1])) b.ref[1] = 2;
      else b.ref[1] = s_.get(cdf_->uniCompRef[refCtx(4)][2]) ? 4 : 3;
      return;
    }
    if (!s_.get(cdf_->compRef[refCtx(2)][0])) b.ref[0] = s_.get(cdf_->compRef[refCtx(3)][1]) ? 2 : 1;
    else b.ref[0] = s_.get(cdf_->compRef[refCtx(4)][2]) ? 4 : 3;
    if (!s_.get(cdf_->compBwdRef[refCtx(1)][0])) b.ref[1] = s_.get(cdf_->compBwdRef[refCtx(5)][1]) ? 6 : 5;
    else b.ref[1] = 7;
  }

  void interBlock() {
    Block& b = *b_;
    refs();
    const bool comp = b.ref[1] > 0;
    findMvs(comp);
    if (b.skipMode) b.mode = NEAREST_NEAREST;
    else if (feature(S_SKIP) || feature(S_GLOBAL)) b.mode = GLOBAL;
    else if (comp) {
      static const uint8_t map[3][5] = {{0, 1, 1, 1, 1}, {1, 2, 3, 4, 4}, {4, 4, 5, 6, 7}};
      b.mode = NEAREST_NEAREST + s_.get(cdf_->compoundMode[map[refCtx_ >> 1][std::min(newCtx_, 4)]]);
    } else if (!s_.get(cdf_->newMv[newCtx_])) b.mode = NEWMV;
    else if (!s_.get(cdf_->zeroMv[zeroCtx_])) b.mode = GLOBAL;
    else b.mode = s_.get(cdf_->refMv[refCtx_]) ? NEAR : NEAREST;
    int idx = 0;
    const bool isNew = b.mode == NEWMV || b.mode == NEW_NEWMV, near = b.mode == NEAR || b.mode == NEAR_NEAR || b.mode == NEAR_NEW || b.mode == NEW_NEARMV;
    if (isNew || near) {
      idx = near;
      for (int i = near; i < 2 + near; i++) if (found_ > i + 1) { if (!s_.get(cdf_->drlMode[drl(i)])) { idx = i; break; } idx = i + 1; }
    }
    for (int l = 0; l < 1 + comp; l++) {
      const int m = single(b.mode, l);
      if (m == GLOBAL) { b.mv[l] = global_[l]; continue; }
      const int pos = m == NEAREST || (m == NEWMV && found_ <= 1) ? 0 : idx;
      const Mv p = stack_[pos].mv[l];
      b.mv[l] = m == NEWMV ? readMv(p, 0) : p;
    }
    // Blending with an intra prediction
    if (!b.skipMode && h_.interIntra && !comp && b.size >= B8x8 && b.size <= B32x32) {
      const int g = kSizeGroup[b.size] - 1;
      if (s_.get(cdf_->interIntra[g])) {
        b.interIntra = 1 + s_.get(cdf_->interIntraMode[g]);
        b.ref[1] = 0;
        if (s_.get(cdf_->wedgeInterIntra[b.size])) { b.wedgeIi = true; b.wedge = s_.get(cdf_->wedgeIndex[b.size]); }
      }
    }
    motionMode(comp);
    b.compType = AVERAGE; b.compGroup = 0; b.compIdx = 1;
    if (comp && !b.skipMode) {
      auto near2 = [&](bool group) {
        int c = 0;
        for (const Block* n : {a_, l_}) if (n) c += n->ref[1] > 0 ? (group ? n->compGroup : n->compIdx) : n->ref[0] == 7 ? (group ? 3 : 1) : 0;
        return c;
      };
      if (h_.masked) b.compGroup = s_.get(cdf_->compGroupIdx[std::min(5, near2(true))]);
      if (!b.compGroup) {
        if (h_.jntComp) {
          const int f = abs(h_.dist(h_.hints[(int)b.ref[0]], h_.hint)), k = abs(h_.dist(h_.hints[(int)b.ref[1]], h_.hint));
          b.compIdx = s_.get(cdf_->compoundIdx[(f == k ? 3 : 0) + near2(false)]);
          b.compType = b.compIdx ? AVERAGE : DISTANCE;
        }
      } else b.compType = kWedgeBits[b.size] ? s_.get(cdf_->compoundType[b.size]) : DIFFWTD;
      if (b.compType == WEDGE) { b.wedge = s_.get(cdf_->wedgeIndex[b.size]); b.wedgeSign = s_.bit(); }
      else if (b.compType == DIFFWTD) b.maskType = s_.bit();
    }
    if (h_.filter != 4) { b.filter[0] = b.filter[1] = h_.filter; return; }
    for (int d = 0; d < (h_.dualFilter ? 2 : 1); d++) {
      const bool large = std::min(w4_, h4_) >= 2;
      bool need = true;
      if (b.skipMode || b.motion == WARPED) need = false;
      else if (large && b.mode == GLOBAL) need = h_.gmType[(int)b.ref[0]] == 1;
      else if (large && b.mode == GLOBAL_GLOBAL) need = h_.gmType[(int)b.ref[0]] == 1 || h_.gmType[(int)b.ref[1]] == 1;
      if (!need) { b.filter[d] = 0; continue; }
      auto type = [&](const Block* n) { return n && (n->ref[0] == b.ref[0] || n->ref[1] == b.ref[0]) ? n->filter[d] : 3; };
      const int l = type(l_), a = type(a_);
      b.filter[d] = s_.get(cdf_->interpFilter[(d * 2 + (b.ref[1] > 0)) * 4 + (l == a ? l : l == 3 ? a : a == 3 ? l : 3)]);
    }
    if (!h_.dualFilter) b.filter[1] = b.filter[0];
  }
  static int single(int m, int l) {
    if (m < NEAREST_NEAREST) return m;
    static const uint8_t t[8][2] = {{NEAREST, NEAREST}, {NEAR, NEAR}, {NEAREST, NEWMV}, {NEWMV, NEAREST}, {NEAR, NEWMV}, {NEWMV, NEAR}, {GLOBAL, GLOBAL}, {NEWMV, NEWMV}};
    return t[m - NEAREST_NEAREST][l];
  }
  Mv readMv(Mv p, int ctx) {
    const int j = s_.get(cdf_->mvJoint[ctx]);
    auto part = [&](int c) {
      const bool neg = s_.get(cdf_->mvSign[ctx][c]);
      const int cls = s_.get(cdf_->mvClass[ctx][c]);
      int d = 0, fr = 3, hp = 1, mag;
      if (!cls) {
        d = s_.get(cdf_->mvClass0Bit[ctx][c]);
        if (!h_.wholeMv) fr = s_.get(cdf_->mvClass0Fr[ctx][c][d]);
        if (h_.hp) hp = s_.get(cdf_->mvClass0Hp[ctx][c]);
        mag = 0;
      } else {
        for (int i = 0; i < cls; i++) d |= s_.get(cdf_->mvBit[ctx][c][i]) << i;
        mag = 2 << (cls + 2);
        if (!h_.wholeMv) fr = s_.get(cdf_->mvFr[ctx][c]);
        if (h_.hp) hp = s_.get(cdf_->mvHp[ctx][c]);
      }
      mag += (d << 3 | fr << 1 | hp) + 1;
      return neg ? -mag : mag;
    };
    int y = p.y, x = p.x;
    if (j >= 2) y += part(0);
    if (j & 1) x += part(1);
    if (abs(y) >= 1 << 14 || abs(x) >= 1 << 14) throw Bad{"vector"};
    Mv r; r.y = y; r.x = x; return r;
  }

  void motionMode(bool comp) {
    Block& b = *b_;
    b.motion = SIMPLE;
    if (b.skipMode || !h_.motionSwitch || std::min(w4_, h4_) < 2) return;
    if (!h_.wholeMv && (b.mode == GLOBAL || b.mode == GLOBAL_GLOBAL) && h_.gmType[(int)b.ref[0]] > 1) return;
    if (comp || b.ref[1] == 0 || !overlappable()) return;
    int cand[8][4];
    const int n = samples(cand);
    if (h_.wholeMv || !n || !h_.warpOk || h_.scaled[(int)b.ref[0]]) { b.motion = s_.get(cdf_->useObmc[b.size]); return; }
    b.motion = s_.get(cdf_->motionMode[b.size]);
    if (b.motion == WARPED) fit(cand, n);
  }
  bool overlappable() const {
    const Block& b = *b_;
    if (a_) for (int x = b.col; x < std::min(cols_, b.col + w4_); x += 2) if (at(b.row - 1, std::min(x | 1, stride_ - 1))->ref[0] > 0) return true;
    if (l_) for (int y = b.row; y < std::min(rows_, b.row + h4_); y += 2) if (at(y | 1, b.col - 1)->ref[0] > 0) return true;
    return false;
  }
  int samples(int (*cand)[4]) const {
    const Block& b = *b_;
    int n = 0, seen = 0;
    const int limit = clip3(16, 112, std::max(w4_, h4_) * 4);
    auto add = [&](int dr, int dc) {
      if (seen >= 8 || !inside(b.row + dr, b.col + dc)) return;
      const Block* c = at(b.row + dr, b.col + dc);
      if (!c || c->ref[0] != b.ref[0] || c->ref[1] != -1) return;
      const int y = c->row * 4 + kH4[c->size] * 2 - 1, x = c->col * 4 + kW4[c->size] * 2 - 1;
      const bool ok = abs(c->mv[0].y - b.mv[0].y) + abs(c->mv[0].x - b.mv[0].x) <= limit;
      seen++;
      if (!ok && seen > 1) return;
      const int v[4] = {y * 8, x * 8, y * 8 + c->mv[0].y, x * 8 + c->mv[0].x};
      memcpy(cand[n], v, sizeof v);
      n += ok;
    };
    bool tl = true, tr = true;
    if (a_) {
      const int w = kW4[a_->size];
      if (w4_ <= w) { const int off = -(b.col & (w - 1)); if (off < 0) tl = false; if (off + w > w4_) tr = false; add(-1, 0); }
      else for (int i = 0; i < std::min(w4_, cols_ - b.col);) { const int s = std::min<int>(w4_, kW4[at(b.row - 1, b.col + i)->size]); add(-1, i); i += s; }
    }
    if (l_) {
      const int h = kH4[l_->size];
      if (h4_ <= h) { if (b.row & (h - 1)) tl = false; add(0, -1); }
      else for (int i = 0; i < std::min(h4_, rows_ - b.row);) { const int s = std::min<int>(h4_, kH4[at(b.row + i, b.col - 1)->size]); add(i, -1); i += s; }
    }
    if (tl) add(-1, -1);
    if (tr && std::max(w4_, h4_) <= 16) add(-1, w4_);
    return !n && seen ? 1 : n;
  }
  // Least squares: the affine motion that explains the neighbours' vectors best.
  void fit(int (*cand)[4], int n) {
    Block& b = *b_;
    b.warp = k_.arena.make<Warp>();
    int64_t A[3] = {}, X[2] = {}, Y[2] = {};
    const int my = b.row * 4 + h4_ * 2 - 1, mx = b.col * 4 + w4_ * 2 - 1, suy = my * 8, sux = mx * 8, duy = suy + b.mv[0].y, dux = sux + b.mv[0].x;
    auto ls = [](int p, int q) { return ((int64_t)(p * q) >> 2) + p + q; };
    for (int i = 0; i < n; i++) {
      const int sy = cand[i][0] - suy, sx = cand[i][1] - sux, dy = cand[i][2] - duy, dx = cand[i][3] - dux;
      if (abs(sx - dx) >= 256 || abs(sy - dy) >= 256) continue;
      A[0] += ls(sx, sx) + 8; A[1] += ls(sx, sy) + 4; A[2] += ls(sy, sy) + 8;
      X[0] += ls(sx, dx) + 8; X[1] += ls(sy, dx) + 4; Y[0] += ls(sx, dy) + 4; Y[1] += ls(sy, dy) + 8;
    }
    const int64_t det = A[0] * A[2] - A[1] * A[1];
    if (!det) return;
    int sh, f; divisor(det, &sh, &f);
    sh -= 16;
    int64_t F = f;
    if (sh < 0) { F = F * (1ll << -sh); sh = 0; }
    auto scaled = [&](int64_t v, int mid) {
      __int128 q = (__int128)v * F;
      const __int128 half = sh ? (__int128)1 << (sh - 1) : 0;
      q = q < 0 ? -((-q + half) >> sh) : (q + half) >> sh;
      const __int128 lo = mid - 8191, hi = mid + 8191;
      return (int32_t)(q < lo ? lo : q > hi ? hi : q);
    };
    int32_t* p = b.warp->p;
    p[2] = scaled(A[2] * X[0] - A[1] * X[1], 65536); p[3] = scaled(-A[1] * X[0] + A[0] * X[1], 0);
    p[4] = scaled(A[2] * Y[0] - A[1] * Y[1], 0); p[5] = scaled(-A[1] * Y[0] + A[0] * Y[1], 65536);
    const int64_t vx = (int64_t)b.mv[0].x * 8192 - ((int64_t)mx * (p[2] - 65536) + (int64_t)my * p[3]), vy = (int64_t)b.mv[0].y * 8192 - ((int64_t)mx * p[4] + (int64_t)my * (p[5] - 65536));
    auto lim = [](int64_t v) { return (int32_t)std::max<int64_t>(-(1 << 23), std::min<int64_t>((1 << 23) - 1, v)); };
    p[0] = lim(vx); p[1] = lim(vy);
    b.warp->ok = shear(p, b.warp->shear);
  }

  // ---- Likely motion vectors, best first
  struct Cand { Mv mv[2]; int weight; };
  Cand stack_[10]; int found_ = 0, newCount_ = 0, newCtx_ = 0, refCtx_ = 0, zeroCtx_ = 0; bool match_ = false;
  Mv global_[2];
  int drl(int i) const { return i + 1 < found_ ? (stack_[i].weight >= 640 ? stack_[i + 1].weight < 640 : 2) : 0; }
  void lower(Mv& m) const {
    if (h_.hp) return;
    auto f = [&](int16_t& v) {
      if (h_.wholeMv) { const int a = (abs(v) + 3) >> 3; v = v > 0 ? a * 8 : -(a * 8); }
      else if (v & 1) v += v > 0 ? -1 : 1;
    };
    f(m.y); f(m.x);
  }
  Mv globalMv(int ref) const {
    Mv m;
    if (ref <= 0 || !h_.gmType[ref]) return m;
    const int32_t* g = h_.gm[ref];
    if (h_.gmType[ref] == 1) { m.y = g[0] >> 13; m.x = g[1] >> 13; }
    else {
      const int x = b_->col * 4 + w4_ * 2 - 1, y = b_->row * 4 + h4_ * 2 - 1;
      const int64_t xc = (int64_t)(g[2] - 65536) * x + (int64_t)g[3] * y + g[0], yc = (int64_t)g[4] * x + (int64_t)(g[5] - 65536) * y + g[1];
      auto keep = [](int64_t v) { return (int16_t)std::max<int64_t>(-32767, std::min<int64_t>(32767, v)); };
      if (h_.hp) { m.y = keep(round2s(yc, 13)); m.x = keep(round2s(xc, 13)); }
      else { m.y = keep(round2s(yc, 14) * 2); m.x = keep(round2s(xc, 14) * 2); }
    }
    lower(m);
    return m;
  }
  void push(const Mv* m, bool comp, int weight) {
    for (int i = 0; i < found_; i++) if (stack_[i].mv[0] == m[0] && (!comp || stack_[i].mv[1] == m[1])) { stack_[i].weight += weight; return; }
    if (found_ < 8) { stack_[found_].mv[0] = m[0]; if (comp) stack_[found_].mv[1] = m[1]; stack_[found_++].weight = weight; }
  }
  void consider(int r, int c, bool comp, int weight) {
    const Block& n = *at(r, c), &b = *b_;
    if (!n.inter) return;
    const bool global = n.mode == GLOBAL || n.mode == GLOBAL_GLOBAL, large = std::min(kW4[n.size], kH4[n.size]) >= 2;
    if (!comp) {
      for (int l = 0; l < 2; l++) if (n.ref[l] == b.ref[0]) {
        Mv m = global && large && h_.gmType[(int)b.ref[0]] > 1 ? global_[0] : n.mv[l];
        lower(m);
        newCount_ += hasNew(n.mode); match_ = true;
        push(&m, false, weight);
      }
    } else if (n.ref[0] == b.ref[0] && n.ref[1] == b.ref[1]) {
      Mv m[2] = {n.mv[0], n.mv[1]};
      for (int l = 0; l < 2; l++) { if (n.mode == GLOBAL_GLOBAL && h_.gmType[(int)b.ref[l]] > 1) m[l] = global_[l]; lower(m[l]); }
      match_ = true;
      push(m, true, weight);
      newCount_ += hasNew(n.mode);
    }
  }
  void scanRow(int dr, bool comp) {
    const Block& b = *b_;
    const int end = std::min(std::min(w4_, cols_ - b.col), 16), far = abs(dr) > 1;
    int dc = 0;
    if (far) { dr += b.row & 1; dc = 1 - (b.col & 1); }
    for (int i = 0; i < end;) {
      const int r = b.row + dr, c = b.col + dc + i;
      if (!inside(r, c)) break;
      int len = std::min<int>(w4_, kW4[at(r, c)->size]);
      if (far) len = std::max(2, len);
      if (w4_ >= 16) len = std::max(4, len);
      consider(r, c, comp, len * 2);
      i += len;
    }
  }
  void scanCol(int dc, bool comp) {
    const Block& b = *b_;
    const int end = std::min(std::min(h4_, rows_ - b.row), 16), far = abs(dc) > 1;
    int dr = 0;
    if (far) { dr = 1 - (b.row & 1); dc += b.col & 1; }
    for (int i = 0; i < end;) {
      const int r = b.row + dr + i, c = b.col + dc;
      if (!inside(r, c)) break;
      const Block* n = at(r, c);
      if (!n) break;
      int len = std::min<int>(h4_, kH4[n->size]);
      if (far) len = std::max(2, len);
      if (h4_ >= 16) len = std::max(4, len);
      consider(r, c, comp, len * 2);
      i += len;
    }
  }
  void scanPoint(int dr, int dc, bool comp) { const int r = b_->row + dr, c = b_->col + dc; if (inside(r, c) && at(r, c)) consider(r, c, comp, 4); }
  void inTime(int dr, int dc, bool comp) {
    const Block& b = *b_;
    const int r = (b.row + dr) | 1, c = (b.col + dc) | 1;
    if (!inside(r, c)) return;
    const Trail& t = field_[(size_t)(r >> 1) * (stride_ >> 1) + (c >> 1)];
    const bool here = !dr && !dc;
    if (here) zeroCtx_ = 1;
    if (!t.off) return;
    Mv m[2]; bool far = false;
    for (int l = 0; l < 1 + comp; l++) {
      m[l] = project(t.mv, h_.dist(h_.hint, h_.hints[(int)b.ref[l]]), t.off);
      lower(m[l]);
      far |= abs(m[l].y - global_[l].y) >= 16 || abs(m[l].x - global_[l].x) >= 16;
    }
    if (here) zeroCtx_ = far;
    push(m, comp, 2);
  }
  void findMvs(bool comp) {
    const Block& b = *b_;
    found_ = newCount_ = 0; zeroCtx_ = 0;
    global_[0] = globalMv(b.ref[0]); global_[1] = comp ? globalMv(b.ref[1]) : Mv();
    auto step = [&](bool& side) { side |= match_; match_ = false; };
    bool up = false, left = false;
    match_ = false;
    scanRow(-1, comp); step(up);
    scanCol(-1, comp); step(left);
    if (std::max(w4_, h4_) <= 16) scanPoint(-1, w4_, comp);
    step(up);
    const int close = up + left, nearest = found_, fresh = newCount_;
    for (int i = 0; i < nearest; i++) stack_[i].weight += 640;
    if (h_.useMvs) {
      const int sw = w4_ >= 16 ? 4 : 2, sh = h4_ >= 16 ? 4 : 2;
      for (int y = 0; y < std::min(h4_, 16); y += sh) for (int x = 0; x < std::min(w4_, 16); x += sw) inTime(y, x, comp);
      if (h4_ >= 2 && h4_ < 16 && w4_ >= 2 && w4_ < 16) {
        const int at[3][2] = {{h4_, -2}, {h4_, w4_}, {h4_ - 2, w4_}};
        for (auto& p : at) { const int r = (b.row & 15) + p[0], c = (b.col & 15) + p[1]; if (r >= 0 && r < 16 && c >= 0 && c < 16) inTime(p[0], p[1], comp); }
      }
    }
    scanPoint(-1, -1, comp); step(up);
    scanRow(-3, comp); step(up);
    scanCol(-3, comp); step(left);
    if (h4_ > 1) { scanRow(-5, comp); step(up); }
    if (w4_ > 1) { scanCol(-5, comp); step(left); }
    const int total = up + left;
    auto heavier = [](const Cand& p, const Cand& q) { return p.weight > q.weight; };
    std::stable_sort(stack_, stack_ + nearest, heavier); std::stable_sort(stack_ + nearest, stack_ + found_, heavier);
    if (found_ < 2) extra(comp);
    const int by = 128 + h4_ * 32, bx = 128 + w4_ * 32;
    for (int i = 0; i < found_; i++) for (int l = 0; l < 1 + comp; l++) {
      Mv& m = stack_[i].mv[l];
      m.y = clip3(-(b.row * 32) - by, (rows_ - h4_ - b.row) * 32 + by, m.y); m.x = clip3(-(b.col * 32) - bx, (cols_ - w4_ - b.col) * 32 + bx, m.x);
    }
    const int n = std::min(fresh, 1);
    if (!close) { newCtx_ = std::min(total, 1); refCtx_ = total; }
    else if (close == 1) { newCtx_ = 3 - n; refCtx_ = 2 + total; }
    else { newCtx_ = 5 - n; refCtx_ = 5; }
  }
  void extra(bool comp) {
    const Block& b = *b_;
    Mv same[2][2], other[2][2]; int ns[2] = {}, no[2] = {};
    const int num = std::min(std::min(std::min(16, w4_), cols_ - b.col), std::min(std::min(16, h4_), rows_ - b.row));
    for (int pass = 0; pass < 2; pass++) for (int i = 0; i < num && found_ < 2;) {
      const int r = pass ? b.row + i : b.row - 1, c = pass ? b.col - 1 : b.col + i;
      if (!inside(r, c)) break;
      const Block& n = *at(r, c);
      for (int l = 0; l < 2; l++) {
        const int f = n.ref[l];
        if (f <= 0) continue;
        if (comp) for (int k = 0; k < 2; k++) {
          Mv m = n.mv[l];
          if (f == b.ref[k] && ns[k] < 2) same[k][ns[k]++] = m;
          else if (no[k] < 2) { if (h_.bias[f] != h_.bias[(int)b.ref[k]]) { m.y = -m.y; m.x = -m.x; } other[k][no[k]++] = m; }
        } else {
          Mv m = n.mv[l];
          if (h_.bias[f] != h_.bias[(int)b.ref[0]]) { m.y = -m.y; m.x = -m.x; }
          int j = 0;
          while (j < found_ && stack_[j].mv[0] != m) j++;
          if (j == found_) { stack_[j].mv[0] = m; stack_[j].weight = 2; found_++; }
        }
      }
      i += pass ? kH4[n.size] : kW4[n.size];
    }
    if (!comp) { for (int i = found_; i < 2; i++) stack_[i].mv[0] = global_[0]; return; }
    Mv all[2][2];
    for (int k = 0; k < 2; k++) {
      int n = 0;
      for (int i = 0; i < ns[k]; i++) all[n++][k] = same[k][i];
      for (int i = 0; i < no[k] && n < 2; i++) all[n++][k] = other[k][i];
      while (n < 2) all[n++][k] = global_[k];
    }
    if (found_ == 1) { const int k = all[0][0] == stack_[0].mv[0] && all[0][1] == stack_[0].mv[1]; memcpy(stack_[1].mv, all[k], sizeof all[k]); stack_[1].weight = 2; found_ = 2; }
    else for (int i = 0; i < 2; i++) { memcpy(stack_[found_].mv, all[i], sizeof all[i]); stack_[found_++].weight = 2; }
  }
