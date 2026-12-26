// Compressed data -> block records (included by vp9.cpp).
class Reader {
 public:
  Reader(const Header& h, Pic& p, Work& w, Memory& m, const Pic* before) : h_(h), pic_(p), k_(w), mem_(m), before_(before) {}

  void picture(const std::vector<uint8_t>& d, size_t first, bool fresh, int resetCtx, bool lastKey) {
    const size_t n = (size_t)h_.cols * h_.rows;
    sbCols_ = (h_.cols + 7) >> 3; sbRows_ = (h_.rows + 7) >> 3;
    k_.blocks.clear(); k_.eobs.clear(); k_.coef.clear();
    k_.grid.assign(n, 0); k_.range.assign((size_t)sbCols_ * sbRows_, {0, 0});
    pic_.trace.assign(n, Trace{{0, -1}, {}});
    Block none{}; none.ref[1] = -1; k_.blocks.push_back(none);  // grid value 0: nothing there
    if (mem_.segs.size() != n || fresh) mem_.segs.assign(n, 0);
    segs_.assign(n, 0);
    if (fresh) {
      const Probs p = defaults();
      if (h_.reset == 3) for (auto& s : mem_.saved) s = p; else if (h_.reset == 2) mem_.saved[resetCtx] = p;
    }
    before_probs_ = mem_.saved[h_.ctx];
    p_ = before_probs_;
    if (fresh && h_.reset < 2) p_ = before_probs_;
    r_.init(d.data(), first);
    compressed();
    if (r_.overrun()) throw Bad{"header data"};
    memset(&c_, 0, sizeof c_);
    quant();
    size_t at = first;
    const int cols = 1 << h_.tileCols, rows = 1 << h_.tileRows;
    auto edge = [](int i, int sbs, int lg, int mis) { return std::min(((i * sbs) >> lg) << 3, mis); };
    for (auto& a : aboveNz_) a.assign(sbCols_ * 16 + 16, 0);
    aboveSeg_.assign(sbCols_ * 8, 0);
    for (int tr = 0; tr < rows; tr++) {
      for (int tc = 0; tc < cols; tc++) {
        size_t size = d.size() - at;
        if (!(tr == rows - 1 && tc == cols - 1)) { if (size < 4) throw Bad{"tile size"}; size = (size_t)d[at] << 24 | d[at + 1] << 16 | d[at + 2] << 8 | d[at + 3]; at += 4; if (size > d.size() - at) throw Bad{"tile size"}; }
        r_.init(d.data() + at, size); at += size;
        left_ = edge(tc, sbCols_, h_.tileCols, h_.cols); right_ = edge(tc + 1, sbCols_, h_.tileCols, h_.cols);
        for (int y = edge(tr, sbRows_, h_.tileRows, h_.rows); y < edge(tr + 1, sbRows_, h_.tileRows, h_.rows); y += 8) {
          memset(leftSeg_, 0, 8); memset(leftNz_, 0, sizeof leftNz_);
          for (int x = left_; x < right_; x += 8) {
            auto& g = k_.range[(y >> 3) * sbCols_ + (x >> 3)];
            g.first = (uint32_t)k_.blocks.size();
            split(y, x, 3);
            g.second = (uint32_t)k_.blocks.size();
            if (r_.overrun()) throw Bad{"tile data"};
          }
        }
      }
    }
    if (h_.seg) mem_.segs = segs_;
    if (!h_.robust && !h_.parallel) adapt(lastKey);
    if (h_.refreshCtx) mem_.saved[h_.ctx] = p_;
  }
  // Leaves the records in a state the drawing stage can handle.
  void abandon() {}

