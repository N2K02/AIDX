// Part of gpu_test: pictures of the video chip, clean-up, smoothing, and what AI colour decides.
#pragma once
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <vector>
#include "../../engine/src/main/cpp/gpu.h"

// They arrive as a texture that already holds red, green and blue. Here an ordinary texture plays that part, stored
// bottom-up like Android's.
static int chip() {
  using namespace aidx;
  int wrong = 0;
  auto check = [&](const char* name, bool ok) { printf("%s chip: %s\n", ok ? "ok  " : "FAIL", name); wrong += !ok; };
  const int W = 640, H = 360, S = 720;
  std::vector<uint8_t> rgb(W * H * 3);
  auto fill = [&](auto colour) { for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) { int c[3]; colour(x, y, c); for (int i = 0; i < 3; i++) rgb[((H - 1 - y) * W + x) * 3 + i] = c[i]; } };
  Gpu g(S);
  g.plainTexture = true;
  if (!g.open()) { printf("FAIL chip: %s\n", g.error().c_str()); return 1; }
  ChipPicture p;
  p.width = W; p.height = H; p.texture = g.chipTexture();
  std::vector<uint8_t> out(S * S * 4);
  auto show = [&](float sharpen, const Look& look, int times = 1, bool extras = true) {
    glActiveTexture(GL_TEXTURE5); glBindTexture(GL_TEXTURE_2D, p.texture); glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGB8, W, H, 0, GL_RGB, GL_UNSIGNED_BYTE, rgb.data());
    for (int i = 0; i < times; i++) if (!g.draw(p, 0, sharpen, look, extras)) { printf("FAIL chip: %s\n", g.error().c_str()); wrong++; return; }
    glReadPixels(0, 0, S, S, GL_RGBA, GL_UNSIGNED_BYTE, out.data());
  };
  auto at = [&](float x, float y, int c) { return (int)out[((S - 1 - (int)(y * S)) * S + (int)(x * S)) * 4 + c]; };
  auto close = [](int a, int b, int t) { return std::abs(a - b) <= t; };
  // Four corners in four colours: nothing is mirrored and no colour changes.
  fill([&](int x, int y, int* c) { c[0] = x < W / 2 ? 200 : 40; c[1] = y < H / 2 ? 180 : 60; c[2] = 90; });
  show(0, Look());
  check("corners and colours", close(at(.2f, .2f, 0), 200, 1) && close(at(.2f, .2f, 1), 180, 1) && close(at(.8f, .2f, 0), 40, 1) && close(at(.8f, .8f, 1), 60, 1) && close(at(.2f, .8f, 0), 200, 1) && close(at(.5f, .2f, 2), 90, 1));
  Look cut; cut.left = .5f;
  show(0, cut);
  check("cut off on the left", close(at(.05f, .2f, 0), 40, 1));
  // AI colour measures what it measures on AIDX's own pictures, and black bars are found.
  fill([&](int x, int y, int* c) { const bool bar = y < 45 || y >= H - 45; const int v = 70 + (x * 7 % 97) + (y / 20 % 2) * 30; c[0] = bar ? 0 : v; c[1] = bar ? 0 : v - 10; c[2] = bar ? 0 : v - 5; });
  Look automatic; automatic.automatic = 1;
  show(.5f, automatic, 30);
  const Borders b = g.framed();
  check("black bars found", b.ok && std::fabs(b.top - .125f) < .006f && std::fabs(b.bottom - .125f) < .006f && b.left == 0);
  check("scene measured", g.seen().ok && g.seen().v[2] > .3f && g.seen().v[2] < .7f && g.seen().v[1] > .2f);
  std::vector<uint8_t> piece;
  check("piece for the judge", g.tile(&piece) && piece.size() == (size_t)Gpu::kTile * Gpu::kTile && !g.tile(&piece));
  bool same = !piece.empty();  // the middle of the video, pixel for pixel
  for (int y = 0; y < Gpu::kTile && same; y += 17) for (int x = 0; x < Gpu::kTile; x += 13) {
    const uint8_t* q = &rgb[((H - 1 - (y + (H - Gpu::kTile) / 2)) * W + x + (W - Gpu::kTile) / 2) * 3];
    same &= std::abs(piece[y * Gpu::kTile + x] - (.2126f * q[0] + .7152f * q[1] + .0722f * q[2])) < 1.6f;
  }
  check("piece shows the right pixels", same);
  // A washed-out picture gets its range back; the left half stays as it is when comparing.
  automatic.compare = 1;
  show(0, automatic, 60);
  int low = 255, high = 0, low0 = 255, high0 = 0;
  for (float x = .05f; x < .45f; x += .003f) { low0 = std::min(low0, at(x, .5f, 0)); high0 = std::max(high0, at(x, .5f, 0)); low = std::min(low, at(x + .5f, .5f, 0)); high = std::max(high, at(x + .5f, .5f, 0)); }
  printf("     washed out: %d to %d, repaired: %d to %d\n", low0, high0, low, high);
  check("washed-out picture repaired", high - low > (high0 - low0) * 1.15f);
  // Clean-up: weak noise fades, a strong edge keeps its height.
  fill([&](int x, int y, int* c) { c[0] = c[1] = c[2] = (x < W / 2 ? 70 : 170) + ((x + y) & 1 ? 7 : -7); });
  auto rough = [&] { double s = 0; for (int y = 200; y < 500; y++) for (int x = 40; x < 320; x++) s += std::abs(out[(y * S + x) * 4] - 70); return s / 280 / 300; };
  g.clean = 0; show(.5f, Look(), 80); const double noisy = rough();
  g.clean = 1; show(.5f, Look(), 80); const double calm = rough();
  printf("     noise %.2f, cleaned %.2f\n", noisy, calm);
  check("noise cleaned, edge kept", calm < noisy * .5 && close(at(.45f, .5f, 0), 70, 5) && close(at(.55f, .5f, 0), 170, 5) && at(.505f, .5f, 0) - at(.495f, .5f, 0) > 80);
  g.clean = 0; show(.5f, Look(), 80);
  // The steps of a soft gradient are smoothed, and no brightness moves away.
  fill([&](int x, int, int* c) { c[0] = c[1] = c[2] = 60 + x / 32; });
  show(.5f, Look());
  double far = 0; int mixed = 0;
  for (int k = -6; k <= 6; k++) { double s = 0; for (int y = 100; y < 600; y++) s += out[(y * S + 324 + k) * 4]; s /= 500; far = std::max(far, std::fabs(s - (59.5 + (324 + k) / 36.))); mixed += s > 68.1 && s < 68.9; }
  check("colour steps smoothed", mixed >= 5 && far < 1);
  // Upscaling: the network gets every pixel of the picture in the right place, and its detail lands there too. The
  // width is no multiple of four, as in many 480p videos.
  p.width = W - 2;
  fill([&](int x, int y, int* c) { c[0] = c[1] = c[2] = 40 + (x * 3 + y * 5) % 160; });
  std::vector<uint8_t> narrow((W - 2) * H * 3);
  for (int y = 0; y < H; y++) std::copy_n(&rgb[y * W * 3], (W - 2) * 3, &narrow[y * (W - 2) * 3]);
  glActiveTexture(GL_TEXTURE5); glBindTexture(GL_TEXTURE_2D, p.texture); glPixelStorei(GL_UNPACK_ALIGNMENT, 1); glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
  glTexImage2D(GL_TEXTURE_2D, 0, GL_RGB8, W - 2, H, 0, GL_RGB, GL_UNSIGNED_BYTE, narrow.data());
  bool exact = true; int asked = 0;
  const Enlarge enlarge = [&](const uint8_t* light, int w, int h, std::vector<uint8_t>* d) {
    asked++;
    exact &= w == W && h == H;
    for (int y = 0; y < h && exact; y += 7) for (int x = 0; x < W - 2; x += 5) exact &= std::abs(light[y * w + x] - (16 + (40 + (x * 3 + y * 5) % 160) * 219 / 255.)) <= 1.1;
    d->assign((size_t)w * 4 * h, 128);
    for (int y = h; y < h * 2; y++) for (int x = 0; x < w; x++) (*d)[(size_t)y * w * 2 + x] = 132;  // lower left quarter brighter
    return true;
  };
  auto shot = [&](const Enlarge* e, const Look& l) { if (!g.draw(p, 0, 0, l, true, e)) wrong++; glReadPixels(0, 0, S, S, GL_RGBA, GL_UNSIGNED_BYTE, out.data()); return out; };
  const auto bare = shot(nullptr, Look()), rich = shot(&enlarge, Look());
  auto gain = [&](const std::vector<uint8_t>& b, int x, int y) { return b[((S - 1 - y) * S + x) * 4] - bare[((S - 1 - y) * S + x) * 4]; };
  check("the network sees the whole picture", asked == 1 && exact);
  check("detail lands where it belongs", close(gain(rich, 100, 600), 5, 1) && gain(rich, 100, 100) == 0 && gain(rich, 600, 600) == 0 && close(gain(rich, 352, 700), 5, 1));
  Look compare; compare.compare = 1;
  const auto half = shot(&enlarge, compare);
  check("comparing shows the video without it", gain(half, 100, 600) == 0);
  const Enlarge none = [](const uint8_t*, int, int, std::vector<uint8_t>*) { return false; };
  check("no answer, no change", shot(&none, Look()) == bare);
  p.width = W;
  // Leaving the screen and coming back keeps the texture.
  g.park();
  fill([&](int, int, int* c) { c[0] = 10; c[1] = 120; c[2] = 250; });
  show(0, Look());
  check("back after leaving the screen", close(at(.5f, .5f, 0), 10, 1) && close(at(.5f, .5f, 1), 120, 1) && close(at(.5f, .5f, 2), 250, 1));
  std::swap(p.width, p.height);
  show(.5f, automatic, 3, false);
  check("portrait without extras", at(.8f, .5f, 2) > 200);
  return wrong;
}

