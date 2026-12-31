// Stage 2: compressed data -> drawing steps (included by hevc.cpp).
class Reader {
 public:
  Reader(Pic& p, const Sps& s, Work& w, Progress& g) : pic_(p), s_(s), k_(w), progress_(g) {}

  void picture(std::vector<SliceData>& data) {
    w4_ = s_.cw << (s_.ctb - 2); const int h4 = s_.ch << (s_.ctb - 2); const size_t n = (size_t)w4_ * h4, blocks = (size_t)s_.cw * s_.ch;
    pic_.motion.assign(n, Motion{});
    pic_.slice.assign(blocks, -1);
    k_.ops.clear(); k_.coef.clear(); k_.parts.clear();
    k_.range.assign(blocks, {0, 0}); k_.sao.assign(blocks, Sao());
    k_.qp.assign(n, 0); k_.edge.assign(n, 0); k_.keep.assign(n, 0); k_.cbf.assign(n, 0);
    k_.mode.assign(n, 1); k_.depth.assign(n, 0); k_.skip.assign(n, 0);
    for (auto& d : data) {
      try { slice(d); }
      catch (const Bad&) { pic_.corrupt = true; tidy_ = false; if (ctb_ >= 0) { pic_.slice[ctb_] = -1; k_.range[ctb_].second = k_.range[ctb_].first; } }
    }
    if (next_ < (int)blocks) pic_.corrupt = true;
    progress_.publish(pic_.read, INT_MAX);
  }

 private:
  void contexts() {
    const int t = sl_->type, k = t == 0 ? 0 : sl_->cabacInit ? 3 - t : t, q = clip3(0, 51, sl_->qp);
    for (int i = 0; i < cCount; i++) {
      const int v = kInit[k][i], m = (v >> 4) * 5 - 45, n = ((v & 15) << 3) - 16;
      c_.set(i, clip3(1, 126, ((m * q) >> 4) + n));
    }
  }
  void slice(SliceData& d) {
    ctb_ = -1;
    sl_ = d.slice; p_ = sl_->pps.get(); index_ = d.index;
    noBackward_ = true;
    for (int l = 0; l < sl_->type; l++) for (int i = 0; i < sl_->num[l]; i++) if (sl_->poc[l][i] > pic_.poc) noBackward_ = false;
    lists_ = !s_.scaling ? nullptr : p_->scaling ? &p_->lists : &s_.lists;
    const int blocks = s_.cw * s_.ch;
    int ts = p_->toTs[d.first];
    c_.init(d.bytes.data(), d.bytes.size(), d.at);
    if (d.dependent && saved_) c_.load(end_); else contexts();
    if (!d.dependent) lastQp_ = qp_ = sl_->qp;
    bool fresh = true;
    for (;; ts++) {
      if (ts >= blocks) throw Bad{"too many blocks"};
      const int rs = p_->toRs[ts], x = rs % s_.cw, y = rs / s_.cw;
      if (pic_.slice[rs] >= 0) throw Bad{"block sent twice"};
      const bool newTile = ts > 0 && p_->tile[rs] != p_->tile[p_->toRs[ts - 1]];
      const bool rowStart = p_->wpp && (x == 0 || p_->tile[rs] != p_->tile[rs - 1]);
      if (newTile) { if (!fresh) contexts(); else if (d.dependent) contexts(); lastQp_ = qp_ = sl_->qp; }
      else if (rowStart) {
        lastQp_ = qp_ = sl_->qp;
        if (!fresh || d.dependent) {
          // The block above and to the right decides whether this row continues its statistics.
          pic_.slice[rs] = index_;
          const int size = 1 << s_.ctb;
          const bool up = available(x * size, y * size, x * size + size, y * size - size);
          pic_.slice[rs] = -1;
          if (up && rowSaved_) c_.load(row_); else contexts();
        }
      }
      if (fresh && !d.dependent) lastQp_ = qp_ = sl_->qp;
      fresh = false;
      ctb_ = rs; pic_.slice[rs] = index_;
      if (sl_->mvp && sl_->type) progress_.wait(sl_->list[sl_->colList][sl_->colRef]->read, y + 1);
      k_.range[rs].first = (uint32_t)k_.ops.size();
      if (sl_->sao[0] || sl_->sao[1]) sao(x, y);
      quad(x << s_.ctb, y << s_.ctb, s_.ctb, 0);
      k_.range[rs].second = (uint32_t)k_.ops.size();
      if (c_.overrun()) throw Bad{"slice data"};
      const bool last = c_.terminate();
      ctb_ = -1;  // complete: a later error must not take it back, others may already use it
      if (ts == next_) next_++; else tidy_ = false;
      if (tidy_ && !p_->tiles && x == s_.cw - 1) progress_.publish(pic_.read, y + 1);
      if (p_->wpp) {
        if (x > 0 && p_->tile[rs - 1] == p_->tile[rs] && (x == 1 || p_->tile[rs - 2] != p_->tile[rs])) { c_.save(&row_); rowSaved_ = true; }
      }
      if (last) { c_.save(&end_); saved_ = true; return; }
      if (ts + 1 < blocks) {
        const int nrs = p_->toRs[ts + 1];
        const bool tile = p_->tiles && p_->tile[nrs] != p_->tile[rs];
        if (tile || (p_->wpp && (nrs % s_.cw == 0 || p_->tile[nrs] != p_->tile[nrs - 1]))) {
          if (!c_.terminate()) throw Bad{"end of part"};
          c_.init(d.bytes.data(), d.bytes.size(), c_.rawPos());
        }
      }
    }
  }

