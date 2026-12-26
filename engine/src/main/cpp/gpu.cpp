#include "gpu.h"

namespace aidx {
namespace {

const char* kVertex = R"(#version 300 es
out vec2 uv;
uniform mat2 turn;
void main() {
  vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
  uv = turn * (vec2(p.x, 1.0 - p.y) - 0.5) + 0.5;
  gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
})";

// Catmull-Rom scaling for luma (9 taps), bilinear chroma, optional unsharp step, video range to RGB.
const char* kFragment = R"(#version 300 es
precision highp float;
precision highp sampler2D;
uniform sampler2D ty, tu, tv;
uniform vec2 size;
uniform float sharpen;
uniform vec4 matrix;  // r from v, g from u, g from v, b from u
uniform vec3 range;   // black level, brightness scale, colour scale
uniform vec4 look;    // brightness, contrast, saturation, gamma
uniform vec4 fix;     // automatic correction: black, white, colour cast u, v
uniform mat3 grade;
in vec2 uv;
out vec4 color;
float luma(vec2 p) {
  vec2 c = floor(p - 0.5) + 0.5, f = p - c;
  vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f)), w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
  vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f)), w3 = f * f * (-0.5 + 0.5 * f), w12 = w1 + w2;
  vec2 a = (c - 1.0) / size, b = (c + w2 / w12) / size, d = (c + 2.0) / size;
  return texture(ty, vec2(a.x, a.y)).r * w0.x * w0.y + texture(ty, vec2(b.x, a.y)).r * w12.x * w0.y + texture(ty, vec2(d.x, a.y)).r * w3.x * w0.y
       + texture(ty, vec2(a.x, b.y)).r * w0.x * w12.y + texture(ty, vec2(b.x, b.y)).r * w12.x * w12.y + texture(ty, vec2(d.x, b.y)).r * w3.x * w12.y
       + texture(ty, vec2(a.x, d.y)).r * w0.x * w3.y + texture(ty, vec2(b.x, d.y)).r * w12.x * w3.y + texture(ty, vec2(d.x, d.y)).r * w3.x * w3.y;
}
void main() {
  float y = luma(uv * size);
  if (sharpen > 0.0) {
    vec2 o = 1.0 / size;
    float n = texture(ty, uv + vec2(o.x, 0.0)).r + texture(ty, uv - vec2(o.x, 0.0)).r + texture(ty, uv + vec2(0.0, o.y)).r + texture(ty, uv - vec2(0.0, o.y)).r;
    y += sharpen * (y - 0.25 * n);
  }
  y = (y - range.x) * range.y;
  y = (y - fix.x) / (fix.y - fix.x);
  float u = ((texture(tu, uv).r - 128.0 / 255.0) * range.z - fix.z) * look.z, v = ((texture(tv, uv).r - 128.0 / 255.0) * range.z - fix.w) * look.z;
  y = (y - 0.5) * look.y + 0.5 + look.x;
  vec3 rgb = clamp(vec3(y + matrix.x * v, y - matrix.y * u - matrix.z * v, y + matrix.w * u), 0.0, 1.0);
  rgb = clamp(grade * rgb, 0.0, 1.0);
  color = vec4(look.w == 1.0 ? rgb : pow(rgb, vec3(1.0 / look.w)), 1.0);
})";

GLuint shader(GLenum type, const char* src, std::string* err) {
  GLuint s = glCreateShader(type);
  glShaderSource(s, 1, &src, nullptr);
  glCompileShader(s);
  GLint ok = 0;
  glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
  if (ok) return s;
  char log[512] = {};
  glGetShaderInfoLog(s, sizeof log - 1, nullptr, log);
  *err = std::string("shader: ") + log;
  glDeleteShader(s);
  return 0;
}

}  // namespace

