// Headers and reference pictures (included by av1.cpp).

class Av1 final : public VideoDecoder {
 public:
  explicit Av1(int threads) : shelf_(std::make_shared<Shelf>()), pipe_(threads, 4) {}
  bool configure(const uint8_t* d, size_t n) override {
    if (n > 4 && d[0] == 0x81) { d += 4; n -= 4; }  // av1C box
    return decode(d, n, 0);
  }
  static std::string probe(const uint8_t* d, size_t n) {
    if (n > 4 && d[0] == 0x81) { d += 4; n -= 4; }
    Av1 a(1); a.decode(d, n, 0);
    return a.err_;
  }
  bool decode(const uint8_t* d, size_t n, int64_t pts) override {
    draining_ = false;
    if (!err_.empty()) return false;
    pts_ = pts;
    const uint8_t* end = d + n;
    try {
      while (d < end) {
        Bits b(d, end - d);
        b.bit(); const int type = b.get(4); const bool ext = b.bit(), sized = b.bit(); b.bit();
        int tid = 0, sid = 0;
        if (ext) { tid = b.get(3); sid = b.get(2); b.get(3); }
        size_t size = end - d - 1 - ext, head = 1 + ext;
        if (sized) { size = 0; for (int i = 0; i < 8; i++) { const int v = b.get(8); size |= (size_t)(v & 127) << (7 * i); head++; if (!(v & 128)) break; } }
        if (head > (size_t)(end - d) || size > (size_t)(end - d) - head) throw Bad{"unit size"};
        const uint8_t* p = d + head;
        d = p + size;
        if (type != 1 && type != 2 && ext && seq_.op && !((seq_.op >> tid & 1) && (seq_.op >> (sid + 8) & 1))) continue;
        switch (type) {
          case 1: sequence(p, size); break;
          case 2: finish(); break;
          case 3: case 7: if (!job_) header(p, size, false); break;
          case 6: finish(); header(p, size, true); break;
          case 4: if (job_) tileGroup(p, size); break;
          default: break;
        }
      }
      finish();
    } catch (const Bad&) { job_.reset(); damaged_ = true; }
    catch (const Unsupported& u) { err_ = u.why; job_.reset(); return false; }
    return true;
  }
  bool next(Frame* f) override {
    if (out_.empty()) return false;
    auto s = out_.front();
    if (s->job) { if (!draining_ && !pipe_.done(*s->job)) return false; pipe_.wait(*s->job); }
    const Pic& p = *s->pic; auto px = s->px ? s->px : p.px;
    out_.pop_front();
    if (!px) return next(f);
    *f = Frame();
    f->width = p.w; f->height = p.h; f->depth = p.depth; f->pts = s->pts; f->corrupt = p.corrupt; f->colorspace = p.colorspace; f->fullRange = p.fullRange; f->transfer = p.transfer; f->ssx = p.subX; f->ssy = p.subY;
    for (int i = 0; i < 3; i++) { f->plane[i] = px->p[i]; f->stride[i] = px->stride[i]; }
    f->owner = px;
    return true;
  }
  void drain() override { draining_ = true; }
  void flush() override { job_.reset(); out_.clear(); for (auto& r : slot_) r.reset(); start_ = true; }
  void setThreads(int n) override { pipe_.setThreads(n); }
  void setEase(int level) override { ease_ = level; }
  void work(uint64_t* n, uint64_t* p) const override { pipe_.work(n, p); }
  void pace(uint64_t* r, uint64_t* d) const override { pipe_.pace(r, d); }
  void crew(std::vector<int>* r, std::vector<int>* p) override { pipe_.crew(r, p); }
  const std::string& error() const override { return err_; }

 private:
  static int su(Bits& b, int n) { const int v = b.get(n); return v & 1 << (n - 1) ? v - (1 << n) : v; }
  static int ns(Bits& b, int n) { const int w = msb(n) + 1, m = (1 << w) - n, v = b.get(w - 1); return v < m ? v : (v << 1) - m + b.bit(); }