  // Is the block at (xn, yn) already read and in the same slice and tile as (x, y)?
  bool available(int x, int y, int xn, int yn) const {
    if (xn < 0 || yn < 0 || xn >= s_.w || yn >= s_.h) return false;
    const int d = s_.minTb, w = s_.cw << (s_.ctb - d);
    if (p_->zs[(yn >> d) * w + (xn >> d)] > p_->zs[(y >> d) * w + (x >> d)]) return false;
    const int a = (y >> s_.ctb) * s_.cw + (x >> s_.ctb), b = (yn >> s_.ctb) * s_.cw + (xn >> s_.ctb);
    return a == b || (pic_.slice[b] == index_ && p_->tile[a] == p_->tile[b]);
  }
  int at(int x, int y) const { return (y >> 2) * w4_ + (x >> 2); }
  template <class T, class V> void fill(std::vector<T>& v, int x, int y, int w, int h, V value) {
    T* r = &v[at(x, y)];
    for (int j = 0; j < h >> 2; j++, r += w4_) std::fill_n(r, w >> 2, (T)value);
  }

  void sao(int rx, int ry) {
    const int rs = ry * s_.cw + rx;
    auto same = [&](int o) { return pic_.slice[o] == index_ && p_->tile[o] == p_->tile[rs]; };
    if (rx > 0 && same(rs - 1) && c_.get(cSao)) { k_.sao[rs] = k_.sao[rs - 1]; return; }
    if (ry > 0 && same(rs - s_.cw) && c_.get(cSao)) { k_.sao[rs] = k_.sao[rs - s_.cw]; return; }
    Sao& o = k_.sao[rs];
    const int max = (1 << (std::min(s_.depth, 10) - 5)) - 1;
    for (int c = 0; c < (s_.cf ? 3 : 1); c++) {
      if (!sl_->sao[c > 0]) continue;
      if (c < 2) o.type[c] = c_.get(cSaoType) ? 1 + c_.bypass() : 0; else o.type[2] = o.type[1];
      if (!o.type[c]) continue;
      int v[4];
      for (int& a : v) { a = 0; while (a < max && c_.bypass()) a++; }
      if (o.type[c] == 1) { for (int& a : v) if (a && c_.bypass()) a = -a; o.band[c] = c_.bypass(5); }
      else { v[2] = -v[2]; v[3] = -v[3]; if (c < 2) o.dir[c] = c_.bypass(2); else o.dir[2] = o.dir[1]; }
      o.off[c][0] = 0;
      for (int i = 0; i < 4; i++) o.off[c][i + 1] = v[i];
    }
  }

  void quad(int x, int y, int lg, int depth) {
    const int n = 1 << lg;
    bool split;
    if (x + n <= s_.w && y + n <= s_.h && lg > s_.minCb) {
      int inc = (available(x, y, x - 1, y) && k_.depth[at(x - 1, y)] > depth) + (available(x, y, x, y - 1) && k_.depth[at(x, y - 1)] > depth);
      split = c_.get(cSplit + inc);
    } else split = lg > s_.minCb;
    if (p_->cuQp && lg >= s_.ctb - p_->qgDepth) { deltaKnown_ = false; delta_ = 0; startGroup(x, y); }
    else if (!p_->cuQp && lg == s_.ctb) startGroup(x, y);
    if (!split) { unit(x, y, lg, depth); return; }
    const int h = n / 2;
    for (int i = 0; i < 4; i++) { int a = x + (i & 1) * h, b = y + (i >> 1) * h; if (a < s_.w && b < s_.h) quad(a, b, lg - 1, depth + 1); }
  }
  void startGroup(int x, int y) {
    const int mask = (1 << s_.ctb) - 1, l = x & mask ? k_.qp[at(x - 1, y)] : lastQp_, u = y & mask ? k_.qp[at(x, y - 1)] : lastQp_;
    predQp_ = (l + u + 1) >> 1;
    setQp();
  }
  void setQp() {
    const int off = 6 * (s_.depth - 8);
    qp_ = (predQp_ + delta_ + 52 + 2 * off) % (52 + off) - off;
    tuQp_[0] = qp_ + off;
    for (int c = 0; c < 2; c++) tuQp_[c + 1] = chromaQp(clip3(-off, 57, qp_ + p_->cqp[c] + sl_->cqp[c]), s_.cf) + off;
  }

