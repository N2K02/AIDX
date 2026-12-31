  // ---- Stage 3: macroblock records -> pixels (included inside class H264)
  void reconLoop() {
    crew_.join(false);
    for (;;) {
      PicP p;
      {
        std::unique_lock<std::mutex> l(m_);
        cv_.wait(l, [this] { return jobs_.empty() ? stop_ : jobs_.front()->ready; });
        if (jobs_.empty()) return;
        p = jobs_.front()->pic;
      }
      const uint64_t began = wallNanos();
      int w = p->px->stride[0] / 16, h = (int)p->mb.size() / w;
      pool_.wavefront(w, h, [&](int x, int y) { reconMb(*p, w, x, y); });
      bool filter = false;
      for (auto& s : p->slices) filter |= s.deblock != 1;
      if (filter && !p->light) pool_.wavefront(w, h, [&](int x, int y) { deblockMb(*p, w, x, y); });
      drawWall_ += wallNanos() - began;
      {
        std::lock_guard<std::mutex> l(m_);
        for (auto& s : p->slices) { s.list[0].clear(); s.list[1].clear(); s.hold.reset(); }
        if (freeCoef_.size() < 4) freeCoef_.push_back(std::move(p->coef));
        p->coef.clear();
        p->done = true;
        drawn_++;
        jobs_.pop_front();
      }
      cv_.notify_all();
    }
  }

  static void reconMb(Pic& p, int w, int mx, int my) {
    const Mb& m = p.mb[my * w + mx];
    const Slice& s = p.slices[m.slice];
    int16_t* c = &p.coef[(size_t)(my * w + mx) * 384];
    int sy = p.px->stride[0], sc = p.px->stride[1];
    uint8_t* Y = p.px->p[0] + my * 16 * sy + mx * 16;
    uint8_t* UV[2] = {p.px->p[1] + my * 8 * sc + mx * 8, p.px->p[2] + my * 8 * sc + mx * 8};
    if (m.kind == kPcm) {
      for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) Y[y * sy + x] = (uint8_t)c[y * 16 + x];
      for (int k = 0; k < 2; k++) for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) UV[k][y * sc + x] = (uint8_t)c[256 + k * 64 + y * 8 + x];
      memset(c, 0, 768);
      return;
    }
    if (m.intra()) {
      auto ok = [&](bool in, int d) {
        if (!in || my * w + mx < d) return false;
        const Mb& n = (&m)[-d];
        return n.slice == m.slice && !(s.pps->constrainedIntra && !n.intra());
      };
      int av = ok(mx > 0, 1) | ok(my > 0, w) << 1 | ok(my > 0 && mx < w - 1, w - 1) << 2 | ok(my > 0 && mx > 0, w + 1) << 3;
      if (m.kind == kI16) {
        int mode = m.i16, need[4] = {2, 1, 0, 11};
        if ((av & need[mode]) != need[mode]) mode = 2;
        dsp::intra16(Y, sy, mode, av);
      } else {
        int n = m.kind == kI8 ? 4 : 16, sz = m.kind == kI8 ? 2 : 1;
        for (int i = 0; i < n; i++) {
          int k = sz == 2 ? i * 4 : i, x = blkX(k), y = blkY(k);
          bool L = x || (av & 1), T = y || (av & 2), D = x && y ? true : x ? (av & 2) != 0 : y ? (av & 1) != 0 : (av & 8) != 0, R;
          if (!y) R = x + sz < 4 ? (av & 2) != 0 : (av & 4) != 0;
          else if (sz == 2) R = i == 2;
          else R = x < 3 && topRight4(k);
          int a = L | T << 1 | R << 2 | D << 3;
          uint8_t* d = Y + y * 4 * sy + x * 4;
          if (sz == 2) { dsp::intra8(d, sy, m.ipred[y * 4 + x], a); if (m.nz >> (y * 4 + x) & 1) dsp::idct8(d, sy, c + i * 64); }
          else { dsp::intra4(d, sy, m.ipred[y * 4 + x], a); if (m.nz >> (y * 4 + x) & 1) dsp::idct4(d, sy, c + k * 16); }
        }
      }
      int cm = m.chroma, need[4] = {0, 1, 2, 11};
      if ((av & need[cm]) != need[cm]) cm = 0;
      for (int k = 0; k < 2; k++) dsp::intraChroma(UV[k], sc, cm, av);
    } else interMb(p, s, m, mx, my, Y, UV, sy, sc);

    if (m.kind == kI16) {
      for (int k = 0; k < 16; k++) if (c[k * 16] || (m.nz >> (blkY(k) * 4 + blkX(k)) & 1)) dsp::idct4(Y + blkY(k) * 4 * sy + blkX(k) * 4, sy, c + k * 16);
    } else if (!m.intra() && m.nz) {
      if (m.t8) { for (int q = 0; q < 4; q++) { int x = (q & 1) * 2, y = (q >> 1) * 2; if (m.nz >> (y * 4 + x) & 1) dsp::idct8(Y + y * 4 * sy + x * 4, sy, c + q * 64); } }
      else for (int k = 0; k < 16; k++) if (m.nz >> (blkY(k) * 4 + blkX(k)) & 1) dsp::idct4(Y + blkY(k) * 4 * sy + blkX(k) * 4, sy, c + k * 16);
    }
    if (m.cbp >> 4) for (int k = 0; k < 8; k++) {
      int16_t* q = c + 256 + k * 16;
      if (q[0] || m.cnz[k >> 2][k & 3]) dsp::idct4(UV[k >> 2] + (k >> 1 & 1) * 4 * sc + (k & 1) * 4, sc, q);
    }
  }
  // Is the 4x4 block above and to the right already decoded (inside this macroblock)?
  static bool topRight4(int k) { return (0x5757 >> k & 1) && k != 13; }

  static void fetch(uint8_t* t, const uint8_t* src, int stride, int W, int H, int x, int y, int w, int h) {
    for (int j = 0; j < h; j++) {
      const uint8_t* r = src + dsp::clip3(0, H - 1, y + j) * stride;
      for (int i = 0; i < w; i++) t[j * 32 + i] = r[dsp::clip3(0, W - 1, x + i)];
    }
  }
  static void mcPart(const Pic& r, uint8_t* const d[3], int ds, int dc, int px, int py, int w, int h, const int16_t* mv) {
    const Planes& P = *r.px;
    int W = P.stride[0], H = (int)((P.p[1] - P.p[0]) / W);
    int x = px + (mv[0] >> 2), y = py + (mv[1] >> 2);
    uint8_t t[32 * 24];
    const uint8_t* s = P.p[0] + (ptrdiff_t)y * W + x; int ss = W;
    if (x < 2 || y < 2 || x + w + 3 > W || y + h + 3 > H) { fetch(t, P.p[0], W, W, H, x - 2, y - 2, w + 5, h + 5); s = t + 2 * 32 + 2; ss = 32; }
    dsp::lumaMc(d[0], ds, s, ss, w, h, mv[0] & 3, mv[1] & 3);
    int cw = W / 2, ch = H / 2, cx = px / 2 + (mv[0] >> 3), cy = py / 2 + (mv[1] >> 3);
    w /= 2; h /= 2;
    for (int c = 1; c < 3; c++) {
      s = P.p[c] + (ptrdiff_t)cy * cw + cx; ss = cw;
      if (cx < 0 || cy < 0 || cx + w + 1 > cw || cy + h + 1 > ch) { fetch(t, P.p[c], cw, cw, ch, cx, cy, w + 1, h + 1); s = t; ss = 32; }
      dsp::chromaMc(d[c], dc, s, ss, w, h, mv[0] & 7, mv[1] & 7);
    }
  }
  static void interPart(const Slice& s, const Mb& m, int mx, int my, uint8_t* const D[3], const int S[3], int x, int y, int w, int h) {
    int b = y / 4 * 4 + x / 4, q = y / 8 * 2 + x / 8, r0 = m.ref[0][q], r1 = m.ref[1][q];
    uint8_t buf[2][3][16 * 16];
    int px = mx * 16 + x, py = my * 16 + y;
    if ((r0 < 0) != (r1 < 0)) {  // one source and no weights: straight into the picture
      const int l = r0 < 0, r = l ? r1 : r0;
      bool plain = true;
      if (s.wmode == 1) for (int c = 0; c < 3; c++) plain &= s.w[l][r][c] == 1 << s.wd[c > 0] && !s.o[l][r][c];
      if (plain) {
        uint8_t* d[3] = {D[0] + y * S[0] + x, D[1] + y / 2 * S[1] + x / 2, D[2] + y / 2 * S[2] + x / 2};
        mcPart(*s.list[l][r], d, S[0], S[1], px, py, w, h, m.mv[l][b]);
        return;
      }
    }
    for (int l = 0; l < 2; l++) if ((l ? r1 : r0) >= 0) {
      uint8_t* d[3] = {buf[l][0], buf[l][1], buf[l][2]};
      mcPart(*s.list[l][l ? r1 : r0], d, 16, 16, px, py, w, h, m.mv[l][b]);
    }
    for (int c = 0; c < 3; c++) {
      int sh = c > 0, W = w >> sh, H = h >> sh, st = S[c];
      uint8_t* d = D[c] + (y >> sh) * st + (x >> sh);
      if (r0 >= 0 && r1 >= 0) {
        const uint8_t *a = buf[0][c], *e = buf[1][c];
        int w0 = 1, w1 = 1, o = 0, lg = 0;
        if (s.wmode == 1) { w0 = s.w[0][r0][c]; w1 = s.w[1][r1][c]; o = (s.o[0][r0][c] + s.o[1][r1][c] + 1) >> 1; lg = s.wd[sh]; }
        else if (s.wmode == 2) { w1 = s.iw[r0][r1]; w0 = 64 - w1; lg = 5; }
        if (w0 == w1 && !o && w0 == 1 << lg) dsp::average(d, st, a, e, W, H);
        else for (int j = 0; j < H; j++) for (int i = 0; i < W; i++) d[j * st + i] = dsp::clip(((a[j * 16 + i] * w0 + e[j * 16 + i] * w1 + (1 << lg)) >> (lg + 1)) + o);
      } else {
        int l = r0 < 0, r = l ? r1 : r0;
        const uint8_t* a = buf[l][c];
        {
          int g = s.w[l][r][c], o = s.o[l][r][c], lg = s.wd[sh], rnd = lg ? 1 << (lg - 1) : 0;
          for (int j = 0; j < H; j++) for (int i = 0; i < W; i++) d[j * st + i] = dsp::clip(((a[j * 16 + i] * g + rnd) >> lg) + o);
        }
      }
    }
  }
  static void interMb(const Pic&, const Slice& s, const Mb& m, int mx, int my, uint8_t* Y, uint8_t* const UV[2], int sy, int sc) {
    uint8_t* D[3] = {Y, UV[0], UV[1]};
    const int S[3] = {sy, sc, sc};
    if (m.part == 0) interPart(s, m, mx, my, D, S, 0, 0, 16, 16);
    else if (m.part == 1) for (int i = 0; i < 2; i++) interPart(s, m, mx, my, D, S, 0, i * 8, 16, 8);
    else if (m.part == 2) for (int i = 0; i < 2; i++) interPart(s, m, mx, my, D, S, i * 8, 0, 8, 16);
    else for (int q = 0; q < 4; q++) {
      int w = m.sub[q] >= 2 ? 4 : 8, h = m.sub[q] & 1 ? 4 : 8;
      for (int j = 0; j < 8; j += h) for (int i = 0; i < 8; i += w) interPart(s, m, mx, my, D, S, (q & 1) * 8 + i, (q >> 1) * 8 + j, w, h);
    }
  }

  // Do two blocks move differently enough to need smoothing between them?
  static bool moves(const Mb& a, int i, const Mb& b, int j) {
    int qa = (i >> 3) * 2 + (i >> 1 & 1), qb = (j >> 3) * 2 + (j >> 1 & 1);
    int a0 = a.refId[0][qa], a1 = a.refId[1][qa], b0 = b.refId[0][qb], b1 = b.refId[1][qb];
    auto far = [&](int la, int lb) { return abs(a.mv[la][i][0] - b.mv[lb][j][0]) >= 4 || abs(a.mv[la][i][1] - b.mv[lb][j][1]) >= 4; };
    if (!((a0 == b0 && a1 == b1) || (a0 == b1 && a1 == b0))) return true;
    bool straight = (a0 >= 0 && far(0, 0)) || (a1 >= 0 && far(1, 1)), cross = (a0 >= 0 && far(0, 1)) || (a1 >= 0 && far(1, 0));
    if (a0 == a1) return straight && cross;
    return a0 == b0 ? straight : cross;
  }
  static void deblockMb(Pic& p, int w, int mx, int my) {
    const Mb& m = p.mb[my * w + mx];
    const Slice& s = p.slices[m.slice];
    if (s.deblock == 1) return;
    int sy = p.px->stride[0], sc = p.px->stride[1];
    uint8_t* D[3] = {p.px->p[0] + my * 16 * sy + mx * 16, p.px->p[1] + my * 8 * sc + mx * 8, p.px->p[2] + my * 8 * sc + mx * 8};
    const bool plain = !m.intra() && !m.part && !m.nz;  // one motion, no residual: nothing to smooth inside
    for (int dir = 0; dir < 2; dir++) for (int e = 0; e < (plain ? 1 : 4); e++) {
      const Mb* n = &m;
      if (!e) {
        if (dir ? !my : !mx) continue;
        n = &m - (dir ? w : 1);
        if (s.deblock == 2 && n->slice != m.slice) continue;
      } else if ((e & 1) && m.t8) continue;
      uint8_t bs[4];
      int any = 0;
      for (int k = 0; k < 4; k++) {
        int q = dir ? e * 4 + k : k * 4 + e, r = dir ? ((e + 3) & 3) * 4 + k : k * 4 + ((e + 3) & 3);
        bs[k] = m.intra() || n->intra() ? (e ? 3 : 4) : (m.nz >> q & 1) || (n->nz >> r & 1) ? 2 : moves(m, q, *n, r);
        any |= bs[k];
      }
      if (!any) continue;
      int qp = (m.qp + n->qp + 1) >> 1, ia = dsp::clip3(0, 51, qp + s.alphaOff), ib = dsp::clip3(0, 51, qp + s.betaOff);
      dsp::edgeLuma(D[0] + e * 4 * (dir ? sy : 1), dir ? sy : 1, dir ? 1 : sy, kAlpha[ia], kBeta[ib], kTc0[ia], bs);
      if (e & 1) continue;
      for (int c = 0; c < 2; c++) {
        int qc = (Reader::chromaQp(*s.pps, m.qp, c) + Reader::chromaQp(*s.pps, n->qp, c) + 1) >> 1;
        ia = dsp::clip3(0, 51, qc + s.alphaOff); ib = dsp::clip3(0, 51, qc + s.betaOff);
        dsp::edgeChroma(D[1 + c] + e * 2 * (dir ? sc : 1), dir ? sc : 1, dir ? 1 : sc, kAlpha[ia], kBeta[ib], kTc0[ia], bs);
      }
    }
  }