// The shader for the phone's own texture type must at least compile and draw; here nothing is in the texture.
static int realTexture() {
  using namespace aidx;
  Gpu g(64);
  if (!g.open()) return 1;
  const auto* e = reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS));
  if (!e || !std::strstr(e, "GL_OES_EGL_image_external_essl3")) { printf("skip chip: this GPU driver has no external textures\n"); return 0; }
  ChipPicture p;
  p.width = 640; p.height = 360; p.texture = g.chipTexture();
  Look automatic; automatic.automatic = 1;
  bool ok = true;
  for (int i = 0; i < 30 && ok; i++) ok = g.draw(p, 0, .5f, automatic, true);
  printf("%s chip: shaders for the phone's texture type %s\n", ok ? "ok  " : "FAIL", g.error().c_str());
  return !ok;
}

// Colours as the eye judges them: skin, greys, faded pictures.
static int natural() {
  using namespace aidx;
  int wrong = 0;
  auto check = [&](const char* name, bool ok) { printf("%s natural: %s\n", ok ? "ok  " : "FAIL", name); wrong += !ok; };
  const int S = 480;
  std::vector<uint8_t> px(S * S * 3), out(S * S * 4);
  auto draw = [&](bool automatic) {
    Gpu g(S);
    std::vector<uint8_t> p(S * S * 3);
    for (int i = 0; i < S * S; i++) { p[i] = px[i * 3 + 1]; p[S * S + i] = px[i * 3 + 2]; p[2 * S * S + i] = px[i * 3]; }
    Frame f; f.width = f.height = S; f.ssx = f.ssy = 0; f.colorspace = 4; f.fullRange = true;
    for (int i = 0; i < 3; i++) { f.plane[i] = p.data() + i * S * S; f.stride[i] = S; }
    Look l; l.automatic = automatic;
    for (int i = 0; i < 90; i++) if (!g.draw(f, 0, 0, 0, l)) { printf("FAIL natural: %s\n", g.error().c_str()); wrong++; return; }
    glReadPixels(0, 0, S, S, GL_RGBA, GL_UNSIGNED_BYTE, out.data());
  };
  struct C { float y, u, v; float s() const { return std::sqrt(u * u + v * v); } float hue() const { return std::atan2(v, u) * 57.2958f; } };
  auto of = [](const uint8_t* q) { const float r = q[0] / 255.f, g = q[1] / 255.f, b = q[2] / 255.f, y = .2126f * r + .7152f * g + .0722f * b; return C{y, (b - y) / 1.8556f, (r - y) / 1.5748f}; };
  auto at = [&](int x, int y) { return of(&out[((S - 1 - y) * S + x) * 4]); };
  auto put = [&](auto colour) { for (int y = 0; y < S; y++) for (int x = 0; x < S; x++) { int c[3]; colour(x, y, c); for (int i = 0; i < 3; i++) px[(y * S + x) * 3 + i] = std::min(255, std::max(0, c[i])); } };
  // Eight patches in an ordinary scene: four faces, two of them pale or greenish, two greys, a leaf, a sky.
  const int patch[8][3] = {{241, 194, 173}, {110, 70, 50}, {200, 178, 168}, {176, 150, 112}, {128, 128, 128}, {40, 40, 40}, {98, 122, 84}, {120, 150, 178}};
  put([&](int x, int y, int* c) { const int k = y / 240 * 4 + x / 120, t = ((x / 4 + y / 4) % 9) * 5 - 20; for (int i = 0; i < 3; i++) c[i] = patch[k][i] + t; });
  draw(true);
  auto patchNow = [&](int k) { C m{0, 0, 0}; int n = 0; for (int y = 30; y < 210; y += 6) for (int x = 15; x < 105; x += 5) { const C c = at(k % 4 * 120 + x, k / 4 * 240 + y); m.y += c.y; m.u += c.u; m.v += c.v; n++; } return C{m.y / n, m.u / n, m.v / n}; };
  auto before = [&](int k) { const uint8_t q[3] = {(uint8_t)patch[k][0], (uint8_t)patch[k][1], (uint8_t)patch[k][2]}; return of(q); };
  const float line = std::atan2(.848f, -.53f) * 57.2958f;
  for (int k = 0; k < 4; k++) {
    const C a = before(k), b = patchNow(k);
    printf("     face %d: hue %.0f to %.0f (natural %.0f), colour %.3f to %.3f\n", k, a.hue(), b.hue(), line, a.s(), b.s());
    check("face not further from natural, never orange", std::fabs(b.hue() - line) < std::fabs(a.hue() - line) + 5 && b.s() < std::max(a.s() * 1.3f, .15f));
  }
  // An ordinary scene is right as it is: no colour gets stronger, weaker or another tint.
  bool kept = true;
  for (int k = 0; k < 8; k++) { const C a = before(k), b = patchNow(k); kept &= std::fabs(a.y - b.y) < .025f && std::fabs(a.u - b.u) < .006f && std::fabs(a.v - b.v) < .006f; }
  check("an ordinary scene keeps its colours", kept);
  // The same scene faded: contrast and colour come back, and the greys stay grey.
  put([&](int x, int y, int* c) { const int k = y / 240 * 4 + x / 120, t = ((x / 4 + y / 4) % 9) * 5 - 20; for (int i = 0; i < 3; i++) c[i] = (int)((patch[k][i] + t) * .6f + 75); });
  draw(true);
  auto faded = [&](int k) { const uint8_t q[3] = {(uint8_t)(patch[k][0] * .6f + 75), (uint8_t)(patch[k][1] * .6f + 75), (uint8_t)(patch[k][2] * .6f + 75)}; return of(q); };
  printf("     faded: leaf x%.2f, sky x%.2f, pale face x%.2f\n", patchNow(6).s() / faded(6).s(), patchNow(7).s() / faded(7).s(), patchNow(2).s() / faded(2).s());
  bool better = true;
  for (int k : {1, 2, 6, 7}) printf("     patch %d: %.3f to %.3f, original %.3f\n", k, faded(k).s(), patchNow(k).s(), before(k).s());
  for (int k : {1, 2, 6, 7}) better &= patchNow(k).s() > faded(k).s() * 1.1f && patchNow(k).s() < before(k).s() * 1.35f;
  check("faded colours come back, but not beyond the original", better);
  check("greys stay grey", patchNow(4).s() < .012f && patchNow(5).s() < .012f);
  // Fog over everything goes; a hazy distance behind a clear front is how the world looks and stays.
  auto scene = [](int x, int y, int c) { return 50 + 120 * ((x / 24 + y / 24) & 1) + (c == 1 ? 30 : c == 2 ? -15 : 0) * ((x / 48) & 1); };
  auto spread = [&](const auto& get, int from, int to) { double s = 0, q = 0; int n = 0; for (int y = from; y < to; y += 3) for (int x = 5; x < S; x += 3) { const double v = get(x, y); s += v; q += v * v; n++; } return std::sqrt(q / n - s / n * s / n); };
  auto was = [&](int x, int y) { return of(&px[(y * S + x) * 3]).y; };
  auto is = [&](int x, int y) { return at(x, y).y; };
  double gain[2];
  for (int fog = 0; fog < 2; fog++) {
    put([&](int x, int y, int* c) { const float v = fog || y < S / 2 ? .5f : 0; for (int i = 0; i < 3; i++) c[i] = (int)((scene(x, y, i) - (fog ? 0 : 40)) * (1 - v) + 190 * v); });
    draw(true);
    gain[fog] = spread(is, 60, 180) / spread(was, 60, 180);
  }
  printf("     contrast: distance x%.2f, fog x%.2f\n", gain[0], gain[1]);
  check("fog clears, distance stays", gain[1] > 1.15 && gain[0] < 1.1);
  // Without the repair switch, which is how every video starts: clean-up, sharpening and enlarging leave all colours alone.
  auto colours = [&](int k, int seed) { return k ? (seed * 53 + k * 91) % 200 + 28 : 0; };
  for (int bright = 0; bright < 3; bright++) {  // dark, ordinary, and a pale scene that looks like fog
    put([&](int x, int y, int* c) { const int k = y / 80 * 6 + x / 80, t = ((x / 3 + y / 3) % 5) * 3 - 6; for (int i = 0; i < 3; i++) { const int v = colours(i + 1, k); c[i] = (bright == 0 ? v / 3 : bright == 1 ? v : 150 + v / 3) + t; } });
    Gpu g(S);
    std::vector<uint8_t> p(S * S * 3), d(S * S * 4);
    for (int i = 0; i < S * S; i++) { p[i] = px[i * 3 + 1]; p[S * S + i] = px[i * 3 + 2]; p[2 * S * S + i] = px[i * 3]; }
    for (size_t i = 0; i < d.size(); i++) d[i] = 128 + (int)(i * 7 % 13) - 6;
    Frame f; f.width = f.height = S; f.ssx = f.ssy = 0; f.colorspace = 4; f.fullRange = true; f.detail = d.data();
    for (int i = 0; i < 3; i++) { f.plane[i] = p.data() + i * S * S; f.stride[i] = S; }
    g.clean = .5f;
    for (int i = 0; i < 40; i++) if (!g.draw(f, 0, .7f, 0, Look())) wrong++;
    glReadPixels(0, 0, S, S, GL_RGBA, GL_UNSIGNED_BYTE, out.data());
    double worst = 0;
    for (int k = 0; k < 36; k++) for (int i = 0; i < 3; i++) {
      double was = 0, is = 0; int n = 0;
      for (int y = k / 6 * 80 + 10; y < k / 6 * 80 + 70; y++) for (int x = k % 6 * 80 + 10; x < k % 6 * 80 + 70; x++) { was += px[(y * S + x) * 3 + i]; is += out[((S - 1 - y) * S + x) * 4 + i]; n++; }
      worst = std::max(worst, std::fabs(was - is) / n);
    }
    printf("     scene %d: colours move by at most %.2f of 255\n", bright, worst);
    check("the video's own colours, exactly", worst < 1);
  }
  return wrong;
}

