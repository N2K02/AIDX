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

// Dull colours get more life, strong ones and greys stay; dark pictures are not pushed.
static int judgement() {
  using namespace aidx;
  int wrong = 0;
  auto check = [&](const char* name, bool ok) { printf("%s judgement: %s\n", ok ? "ok  " : "FAIL", name); wrong += !ok; };
  auto made = [](float mean, float sat, float local) { Features f; const float v[11] = {.02f, .1f, mean, .75f, .92f, mean, sat, sat * 1.6f, 0, 0, .5f}; std::copy(v, v + 11, f.v); f.local = local; f.ok = true; return judge(f); };
  check("dull more than vivid", made(.4f, .03f, .05f).vivid > .3f && made(.4f, .14f, .05f).vivid < .05f);
  check("black and white stays", made(.4f, .002f, .05f).vivid == 0);
  check("haze more than contrast", made(.4f, .08f, .02f).clarity > made(.4f, .08f, .06f).clarity + .1f);
  check("limits", made(.4f, .03f, 0).clarity <= .5f && made(.04f, .03f, 0).clarity < .2f);
  return wrong;
}