  // ---- Coding unit
  enum { k2Nx2N, k2NxN, kNx2N, kNxN, k2NxnU, k2NxnD, knLx2N, knRx2N };
  int partMode(int lg) {
    if (c_.get(cPart)) return k2Nx2N;
    if (intra_) return kNxN;
    if (lg == s_.minCb) {
      if (c_.get(cPart + 1)) return k2NxN;
      if (lg == 3) return kNx2N;
      return c_.get(cPart + 2) ? kNx2N : kNxN;
    }
    const bool wide = c_.get(cPart + 1);
    if (!s_.amp || c_.get(cPart + 3)) return wide ? k2NxN : kNx2N;
    return (wide ? k2NxnU : knLx2N) + c_.bypass();
  }
  void unit(int x, int y, int lg, int depth) {
    const int n = 1 << lg;
    cx_ = x; cy_ = y; cn_ = n; depth_ = depth;
    bypass_ = p_->bypass && c_.get(cBypass);
    bool skip = false, pcm = false;
    intra_ = false;
    part_ = k2Nx2N;
    if (sl_->type) {
      int inc = (available(x, y, x - 1, y) && k_.skip[at(x - 1, y)]) + (available(x, y, x, y - 1) && k_.skip[at(x, y - 1)]);
      skip = c_.get(cSkip + inc);
    }
    fill(k_.depth, x, y, n, n, depth);
    if (skip) fill(k_.skip, x, y, n, n, 1);
    markEdges(x, y, n, n, 1);
    if (skip) { predict(x, y, n, n, 0, true); }
    else {
      intra_ = !sl_->type || c_.get(cPredMode);
      if (!intra_ || lg == s_.minCb) part_ = partMode(lg);
      if (part_ == kNxN && intra_ && lg <= s_.minTb) throw Bad{"partition"};
      if (intra_) {
        if (part_ == k2Nx2N && s_.pcm && lg >= s_.pcmMin && lg <= s_.pcmMax) pcm = c_.terminate();
        if (pcm) pcmUnit(x, y, lg); else intraModes(x, y, n);
      } else {
        const int h = n / 2, q = n / 4;
        merged_ = false;
        switch (part_) {
          case k2Nx2N: predict(x, y, n, n, 0, false); break;
          case k2NxN: predict(x, y, n, h, 0, false); predict(x, y + h, n, h, 1, false); break;
          case kNx2N: predict(x, y, h, n, 0, false); predict(x + h, y, h, n, 1, false); break;
          case k2NxnU: predict(x, y, n, q, 0, false); predict(x, y + q, n, n - q, 1, false); break;
          case k2NxnD: predict(x, y, n, n - q, 0, false); predict(x, y + n - q, n, q, 1, false); break;
          case knLx2N: predict(x, y, q, n, 0, false); predict(x + q, y, n - q, n, 1, false); break;
          case knRx2N: predict(x, y, n - q, n, 0, false); predict(x + n - q, y, q, n, 1, false); break;
          default: for (int i = 0; i < 4; i++) predict(x + (i & 1) * h, y + (i >> 1) * h, h, h, i, false);
        }
      }
      if (!pcm) {
        bool root = true;
        if (!intra_ && !(part_ == k2Nx2N && merged_)) root = c_.get(cRootCbf);
        if (root) {
          maxDepth_ = intra_ ? s_.depthIntra + (part_ == kNxN) : s_.depthInter;
          tree(x, y, x, y, lg, 0, 0, s_.cf != 0, s_.cf != 0);
        }
      }
    }
    fill(k_.qp, x, y, n, n, qp_);
    lastQp_ = qp_;
    if (bypass_ || (pcm && s_.pcmNoFilter)) fill(k_.keep, x, y, n, n, 1);
  }
  void markEdges(int x, int y, int w, int h, int bit) {
    uint8_t* e = &k_.edge[at(x, y)];
    if (!(x & 7)) for (int j = 0; j < h >> 2; j++) e[j * w4_] |= bit;
    if (!(y & 7)) for (int i = 0; i < w >> 2; i++) e[i] |= bit * 2;
  }
  void pcmUnit(int x, int y, int lg) {
    Bits b = c_.rest();
    const int n = 1 << lg, colour = s_.cf ? 2 * (n >> s_.sx) * (n >> s_.sy) : 0;
    const size_t need = (size_t)n * n * s_.pcmDepth[0] + (size_t)colour * s_.pcmDepth[1];
    if (b.pos() + need > b.size()) throw Bad{"PCM data"};
    Op o{}; o.kind = Op::kPcm; o.x = x; o.y = y; o.lg = lg; o.coef = (uint32_t)k_.coef.size();
    for (int i = 0; i < n * n; i++) k_.coef.push_back(b.get(s_.pcmDepth[0]) << (s_.depth - s_.pcmDepth[0]));
    for (int i = 0; i < colour; i++) k_.coef.push_back(b.get(s_.pcmDepth[1]) << (s_.depth - s_.pcmDepth[1]));
    c_.restart((b.pos() + 7) / 8);
    k_.ops.push_back(o);
    // Neighbours see plain (DC) prediction, which is what `mode` already holds unless another picture part wrote it.
    fill(k_.mode, x, y, n, n, 1);
  }
  void intraModes(int x, int y, int n) {
    const int parts = part_ == kNxN ? 4 : 1, h = part_ == kNxN ? n / 2 : n;
    bool prev[4]; int idx[4];
    for (int i = 0; i < parts; i++) prev[i] = c_.get(cIntra);
    for (int i = 0; i < parts; i++) idx[i] = prev[i] ? (c_.bypass() ? 1 + c_.bypass() : 0) : c_.bypass(5);
    for (int i = 0; i < parts; i++) {
      const int a = x + (i & 1) * h, b = y + (i >> 1) * h;
      int A = available(a, b, a - 1, b) ? k_.mode[at(a - 1, b)] : 1;
      int B = available(a, b, a, b - 1) && b - 1 >= (b >> s_.ctb) << s_.ctb ? k_.mode[at(a, b - 1)] : 1;
      int m[3];
      if (A == B) {
        if (A < 2) { m[0] = 0; m[1] = 1; m[2] = 26; }
        else { m[0] = A; m[1] = 2 + ((A + 29) % 32); m[2] = 2 + ((A - 2 + 1) % 32); }
      } else { m[0] = A; m[1] = B; m[2] = A && B ? 0 : A != 1 && B != 1 ? 1 : 26; }
      int v;
      if (prev[i]) v = m[idx[i]];
      else {
        if (m[0] > m[1]) std::swap(m[0], m[1]);
        if (m[0] > m[2]) std::swap(m[0], m[2]);
        if (m[1] > m[2]) std::swap(m[1], m[2]);
        v = idx[i];
        for (int k : m) v += v >= k;
      }
      modes_[i] = v;
      fill(k_.mode, a, b, h, h, v);
    }
    static const uint8_t other[4] = {0, 26, 10, 1};
    static const uint8_t flat[35] = {0,1,2,2,2,2,3,5,7,8,10,12,13,15,17,18,19,20,21,22,23,23,24,24,25,25,26,27,27,28,28,29,29,30,31};  // 4:2:2 samples are not square
    if (s_.cf) for (int i = 0; i < (s_.cf == 3 ? parts : 1); i++) {
      int& m = chroma_[i];
      if (!c_.get(cChroma)) m = modes_[i];
      else { m = other[c_.bypass(2)]; if (m == modes_[i]) m = 34; }
      if (s_.cf == 2) m = flat[m];
    }
  }