// A pale animal under lamps of different colours keeps every colour as it was filmed.
static int whiteFur() {
  using namespace aidx;
  int wrong = 0;
  const int S = 480, W = 480, H = 480;
  Gpu g(S);
  Frame f; f.width = W; f.height = H; f.ssx = f.ssy = 1; f.colorspace = 2;
  std::vector<uint8_t> y(W * H), u(W * H / 4), v(W * H / 4);
  // Left purple light, middle white, right green light, below wood, and a black nose.
  auto kind = [&](int a, int b) { return b >= 300 ? 3 : a < 160 ? 0 : a < 320 ? 1 : 2; };
  const int U[4] = {136, 128, 124, 118}, V[4] = {130, 129, 124, 135};
  for (int b = 0; b < H; b++) for (int a = 0; a < W; a++) y[b * W + a] = (a > 200 && a < 260 && b > 100 && b < 160) ? 20 : (kind(a, b) == 3 ? 80 : 118) + (a * 7 + b * 5) % 9;
  for (int b = 0; b < H / 2; b++) for (int a = 0; a < W / 2; a++) { u[b * W / 2 + a] = U[kind(a * 2, b * 2)]; v[b * W / 2 + a] = V[kind(a * 2, b * 2)]; }
  f.plane[0] = y.data(); f.plane[1] = u.data(); f.plane[2] = v.data(); f.stride[0] = W; f.stride[1] = f.stride[2] = W / 2;
  Look on, off; on.automatic = 1;
  std::vector<uint8_t> out(S * S * 4);
  auto strength = [&](const Look& l, int k) {
    for (int i = 0; i < 60; i++) if (!g.draw(f, 0, 0, 0, l)) wrong++;
    glReadPixels(0, 0, S, S, GL_RGBA, GL_UNSIGNED_BYTE, out.data());
    double r = 0, gr = 0, b = 0;
    for (int yy = k == 3 ? 330 : 180; yy < (k == 3 ? 460 : 280); yy += 3) for (int x = k % 3 * 160 + 30; x < k % 3 * 160 + 130; x += 3) { const uint8_t* p = &out[((S - 1 - yy) * S + x) * 4]; r += p[0]; gr += p[1]; b += p[2]; }
    return (std::max({r, gr, b}) - std::min({r, gr, b})) / std::max({r, gr, b});
  };
  for (int k = 0; k < 4; k++) {
    const double was = strength(off, k), is = strength(on, k);
    const bool ok = is <= was * 1.03 + .004 && is >= was * .95 - .004;
    printf("%s white fur %d: colour %.3f -> %.3f\n", ok ? "ok  " : "FAIL", k, was, is); wrong += !ok;
  }
  return wrong;
}

