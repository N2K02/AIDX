// AIDX GPU stage: uploads decoded planes and does colour conversion, scaling and sharpening in a shader.
#pragma once
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <string>
#include "aidx.h"
#include "grade.h"
#include "view.h"

namespace aidx {

// All calls must come from the playback thread.
class Gpu {
 public:
  // `offscreen`: draw into a hidden square of that size instead of a window (tests).
  explicit Gpu(int offscreen = 0) : offscreen_(offscreen) {}
  ~Gpu() { release(); }
  bool draw(const Frame& f, EGLNativeWindowType window, float sharpen, int degrees, const Look& look);
  void release();  // also frees the surface for another decoder
  int screenWidth() const { return sw_; }
  int screenHeight() const { return sh_; }
  const Features& seen() const { return auto_.seen(); }
  const Borders& framed() const { return borders_; }
  const std::string& error() const { return err_; }

 private:
  bool fail(const char* w) { err_ = w; release(); return false; }
  bool setup();
  EGLDisplay dpy_ = EGL_NO_DISPLAY;
  EGLContext ctx_ = EGL_NO_CONTEXT;
  EGLSurface surf_ = EGL_NO_SURFACE;
  EGLConfig cfg_ = nullptr;
  EGLNativeWindowType win_ = 0;
  GLuint prog_ = 0, tex_[4] = {}, vao_ = 0;
  const int offscreen_;
  int w_ = 0, h_ = 0, depth_ = 0, ssx_ = 1, ssy_ = 1, dw_ = 0, dh_ = 0;
  int sw_ = 0, sh_ = 0;
  AutoGrade auto_;
  Borders borders_;
  long drawn_ = 0;
  std::string err_;
};

}  // namespace aidx
