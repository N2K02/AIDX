  // ---- Coefficients (part of Reader)
  int txSet(int t) const {
    const int up = kTxSqrUp[t], sq = kTxSqr[t];
    if (up > 3) return 0;
    if (b_->inter) return h_.smallSet || up == 3 ? 3 : sq == 2 ? 2 : 1;
    return up == 3 ? 0 : h_.smallSet || sq == 2 ? 2 : 1;
  }
  static bool allowed(bool inter, int set, int type) {
    static const uint16_t in[4] = {0x0001, 0xffff, 0x0fff, 0x0201}, intra[3] = {0x0001, 0x0e0f, 0x020f};
    return (inter ? in[set] : intra[set]) >> type & 1;
  }
  void residual() {
    Block& b = *b_;
    const int mask = sb_ - 1;
    b.firstTx = (uint32_t)k_.tx.size();
    // What an intra prediction of the whole block may look at (for blending with inter prediction).
    if (b.interIntra) for (int p = 0; p < (b.chroma ? 3 : 1); p++) {
      const int ps = kSubsampled[b.size][h_.sx(p)][h_.sy(p)], y = (b.row & mask) >> h_.sy(p), x = (b.col & mask) >> h_.sx(p);
      b.corner |= (done_[p][y][x + kW4[ps] + 1] | done_[p][y + kH4[ps] + 1][x] << 1) << (2 * p);
    }
    const int cw = std::max(1, w4_ >> 4), ch = std::max(1, h4_ >> 4), chunk = cw > 1 || ch > 1 ? (int)B64x64 : (int)b.size;
    for (int cy = 0; cy < ch; cy++) for (int cx = 0; cx < cw; cx++) for (int p = 0; p < (b.chroma ? 3 : 1); p++) {
      const int sx = h_.sx(p), sy = h_.sy(p), ps = kSubsampled[chunk][sx][sy], w = kW4[ps], h = kH4[ps];
      const int x0 = (b.col >> sx) + (cx << 4 >> sx), y0 = (b.row >> sy) + (cy << 4 >> sy);
      if (b.inter && !b.lossless && !p) { tree(x0, y0, w, h); continue; }
      int t = b.lossless ? 0 : b.tx;
      if (p && !b.lossless) { t = kMaxTx[kSubsampled[b.size][sx][sy]]; if (kTxW[t] == 64 || kTxH[t] == 64) t = kTxW[t] == 16 ? 9 : kTxH[t] == 16 ? 10 : 3; }
      for (int y = 0; y < h; y += kTxH[t] >> 2) for (int x = 0; x < w; x += kTxW[t] >> 2) txBlock(p, x0 + x, y0 + y, t);
    }
    b.countTx = (uint32_t)k_.tx.size() - b.firstTx;
  }
  void tree(int x, int y, int w, int h) {
    if (x >= cols_ || y >= rows_) return;
    const int t = txMap_[(size_t)y * stride_ + x], tw = kTxW[t] >> 2, th = kTxH[t] >> 2;
    if (w <= tw && h <= th) {
      int f = 0;
      while (f < 18 && (kTxW[f] != w * 4 || kTxH[f] != h * 4)) f++;
      txBlock(0, x, y, f);
    } else if (w > h) { tree(x, y, w / 2, h); tree(x + w / 2, y, w / 2, h); }
    else if (w < h) { tree(x, y, w, h / 2); tree(x, y + h / 2, w, h / 2); }
    else for (int i = 0; i < 4; i++) tree(x + (i & 1) * w / 2, y + (i >> 1) * h / 2, w / 2, h / 2);
  }
  void txBlock(int p, int x, int y, int t) {
    const Block& b = *b_;
    const int sx = h_.sx(p), sy = h_.sy(p), C = cols_ >> sx, R = rows_ >> sy, w = kTxW[t] >> 2, h = kTxH[t] >> 2, st = stride_ >> sx;
    if (x >= C || y >= R) return;
    Tx d{};
    d.x = x; d.y = y; d.plane = p; d.size = t;
    const int bx = x & ((sb_ - 1) >> sx), by = y & ((sb_ - 1) >> sy);
    d.corner = done_[p][by][bx + w + 1] | done_[p][by + h + 1][bx] << 1;
    if (!b.skip) coefs(d);
    if (!b.inter || d.count) k_.tx.push_back(d);
    const int x1 = std::min(x + w, st), y1 = std::min(y + h, R);
    if (p < 2) for (int j = y; j < y1; j++) memset(&k_.lfTx[p][(size_t)j * st + x], t, x1 - x);
    for (int j = 0; j < h; j++) memset(&done_[p][by + j + 1][bx + 1], 1, w);
  }

  // What a position adds to the choice of probabilities, for every transform size and direction.
  static const uint8_t* places(int t, int cls) {
    struct Table {
      uint8_t v[19][3][1024];
      Table() {
        for (int t = 0; t < 19; t++) for (int k = 0; k < 3; k++) {
          const int lw = std::min<int>(kTxLogW[t], 5), lh = std::min<int>(kTxLogH[t], 5);
          for (int p = 0; p < 1 << (lw + lh); p++) { const int row = p >> lw, col = p & ((1 << lw) - 1); v[t][k][p] = !k ? kBaseOffset[t][std::min(row, 4)][std::min(col, 4)] : 26 + 5 * std::min(k == 1 ? col : row, 2); }
        }
      }
    };
    static const Table table;
    return table.v[t][cls];
  }
  struct Local : Symbols { Symbols& home; explicit Local(Symbols& s) : Symbols(s), home(s) {} ~Local() { home = *this; } };
  void coefs(Tx& d) {
    const Block& b = *b_;
    const int p = d.plane, s = p > 0, sx = h_.sx(p), sy = h_.sy(p), t = d.size, w4 = kTxW[t] >> 2, h4 = kTxH[t] >> 2, sizeCtx = (kTxSqr[t] + kTxSqrUp[t] + 1) >> 1;
    uint8_t *al = aboveCtx(p, 0) + d.x, *ad = aboveCtx(p, 1) + d.x, *ll = left_[p][0] + (d.y & (31 >> sy)), *ld = left_[p][1] + (d.y & (31 >> sy));
    const int aw = std::min(w4, (cols_ >> sx) - d.x), lh = std::min(h4, (rows_ >> sy) - d.y);
    // Is there anything at all?
    int ctx, top = 0, left = 0;
    const int ps = kSubsampled[b.size][sx][sy];
    if (!p) {
      for (int i = 0; i < aw; i++) top = std::max<int>(top, al[i]);
      for (int i = 0; i < lh; i++) left = std::max<int>(left, ll[i]);
      if (kW4[ps] == w4 && kH4[ps] == h4) ctx = 0;
      else if (!top && !left) ctx = 1;
      else if (!top || !left) ctx = 2 + (std::max(top, left) > 3);
      else ctx = std::max(top, left) <= 3 ? 4 : std::min(top, left) <= 3 ? 5 : 6;
    } else {
      for (int i = 0; i < aw; i++) top |= al[i] | ad[i];
      for (int i = 0; i < lh; i++) left |= ll[i] | ld[i];
      ctx = 7 + !!top + !!left + (kW4[ps] * kH4[ps] > w4 * h4 ? 3 : 0);
    }
    auto finish = [&](int level, int sign) { memset(al, level, w4); memset(ad, sign, w4); memset(ll, level, h4); memset(ld, sign, h4); };
    const int ty = d.y & 31, tx = d.x & 31;
    if (s_.get(cdf_->txbSkip[sizeCtx][ctx])) {
      if (!p) for (int j = 0; j < h4; j++) memset(&types_[(ty + j) & 31][tx], 0, std::min(w4, 32 - tx));
      finish(0, 0);
      return;
    }
    int type = 0;
    const int set = txSet(t);
    if (!p) {
      if (set && h_.qindexBase(b.seg) > 0) {
        static const uint8_t i1[7] = {9, 0, 10, 11, 3, 1, 2}, i2[5] = {9, 0, 3, 1, 2}, e1[16] = {9, 10, 11, 12, 13, 14, 15, 0, 1, 2, 4, 5, 3, 6, 7, 8}, e2[12] = {9, 10, 11, 0, 1, 2, 4, 5, 3, 6, 7, 8};
        const int q = kTxSqr[t];
        if (b.inter) type = set == 1 ? e1[s_.get(cdf_->interTxTypeSet1[q])] : set == 2 ? e2[s_.get(cdf_->interTxTypeSet2)] : s_.get(cdf_->interTxTypeSet3[q]) ? 0 : 9;
        else {
          static const uint8_t f[5] = {DC, V, H, D157, DC};
          const int dir = b.filterIntra ? f[b.filterIntra - 1] : b.mode;
          type = set == 1 ? i1[s_.get(cdf_->intraTxTypeSet1[q][dir])] : i2[s_.get(cdf_->intraTxTypeSet2[q][dir])];
        }
      }
      for (int j = 0; j < h4; j++) memset(&types_[(ty + j) & 31][tx], type, std::min(w4, 32 - tx));
    } else if (!b.lossless && kTxSqrUp[t] <= 3) {
      type = b.inter ? types_[std::max<int>(b.row, d.y << sy) & 31][std::max<int>(b.col, d.x << sx) & 31] : kModeTx[b.uvMode];
      if (!allowed(b.inter, set, type)) type = 0;
    }
    if (!p && (b.lossless || kTxSqrUp[t] > 3)) type = 0;
    d.type = type;
    const int cls = type == 10 || type == 12 || type == 14 ? 2 : type == 11 || type == 13 || type == 15 ? 1 : 0;  // 0 both ways, 1 across, 2 down
    const uint16_t* scan = kScan[cls == 2 ? 1 : cls == 1 ? 2 : 0][t];
    if (!scan) throw Bad{"scan"};
    // Where the last coefficient is
    const int lw = std::min<int>(kTxLogW[t], 5), lh2 = std::min<int>(kTxLogH[t], 5), W = 1 << lw, H = 1 << lh2, flat = cls != 0;
    int pt;
    switch (lw + lh2 - 4) {
      case 0: pt = s_.get(cdf_->eobPt16[s][flat]); break;
      case 1: pt = s_.get(cdf_->eobPt32[s][flat]); break;
      case 2: pt = s_.get(cdf_->eobPt64[s][flat]); break;
      case 3: pt = s_.get(cdf_->eobPt128[s][flat]); break;
      case 4: pt = s_.get(cdf_->eobPt256[s][flat]); break;
      case 5: pt = s_.get(cdf_->eobPt512[s]); break;
      default: pt = s_.get(cdf_->eobPt1024[s]);
    }
    pt++;
    int eob = pt < 2 ? pt : (1 << (pt - 2)) + 1;
    if (pt >= 3) {
      if (s_.get(cdf_->eobExtra[sizeCtx][s][pt - 3])) eob += 1 << (pt - 3);
      for (int i = pt - 4; i >= 0; i--) if (s_.bit()) eob += 1 << i;
    }
    if (eob > W * H) throw Bad{"coefficient count"};
    Local s_{this->s_};  // in registers while it lasts
    // Sizes, from the last to the first; the neighbours already read choose the probabilities.
    const int st = W + 4;
    uint8_t lv[(32 + 4) * (32 + 5)], lo[(32 + 4) * (32 + 5)];  // sizes, and the same but at most 3
    memset(lv, 0, st * (H + 4)); memset(lo, 0, st * (H + 4));
    auto* const base = cdf_->coeffBase[sizeCtx][s];
    auto* const more = cdf_->coeffBr[std::min(sizeCtx, 3)][s];
    const uint8_t* const off = places(t, cls);
    auto size = [&](auto way) {  // one copy of the loop for each scanning direction
      constexpr int K = decltype(way)::value;
      // The neighbours that were read before this one.
      const int a = K == 0 ? st + 1 : K == 1 ? 2 : 2 * st, b1 = K == 0 ? 2 : K == 1 ? 3 : 3 * st, b2 = K == 0 ? 2 * st : K == 1 ? 4 : 4 * st;
      for (int c = eob - 1; c >= 0; c--) {
        const int pos = scan[c], at = pos + (pos >> lw) * 4;
        const uint8_t *q = lv + at, *z = lo + at;
        int level;
        if (__builtin_expect(c == eob - 1, 0)) level = 1 + s_.get(cdf_->coeffBaseEob[sizeCtx][s][!c ? 0 : c <= W * H / 8 ? 1 : c <= W * H / 4 ? 2 : 3]);
        else {
          const int mag = (z[1] + z[st] + z[a] + z[b1] + z[b2] + 1) >> 1;
          level = s_.get(base[K == 0 && !pos ? 0 : (mag < 4 ? mag : 4) + off[pos]]);
        }
        lo[at] = level;
        if (level > 2) {
          int mag = (q[1] + q[st] + q[a] + 1) >> 1;
          mag = mag < 6 ? mag : 6;
          const int row = pos >> lw, col = pos & (W - 1);
          auto& m = more[!pos ? mag : mag + (K == 0 ? (row < 2 && col < 2 ? 7 : 14) : (K == 1 ? col : row) == 0 ? 7 : 14)];
          for (int i = 0; i < 4; i++) { const int v = s_.get(m); level += v; if (v < 3) break; }
        }
        lv[at] = level;
      }
    };
    if (!cls) size(std::integral_constant<int, 0>()); else if (cls == 1) size(std::integral_constant<int, 1>()); else size(std::integral_constant<int, 2>());
    // Signs and very large values, from the first to the last
    d.at = (uint32_t)k_.coef.size(); d.eob = eob;
    int sum = 0, dc = 0;
    for (int c = 0; c < eob; c++) {
      const int pos = scan[c];
      int64_t v = lv[pos + (pos >> lw) * 4];
      if (!v) continue;
      int sign;
      if (!c) {
        int n = 0;
        for (int i = 0; i < aw; i++) n += ad[i] == 1 ? -1 : ad[i] == 2;
        for (int i = 0; i < lh; i++) n += ld[i] == 1 ? -1 : ld[i] == 2;
        sign = s_.get(cdf_->dcSign[s][n < 0 ? 1 : n > 0 ? 2 : 0]);
      } else sign = s_.bit();
      if (v > 14) {
        int len = 0;
        do { if (++len > 32) throw Bad{"coefficient"}; } while (!s_.bit());
        uint64_t x = 1;
        for (int i = len - 2; i >= 0; i--) x = x << 1 | s_.bit();
        v = x + 14;
      }
      if (!pos) dc = sign ? 1 : 2;
      v &= 0xFFFFF;
      sum = (int)std::min<int64_t>(63, sum + v);
      k_.coef.push_back((int32_t)(sign ? -v : v) * 1024 + pos);
    }
    d.count = (uint32_t)k_.coef.size() - d.at;
    if (!d.count) d.count = 0;
    finish(sum, dc);
  }
