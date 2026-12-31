// Values the screen shader needs, computed here so they can be tested without a GPU.
#pragma once
#include <algorithm>
#include <cmath>

namespace aidx {

// `compare` leaves the left half of the screen as it was. `grade` is a row-major 3x3 colour matrix for temperature, tint and colour-vision help.
// `left` to `bottom`: shares of the picture that are cut off, for black bars inside the video.
struct Look { float brightness = 0, contrast = 1, saturation = 1, gamma = 1, automatic = 0, grade[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1}, compare = 0, left = 0, top = 0, right = 0, bottom = 0; };

// Texture coordinate = m * (screen coordinate - 0.5) + 0.5, screen y pointing down.
// `degrees` is the clockwise turn the picture needs, as stored in the file.
struct Turn { float m[4]; };  // column-major 2x2
inline Turn turn(int degrees) {
  switch (((degrees % 360) + 360) % 360) {
    case 90: return {{0, -1, 1, 0}};
    case 180: return {{-1, 0, 0, -1}};
    case 270: return {{0, 1, -1, 0}};
    default: return {{1, 0, 0, 1}};
  }
}

struct Range { float offset, luma, chroma; };
inline Range range(bool full) { return full ? Range{0, 1, 1} : Range{16 / 255.f, 255 / 219.f, 255 / 224.f}; }

struct Matrix { float rv, gu, gv, bu; };
inline Matrix matrix(int colorspace, int width, int height) {
  if (colorspace == 0) colorspace = std::min(width, height) >= 720 ? 2 : 1;
  if (colorspace == 3) return {1.4746f, 0.16455f, 0.57135f, 1.8814f};
  if (colorspace == 2) return {1.5748f, 0.1873f, 0.4681f, 1.8556f};
  return {1.402f, 0.3441f, 0.7141f, 1.772f};
}

}  // namespace aidx