  // ---- Transform tree
  void tree(int x, int y, int xb, int yb, int lg, int depth, int idx, int cb, int cr) {  // cb, cr: one bit per colour block
    const bool intraSplit = intra_ && part_ == kNxN;
    bool split;
    if (lg <= s_.maxTb && lg > s_.minTb && depth < maxDepth_ && !(intraSplit && !depth)) split = c_.get(cSplitT + 5 - lg);
    else split = lg > s_.maxTb || (intraSplit && !depth) || (!s_.depthInter && !intra_ && part_ != k2Nx2N && !depth);
    if (split && lg <= 2) throw Bad{"transform split"};
    if ((lg > 2 && s_.cf) || s_.cf == 3) {
      const bool two = s_.cf == 2 && (!split || lg == 3);
      for (int* c : {&cb, &cr}) if (*c) { *c = c_.get(cCbfC + depth); if (two) *c |= c_.get(cCbfC + depth) << 1; }
    }
    if (split) {
      const int h = 1 << (lg - 1);
      for (int i = 0; i < 4; i++) tree(x + (i & 1) * h, y + (i >> 1) * h, x, y, lg - 1, depth + 1, i, cb, cr);
      return;
    }
    const bool luma = intra_ || depth || cb || cr ? c_.get(cCbfL + !depth) : true;
    transform(x, y, xb, yb, lg, idx, luma, cb, cr);
  }
  void transform(int x, int y, int xb, int yb, int lg, int idx, bool luma, int cb, int cr) {
    const int n = 1 << lg;
    markEdges(x, y, n, n, 1);
    if ((luma || cb || cr) && p_->cuQp && !deltaKnown_) {
      int v = 0;
      while (v < 5 && c_.get(cDqp + (v > 0))) v++;
      if (v == 5) { int k = 0; while (c_.bypass()) { v += 1 << k; if (++k > 16) throw Bad{"QP change"}; } while (k--) v += c_.bypass() << k; }
      if (v && c_.bypass()) v = -v;
      const int off = 6 * (s_.depth - 8);
      if (v < -(26 + off / 2) || v > 25 + off / 2) throw Bad{"QP change"};
      deltaKnown_ = true; delta_ = v;
      setQp();
    }
    if (luma) fill(k_.cbf, x, y, n, n, 1);
    const int q = intra_ && part_ == kNxN ? ((y - cy_) * 2 / cn_) * 2 + (x - cx_) * 2 / cn_ : 0, mode = intra_ ? modes_[q] : -1;
    if (intra_) intraOp(x, y, lg, 0, mode, x, y);
    if (luma) residual(x, y, lg, 0, mode);
    if (!s_.cf) return;
    if (lg == 2 && s_.cf != 3) { if (idx != 3) return; x = xb; y = yb; }
    const int lc = s_.cf == 3 ? lg : lg == 2 ? 2 : lg - 1, cm = chroma_[s_.cf == 3 ? q : 0];
    for (int c = 1; c < 3; c++) for (int k = 0; k < (s_.cf == 2 ? 2 : 1); k++) {
      const int a = x >> s_.sx, b = (y >> s_.sy) + (k << lc);
      if (intra_) intraOp(a, b, lc, c, cm, a << s_.sx, b << s_.sy);
      if ((c == 1 ? cb : cr) >> k & 1) residual(a, b, lc, c, intra_ ? cm : -1);
    }
  }
  // (x, y) in samples of the plane, (lx, ly) in luma samples.
  void intraOp(int x, int y, int lg, int c, int mode, int lx, int ly) {
    Op o{};
    o.kind = Op::kIntra; o.x = x; o.y = y; o.lg = lg; o.comp = c; o.mode = mode;
    const int n = 1 << lg, unit = c && s_.sx ? 2 : 4, u = 2 * n / unit, sx = c ? s_.sx : 0, sy = c ? s_.sy : 0;  // u groups of neighbours on each side
    auto ok = [&](int a, int b) { return available(lx, ly, a, b) && !(p_->constrainedIntra && pic_.motion[at(a, b)].use); };
    // Blocks become available in groups, but checking each one is still cheap next to reading coefficients.
    uint64_t m = 0;
    for (int k = 0; k < u; k++) if (ok(lx - 1, ly + ((2 * n - unit - unit * k) << sy))) m |= 1ull << k;
    if (ok(lx - 1, ly - 1)) m |= 1ull << u;
    for (int k = 0; k < u; k++) if (ok(lx + (unit * k << sx), ly - 1)) m |= 1ull << (u + 1 + k);
    o.have = m;
    k_.ops.push_back(o);
  }