// Dull colours get more life, strong ones and greys stay; dark pictures are not pushed.
static int judgement() {
  using namespace aidx;
  int wrong = 0;
  auto check = [&](const char* name, bool ok) { printf("%s judgement: %s\n", ok ? "ok  " : "FAIL", name); wrong += !ok; };
  auto made = [](float mean, float sat, float local, float darkest = .2f) { Features f; const float v[11] = {darkest, .25f, mean, .75f, .92f, mean, sat, sat * 1.6f, 0, 0, .5f}; std::copy(v, v + 11, f.v); f.local = local; f.ok = true; return judge(f); };
  check("dull more than vivid", made(.4f, .03f, .05f).vivid > .3f && made(.4f, .14f, .05f).vivid < .05f);
  check("black and white stays", made(.4f, .002f, .05f).vivid == 0);
  check("haze more than contrast", made(.4f, .08f, .02f).clarity > made(.4f, .08f, .06f).clarity + .1f);
  check("only pale pictures lose much haze", made(.5f, .03f, .015f).haze > .7f && made(.4f, .1f, .07f, .04f).haze < .35f);
  // Too little light: brighter, and the shadows are not pushed down. Night and good pictures stay as they are.
  auto lit = [](float darkest, float mean, float most) { Features f; const float v[11] = {darkest, mean * .5f, mean, mean * 1.5f, most, mean, .06f, .1f, 0, 0, .3f}; std::copy(v, v + 11, f.v); f.local = .05f; f.ok = true; return judge(f); };
  const Correction dim = lit(.07f, .32f, .58f), night = lit(.01f, .12f, .5f);
  check("a dim room keeps its light and colours", dim.white > .96f && dim.gamma > .97f && dim.black == 0 && dim.saturation == 1 && dim.vivid == 0 && dim.haze == 0 && dim.most == 1);
  check("night stays night", night.white > .95f && night.gamma > .96f && night.black == 0);
  // White fur in a dim room is pale as well, but its black nose says that there is no fog.
  check("white things are not fog", made(.33f, .036f, .033f, .06f).haze <= .3f && made(.33f, .036f, .033f, .06f).most <= 1.22f && made(.33f, .036f, .033f, .06f).clarity < .3f);
  check("limits", made(.4f, .03f, 0).clarity <= .5f && made(.04f, .03f, 0).clarity < .2f);
  return wrong;
}