  void sequence(const uint8_t* d, size_t n) {
    if (seq_.raw.size() == n && !memcmp(seq_.raw.data(), d, n)) return;
    Bits b(d, n); Sequence s;
    s.raw.assign(d, d + n);
    s.profile = b.get(3); s.still = b.bit(); s.reduced = b.bit();
    int delayBits = 0;
    if (s.reduced) b.get(5);
    else {
      if (b.bit()) {
        b.get(32); b.get(32); s.equalTime = b.bit();
        if (s.equalTime) b.ue();
        if ((s.model = b.bit())) { delayBits = b.get(5) + 1; b.get(32); s.removalBits = b.get(5) + 1; s.presentBits = b.get(5) + 1; }
      }
      const bool delay = b.bit();
      s.points = b.get(5) + 1;
      for (int i = 0; i < s.points; i++) {
        s.opIdc[i] = b.get(12);
        if (b.get(5) > 7) b.bit();
        if (s.model && (s.opModel[i] = b.bit())) { b.get(delayBits); b.get(delayBits); b.bit(); }
        if (delay && b.bit()) b.get(4);
      }
      s.op = s.opIdc[0];
    }
    s.wBits = b.get(4) + 1; s.hBits = b.get(4) + 1; s.maxW = b.get(s.wBits) + 1; s.maxH = b.get(s.hBits) + 1;
    if (!s.reduced && (s.ids = b.bit())) { s.idDelta = b.get(4) + 2; s.idBits = b.get(3) + s.idDelta + 1; }
    s.sb128 = b.bit(); s.filterIntra = b.bit(); s.edgeFilter = b.bit();
    if (!s.reduced) {
      s.interIntra = b.bit(); s.masked = b.bit(); s.warped = b.bit(); s.dual = b.bit();
      if ((s.order = b.bit())) { s.jnt = b.bit(); s.refMvs = b.bit(); }
      s.forceScreen = b.bit() ? 2 : (int)b.bit();
      s.forceWhole = s.forceScreen > 0 ? (b.bit() ? 2 : (int)b.bit()) : 2;
      if (s.order) s.hintBits = b.get(3) + 1;
    }
    s.superres = b.bit(); s.cdef = b.bit(); s.restoration = b.bit();
    const bool high = b.bit();
    s.depth = s.profile == 2 && high ? (b.bit() ? 12 : 10) : high ? 10 : 8;
    s.mono = s.profile != 1 && b.bit();
    int primaries = 2; s.transfer = 2;
    if (b.bit()) { primaries = b.get(8); s.transfer = b.get(8); s.matrix = b.get(8); }
    s.colorspace = s.matrix == 1 ? 2 : s.matrix == 9 || s.matrix == 10 ? 3 : s.matrix == 5 || s.matrix == 6 ? 1 : 0;
    if (s.mono) s.fullRange = b.bit();
    else {
      s.subX = s.subY = s.profile == 0;
      if (primaries == 1 && s.transfer == 13 && s.matrix == 0) { s.fullRange = true; s.subX = s.subY = 0; }
      else {
        s.fullRange = b.bit();
        if (s.profile == 2) { s.subX = s.depth == 12 ? b.bit() : 1; s.subY = s.subX && s.depth == 12 ? b.bit() : 0; }
        if (s.subX && s.subY) b.get(2);
      }
      if (!s.matrix && !s.subX) s.colorspace = 4;
      s.uvDelta = b.bit();
    }
    s.grain = b.bit();
    if (b.overrun() || s.profile > 2) throw Bad{"sequence header"};
    if (s.maxW > 8192 || s.maxH > 8192) throw Unsupported{"the picture is too large"};
    finish();
    seq_ = std::move(s); have_ = true;
  }