  void residual(int x, int y, int lg, int comp, int mode) {
    static const uint8_t small[16] = {0, 1, 4, 5, 2, 3, 4, 5, 6, 6, 8, 8, 7, 7, 8, 8};
    static const uint8_t pattern[4][16] = {  // [groups right | below << 1][y * 4 + x]
      {2,1,1,0,1,1,0,0,1,0,0,0,0,0,0,0}, {2,2,2,2,1,1,1,1,0,0,0,0,0,0,0,0}, {2,1,0,0,2,1,0,0,2,1,0,0,2,1,0,0}, {2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2}};
    static const int scale[6] = {40, 45, 51, 57, 64, 72};
    Op o{};
    o.kind = Op::kResidual; o.x = x; o.y = y; o.lg = lg; o.comp = comp; o.coef = (uint32_t)k_.coef.size();
    const int n = 1 << lg;
    k_.coef.resize(k_.coef.size() + n * n);
    int16_t* out = &k_.coef[o.coef];
    if (bypass_) o.flags |= kBypass;
    else if (p_->skipTransform && lg == 2 && c_.get(cSkipT + (comp > 0))) o.flags |= kSkipTransform;
    if (comp == 0 && lg == 2 && intra_ && !o.flags) o.flags |= kSine;

    Cabac::Fast r(c_);
    const int off = comp ? 15 : 3 * (lg - 2) + ((lg - 1) >> 2), sh = comp ? lg - 2 : (lg + 1) >> 2, most = 2 * lg - 1;
    int lx = 0, ly = 0;
    while (lx < most && r.get(cLastX + off + (lx >> sh))) lx++;
    while (ly < most && r.get(cLastY + off + (ly >> sh))) ly++;
    auto suffix = [&](int v) { if (v < 4) return v; int k = (v >> 1) - 1, s = 0; for (int i = 0; i < k; i++) s = s << 1 | r.bypass(); return (1 << k) * (2 + (v & 1)) + s; };
    lx = suffix(lx); ly = suffix(ly);
    int order = 0;
    if (mode >= 0 && (lg == 2 || (lg == 3 && (!comp || s_.cf == 3)))) order = mode >= 6 && mode <= 14 ? 2 : mode >= 22 && mode <= 30 ? 1 : 0;
    if (order == 2) std::swap(lx, ly);

    const Scans& sc = scans();
    const uint8_t *groups = sc.p[order][lg - 2], *inner = sc.p[order][2];
    const int lastGroup = sc.at[order][lg - 2][(ly >> 2) * 8 + (lx >> 2)], lastPos = sc.at[order][2][(ly & 3) * 8 + (lx & 3)];
    uint8_t coded[10][10] = {};
    const int qp = tuQp_[comp], shift = s_.depth + lg - 5, inter = intra_ ? 0 : 3;
    const int64_t mul = (int64_t)scale[qp % 6] << (qp / 6), round = 1ll << (shift - 1);
    const uint8_t* list = nullptr; int dc = 16;
    if (lists_) {
      const int m = inter + comp;
      list = lg == 2 ? lists_->s4[m] : lg == 3 ? lists_->s8[m] : lg == 4 || comp ? lists_->s16[m] : lists_->s32[m];
      dc = lg == 4 || (lg == 5 && comp) ? lists_->dc16[m] : lg == 5 ? lists_->dc32[m] : list[0];
    }
    int one = 1, right = 0, low = 0;
    for (int g = lastGroup; g >= 0; g--) {
      const int gx = groups[g] & 7, gy = groups[g] >> 3, near = coded[gy][gx + 1] | coded[gy + 1][gx] << 1;
      bool infer = false, on = true;
      if (g < lastGroup && g > 0) { on = r.get(cGroup + (near ? 1 : 0) + (comp ? 2 : 0)); infer = true; }
      if (!on) continue;
      coded[gy][gx] = 1;
      int pos[16], num = 0;
      int start = 15;
      if (g == lastGroup) { start = lastPos - 1; pos[num++] = lastPos; }
      const int base = cSig + (comp ? 27 + (lg == 3 ? 9 : 12) : (gx || gy ? 3 : 0) + (lg == 3 ? (order ? 15 : 9) : 21));
      const uint8_t* pat = pattern[near];
      for (int i = start; i > 0; i--) {
        const int q = inner[i], k = (q >> 3) * 4 + (q & 7);
        if (r.get(lg == 2 ? cSig + (comp ? 27 : 0) + small[k] : base + pat[k])) { pos[num++] = i; infer = false; }
      }
      if (start >= 0) {
        if (infer) pos[num++] = 0;
        else {
          int ctx = lg == 2 || !(gx | gy) ? cSig + (comp ? 27 : 0) : base + pat[0];
          if (r.get(ctx)) pos[num++] = 0;
        }
      }
      if (!num) continue;
      int set = g == 0 || comp ? 0 : 2;
      if (g != lastGroup && one == 0) set++;
      one = 1;
      int level[16], firstOne = -1;
      const int eight = std::min(num, 8);
      for (int i = 0; i < eight; i++) {
        const int f = r.get(cOne + set * 4 + one + (comp ? 16 : 0));
        level[i] = 1 + f;
        if (f) { one = 0; if (firstOne < 0) firstOne = i; } else if (one > 0 && one < 3) one++;
      }
      for (int i = eight; i < num; i++) level[i] = 1;
      if (firstOne >= 0) level[firstOne] += r.get(cTwo + set + (comp ? 4 : 0));
      const bool hide = p_->signHiding && !bypass_ && pos[0] - pos[num - 1] > 3;
      int signs = 0;
      const int ns = num - hide;
      for (int i = 0; i < ns; i++) signs = signs << 1 | r.bypass();
      signs <<= 16 - ns;
      int rice = 0, sum = 0;
      for (int i = 0; i < num; i++) {
        int v = level[i];
        if (v == (i < 8 ? (i == firstOne ? 3 : 2) : 1)) {
          int pre = 0, rem;
          while (pre < 32 && r.bypass()) pre++;
          if (pre > 24) throw Bad{"coefficient"};
          auto bits = [&](int k) { int t = 0; while (k--) t = t << 1 | r.bypass(); return t; };
          if (pre <= 3) rem = (pre << rice) + bits(rice); else rem = (((1 << (pre - 3)) + 3 - 1) << rice) + bits(pre - 3 + rice);
          v += rem;
          if (v > 3 * (1 << rice)) rice = std::min(rice + 1, 4);
        }
        sum += v;
        if (signs & 0x8000) v = -v;
        signs <<= 1;
        if (hide && i == num - 1 && (sum & 1)) v = -v;
        const int q = inner[pos[i]], px = gx * 4 + (q & 7), py = gy * 4 + (q >> 3);
        if (!bypass_) {
          int m = 16;
          if (list) m = lg == 2 ? list[py * 4 + px] : px | py ? list[(py >> (lg - 3)) * 8 + (px >> (lg - 3))] : dc;
          v = (int)std::min<int64_t>(32767, std::max<int64_t>(-32768, (sat16(v) * mul * m + round) >> shift));
        }
        right = std::max(right, px); low = std::max(low, py);
        out[py * n + px] = v;
      }
    }
    o.right = right; o.low = low;
    k_.ops.push_back(o);
  }