 private:
  // ---- Changes to the probabilities, sent with every picture
  static int back(int v, int m) { return v > 2 * m ? v : v & 1 ? m - ((v + 1) >> 1) : m + (v >> 1); }
  void change(uint8_t& p) {
    if (!r_.get(252)) return;
    int d;
    if (!r_.get(128)) d = r_.lit(4);
    else if (!r_.get(128)) d = r_.lit(4) + 16;
    else if (!r_.get(128)) d = r_.lit(5) + 32;
    else { d = r_.lit(7); d = d < 65 ? d + 64 : (d << 1) - 1 + r_.get(128); }
    if (d > 253) throw Bad{"probability"};
    // Coarse steps come first in the numbering, then everything between them.
    int v = d < 20 ? 7 + 13 * d : d - 20 + 1;
    if (d >= 20) v += (v + 5) / 12;  // skip the values already used: 7, 20, 33, ...
    if (d == 253) v = 253;
    const int m = p - 1;
    p = m * 2 <= 254 ? 1 + back(v, m) : 255 - back(v, 254 - m);
  }
  void changeMv(uint8_t& p) { if (r_.get(252)) p = r_.lit(7) << 1 | 1; }
  template <class T> void changeAll(T& a) { uint8_t* p = (uint8_t*)&a; for (size_t i = 0; i < sizeof a; i++) change(p[i]); }
  void compressed() {
    txMode_ = h_.lossless ? 0 : r_.lit(2);
    if (txMode_ == 3) txMode_ += r_.lit(1);
    if (txMode_ == 4) { changeAll(p_.tx8); changeAll(p_.tx16); changeAll(p_.tx32); }
    for (int t = 0; t <= std::min(txMode_, 3); t++) if (r_.lit(1))
      for (auto& a : p_.coef[t]) for (auto& b : a) for (int k = 0; k < 6; k++) for (int l = 0; l < (k ? 6 : 3); l++) for (auto& q : b[k][l]) change(q);
    changeAll(p_.skip);
    if (h_.intra()) return;
    changeAll(p_.inter);
    if (h_.filter == 4) changeAll(p_.filter);
    changeAll(p_.isInter);
    const int* s = h_.bias;
    refMode_ = 0;
    if (s[1] != s[2] || s[1] != s[3]) {
      if (r_.lit(1)) refMode_ = 1 + r_.lit(1);
      if (s[1] == s[2]) { fixed_ = 3; var_[0] = 1; var_[1] = 2; }
      else if (s[1] == s[3]) { fixed_ = 2; var_[0] = 1; var_[1] = 3; }
      else { fixed_ = 1; var_[0] = 2; var_[1] = 3; }
    }
    if (refMode_ == 2) changeAll(p_.comp);
    if (refMode_ != 1) changeAll(p_.single);
    if (refMode_) changeAll(p_.compRef);
    changeAll(p_.y); changeAll(p_.part);
    MvProbs& m = p_.mv;
    for (auto& q : m.joint) changeMv(q);
    for (auto& c : m.c) { changeMv(c.sign); for (auto& q : c.cls) changeMv(q); changeMv(c.c0); for (auto& q : c.bits) changeMv(q); }
    for (auto& c : m.c) { for (auto& a : c.c0fp) for (auto& q : a) changeMv(q); for (auto& q : c.fp) changeMv(q); }
    if (h_.hp) for (auto& c : m.c) { changeMv(c.c0hp); changeMv(c.hp); }
  }
  void quant() {
    const int t = h_.depth == 8 ? 0 : h_.depth == 10 ? 1 : 2;
    for (int i = 0; i < 8; i++) {
      int q = h_.qp;
      if (h_.seg && h_.segOn[i][0]) q = clip3(0, 255, h_.segAbs ? h_.segData[i][0] : q + h_.segData[i][0]);
      auto c = [](int v) { return clip3(0, 255, v); };
      dq_[i][0][0] = kDc[t][c(q + h_.dq[0])]; dq_[i][0][1] = kAc[t][q]; dq_[i][1][0] = kDc[t][c(q + h_.dq[1])]; dq_[i][1][1] = kAc[t][c(q + h_.dq[2])];
    }
  }