  // ---- Picture size
  void superres(Bits& b, Header& h) {
    h.superres = seq_.superres && b.bit(); h.denom = h.superres ? b.get(3) + 9 : 8;
    h.upW = h.w; h.w = (h.upW * 8 + h.denom / 2) / h.denom;
    h.miCols = 2 * ((h.w + 7) >> 3); h.miRows = 2 * ((h.h + 7) >> 3);
  }
  void size(Bits& b, Header& h, bool custom) {
    if (custom) { h.w = b.get(seq_.wBits) + 1; h.h = b.get(seq_.hBits) + 1; } else { h.w = seq_.maxW; h.h = seq_.maxH; }
    superres(b, h);
    if (b.bit()) { b.get(16); b.get(16); }
  }
  void shortRefs(Header& h, int last, int gold) {
    int hint[8]; bool used[8] = {}; const int cur = 1 << (h.hintBits - 1);
    for (int& r : h.ref) r = -1;
    h.ref[0] = last; h.ref[3] = gold; used[last] = used[gold] = true;
    for (int i = 0; i < 8; i++) hint[i] = cur + h.dist(slot_[i] ? slot_[i]->hint : 0, h.hint);
    auto pick = [&](bool ahead, bool latest) {
      int r = -1;
      for (int i = 0; i < 8; i++) if (!used[i] && (hint[i] >= cur) == ahead && (r < 0 || (latest ? hint[i] >= hint[r] : hint[i] < hint[r]))) r = i;
      if (r >= 0) used[r] = true;
      return r;
    };
    h.ref[6] = pick(true, true); h.ref[4] = pick(true, false); h.ref[5] = pick(true, false);
    static const uint8_t rest[5] = {1, 2, 4, 5, 6};
    for (int i : rest) if (h.ref[i] < 0) h.ref[i] = pick(false, true);
    int r = 0;
    for (int i = 1; i < 8; i++) if (hint[i] < hint[r]) r = i;
    for (int& q : h.ref) if (q < 0) q = r;
  }

