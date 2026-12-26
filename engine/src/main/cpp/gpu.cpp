#include "gpu.h"

namespace aidx {
namespace {

const char* kVertex = R"(#version 300 es
out vec2 uv;
uniform mat2 turn;
uniform vec4 crop;    // the part that is shown: left, top, width, height
void main() {
  vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
  uv = crop.xy + crop.zw * (turn * (vec2(p.x, 1.0 - p.y) - 0.5) + 0.5);
  gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
})";

// Catmull-Rom scaling for luma (9 taps), bilinear chroma, optional unsharp step, video range to RGB.
const char* kFragment = R"(#version 300 es
precision highp float;
precision highp sampler2D;
uniform sampler2D ty, tu, tv, td;
uniform vec2 size;
uniform float sharpen;
uniform vec4 matrix;  // r from v, g from u, g from v, b from u
uniform vec3 range;   // black level, brightness scale, colour scale
uniform vec4 look;    // brightness, contrast, saturation, gamma
uniform vec4 fix;     // AI colour: black, white, colour cast u, v
uniform vec2 fix2;    // AI colour: gamma, saturation
uniform float detail; // 1 when a network supplied what enlarging adds
uniform bool weave;   // two moments in alternating lines (interlaced video)
uniform float split;  // pixels from the left that stay untouched, for comparing
uniform mat3 grade;
uniform vec2 pick;    // joins the low and high byte of deep samples, on the 8-bit scale
uniform bool direct;  // the planes hold green, blue and red
uniform int curve;    // 0 ordinary video, 1 PQ, 2 HLG
in vec2 uv;
out vec4 color;
// Bright HDR pictures on an ordinary screen: decode to light, compress what is brighter than paper white, encode.
vec3 toScreen(vec3 c) {
  vec3 l;  // 1.0 is paper white, 203 candela per square metre
  if (curve == 1) {
    vec3 p = pow(c, vec3(1.0 / 78.84375));
    l = pow(max(p - 0.8359375, 0.0) / (18.8515625 - 18.6875 * p), vec3(1.0 / 0.1593017578125)) * (10000.0 / 203.0);
  } else {
    l = mix(c * c / 3.0, (exp((c - 0.55991073) / 0.17883277) + 0.28466892) / 12.0, step(0.5, c));
    l *= pow(max(dot(l, vec3(0.2627, 0.678, 0.0593)), 1e-6), 0.2) * (1000.0 / 203.0);
  }
  float y = max(dot(l, vec3(0.2627, 0.678, 0.0593)), 1e-6), k = 0.6;
  l *= (y < k ? y : k + (1.0 - k) * (1.0 - exp(-(y - k) / (1.0 - k)))) / y;
  l = mat3(1.6605, -0.1246, -0.0182, -0.5876, 1.1329, -0.1006, -0.0728, -0.0083, 1.1187) * l;
  return pow(clamp(l, 0.0, 1.0), vec3(1.0 / 2.2));
}
float luma(vec2 p) {
  vec2 c = floor(p - 0.5) + 0.5, f = p - c;
  vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f)), w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
  vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f)), w3 = f * f * (-0.5 + 0.5 * f), w12 = w1 + w2;
  vec2 a = (c - 1.0) / size, b = (c + w2 / w12) / size, d = (c + 2.0) / size;
  return dot(texture(ty, vec2(a.x, a.y)).rg, pick) * w0.x * w0.y + dot(texture(ty, vec2(b.x, a.y)).rg, pick) * w12.x * w0.y + dot(texture(ty, vec2(d.x, a.y)).rg, pick) * w3.x * w0.y
       + dot(texture(ty, vec2(a.x, b.y)).rg, pick) * w0.x * w12.y + dot(texture(ty, vec2(b.x, b.y)).rg, pick) * w12.x * w12.y + dot(texture(ty, vec2(d.x, b.y)).rg, pick) * w3.x * w12.y
       + dot(texture(ty, vec2(a.x, d.y)).rg, pick) * w0.x * w3.y + dot(texture(ty, vec2(b.x, d.y)).rg, pick) * w12.x * w3.y + dot(texture(ty, vec2(d.x, d.y)).rg, pick) * w3.x * w3.y;
}
float row(float n) { return dot(texture(ty, vec2(uv.x, (n + 0.5) / size.y)).rg, pick); }
// Interlaced video: where a line fits the lines two away but not its neighbours, something moved between the
// two fields. Only there it is replaced by its neighbours. x: brightness, y: how much was replaced.
vec2 unweave() {
  float p = uv.y * size.y - 0.5, r = floor(p), f = p - r;
  bool low = mod(r, 2.0) > 0.5;
  float n = low ? r : r + 1.0;
  float a = row(n - 1.0), b = row(n + 1.0), c = row(n), d = c - a, e = c - b;
  float comb = d * e > 0.0 ? min(abs(d), abs(e)) : 0.0;
  float own = 0.5 * (abs(c - row(n - 2.0)) + abs(c - row(n + 2.0)));
  float k = smoothstep(0.015, 0.05, comb - own);
  c = mix(c, 0.5 * (a + b), k);
  return vec2(low ? mix(c, b, f) : mix(a, c, f), k);
}
void main() {
  float y = luma(uv * size), still = 1.0;
  vec2 cv = vec2(0.0);
  if (weave) {
    vec2 w = unweave();
    y = mix(y, w.x, w.y); still = 1.0 - w.y;
    cv.y = w.y / size.y;  // half a colour line up and down mixes both fields
  }
  if (sharpen > 0.0 && still > 0.0) {
    vec2 o = 1.0 / size;
    float n = dot(texture(ty, uv + vec2(o.x, 0.0)).rg, pick) + dot(texture(ty, uv - vec2(o.x, 0.0)).rg, pick) + dot(texture(ty, uv + vec2(0.0, o.y)).rg, pick) + dot(texture(ty, uv - vec2(0.0, o.y)).rg, pick);
    y += still * sharpen * (y - 0.25 * n);
  }
  if (detail > 0.0) y += still * (texture(td, uv).r - 128.0 / 255.0);
  bool plain = gl_FragCoord.x < split;
  vec4 k = plain ? vec4(0.0, 1.0, 1.0, 1.0) : look, a = plain ? vec4(0.0, 1.0, 0.0, 0.0) : fix;
  vec2 b = plain ? vec2(1.0) : fix2;
  y = (y - range.x) * range.y;
  vec2 c = vec2(dot(0.5 * (texture(tu, uv - cv).rg + texture(tu, uv + cv).rg), pick), dot(0.5 * (texture(tv, uv - cv).rg + texture(tv, uv + cv).rg), pick));
  if (direct) {
    c = (c - range.x) * range.y;
    y = dot(vec3(c.y, y, c.x), vec3(0.2126, 0.7152, 0.0722));
    c = (c - y) / vec2(1.8556, 1.5748);
  } else c = (c - 128.0 / 255.0) * range.z;
  y = (y - a.x) / (a.y - a.x);
  if (b.x != 1.0) y = pow(max(y, 0.0), b.x);
  float u = (c.x - a.z) * b.y * k.z, v = (c.y - a.w) * b.y * k.z;
  y = (y - 0.5) * k.y + 0.5 + k.x;
  vec3 rgb = clamp(vec3(y + matrix.x * v, y - matrix.y * u - matrix.z * v, y + matrix.w * u), 0.0, 1.0);
  if (curve > 0) rgb = toScreen(rgb);
  if (!plain) rgb = clamp(grade * rgb, 0.0, 1.0);
  if (split > 0.0 && abs(gl_FragCoord.x - split) < 1.5) { color = vec4(1.0); return; }
  color = vec4(k.w == 1.0 ? rgb : pow(rgb, vec3(1.0 / k.w)), 1.0);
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
  const EGLint want[] = {EGL_RENDERABLE_TYPE, 0x40 /* ES3 */, EGL_SURFACE_TYPE, offscreen_ ? EGL_PBUFFER_BIT : EGL_WINDOW_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_NONE};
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
    const EGLint size[] = {EGL_WIDTH, offscreen_, EGL_HEIGHT, offscreen_, EGL_NONE};
    surf_ = offscreen_ ? eglCreatePbufferSurface(dpy_, cfg_, size) : eglCreateWindowSurface(dpy_, cfg_, window, nullptr);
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
    glGenTextures(4, tex_);
    glUseProgram(prog_);
    glUniform1i(glGetUniformLocation(prog_, "ty"), 0);
    glUniform1i(glGetUniformLocation(prog_, "tu"), 1);
    glUniform1i(glGetUniformLocation(prog_, "tv"), 2);
    glUniform1i(glGetUniformLocation(prog_, "td"), 3);
  }
  glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
  const bool deep = f.depth > 8;
  const GLenum format = deep ? GL_RG : GL_RED;
  bool resize = w_ != f.width || h_ != f.height || depth_ != f.depth || ssx_ != f.ssx || ssy_ != f.ssy;
  for (int i = 0; i < 3; i++) {
    int w = i ? (f.width + f.ssx) >> f.ssx : f.width, h = i ? (f.height + f.ssy) >> f.ssy : f.height;
    glActiveTexture(GL_TEXTURE0 + i);
    glBindTexture(GL_TEXTURE_2D, tex_[i]);
    glPixelStorei(GL_UNPACK_ROW_LENGTH, f.stride[i]);
    if (resize) {
      glTexImage2D(GL_TEXTURE_2D, 0, deep ? GL_RG8 : GL_R8, w, h, 0, format, GL_UNSIGNED_BYTE, f.plane[i]);
      for (GLenum k : {GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER}) glTexParameteri(GL_TEXTURE_2D, k, GL_LINEAR);
      for (GLenum k : {GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T}) glTexParameteri(GL_TEXTURE_2D, k, GL_CLAMP_TO_EDGE);
    } else glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, format, GL_UNSIGNED_BYTE, f.plane[i]);
  }
  w_ = f.width; h_ = f.height; depth_ = f.depth; ssx_ = f.ssx; ssy_ = f.ssy;
  glActiveTexture(GL_TEXTURE3);
  glBindTexture(GL_TEXTURE_2D, tex_[3]);
  if (f.detail) {
    glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
    if (dw_ != w_ * 2 || dh_ != h_ * 2) {
      dw_ = w_ * 2; dh_ = h_ * 2;
      glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, dw_, dh_, 0, GL_RED, GL_UNSIGNED_BYTE, f.detail);
      for (GLenum k : {GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER}) glTexParameteri(GL_TEXTURE_2D, k, GL_LINEAR);
      for (GLenum k : {GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T}) glTexParameteri(GL_TEXTURE_2D, k, GL_CLAMP_TO_EDGE);
    } else glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, dw_, dh_, GL_RED, GL_UNSIGNED_BYTE, f.detail);
  }
  EGLint sw = 0, sh = 0;
  eglQuerySurface(dpy_, surf_, EGL_WIDTH, &sw);
  eglQuerySurface(dpy_, surf_, EGL_HEIGHT, &sh);
  sw_ = sw; sh_ = sh;
  glViewport(0, 0, sw, sh);
  glUseProgram(prog_);
  glBindVertexArray(vao_);
  glUniform2f(glGetUniformLocation(prog_, "size"), (float)w_, (float)h_);
  glUniform1f(glGetUniformLocation(prog_, "sharpen"), sharpen);
  Matrix c = matrix(f.colorspace == 4 ? 2 : f.colorspace, f.width, f.height);
  Range r = range(f.fullRange);
  Turn t = turn(degrees);
  glUniform4f(glGetUniformLocation(prog_, "matrix"), c.rv, c.gu, c.gv, c.bu);
  glUniform3f(glGetUniformLocation(prog_, "range"), r.offset, r.luma, r.chroma);
  glUniform4f(glGetUniformLocation(prog_, "look"), look.brightness, look.contrast, look.saturation, look.gamma);
  const float unit = 1.f / (1 << (f.depth - 8));
  glUniform2f(glGetUniformLocation(prog_, "pick"), deep ? unit : 1.f, deep ? 256 * unit : 0.f);
  glUniform1i(glGetUniformLocation(prog_, "curve"), f.transfer == 16 ? 1 : f.transfer == 18 ? 2 : 0);
  Correction x = look.automatic > 0 ? auto_.update(f) : Correction();
  glUniform4f(glGetUniformLocation(prog_, "fix"), x.black, x.white, x.u, x.v);
  glUniform2f(glGetUniformLocation(prog_, "fix2"), x.gamma, x.saturation);
  glUniform1f(glGetUniformLocation(prog_, "detail"), f.detail ? 1.f : 0.f);
  glUniform1i(glGetUniformLocation(prog_, "weave"), f.interlaced);
  glUniform1f(glGetUniformLocation(prog_, "split"), look.compare > 0 ? (float)(sw / 2) : 0.f);
  glUniformMatrix3fv(glGetUniformLocation(prog_, "grade"), 1, GL_TRUE, look.grade);
  glUniform1i(glGetUniformLocation(prog_, "direct"), f.colorspace == 4);
  if (drawn_++ % 12 == 0) borders_ = borders(f);
  glUniform4f(glGetUniformLocation(prog_, "crop"), look.left, look.top, 1 - look.left - look.right, 1 - look.top - look.bottom);
  glUniformMatrix2fv(glGetUniformLocation(prog_, "turn"), 1, GL_FALSE, t.m);
  glDrawArrays(GL_TRIANGLES, 0, 3);
  if (!eglSwapBuffers(dpy_, surf_)) return fail("the screen surface went away");
  return true;
}

void Gpu::release() {
  if (dpy_ != EGL_NO_DISPLAY) {
    if (surf_ != EGL_NO_SURFACE && ctx_ != EGL_NO_CONTEXT && prog_ && eglMakeCurrent(dpy_, surf_, surf_, ctx_)) {
      glDeleteTextures(4, tex_);
      glDeleteVertexArrays(1, &vao_);
      glDeleteProgram(prog_);
    }
    eglMakeCurrent(dpy_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (surf_ != EGL_NO_SURFACE) eglDestroySurface(dpy_, surf_);
    if (ctx_ != EGL_NO_CONTEXT) eglDestroyContext(dpy_, ctx_);
  }
  dpy_ = EGL_NO_DISPLAY; ctx_ = EGL_NO_CONTEXT; surf_ = EGL_NO_SURFACE; win_ = 0;
  prog_ = vao_ = 0; w_ = h_ = depth_ = dw_ = dh_ = sw_ = sh_ = 0;
}

}  // namespace aidx