  // ---- Motion
  bool usable(int x, int y, int xn, int yn, int w, int h, int part) const {
    if (xn >= cx_ && yn >= cy_ && xn < cx_ + cn_ && yn < cy_ + cn_) {
      if (w * 2 == cn_ && h * 2 == cn_ && part == 1 && cy_ + h <= yn && cx_ + w > xn) return false;
      // Parts of this unit that come later have not been read yet.
    } else if (!available(x, y, xn, yn)) return false;
    return pic_.motion[at(xn, yn)].use != 0;
  }
  static Mv scaleMv(Mv v, int td, int tb) {
    td = clip3(-128, 127, td); tb = clip3(-128, 127, tb);
    if (!td) return v;
    const int tx = (16384 + abs(td) / 2) / td, f = clip3(-4096, 4095, (tb * tx + 32) >> 6);
    auto one = [&](int a) { a *= f; return sat16(a < 0 ? -((-a + 127) >> 8) : (a + 127) >> 8); };
    return {one(v.x), one(v.y)};
  }
  bool temporalAt(const Pic& col, int x, int y, int ref, int l, Mv* out) const {
    x &= ~15; y &= ~15;
    const Motion& m = col.motion[at(x, y)];
    const int si = col.slice[(y >> s_.ctb) * s_.cw + (x >> s_.ctb)];
    if (!m.use || si < 0) return false;
    const int k = m.use == 1 ? 0 : m.use == 2 ? 1 : noBackward_ ? l : !sl_->colList;
    const Slice& cs = col.slices[si];
    if (cs.lt[k][m.ref[k]] != sl_->lt[l][ref]) return false;
    const int a = col.poc - cs.poc[k][m.ref[k]], b = pic_.poc - sl_->poc[l][ref];
    *out = sl_->lt[l][ref] || a == b ? m.mv[k] : scaleMv(m.mv[k], a, b);
    return true;
  }
  bool temporal(int x, int y, int w, int h, int ref, int l, Mv* out) const {
    if (!sl_->mvp) return false;
    const Pic& col = *sl_->list[sl_->colList][sl_->colRef];
    if (col.motion.size() != pic_.motion.size()) return false;
    const int bx = x + w, by = y + h;
    if (y >> s_.ctb == by >> s_.ctb && by < s_.h && bx < s_.w && temporalAt(col, bx, by, ref, l, out)) return true;
    return temporalAt(col, x + w / 2, y + h / 2, ref, l, out);
  }
  Motion merge(int x, int y, int w, int h, int part, int want) const {
    Motion c[6];
    int n = 0;
    int mode = part_;
    if (p_->parMerge > 2 && cn_ == 8) { x = cx_; y = cy_; w = h = cn_; part = 0; mode = k2Nx2N; }
    auto near = [&](int xn, int yn) -> const Motion* {
      if (x >> p_->parMerge == xn >> p_->parMerge && y >> p_->parMerge == yn >> p_->parMerge) return nullptr;
      return usable(x, y, xn, yn, w, h, part) ? &pic_.motion[at(xn, yn)] : nullptr;
    };
    const Motion *a1 = nullptr, *b1 = nullptr;
    if (!(part == 1 && (mode == kNx2N || mode == knLx2N || mode == knRx2N))) a1 = near(x - 1, y + h - 1);
    if (a1) c[n++] = *a1;
    if (!(part == 1 && (mode == k2NxN || mode == k2NxnU || mode == k2NxnD))) b1 = near(x + w - 1, y - 1);
    if (b1 && !(a1 && *a1 == *b1)) c[n++] = *b1;
    const Motion* t = near(x + w, y - 1);
    if (t && !(b1 && *b1 == *t)) c[n++] = *t;
    t = near(x - 1, y + h);
    if (t && !(a1 && *a1 == *t)) c[n++] = *t;
    if (n < 4) { t = near(x - 1, y - 1); if (t && !(a1 && *a1 == *t) && !(b1 && *b1 == *t)) c[n++] = *t; }
    if (n > want) return c[want];
    const int max = sl_->maxMerge;
    if (n < max) {
      Motion m{};
      for (int l = 0; l < sl_->type; l++) if (temporal(x, y, w, h, 0, l, &m.mv[l])) m.use |= 1 << l;
      if (m.use) c[n++] = m;
    }
    if (n > want) return c[want];
    if (sl_->type == 2 && n > 1 && n < max) {
      static const uint8_t p0[12] = {0, 1, 0, 2, 1, 2, 0, 3, 1, 3, 2, 3}, p1[12] = {1, 0, 2, 0, 2, 1, 3, 0, 3, 1, 3, 2};
      const int orig = n;
      for (int i = 0; i < orig * (orig - 1) && n < max; i++) {
        const Motion &a = c[p0[i]], &b = c[p1[i]];
        if (!(a.use & 1) || !(b.use & 2)) continue;
        if (sl_->id[0][a.ref[0]] == sl_->id[1][b.ref[1]] && a.mv[0] == b.mv[1]) continue;
        Motion m; m.use = 3; m.mv[0] = a.mv[0]; m.mv[1] = b.mv[1]; m.ref[0] = a.ref[0]; m.ref[1] = b.ref[1];
        c[n++] = m;
      }
    }
    if (n > want) return c[want];
    const int refs = sl_->type == 1 ? sl_->num[0] : std::min(sl_->num[0], sl_->num[1]), z = want - n;
    Motion m{};
    m.use = sl_->type == 1 ? 1 : 3; m.ref[0] = m.ref[1] = z < refs ? z : 0;
    return m;
  }
  Mv guess(int x, int y, int w, int h, int part, int l, int ref, int which) const {
    const int id = sl_->id[l][ref], poc = sl_->poc[l][ref]; const bool lt = sl_->lt[l][ref];
    auto near = [&](int xn, int yn) -> const Motion* { return usable(x, y, xn, yn, w, h, part) ? &pic_.motion[at(xn, yn)] : nullptr; };
    auto exact = [&](const Motion* m, Mv* o) {
      if (m) for (int k : {l, 1 - l}) if (m->use >> k & 1 && sl_->id[k][m->ref[k]] == id) { *o = m->mv[k]; return true; }
      return false;
    };
    auto scaled = [&](const Motion* m, Mv* o) {
      if (m) for (int k : {l, 1 - l}) if (m->use >> k & 1 && sl_->lt[k][m->ref[k]] == lt) {
        const int p = sl_->poc[k][m->ref[k]];
        *o = lt || p == poc ? m->mv[k] : scaleMv(m->mv[k], pic_.poc - p, pic_.poc - poc);
        return true;
      }
      return false;
    };
    const Motion *a[2] = {near(x - 1, y + h), near(x - 1, y + h - 1)}, *b[3] = {near(x + w, y - 1), near(x + w - 1, y - 1), near(x - 1, y - 1)};
    Mv A{}, B{}, list[3] = {};
    const bool isScaled = a[0] || a[1];
    bool hasA = exact(a[0], &A) || exact(a[1], &A) || scaled(a[0], &A) || scaled(a[1], &A);
    bool hasB = exact(b[0], &B) || exact(b[1], &B) || exact(b[2], &B);
    if (!isScaled) {
      if (hasB) { hasA = true; A = B; }
      hasB = scaled(b[0], &B) || scaled(b[1], &B) || scaled(b[2], &B);
    }
    int n = 0;
    if (hasA) list[n++] = A;
    if (hasB && !(hasA && A == B)) list[n++] = B;
    if (n < 2 && which >= n) { Mv t; if (temporal(x, y, w, h, ref, l, &t)) list[n++] = t; }
    return list[which];
  }
  Mv readMvd() {
    const bool g0 = c_.get(cMvd), g1 = c_.get(cMvd);
    const bool h0 = g0 && c_.get(cMvd + 1), h1 = g1 && c_.get(cMvd + 1);
    auto rest = [&](bool g, bool h) {
      if (!g) return 0;
      int v = 1;
      if (h) { int k = 1; v = 2; while (c_.bypass()) { v += 1 << k; if (++k > 16) throw Bad{"motion"}; } while (k--) v += c_.bypass() << k; }
      return c_.bypass() ? -v : v;
    };
    const int x = rest(g0, h0), y = rest(g1, h1);
    return {(int16_t)x, (int16_t)y};
  }
  int refIdx(int l) {
    const int max = sl_->num[l] - 1;
    int v = 0;
    while (v < max && (v < 2 ? c_.get(cRef + v) : c_.bypass())) v++;
    return v;
  }
  void predict(int x, int y, int w, int h, int part, bool skip) {
    Motion m{};
    merged_ = skip || c_.get(cMerge);
    if (merged_) {
      int idx = 0;
      if (sl_->maxMerge > 1 && c_.get(cMergeIdx)) { idx = 1; while (idx < sl_->maxMerge - 1 && c_.bypass()) idx++; }
      m = merge(x, y, w, h, part, idx);
      if (m.use == 3 && w + h == 12) m.use = 1;
    } else {
      int dir = 1;
      if (sl_->type == 2) {
        if (w + h != 12 && c_.get(cInterDir + depth_)) dir = 3; else dir = 1 + c_.get(cInterDir + 4);
      }
      m.use = dir;
      Mv d[2] = {}; int which[2] = {};
      for (int l = 0; l < 2; l++) if (dir >> l & 1) {
        m.ref[l] = refIdx(l);
        if (!(l == 1 && sl_->mvdZero && dir == 3)) d[l] = readMvd();
        which[l] = c_.get(cMvp);
      }
      for (int l = 0; l < 2; l++) if (dir >> l & 1) {
        Mv g = guess(x, y, w, h, part, l, m.ref[l], which[l]);
        m.mv[l] = {(int16_t)(g.x + d[l].x), (int16_t)(g.y + d[l].y)};
      }
    }
    if ((m.use & 1 && m.ref[0] >= sl_->num[0]) || (m.use & 2 && m.ref[1] >= sl_->num[1])) throw Bad{"reference index"};
    fill(pic_.motion, x, y, w, h, m);
    if (part) markEdges(x, y, w, h, 4);
    Op o{};
    o.kind = Op::kInter; o.x = x; o.y = y; o.w4 = w >> 2; o.h4 = h >> 2; o.coef = (uint32_t)k_.parts.size();
    k_.parts.push_back(m);
    k_.ops.push_back(o);
  }

  Pic& pic_; const Sps& s_; Work& k_; Progress& progress_;
  const Slice* sl_ = nullptr; const Pps* p_ = nullptr; const Lists* lists_ = nullptr;
  Cabac c_; Cabac::Saved row_, end_;
  bool rowSaved_ = false, saved_ = false, noBackward_ = false, tidy_ = true, intra_ = false, bypass_ = false, merged_ = false, deltaKnown_ = false;
  int index_ = 0, ctb_ = -1, next_ = 0, w4_ = 0, cx_ = 0, cy_ = 0, cn_ = 0, depth_ = 0, part_ = 0, maxDepth_ = 0;
  int qp_ = 0, lastQp_ = 0, predQp_ = 0, delta_ = 0, tuQp_[3] = {}, modes_[4] = {}, chroma_[4] = {};
};
