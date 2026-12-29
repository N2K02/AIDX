// AIDX GPU stage: colour, scaling, clean-up and sharpening in shaders, for AIDX's own pictures and for those of the
// phone's video chip, which arrive as a texture and never touch the processor.
#pragma once
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <functional>
#include <map>
#include <string>
#include <vector>
#include "aidx.h"
#include "grade.h"
#include "view.h"

namespace aidx {

// A picture of the video chip. `matrix` is what Android says about its position in the texture, column by column.
struct ChipPicture { GLuint texture = 0; float matrix[16] = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1}; int width = 0, height = 0; int64_t showAtNs = 0; };

// Gets the brightness of a picture in the video's own pixels, 16 to 235, and answers with the detail that twice the size
// adds (128: nothing). False when there is none this time.
using Enlarge = std::function<bool(const uint8_t* light, int width, int height, std::vector<uint8_t>* detail)>;

// All calls must come from one thread.
class Gpu {
 public:
  static constexpr int kTile = 256;  // the piece of the picture that [tile] cuts out, in pixels of the video
  // `offscreen`: draw into a hidden square of that size instead of a window (tests).
  explicit Gpu(int offscreen = 0) : offscreen_(offscreen) {}
  ~Gpu() { release(); }
  bool draw(const Frame& f, EGLNativeWindowType window, float sharpen, int degrees, const Look& look, int64_t showAtNs = 0);
  // `extras` false: only colour, for a phone that is busy.
  bool draw(const ChipPicture& p, EGLNativeWindowType window, float sharpen, const Look& look, bool extras, const Enlarge* enlarge = nullptr);
  // Prepares drawing without a screen, so a texture for the chip can exist first.
  bool open();
  // Lets go of the screen but keeps textures and shaders.
  void park();
  // A new texture for the chip's pictures.
  GLuint chipTexture();
  void release();  // also frees the surface for another decoder
  int screenWidth() const { return sw_; }
  int screenHeight() const { return sh_; }
  const Features& seen() const { return auto_.seen(); }
  const Borders& framed() const { return borders_; }
  const std::string& error() const { return err_; }
  // How strongly compression damage is cleaned, 0 to 1. Set by whoever judged the picture.
  float clean = 0;
  // A piece of the brightness in the video's own pixels, kTile square, when a new one is there.
  bool tile(std::vector<uint8_t>* out);
  float packMs() const { return packMs_; }  // to hand one picture of the chip to the network
  // Tests feed the chip's path from an ordinary texture.
  bool plainTexture = false;
  float soft() const { return soft_; }  // 0 sharp already, 1 soft
  const Correction& correction() const { return auto_.now(); }

 private:
  struct Program { GLuint id = 0; std::map<std::string, GLint> at; };
  enum Pass { kScreen, kSmall, kPiece, kPack };
  bool fail(const char* w) { err_ = w; release(); return false; }
  bool setup();
  bool attach(EGLNativeWindowType window);
  const Program* use(Pass pass, bool chip);
  GLint at(const Program* p, const char* name);
  void target(int index, int w, int h);
  void survey(const ChipPicture& p);
  void examine();
  // Less detail from the network where the video is damaged, or it would draw the damage finer, and where it is sharp already.
  float adding() const { return (1 - .6f * faded_) * (.5f + .5f * soft_); }
  void source(const Program* p, bool chip, const ChipPicture* c);
  void read(int kind, int w, int h);
  void collect();
  bool pack(const ChipPicture& c);
  void addDetail(const uint8_t* data, int w, int h);
  bool finish(const Program* p, float sharpen, const Look& look, const Correction& x, int64_t showAt);
  EGLDisplay dpy_ = EGL_NO_DISPLAY;
  EGLContext ctx_ = EGL_NO_CONTEXT;
  EGLSurface surf_ = EGL_NO_SURFACE;
  EGLConfig cfg_ = nullptr;
  EGLNativeWindowType win_ = 0;
  Program prog_[10];
  GLuint tex_[4] = {}, vao_ = 0, small_[5] = {}, fbo_[5] = {}, pbo_ = 0;
  int sizes_[5][2] = {};
  GLsync fence_ = nullptr;
  int reading_ = 0;  // 1: the small picture, 2: a piece
  std::vector<uint8_t> piece_, planes_, packed_, detail_;
  bool pieceNew_ = false, parked_ = false;
  const int offscreen_;
  int w_ = 0, h_ = 0, depth_ = 0, ssx_ = 1, ssy_ = 1, dw_ = 0, dh_ = 0;
  int sw_ = 0, sh_ = 0;
  AutoGrade auto_;
  Borders borders_;
  long drawn_ = 0;
  float faded_ = 0, soft_ = 0, softGoal_ = 0;
  bool known_ = false;
  Range planeRange_{0, 1, 1};
  float pick_[2] = {1, 0};
  float matrix_[4] = {};
  bool direct_ = false;
  float packMs_ = 0;
  std::string err_;
};

}  // namespace aidx
