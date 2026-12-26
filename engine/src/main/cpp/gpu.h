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
  const std::string& error() const { return err_; }

 private:
  bool fail(const char* w) { err_ = w; release(); return false; }
  bool setup();
  EGLDisplay dpy_ = EGL_NO_DISPLAY;
  EGLContext ctx_ = EGL_NO_CONTEXT;
  EGLSurface surf_ = EGL_NO_SURFACE;
  EGLConfig cfg_ = nullptr;
  EGLNativeWindowType win_ = 0;
  GLuint prog_ = 0, tex_[3] = {}, vao_ = 0;
  const int offscreen_;
  int w_ = 0, h_ = 0, depth_ = 0;
  AutoGrade auto_;
  std::string err_;
};

}  // namespace aidx