  void header(const uint8_t* d, size_t n, bool withTiles) {
    if (!have_) throw Bad{"no sequence header"};
    const Sequence& s = seq_;
    Bits b(d, n); Header h;
    h.depth = s.depth; h.mono = s.mono; h.subX = s.subX; h.subY = s.subY; h.sb128 = s.sb128; h.hintBits = s.hintBits;
    h.filterIntra = s.filterIntra; h.edgeFilter = s.edgeFilter; h.interIntra = s.interIntra; h.masked = s.masked; h.dualFilter = s.dual; h.jntComp = s.jnt;
    if (!s.reduced) {
      if (b.bit()) {
        const int k = b.get(3); PicP p = slot_[k];
        if (s.model && !s.equalTime) b.get(s.presentBits);
        if (s.ids) b.get(s.idBits);
        if (!p) { if (start_) return; throw Bad{"missing picture"}; }
        if (p->key) { start_ = false; for (auto& r : slot_) r = p; }
        else if (start_) return;
        show(p, p->grain);
        return;
      }
      h.type = b.get(2); h.show = b.bit();
      if (h.show && s.model && !s.equalTime) b.get(s.presentBits);
      h.showable = h.show ? h.type != 0 : b.bit();
      h.robust = h.type == 3 || (h.type == 0 && h.show) || b.bit();
    } else h.robust = true;
    const bool fresh = h.type == 0 && h.show;
    h.fixedCdf = b.bit();
    h.screen = s.forceScreen == 2 ? b.bit() : s.forceScreen;
    if (h.screen) h.wholeMv = s.forceWhole == 2 ? b.bit() : s.forceWhole;
    if (h.intra()) h.wholeMv = true;
    if (s.ids) b.get(s.idBits);
    const bool custom = h.type == 3 || (!s.reduced && b.bit());
    h.hint = b.get(h.hintBits);
    h.primary = h.intra() || h.robust ? 7 : b.get(3);
    if (s.model && b.bit()) for (int i = 0; i < s.points; i++) if (s.opModel[i] && (!s.opIdc[i] || ((s.opIdc[i] & 1) && (s.opIdc[i] >> 8 & 1)))) b.get(s.removalBits);
    h.refresh = h.type == 3 || fresh ? 255 : b.get(8);
    if (h.type == 2 && h.refresh == 255) throw Bad{"intra-only picture"};
    if ((!h.intra() || h.refresh != 255) && h.robust && s.order) for (int i = 0; i < 8; i++) {
      const int v = b.get(h.hintBits);
      if (!start_ && (!slot_[i] || slot_[i]->hint != v) && !h.intra()) throw Bad{"missing reference"};
    }
    if (h.intra()) {
      size(b, h, custom);
      if (h.screen && h.upW == h.w) h.intrabc = b.bit();
    } else {
      if (start_) return;  // needs pictures from before the seek
      const bool brief = s.order && b.bit();
      if (brief) { const int l = b.get(3), g = b.get(3); shortRefs(h, l, g); }
      for (int i = 0; i < 7; i++) { if (!brief) h.ref[i] = b.get(3); if (s.ids) b.get(s.idDelta); }
      for (int r : h.ref) if (!slot_[r]) throw Bad{"missing reference"};
      bool found = false;
      if (custom && !h.robust) for (int i = 0; i < 7 && !found; i++) if ((found = b.bit())) { h.w = slot_[h.ref[i]]->w; h.h = slot_[h.ref[i]]->h; superres(b, h); }
      if (!found) size(b, h, custom);
      h.hp = !h.wholeMv && b.bit();
      h.filter = b.bit() ? 4 : b.get(2);
      h.motionSwitch = b.bit();
      h.useMvs = !h.robust && s.refMvs && b.bit();
      for (int i = 0; i < 7; i++) {
        const Pic& r = *slot_[h.ref[i]];
        h.hints[i + 1] = r.hint; h.bias[i + 1] = h.dist(r.hint, h.hint) > 0;
        if (r.depth != h.depth || r.mono != h.mono || r.subX != h.subX || r.subY != h.subY) throw Bad{"reference format"};
        if (2 * h.w < r.w || 2 * h.h < r.h || h.w > 16 * r.w || h.h > 16 * r.h) throw Bad{"reference size"};
        h.scaled[i + 1] = ((r.w << 14) + h.w / 2) / h.w != 1 << 14 || ((r.h << 14) + h.h / 2) / h.h != 1 << 14;
      }
    }
    if (h.w > 8192 || h.h > 8192 || h.upW > 8192) throw Unsupported{"the picture is too large"};
    if (h.w < 16 || h.h < 16) throw Unsupported{"the picture is too small"};
    h.keepCdf = !(s.reduced || h.fixedCdf) && !b.bit();
    const Pic* prev = h.primary == 7 ? nullptr : slot_[h.ref[h.primary]].get();
    if (prev) { memcpy(h.refDelta, prev->refDelta, sizeof h.refDelta); memcpy(h.modeDelta, prev->modeDelta, sizeof h.modeDelta); memcpy(h.segHas, prev->segHas, sizeof h.segHas); memcpy(h.segData, prev->segData, sizeof h.segData); }
    tileInfo(b, h);
    auto dq = [&] { return b.bit() ? su(b, 7) : 0; };
    h.qp = b.get(8); h.dq[0][0] = dq();
    if (!h.mono) {
      const bool split = s.uvDelta && b.bit();
      h.dq[1][0] = dq(); h.dq[1][1] = dq();
      if (split) { h.dq[2][0] = dq(); h.dq[2][1] = dq(); } else { h.dq[2][0] = h.dq[1][0]; h.dq[2][1] = h.dq[1][1]; }
    }
    if ((h.qmOn = b.bit())) { h.qm[0] = b.get(4); h.qm[1] = b.get(4); h.qm[2] = s.uvDelta ? b.get(4) : h.qm[1]; }
    segments(b, h, prev);
    if (h.qp > 0 && (h.deltaQ = b.bit())) { h.deltaQRes = b.get(2); if (!h.intrabc && (h.deltaLf = b.bit())) { h.deltaLfRes = b.get(2); h.deltaLfMulti = b.bit(); } }
    h.codedLossless = true;
    for (int i = 0; i < 8; i++) { h.lossless[i] = !h.qindexBase(i) && !h.dq[0][0] && !h.dq[1][0] && !h.dq[1][1] && !h.dq[2][0] && !h.dq[2][1]; h.codedLossless &= h.lossless[i]; }
    h.allLossless = h.codedLossless && h.w == h.upW;
    filters(b, h);
    h.txSelect = !h.codedLossless && b.bit();
    h.refSelect = !h.intra() && b.bit();
    skipMode(b, h);
    h.warpOk = !h.intra() && !h.robust && s.warped && b.bit();
    h.smallSet = b.bit();
    globalMotion(b, h, prev);
    grain(b, h);
    if (b.overrun()) throw Bad{"header"};
    begin(h);
    if (withTiles) { const size_t at = (b.pos() + 7) / 8; if (at > n) throw Bad{"header"}; tileGroup(d + at, n - at); }
  }