  // ---- Blocks
  const Block* at(int y, int x) const { return &k_.blocks[k_.grid[(size_t)y * h_.cols + x]]; }
  void split(int y, int x, int lg) {
    if (y >= h_.rows || x >= h_.cols) return;
    const int half = (1 << lg) >> 1;
    const int ctx = lg * 4 + (leftSeg_[y & 7] >> lg & 1) * 2 + (aboveSeg_[x] >> lg & 1);
    const uint8_t* p = h_.intra() ? kKfPartition[ctx] : p_.part[ctx];
    const bool down = y + half < h_.rows, side = x + half < h_.cols;
    int part;
    if (lg == 0 || (down && side)) part = r_.tree(kPartTree, p);
    else if (side) part = r_.get(p[1]) ? 3 : 1;
    else if (down) part = r_.get(p[2]) ? 3 : 2;
    else part = 3;
    c_.part[ctx][part]++;
    const int size = kSub[part][lg];
    if (!lg) block(y, x, size);
    else if (part == 0) block(y, x, size);
    else if (part == 1) { block(y, x, size); if (down) block(y + half, x, size); }
    else if (part == 2) { block(y, x, size); if (side) block(y, x + half, size); }
    else { split(y, x, lg - 1); split(y, x + half, lg - 1); split(y + half, x, lg - 1); split(y + half, x + half, lg - 1); }
    if (!lg || part != 3) {
      memset(&aboveSeg_[x], kPartAbove[size], std::min(1 << lg, (int)aboveSeg_.size() - x)); memset(leftSeg_ + (y & 7), kPartLeft[size], 1 << lg);
    }
  }
  int predictedSegment(int y, int x, int w, int h) const { int v = 7; for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) v = std::min<int>(v, mem_.segs[(size_t)(y + j) * h_.cols + x + i]); return v; }
  bool feature(int seg, int f) const { return h_.seg && h_.segOn[seg][f]; }

  void block(int y, int x, int size) {
    const int w = std::min<int>(kW8[size], h_.cols - x), h = std::min<int>(kH8[size], h_.rows - y);
    k_.blocks.emplace_back();
    const uint32_t id = (uint32_t)k_.blocks.size() - 1;
    Block& b = k_.blocks.back();
    b = Block{};
    b.size = size; b.row = y; b.col = x; b.ref[1] = -1; b.filter = 3;
    A_ = y > 0 ? at(y - 1, x) : nullptr; L_ = x > left_ ? at(y, x - 1) : nullptr;
    // Segment
    if (h_.seg) {
      if (h_.intra()) { if (h_.segMap) b.seg = r_.tree(kSegTree, h_.segTree); }
      else {
        const int guess = predictedSegment(y, x, w, h);
        if (!h_.segMap) b.seg = guess;
        else if (h_.segTime) {
          b.segFlag = r_.get(h_.segPred[(A_ ? A_->segFlag : 0) + (L_ ? L_->segFlag : 0)]);
          b.seg = b.segFlag ? guess : r_.tree(kSegTree, h_.segTree);
        } else b.seg = r_.tree(kSegTree, h_.segTree);
      }
      const int keep = h_.segMap ? b.seg : -1;  // otherwise the old map stays as it is
      for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) { const size_t k = (size_t)(y + j) * h_.cols + x + i; segs_[k] = keep < 0 ? mem_.segs[k] : keep; }
    }
    if (feature(b.seg, 3)) b.skip = true;
    else { const int c = (A_ ? A_->skip : 0) + (L_ ? L_->skip : 0); b.skip = r_.get(p_.skip[c]); c_.skip[c][b.skip]++; }
    bool inter = false;
    if (!h_.intra()) {
      if (feature(b.seg, 2)) inter = h_.segData[b.seg][2] != 0;
      else {
        const bool ai = A_ && !A_->inter(), li = L_ && !L_->inter();
        const int c = A_ && L_ ? (ai && li ? 3 : ai || li) : A_ || L_ ? 2 * (ai || li) : 0;
        inter = r_.get(p_.isInter[c]); c_.isInter[c][inter]++;
      }
    }
    b.tx = txSize(b, !b.skip || !inter);
    b.uvTx = size < B8x8 ? 0 : std::min<int>(b.tx, uvMax(size));
    if (inter) interBlock(b, y, x); else intraBlock(b);
    for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) {
      const size_t k = (size_t)(y + j) * h_.cols + x + i;
      k_.grid[k] = id;
      pic_.trace[k] = {{b.ref[0], b.ref[1]}, {b.mv[3][0], b.mv[3][1]}};
    }
    if (b.skip) {
      for (int c = 0; c < 3; c++) {
        const int s = c > 0, n4w = std::max(1, kW8[size] * 2 >> s), n4h = std::max(1, kH8[size] * 2 >> s);
        std::fill_n(&aboveNz_[c][x * 2 >> s], n4w, 0); memset(&leftNz_[c][(y & 7) * 2 >> s], 0, n4h);
      }
    } else {
      b.eob = (uint32_t)k_.eobs.size(); b.coef = (uint32_t)k_.coef.size();
      const bool any = residual(b, y, x);
      b.draw = any;
      if (!any && inter && size >= B8x8) b.skip = true;
    }
  }
  static int uvMax(int size) { const int m = std::min(kW8[size], kH8[size]); return m >= 8 ? 3 : m >= 4 ? 2 : m >= 2 ? 1 : 0; }
  int txSize(const Block& b, bool choose) {
    const int most = kMaxTx[b.size];
    if (!choose || txMode_ != 4 || b.size < B8x8) return std::min(most, std::min(txMode_, 3));
    int a = A_ && !A_->skip ? A_->tx : most, l = L_ && !L_->skip ? L_->tx : most;
    if (!L_) l = a;
    if (!A_) a = l;
    const int c = a + l > most;
    const uint8_t* p = most == 1 ? p_.tx8[c] : most == 2 ? p_.tx16[c] : p_.tx32[c];
    int t = r_.get(p[0]);
    if (t && most > 1) { t += r_.get(p[1]); if (t > 1 && most > 2) t += r_.get(p[2]); }
    (most == 1 ? c_.tx8[c] : most == 2 ? c_.tx16[c] : c_.tx32[c])[t]++;
    return t;
  }
  void intraBlock(Block& b) {
    b.ref[0] = 0;
    const int stepX = b.size == B4x4 || b.size == B4x8 ? 1 : 2, stepY = b.size == B4x4 || b.size == B8x4 ? 1 : 2;
    if (b.size >= B8x8) {
      int m;
      if (h_.intra()) m = r_.tree(kModeTree, kKfY[A_ ? A_->sub[2] : (uint8_t)DC][L_ ? L_->sub[1] : (uint8_t)DC]);
      else { m = r_.tree(kModeTree, p_.y[kGroup[b.size]]); c_.y[kGroup[b.size]][m]++; }
      for (auto& s : b.sub) s = m;
    } else for (int j = 0; j < 2; j += stepY) for (int i = 0; i < 2; i += stepX) {
      int m;
      if (h_.intra()) {
        const int a = j ? b.sub[i] : A_ ? A_->sub[2 + i] : (uint8_t)DC, l = i ? b.sub[j * 2] : L_ ? L_->sub[j * 2 + 1] : (uint8_t)DC;
        m = r_.tree(kModeTree, kKfY[a][l]);
      } else { m = r_.tree(kModeTree, p_.y[0]); c_.y[0][m]++; }
      for (int q = j; q < j + stepY; q++) for (int k = i; k < i + stepX; k++) b.sub[q * 2 + k] = m;
    }
    b.mode = b.sub[3];
    if (h_.intra()) b.uvMode = r_.tree(kModeTree, kKfUv[b.mode]);
    else { b.uvMode = r_.tree(kModeTree, p_.uv[b.mode]); c_.uv[b.mode][b.uvMode]++; }
  }

  // ---- References
  int compCtx() const {
    auto one = [&](const Block* b) { return b->ref[1] <= 0; };
    if (A_ && L_) {
      if (one(A_) && one(L_)) return (A_->ref[0] == fixed_) ^ (L_->ref[0] == fixed_);
      if (one(A_)) return 2 + (A_->ref[0] == fixed_ || !A_->inter());
      if (one(L_)) return 2 + (L_->ref[0] == fixed_ || !L_->inter());
      return 4;
    }
    if (const Block* e = A_ ? A_ : L_) return one(e) ? e->ref[0] == fixed_ : 3;
    return 1;
  }
  int compRefCtx() const {
    const int vi = !h_.bias[fixed_];
    auto one = [&](const Block* b) { return b->ref[1] <= 0; };
    if (A_ && L_) {
      const bool ai = !A_->inter(), li = !L_->inter();
      if (ai && li) return 2;
      if (ai || li) { const Block* e = ai ? L_ : A_; return 1 + 2 * ((one(e) ? e->ref[0] : e->ref[vi]) != var_[1]); }
      const bool ls = one(L_), as = one(A_);
      const int a = as ? A_->ref[0] : A_->ref[vi], l = ls ? L_->ref[0] : L_->ref[vi];
      if (a == l && var_[1] == a) return 0;
      if (ls && as) return (a == fixed_ && l == var_[0]) || (l == fixed_ && a == var_[0]) ? 4 : a == l ? 3 : 1;
      if (ls || as) { const int c = ls ? a : l, s = as ? a : l; return c == var_[1] && s != var_[1] ? 1 : s == var_[1] && c != var_[1] ? 2 : 4; }
      return a == l ? 4 : 2;
    }
    if (const Block* e = A_ ? A_ : L_) return !e->inter() ? 2 : one(e) ? 3 * (e->ref[0] != var_[1]) : 4 * (e->ref[vi] != var_[1]);
    return 2;
  }
  int singleCtx1() const {
    auto has = [](const Block* b) { return b->ref[0] == 1 || b->ref[1] == 1; };
    auto one = [](const Block* b) { return b->ref[1] <= 0; };
    auto edge = [&](const Block* e) { return one(e) ? 4 * (e->ref[0] == 1) : 1 + has(e); };
    if (A_ && L_) {
      const bool ai = !A_->inter(), li = !L_->inter();
      if (ai && li) return 2;
      if (ai || li) return edge(ai ? L_ : A_);
      if (!one(A_) && !one(L_)) return 1 + (has(A_) || has(L_));
      if (!one(A_) || !one(L_)) { const Block *s = one(A_) ? A_ : L_, *c = one(A_) ? L_ : A_; return s->ref[0] == 1 ? 3 + has(c) : has(c); }
      return 2 * (A_->ref[0] == 1) + 2 * (L_->ref[0] == 1);
    }
    if (const Block* e = A_ ? A_ : L_) return e->inter() ? edge(e) : 2;
    return 2;
  }
  int singleCtx2() const {
    auto has = [](const Block* b) { return b->ref[0] == 2 || b->ref[1] == 2; };
    auto one = [](const Block* b) { return b->ref[1] <= 0; };
    if (A_ && L_) {
      const bool ai = !A_->inter(), li = !L_->inter();
      if (ai && li) return 2;
      if (ai || li) { const Block* e = ai ? L_ : A_; return one(e) ? (e->ref[0] == 1 ? 3 : 4 * (e->ref[0] == 2)) : 1 + 2 * has(e); }
      const int a = A_->ref[0], l = L_->ref[0];
      if (!one(A_) && !one(L_)) return a == l && A_->ref[1] == L_->ref[1] ? 3 * (has(A_) || has(L_)) : 2;
      if (!one(A_) || !one(L_)) { const int s = one(A_) ? a : l; const Block* c = one(A_) ? L_ : A_; return s == 2 ? 3 + has(c) : s == 3 ? has(c) : 1 + 2 * has(c); }
      if (a == 1 && l == 1) return 3;
      if (a == 1 || l == 1) return 4 * ((a == 1 ? l : a) == 2);
      return 2 * (a == 2) + 2 * (l == 2);
    }
    if (const Block* e = A_ ? A_ : L_) return !e->inter() || (e->ref[0] == 1 && one(e)) ? 2 : one(e) ? 4 * (e->ref[0] == 2) : 3 * has(e);
    return 2;
  }
  void references(Block& b) {
    if (feature(b.seg, 2)) { b.ref[0] = h_.segData[b.seg][2]; return; }
    int comp = refMode_ == 1;
    if (refMode_ == 2) { const int c = compCtx(); comp = r_.get(p_.comp[c]); c_.comp[c][comp]++; }
    if (comp) {
      const int i = h_.bias[fixed_], c = compRefCtx(), bit = r_.get(p_.compRef[c]);
      c_.compRef[c][bit]++;
      b.ref[i] = fixed_; b.ref[!i] = var_[bit];
    } else {
      int c = singleCtx1(), bit = r_.get(p_.single[c][0]);
      c_.single[c][0][bit]++;
      if (!bit) { b.ref[0] = 1; return; }
      c = singleCtx2(); bit = r_.get(p_.single[c][1]); c_.single[c][1][bit]++;
      b.ref[0] = 2 + bit;
    }
  }

  // ---- Motion vectors
  void candidates(const Block& b, int y, int x, int ref, int part, Mv* out) const {
    int n = 0;
    out[0] = out[1] = Mv();
    auto add = [&](Mv v) { if (!n) { out[n++] = v; return false; } if (v != out[0]) { out[n++] = v; return true; } return false; };
    auto find = [&] {
      const auto* near = kNearBlocks[b.size];
      const Block* c[8];
      for (int i = 0; i < 8; i++) {
        const int r = y + near[i][0], q = x + near[i][1];
        c[i] = r < 0 || r >= h_.rows || q < left_ || q >= right_ ? nullptr : at(r, q);
      }
      for (int i = 0; i < 8; i++) if (c[i]) for (int k = 0; k < 2; k++) if (c[i]->ref[k] == ref) {
        static const uint8_t sub[4][2] = {{1, 2}, {1, 3}, {3, 2}, {3, 3}};
        if (add(i < 2 && part >= 0 && c[i]->size < B8x8 ? c[i]->mv[sub[part][near[i][1] == 0]][k] : c[i]->mv[3][k])) return;
        break;
      }
      const Trace* t = before_ ? &before_->trace[(size_t)y * h_.cols + x] : nullptr;
      if (t) for (int k = 0; k < 2; k++) if (t->ref[k] == ref) { if (add(t->mv[k])) return; break; }
      auto other = [&](const int8_t* r, Mv a, Mv d) {
        auto turn = [&](Mv v, int from) { if (h_.bias[from] != h_.bias[ref]) { v.x = -v.x; v.y = -v.y; } return v; };
        if (r[0] > 0 && r[0] != ref && add(turn(a, r[0]))) return true;
        return r[0] > 0 && r[1] > 0 && r[1] != ref && d != a && add(turn(d, r[1]));
      };
      for (int i = 0; i < 8; i++) if (c[i] && c[i]->inter() && other(c[i]->ref, c[i]->mv[3][0], c[i]->mv[3][1])) return;
      if (t) other(t->ref, t->mv[0], t->mv[1]);
    };
    find();
    const int up = -(y * 64) - 128, down = (h_.rows - kH8[b.size] - y) * 64 + 128, le = -(x * 64) - 128, ri = (h_.cols - kW8[b.size] - x) * 64 + 128;
    for (int i = 0; i < 2; i++) { out[i].y = clip3(up, down, out[i].y); out[i].x = clip3(le, ri, out[i].x); }
  }
  static bool fine(Mv v) { return abs(v.y) >> 3 < 8 && abs(v.x) >> 3 < 8; }
  Mv coarse(Mv v) const {
    if (h_.hp && fine(v)) return v;
    if (v.y & 1) v.y += v.y > 0 ? -1 : 1;
    if (v.x & 1) v.x += v.x > 0 ? -1 : 1;
    return v;
  }
  int component(int i, bool hp) {
    auto& p = p_.mv.c[i]; auto& c = c_.c[i];
    const int sign = r_.get(p.sign), cls = r_.tree(kClassTree, p.cls);
    int d = 0;
    if (!cls) { d = r_.get(p.c0); c.c0[d]++; } else for (int k = 0; k < cls; k++) { const int bit = r_.get(p.bits[k]); d |= bit << k; c.bits[k][bit]++; }
    const int f = r_.tree(kFpTree, cls ? p.fp : p.c0fp[d]), e = hp ? r_.get(cls ? p.hp : p.c0hp) : 1;
    c.sign[sign]++; c.cls[cls]++;
    if (cls) { c.fp[f]++; c.hp[e]++; } else { c.c0fp[d][f]++; c.c0hp[e]++; }
    const int v = (cls ? 2 << (cls + 2) : 0) + (d << 3 | f << 1 | e) + 1;
    return sign ? -v : v;
  }
  Mv readMv(Mv from) {
    const bool hp = h_.hp && fine(from);
    const int j = r_.tree(kJointTree, p_.mv.joint);
    c_.joint[j]++;
    int y = 0, x = 0;
    if (j >= 2) y = component(0, hp);
    if (j & 1) x = component(1, hp);
    y += from.y; x += from.x;
    if (abs(y) >= 1 << 14 || abs(x) >= 1 << 14) throw Bad{"motion"};
    Mv v; v.y = y; v.x = x;
    return v;
  }
  void interBlock(Block& b, int y, int x) {
    references(b);
    const int two = b.ref[1] > 0 ? 2 : 1;
    static const uint8_t weight[14] = {9,9,9,9,9,9,9,9,9,9,0,0,3,1}, ctxOf[19] = {2,3,4,1,3,0,0,0,0,5,5,0,5,0,0,0,0,0,6};
    int sum = 0;
    for (int i = 0; i < 2; i++) {
      const int r = y + kNearBlocks[b.size][i][0], q = x + kNearBlocks[b.size][i][1];
      if (r >= 0 && r < h_.rows && q >= left_ && q < right_) sum += weight[at(r, q)->mode];
    }
    const int ctx = ctxOf[sum];
    auto mode = [&] { const int m = r_.tree(kInterTree, p_.inter[ctx]); c_.inter[ctx][m]++; return NEAREST + m; };
    if (feature(b.seg, 3)) { b.mode = ZERO; if (b.size < B8x8) throw Bad{"segment"}; }
    else if (b.size >= B8x8) b.mode = mode();
    if (h_.filter == 4) {
      const int l = L_ ? L_->filter : 3, a = A_ ? A_->filter : 3, c = l == a ? l : l == 3 ? a : a == 3 ? l : 3;
      b.filter = r_.tree(kFilterTree, p_.filter[c]); c_.filter[c][b.filter]++;
    } else b.filter = h_.filter;
    if (b.size >= B8x8) {
      Mv v[2];
      if (b.mode != ZERO) for (int k = 0; k < two; k++) {
        Mv c[2];
        candidates(b, y, x, b.ref[k], -1, c);
        v[k] = coarse(c[b.mode == NEAR]);
      }
      if (b.mode == NEW) for (int k = 0; k < two; k++) v[k] = readMv(v[k]);
      for (auto& m : b.mv) { m[0] = v[0]; m[1] = v[1]; }
      return;
    }
    const int stepX = b.size == B4x8 ? 1 : b.size == B4x4 ? 1 : 2, stepY = b.size == B8x4 || b.size == B4x4 ? 1 : 2;
    Mv best[2]; bool have = false;
    for (int j = 0; j < 2; j += stepY) for (int i = 0; i < 2; i += stepX) {
      const int q = j * 2 + i, m = mode();
      Mv v[2];
      if (m == NEAREST || m == NEAR) for (int k = 0; k < two; k++) {
        Mv c[2];
        if (q == 0) { candidates(b, y, x, b.ref[k], 0, c); v[k] = c[m == NEAR]; continue; }
        const Mv near = q == 3 ? b.mv[2][k] : b.mv[0][k];
        if (m == NEAREST) { v[k] = near; continue; }
        if (q == 3 && near != b.mv[1][k]) { v[k] = b.mv[1][k]; continue; }
        if (q == 3 && near != b.mv[0][k]) { v[k] = b.mv[0][k]; continue; }
        candidates(b, y, x, b.ref[k], q, c);
        v[k] = near != c[0] ? c[0] : near != c[1] ? c[1] : Mv();
      } else if (m == NEW) {
        if (!have) for (int k = 0; k < two; k++) { Mv c[2]; candidates(b, y, x, b.ref[k], -1, c); best[k] = coarse(c[0]); }
        have = true;
        for (int k = 0; k < two; k++) v[k] = readMv(best[k]);
      }
      for (int a = j; a < j + stepY; a++) for (int e = i; e < i + stepX; e++) { b.mv[a * 2 + e][0] = v[0]; b.mv[a * 2 + e][1] = v[1]; }
      b.mode = m;
    }
  }

  // ---- Coefficients
  bool residual(const Block& b, int y, int x) {
    bool any = false;
    const bool inter = b.inter();
    for (int c = 0; c < 3; c++) {
      const int s = c > 0, tx = s ? b.uvTx : b.tx, step = 1 << tx;
      const int w = std::max(1, kW8[b.size] * 2 >> s), h = std::max(1, kH8[b.size] * 2 >> s);
      const int maxW = std::min(w, ((h_.cols - x) * 2 + s) >> s), maxH = std::min(h, ((h_.rows - y) * 2 + s) >> s);
      uint8_t *an = &aboveNz_[c][x * 2 >> s], *ln = &leftNz_[c][(y & 7) * 2 >> s];
      for (int j = 0; j < maxH; j += step) for (int i = 0; i < maxW; i += step) {
        int type = 0;
        if (!s && !inter && !h_.lossless && tx < 3) { static const uint8_t t[10] = {0, 1, 2, 0, 3, 1, 2, 2, 1, 3}; type = t[tx ? b.sub[0] : b.size < B8x8 ? b.sub[j * 2 + i] : b.sub[0]]; }
        int ca = 0, cl = 0;
        for (int k = 0; k < step; k++) { ca |= an[i + k]; cl |= ln[j + k]; }
        const int e = coefficients(b.seg, s, inter, tx, type, ca + cl);
        any |= e > 0;
        k_.eobs.push_back(e);
        for (int k = 0; k < step; k++) { an[i + k] = e > 0 && i + k < maxW; ln[j + k] = e > 0 && j + k < maxH; }
      }
    }
    return any;
  }
  int coefficients(int seg, int plane, int inter, int tx, int type, int ctx) {
    static const int16_t* const scan[4][3] = {{kScanD4, kScanR4, kScanC4}, {kScanD8, kScanR8, kScanC8}, {kScanD16, kScanR16, kScanC16}, {kScanD32, kScanD32, kScanD32}};
    static const int16_t* const near[4][3] = {{kNearD4, kNearR4, kNearC4}, {kNearD8, kNearR8, kNearC8}, {kNearD16, kNearR16, kNearC16}, {kNearD32, kNearD32, kNearD32}};
    static const uint8_t band4[16] = {0,1,1,2,2,2,3,3,3,3,4,4,4,5,5,5};
    const int16_t *sc = scan[tx][type % 3], *nb = near[tx][type % 3];
    const int n = 16 << (2 * tx), sh = tx == 3;
    auto& P = p_.coef[tx][plane][inter]; auto& C = c_.coef[tx][plane][inter]; auto& E = c_.eob[tx][plane][inter];
    uint8_t seen[1024];
    int32_t* out = nullptr;
    int dq = dq_[seg][plane][0], i = 0;
    auto band = [&](int k) { return tx ? (k == 0 ? 0 : k < 3 ? 1 : k < 6 ? 2 : k < 10 ? 3 : k < 21 ? 4 : 5) : band4[k]; };
    auto context = [&](int k) { return (1 + seen[nb[2 * k]] + seen[nb[2 * k + 1]]) >> 1; };
    while (i < n) {
      int bd = band(i);
      const uint8_t* p = P[bd][ctx];
      E[bd][ctx]++;
      if (!r_.get(p[0])) { C[bd][ctx][3]++; break; }
      while (!r_.get(p[1])) {
        C[bd][ctx][0]++;
        dq = dq_[seg][plane][1];
        seen[sc[i]] = 0;
        if (++i >= n) return i;
        ctx = context(i); bd = band(i); p = P[bd][ctx];
      }
      int64_t v;
      const int at = sc[i];
      if (!r_.get(p[2])) { C[bd][ctx][1]++; v = 1; seen[at] = 1; }
      else {
        C[bd][ctx][2]++;
        const uint8_t* q = kPareto[p[2] - 1];
        auto extra = [&](std::initializer_list<int> l) { int t = 0; for (int e : l) t = t << 1 | r_.get(e); return t; };
        if (!r_.get(q[0])) { if (!r_.get(q[1])) { v = 2; seen[at] = 2; } else { v = 3 + r_.get(q[2]); seen[at] = 3; } }
        else if (!r_.get(q[3])) { seen[at] = 4; v = !r_.get(q[4]) ? 5 + extra({159}) : 7 + extra({165, 145}); }
        else {
          seen[at] = 5;
          if (!r_.get(q[5])) v = !r_.get(q[6]) ? 11 + extra({173, 148, 140}) : 19 + extra({176, 155, 140, 135});
          else if (!r_.get(q[7])) v = 35 + extra({180, 157, 141, 134, 130});
          else {
            static const uint8_t big[18] = {255, 255, 255, 255, 254, 254, 254, 252, 249, 243, 230, 196, 177, 153, 140, 133, 130, 129};
            int t = 0;
            for (int k = h_.depth == 8 ? 4 : h_.depth == 10 ? 2 : 0; k < 18; k++) t = t << 1 | r_.get(h_.depth == 8 && k < 7 ? 254 : big[k]);
            v = 67 + t;
          }
        }
      }
      v = (v * dq) >> sh;
      if (!out) { const size_t base = k_.coef.size(); k_.coef.resize(base + n); out = &k_.coef[base]; }
      out[at] = (int32_t)(r_.get(128) ? -v : v);
      dq = dq_[seg][plane][1];
      if (++i < n) ctx = context(i);
    }
    // A block of zeros that was announced as coded still needs its place.
    if (i && !out) k_.coef.resize(k_.coef.size() + n);
    return i;
  }

  void adapt(bool lastKey) {
    const Probs& o = before_probs_;
    const int strength = !h_.intra() && lastKey ? 128 : 112;
    for (int t = 0; t < 4; t++) for (int a = 0; a < 2; a++) for (int b = 0; b < 2; b++) for (int k = 0; k < 6; k++) for (int l = 0; l < (k ? 6 : 3); l++) {
      const uint32_t* c = c_.coef[t][a][b][k][l]; const uint8_t* q = o.coef[t][a][b][k][l]; uint8_t* p = p_.coef[t][a][b][k][l];
      p[0] = learn(q[0], c[3], c_.eob[t][a][b][k][l] - c[3], 24, strength);
      p[1] = learn(q[1], c[0], c[1] + c[2], 24, strength);
      p[2] = learn(q[2], c[1], c[2], 24, strength);
    }
    if (h_.intra()) return;
    auto pairs = [&](const uint8_t* q, const uint32_t (*c)[2], uint8_t* p, int n) { for (int i = 0; i < n; i++) p[i] = learn(q[i], c[i][0], c[i][1]); };
    pairs(o.isInter, c_.isInter, p_.isInter, 4); pairs(o.comp, c_.comp, p_.comp, 5); pairs(o.compRef, c_.compRef, p_.compRef, 5);
    for (int i = 0; i < 5; i++) pairs(o.single[i], c_.single[i], p_.single[i], 2);
    for (int i = 0; i < 7; i++) learnTree(kInterTree, 0, o.inter[i], c_.inter[i], p_.inter[i]);
    for (int i = 0; i < 4; i++) learnTree(kModeTree, 0, o.y[i], c_.y[i], p_.y[i]);
    for (int i = 0; i < 10; i++) learnTree(kModeTree, 0, o.uv[i], c_.uv[i], p_.uv[i]);
    for (int i = 0; i < 16; i++) learnTree(kPartTree, 0, o.part[i], c_.part[i], p_.part[i]);
    if (h_.filter == 4) for (int i = 0; i < 4; i++) learnTree(kFilterTree, 0, o.filter[i], c_.filter[i], p_.filter[i]);
    if (txMode_ == 4) for (int i = 0; i < 2; i++) {
      const uint32_t *a = c_.tx8[i], *b = c_.tx16[i], *d = c_.tx32[i];
      p_.tx8[i][0] = learn(o.tx8[i][0], a[0], a[1]);
      p_.tx16[i][0] = learn(o.tx16[i][0], b[0], b[1] + b[2]); p_.tx16[i][1] = learn(o.tx16[i][1], b[1], b[2]);
      p_.tx32[i][0] = learn(o.tx32[i][0], d[0], d[1] + d[2] + d[3]); p_.tx32[i][1] = learn(o.tx32[i][1], d[1], d[2] + d[3]); p_.tx32[i][2] = learn(o.tx32[i][2], d[2], d[3]);
    }
    pairs(o.skip, c_.skip, p_.skip, 3);
    learnTree(kJointTree, 0, o.mv.joint, c_.joint, p_.mv.joint);
    for (int i = 0; i < 2; i++) {
      auto& p = p_.mv.c[i]; const auto& q = o.mv.c[i]; const auto& c = c_.c[i];
      p.sign = learn(q.sign, c.sign[0], c.sign[1]);
      learnTree(kClassTree, 0, q.cls, c.cls, p.cls);
      p.c0 = learn(q.c0, c.c0[0], c.c0[1]);
      pairs(q.bits, c.bits, p.bits, 10);
      for (int k = 0; k < 2; k++) learnTree(kFpTree, 0, q.c0fp[k], c.c0fp[k], p.c0fp[k]);
      learnTree(kFpTree, 0, q.fp, c.fp, p.fp);
      if (h_.hp) { p.c0hp = learn(q.c0hp, c.c0hp[0], c.c0hp[1]); p.hp = learn(q.hp, c.hp[0], c.hp[1]); }
    }
  }

  const Header& h_; Pic& pic_; Work& k_; Memory& mem_; const Pic* before_;
  Bool r_; Probs p_, before_probs_; Counts c_;
  int sbCols_ = 0, sbRows_ = 0, left_ = 0, right_ = 0, txMode_ = 0, refMode_ = 0, fixed_ = 0, var_[2] = {}, dq_[8][2][2];
  const Block *A_ = nullptr, *L_ = nullptr;
  std::vector<uint8_t> aboveNz_[3], aboveSeg_, segs_;
  uint8_t leftNz_[3][32], leftSeg_[8];
};