bool Gpu::setup() {
  dpy_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
  if (dpy_ == EGL_NO_DISPLAY || !eglInitialize(dpy_, nullptr, nullptr)) return fail("no EGL display");
  const EGLint want[] = {EGL_RENDERABLE_TYPE, 0x40 /* ES3 */, EGL_SURFACE_TYPE, EGL_WINDOW_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_NONE};
  EGLint n = 0;
  if (!eglChooseConfig(dpy_, want, &cfg_, 1, &n) || n < 1) return fail("no EGL config");
  const EGLint attr[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
  ctx_ = eglCreateContext(dpy_, cfg_, EGL_NO_CONTEXT, attr);
  return ctx_ != EGL_NO_CONTEXT || fail("no EGL context");
}

bool Gpu::draw(const Frame& f, EGLNativeWindowType window, float sharpen, int degrees, const Look& look) {
  if (ctx_ == EGL_NO_CONTEXT && !setup()) return false;
  if (win_ != window || surf_ == EGL_NO_SURFACE) {
    eglMakeCurrent(dpy_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (surf_ != EGL_NO_SURFACE) eglDestroySurface(dpy_, surf_);
    surf_ = eglCreateWindowSurface(dpy_, cfg_, window, nullptr);
    if (surf_ == EGL_NO_SURFACE) return fail("could not attach to the screen surface");
    win_ = window;
  }
  if (!eglMakeCurrent(dpy_, surf_, surf_, ctx_)) return fail("could not use the screen surface");
  if (!prog_) {
    eglSwapInterval(dpy_, 0);  // the player already paces frames
    GLuint v = shader(GL_VERTEX_SHADER, kVertex, &err_), p = v ? shader(GL_FRAGMENT_SHADER, kFragment, &err_) : 0;
    if (!p) { std::string e = err_; release(); err_ = e; return false; }
    prog_ = glCreateProgram();
    glAttachShader(prog_, v); glAttachShader(prog_, p);
    glLinkProgram(prog_);
    glDeleteShader(v); glDeleteShader(p);
    GLint ok = 0;
    glGetProgramiv(prog_, GL_LINK_STATUS, &ok);
    if (!ok) return fail("shader link failed");
    glGenVertexArrays(1, &vao_);
    glGenTextures(3, tex_);
    glUseProgram(prog_);
    glUniform1i(glGetUniformLocation(prog_, "ty"), 0);
    glUniform1i(glGetUniformLocation(prog_, "tu"), 1);
    glUniform1i(glGetUniformLocation(prog_, "tv"), 2);
  }
  glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
  bool resize = w_ != f.width || h_ != f.height;
  for (int i = 0; i < 3; i++) {
    int w = i ? (f.width + 1) / 2 : f.width, h = i ? (f.height + 1) / 2 : f.height;
    glActiveTexture(GL_TEXTURE0 + i);
    glBindTexture(GL_TEXTURE_2D, tex_[i]);
    glPixelStorei(GL_UNPACK_ROW_LENGTH, f.stride[i]);
    if (resize) {
      glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, w, h, 0, GL_RED, GL_UNSIGNED_BYTE, f.plane[i]);
      for (GLenum k : {GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER}) glTexParameteri(GL_TEXTURE_2D, k, GL_LINEAR);
      for (GLenum k : {GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T}) glTexParameteri(GL_TEXTURE_2D, k, GL_CLAMP_TO_EDGE);
    } else glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED, GL_UNSIGNED_BYTE, f.plane[i]);
  }
  w_ = f.width; h_ = f.height;
  EGLint sw = 0, sh = 0;
  eglQuerySurface(dpy_, surf_, EGL_WIDTH, &sw);
  eglQuerySurface(dpy_, surf_, EGL_HEIGHT, &sh);
  glViewport(0, 0, sw, sh);
  glUseProgram(prog_);
  glBindVertexArray(vao_);
  glUniform2f(glGetUniformLocation(prog_, "size"), (float)w_, (float)h_);
  glUniform1f(glGetUniformLocation(prog_, "sharpen"), sharpen);
  Matrix c = matrix(f.colorspace, f.width, f.height);
  Range r = range(f.fullRange);
  Turn t = turn(degrees);
  glUniform4f(glGetUniformLocation(prog_, "matrix"), c.rv, c.gu, c.gv, c.bu);
  glUniform3f(glGetUniformLocation(prog_, "range"), r.offset, r.luma, r.chroma);
  glUniform4f(glGetUniformLocation(prog_, "look"), look.brightness, look.contrast, look.saturation, look.gamma);
  Correction x = look.automatic > 0 ? auto_.update(f) : Correction();
  glUniform4f(glGetUniformLocation(prog_, "fix"), x.black, x.white, x.u, x.v);
  glUniformMatrix3fv(glGetUniformLocation(prog_, "grade"), 1, GL_TRUE, look.grade);
  glUniformMatrix2fv(glGetUniformLocation(prog_, "turn"), 1, GL_FALSE, t.m);
  glDrawArrays(GL_TRIANGLES, 0, 3);
  if (!eglSwapBuffers(dpy_, surf_)) return fail("the screen surface went away");
  return true;
}

void Gpu::release() {
  if (dpy_ != EGL_NO_DISPLAY) {
    if (surf_ != EGL_NO_SURFACE && ctx_ != EGL_NO_CONTEXT && prog_ && eglMakeCurrent(dpy_, surf_, surf_, ctx_)) {
      glDeleteTextures(3, tex_);
      glDeleteVertexArrays(1, &vao_);
      glDeleteProgram(prog_);
    }
    eglMakeCurrent(dpy_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (surf_ != EGL_NO_SURFACE) eglDestroySurface(dpy_, surf_);
    if (ctx_ != EGL_NO_CONTEXT) eglDestroyContext(dpy_, ctx_);
  }
  dpy_ = EGL_NO_DISPLAY; ctx_ = EGL_NO_CONTEXT; surf_ = EGL_NO_SURFACE; win_ = 0;
  prog_ = vao_ = 0; w_ = h_ = 0;
}

}  // namespace aidx