  void tileInfo(Bits& b, Header& h) {
    const int shift = h.sb128 ? 5 : 4, cols = (h.miCols + (1 << shift) - 1) >> shift, rows = (h.miRows + (1 << shift) - 1) >> shift, wide = 4096 >> (shift + 2);
    int area = (4096 * 2304) >> (2 * (shift + 2));
    auto log = [](int size, int target) { int k = 0; while (size << k < target) k++; return k; };
    const int minC = log(wide, cols), maxC = log(1, std::min(cols, 64)), maxR = log(1, std::min(rows, 64)), minT = std::max(minC, log(area, rows * cols));
    if (b.bit()) {
      h.colLog = minC; while (h.colLog < maxC && b.bit()) h.colLog++;
      const int w = (cols + (1 << h.colLog) - 1) >> h.colLog;
      for (int i = 0; i < cols; i += w) h.colStart.push_back(i << shift);
      h.rowLog = std::max(minT - h.colLog, 0); while (h.rowLog < maxR && b.bit()) h.rowLog++;
      const int r = (rows + (1 << h.rowLog) - 1) >> h.rowLog;
      for (int i = 0; i < rows; i += r) h.rowStart.push_back(i << shift);
    } else {
      int widest = 0;
      for (int i = 0; i < cols;) { h.colStart.push_back(i << shift); const int w = ns(b, std::min(cols - i, wide)) + 1; widest = std::max(widest, w); i += w; }
      h.colLog = log(1, (int)h.colStart.size());
      area = minT > 0 ? (rows * cols) >> (minT + 1) : rows * cols;
      const int tall = std::max(area / widest, 1);
      for (int i = 0; i < rows;) { h.rowStart.push_back(i << shift); i += ns(b, std::min(rows - i, tall)) + 1; }
      h.rowLog = log(1, (int)h.rowStart.size());
    }
    h.tileCols = (int)h.colStart.size(); h.tileRows = (int)h.rowStart.size();
    h.colStart.push_back(h.miCols); h.rowStart.push_back(h.miRows);
    if (h.tileCols > 64 || h.tileRows > 64) throw Bad{"tiles"};
    if (h.colLog || h.rowLog) { h.ctxTile = b.get(h.colLog + h.rowLog); h.sizeBytes = b.get(2) + 1; if (h.ctxTile >= h.tileCols * h.tileRows) throw Bad{"tiles"}; }
  }
  void segments(Bits& b, Header& h, const Pic* prev) {
    if ((h.segOn = b.bit())) {
      bool data = true;
      h.segUpdate = true;
      if (prev) { if ((h.segUpdate = b.bit())) h.segTime = b.bit(); data = b.bit(); }
      if (data) for (int i = 0; i < 8; i++) for (int j = 0; j < 8; j++) {
        static const uint8_t bits[8] = {8, 6, 6, 6, 6, 3, 0, 0}, lim[8] = {255, 63, 63, 63, 63, 7, 0, 0};
        h.segData[i][j] = 0;
        if ((h.segHas[i][j] = b.bit())) h.segData[i][j] = j < 5 ? clip3(-lim[j], lim[j], su(b, 1 + bits[j])) : clip3(0, lim[j], b.get(bits[j]));
      }
    } else { memset(h.segHas, 0, sizeof h.segHas); memset(h.segData, 0, sizeof h.segData); }
    for (int i = 0; i < 8; i++) for (int j = 0; j < 8; j++) if (h.segHas[i][j]) { h.lastSeg = i; if (j >= 5) h.segPreSkip = true; }
  }
  void filters(Bits& b, Header& h) {
    if (h.codedLossless || h.intrabc) {
      static const int8_t d[8] = {1, 0, 0, 0, -1, 0, -1, -1};
      for (int i = 0; i < 8; i++) h.refDelta[i] = d[i];
      h.modeDelta[0] = h.modeDelta[1] = 0;
    } else {
      h.lfLevel[0] = b.get(6); h.lfLevel[1] = b.get(6);
      if (!h.mono && (h.lfLevel[0] || h.lfLevel[1])) { h.lfLevel[2] = b.get(6); h.lfLevel[3] = b.get(6); }
      h.lfSharp = b.get(3);
      if ((h.lfDeltas = b.bit()) && b.bit()) { for (int& v : h.refDelta) if (b.bit()) v = su(b, 7); for (int& v : h.modeDelta) if (b.bit()) v = su(b, 7); }
    }
    h.cdefOn = seq_.cdef;
    if (!h.codedLossless && !h.intrabc && h.cdefOn) {
      h.cdefDamping = b.get(2) + 3; h.cdefBits = b.get(2);
      for (int i = 0; i < 1 << h.cdefBits; i++) { h.cdefY[i] = b.get(6); if (!h.mono) h.cdefUv[i] = b.get(6); }
    }
    if (h.allLossless || h.intrabc || !seq_.restoration) return;
    static const uint8_t map[4] = {0, 3, 1, 2};
    bool any = false, colour = false;
    for (int i = 0; i < (h.mono ? 1 : 3); i++) { h.lrType[i] = map[b.get(2)]; if (h.lrType[i]) { any = true; colour |= i > 0; } }
    if (!any) return;
    int sh = b.bit();
    if (h.sb128) sh++; else if (sh) sh += b.bit();
    h.lrSize[0] = 64 << sh;
    h.lrSize[1] = h.lrSize[2] = h.lrSize[0] >> (colour && h.subX && h.subY && b.bit());
  }
  void skipMode(Bits& b, Header& h) {
    if (h.intra() || !h.refSelect || !seq_.order) return;
    int f = -1, k = -1;
    for (int i = 0; i < 7; i++) {
      const int v = h.hints[i + 1], d = h.dist(v, h.hint);
      if (d < 0 && (f < 0 || h.dist(v, h.hints[f + 1]) > 0)) f = i;
      if (d > 0 && (k < 0 || h.dist(v, h.hints[k + 1]) < 0)) k = i;
    }
    if (f < 0) return;
    if (k < 0) for (int i = 0; i < 7; i++) { const int v = h.hints[i + 1]; if (h.dist(v, h.hints[f + 1]) < 0 && (k < 0 || h.dist(v, h.hints[k + 1]) > 0)) k = i; }
    if (k < 0) return;
    h.skipRef[0] = 1 + std::min(f, k); h.skipRef[1] = 1 + std::max(f, k);
    h.skipMode = b.bit();
  }
  void globalMotion(Bits& b, Header& h, const Pic* prev) {
    for (auto& g : h.gm) for (int i = 0; i < 6; i++) g[i] = i % 3 == 2 ? 65536 : 0;
    if (h.intra()) return;
    for (int r = 1; r < 8; r++) {
      const int type = b.bit() ? (b.bit() ? 2 : b.bit() ? 1 : 3) : 0;
      h.gmType[r] = type;
      int32_t* g = h.gm[r];
      auto read = [&](int i) {
        int abs = 12, prec = 15;
        if (i < 2) { if (type == 1) { abs = 9 - !h.hp; prec = 3 - !h.hp; } else prec = 6; }
        const int shift = 16 - prec, round = i % 3 == 2 ? 65536 : 0, sub = i % 3 == 2 ? 1 << prec : 0, mx = 1 << abs;
        const int before = prev ? prev->gm[r][i] : round, ref = (before >> shift) - sub + mx, all = 2 * mx + 1;
        int k = 0, mk = 0, v;
        for (;;) {
          const int b2 = k ? 3 + k - 1 : 3, a = 1 << b2;
          if (all <= mk + 3 * a) { v = ns(b, all - mk) + mk; break; }
          if (!b.bit()) { v = b.get(b2) + mk; break; }
          k++; mk += a;
        }
        v = ref << 1 <= all ? recenter(ref, v) : all - 1 - recenter(all - 1 - ref, v);
        g[i] = (v - mx) * (1 << shift) + round;
      };
      if (type >= 2) { read(2); read(3); if (type == 3) { read(4); read(5); } else { g[4] = -g[3]; g[5] = g[2]; } }
      if (type) { read(0); read(1); }
      int sh[4]; h.gmOk[r] = type > 1 && shear(g, sh);
    }
  }
  void grain(Bits& b, Header& h) {
    if (!seq_.grain || (!h.show && !h.showable) || !b.bit()) return;
    GrainInfo g; g.on = true;
    const int seed = b.get(16);
    if (h.type == 1 && !b.bit()) { PicP p = slot_[b.get(3)]; if (!p) throw Bad{"missing reference"}; h.grain = p->grain; h.grain.seed = seed; return; }
    g.seed = seed;
    auto points = [&](int p, int most) { g.count[p] = b.get(4); if (g.count[p] > most) throw Bad{"film grain"}; for (int i = 0; i < g.count[p]; i++) { g.point[p][i][0] = b.get(8); g.point[p][i][1] = b.get(8); if (i && g.point[p][i][0] <= g.point[p][i - 1][0]) throw Bad{"film grain"}; } };
    points(0, 14);
    g.fromLuma = !h.mono && b.bit();
    if (!h.mono && !g.fromLuma && g.count[0]) { points(1, 10); points(2, 10); }
    g.scaleShift = b.get(2) + 8; g.lag = b.get(2);
    const int n = 2 * g.lag * (g.lag + 1), m = n + (g.count[0] > 0);
    if (g.count[0]) for (int i = 0; i < n; i++) g.ar[0][i] = b.get(8) - 128;
    for (int p = 1; p < 3; p++) if (g.fromLuma || g.count[p]) for (int i = 0; i < m; i++) g.ar[p][i] = b.get(8) - 128;
    g.arShift = b.get(2) + 6; g.grainShift = b.get(2);
    for (int p = 0; p < 2; p++) if (g.count[1 + p]) { g.mult[p] = b.get(8) - 128; g.lumaMult[p] = b.get(8) - 128; g.offset[p] = b.get(9) - 256; }
    g.overlap = b.bit(); g.limited = b.bit();
    h.grain = g;
  }

  // ---- Tiles
  void begin(const Header& h) {
    job_ = std::make_shared<Job>();
    job_->h = h; job_->shelf = shelf_;
    if (!h.intra()) for (int i = 0; i < 7; i++) job_->ref[i] = slot_[h.ref[i]];
    if (h.primary != 7) job_->prev = slot_[h.ref[h.primary]];
    nextTile_ = 0;
  }
  void tileGroup(const uint8_t* d, size_t n) {
    const Header& h = job_->h; const int count = h.tileCols * h.tileRows;
    Bits b(d, n);
    int first = 0, last = count - 1;
    if (count > 1 && b.bit()) { first = b.get(h.colLog + h.rowLog); last = b.get(h.colLog + h.rowLog); }
    size_t at = (b.pos() + 7) / 8;
    if (first != nextTile_ || last < first || last >= count || at > n) throw Bad{"tile group"};
    const size_t base = job_->data.size();
    job_->data.insert(job_->data.end(), d, d + n);
    for (int t = first; t <= last; t++) {
      size_t size = n - at;
      if (t < last) {
        if (size < (size_t)h.sizeBytes) throw Bad{"tile size"};
        size = 0; for (int i = 0; i < h.sizeBytes; i++) size |= (size_t)d[at + i] << (8 * i);
        size++; at += h.sizeBytes;
        if (size > n - at) throw Bad{"tile size"};
      }
      job_->tiles.push_back({base + at, size}); at += size;
    }
    nextTile_ = last + 1;
    if (nextTile_ == count) finish();
  }
  void finish() {
    if (!job_) return;
    auto j = std::move(job_); job_.reset();
    const Header& h = j->h;
    if (ease_ >= 2 && !h.refresh) { start_ = false; return; }  // nothing refers to this picture
    j->broken = (int)j->tiles.size() != h.tileCols * h.tileRows;
    j->light = ease_ >= 1 && !h.refresh;
    auto p = std::make_shared<Pic>();
    p->w = h.upW; p->h = h.h; p->codedW = h.w; p->depth = h.depth; p->miCols = h.miCols; p->miRows = h.miRows; p->hint = h.hint; memcpy(p->hints, h.hints, sizeof h.hints);
    p->colorspace = seq_.colorspace; p->transfer = seq_.transfer; p->fullRange = seq_.fullRange; p->mono = h.mono; p->subX = h.subX; p->subY = h.subY; p->intraOnly = h.intra(); p->key = h.type == 0; p->showable = h.showable;
    memcpy(p->refDelta, h.refDelta, sizeof h.refDelta); memcpy(p->modeDelta, h.modeDelta, sizeof h.modeDelta); memcpy(p->segHas, h.segHas, sizeof h.segHas); memcpy(p->segData, h.segData, sizeof h.segData); memcpy(p->gm, h.gm, sizeof h.gm);
    p->grain = h.grain;
    if (h.type == 0) damaged_ = false;
    p->corrupt = damaged_;
    j->pic = p; p->job = j;
    for (int i = 0; i < 8; i++) if (h.refresh >> i & 1) slot_[i] = p;
    start_ = false;
    const bool visible = h.show; const GrainInfo g = h.grain;
    pipe_.submit(j);
    if (visible) show(p, g);
  }
  void show(const PicP& p, const GrainInfo& g) {
    auto s = std::make_shared<Shown>();
    s->pic = p; s->pts = pts_; s->job = p->job;
    if (g.on && !(ease_ >= 1)) {
      auto j = std::make_shared<GrainJob>();
      j->pic = p; j->g = g; j->out = s; j->shelf = shelf_; j->identity = seq_.matrix == 0;
      s->job = j;
      pipe_.submit(j);
    }
    out_.push_back(s);
  }

  std::string err_;
  Sequence seq_;
  PicP slot_[8];
  std::shared_ptr<Job> job_;
  std::deque<std::shared_ptr<Shown>> out_;
  std::shared_ptr<Shelf> shelf_;
  int64_t pts_ = 0;
  int ease_ = 0, nextTile_ = 0;
  bool have_ = false, start_ = true, draining_ = false, damaged_ = false;
  Pipe pipe_;  // last: its threads use everything above
};
