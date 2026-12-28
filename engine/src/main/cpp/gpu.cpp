#include "gpu.h"
#include <chrono>
#include <cstring>

namespace aidx {
namespace {

constexpr float kReach = .08f;  // as in training/clean.py

const char* kVertex = R"(#version 300 es
out vec2 uv;
uniform mat2 turn;
uniform vec4 crop;    // the part that is shown: left, top, width, height
void main() {
  vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
  uv = crop.xy + crop.zw * (turn * (vec2(p.x, 1.0 - p.y) - 0.5) + 0.5);
  gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
})";

// The same text serves every pass. CHIP: the picture comes from the video chip, already converted to red, green and
// blue. Otherwise from AIDX's three planes. PASS says what is drawn.
const char* kHead = R"(
precision highp float;
precision highp sampler2D;
in vec2 uv;
out vec4 color;
uniform vec2 size;    // the video's pixels as they are shown
uniform sampler2D td; // what a network adds at twice the size
#ifdef CHIP
#ifdef PLAIN
uniform sampler2D tc;
#else
precision highp samplerExternalOES;
uniform samplerExternalOES tc;
#endif
uniform mat4 place;   // Android's texture position, whose y points up
vec3 px(vec2 p) { return texture(tc, (place * vec4(p.x, 1.0 - p.y, 0.0, 1.0)).xy).rgb; }
float Y(vec2 p) { return dot(px(p), vec3(0.2126, 0.7152, 0.0722)); }
#else
uniform sampler2D ty, tu, tv;
uniform vec4 matrix;  // r from v, g from u, g from v, b from u
uniform vec3 range;   // black level, brightness scale, colour scale
uniform vec2 pick;    // joins the low and high byte of deep samples, on the 8-bit scale
uniform bool direct;  // the planes hold green, blue and red
float Y(vec2 p) { return dot(texture(ty, p).rg, pick); }
float light(float y) { return (y - range.x) * range.y; }
#endif
)";

// Small helpers: a small copy of the picture, its blur, and a piece in the video's own pixels.
const char* kSmallPass = R"(
uniform vec2 step1;   // distance between the 4 x 4 samples
#if PASS == 1
void main() {
#ifdef CHIP
  vec3 s = vec3(0.0);
  for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) s += px(uv + (vec2(x, y) - 1.5) * step1);
  color = vec4(s / 16.0, 1.0);
#else
  float s = 0.0;
  for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) s += Y(uv + (vec2(x, y) - 1.5) * step1);
  s = light(s / 16.0);
  vec2 c = vec2(dot(texture(tu, uv).rg, pick), dot(texture(tv, uv).rg, pick));  // the colour planes are small already
  if (direct) { c = (c - range.x) * range.y; color = vec4(clamp(vec3(c.y, s, c.x), 0.0, 1.0), 1.0); return; }
  c = (c - 128.0 / 255.0) * range.z;
  color = vec4(clamp(vec3(s + matrix.x * c.y, s - matrix.y * c.x - matrix.z * c.y, s + matrix.w * c.x), 0.0, 1.0), 1.0);
#endif
}
#elif PASS == 2
uniform sampler2D ts;
uniform bool first;
void main() {   // brightness, the weakest of the three colours (high where a veil lies over everything), colourfulness
  vec3 s = vec3(0.0); float n = 0.0;
  for (int y = -2; y <= 2; y++) for (int x = -2; x <= 2; x++) {
    float w = exp(-float(x * x + y * y) / 4.0);
    vec3 a = texture(ts, uv + vec2(x, y) * step1).rgb;
    if (first) { float d = min(a.r, min(a.g, a.b)); a = vec3(dot(a, vec3(0.2126, 0.7152, 0.0722)), d, max(a.r, max(a.g, a.b)) - d); }
    s += w * a; n += w;
  }
  color = vec4(s / n, 1.0);
}
#elif PASS == 4
void main() {   // four neighbours in one pixel, so reading them back is quick
  vec4 v; vec2 at = vec2(floor(gl_FragCoord.x) * 4.0 + 0.5, gl_FragCoord.y);
  for (int i = 0; i < 4; i++) v[i] = Y(vec2(min(at.x + float(i), size.x - 0.5), at.y) / size);
  color = (16.0 + 219.0 * v) / 255.0;
}
#else
void main() { color = vec4(vec3(Y((floor(uv * step1) + 0.5 + floor(size * 0.5 - step1 * 0.5)) / size)), 1.0); }
#endif
)";

// The screen: sharp enlarging (9 taps), repair of interlacing and compression, sharpening, colour.
const char* kScreenPass = R"(
uniform float sharpen;
uniform float detail; // how much of what a network adds is used: less where the video is damaged, or it would draw the damage finer
uniform float cover;  // share of its width that the picture fills
uniform float clean;  // differences between neighbours up to this size count as damage
uniform float smooth1; // colour steps in soft areas up to this size are smoothed out
uniform vec4 look;    // brightness, contrast, saturation, gamma
uniform vec4 fix;     // AI colour: black, white, colour cast u, v
uniform vec4 fix2;    // AI colour: gamma, saturation, clarity, life for dull colours
uniform vec3 fix3;    // AI colour: haze per area, care for skin, the most that any colour may gain
uniform bool wide;    // the screen takes Display P3
uniform float split;  // pixels from the left that stay untouched, for comparing
uniform mat3 grade;
uniform int curve;    // 0 ordinary video, 1 PQ, 2 HLG
uniform sampler2D ta; // the surroundings: brightness, veil, colourfulness
#ifndef CHIP
uniform bool weave;   // two moments in alternating lines (interlaced video)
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
#endif
float noise(vec2 p) { return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715)))); }
void main() {
  float still = 1.0;
  bool plain = gl_FragCoord.x < split;
  vec2 o = 1.0 / size;
#ifdef CHIP
  vec3 s = px(uv);
  float y = dot(s, vec3(0.2126, 0.7152, 0.0722));
  vec2 c = (s.br - y) / vec2(1.8556, 1.5748);
#else
  float y = luma(uv * size);
  vec2 cv = vec2(0.0);
  if (weave) {
    vec2 w = unweave();
    y = mix(y, w.x, w.y); still = 1.0 - w.y;
    cv.y = w.y / size.y;  // half a colour line up and down mixes both fields
  }
#endif
  if (smooth1 > 0.0 && !plain) {
    float a = 6.2831853 * noise(gl_FragCoord.xy), r = 4.0 + 12.0 * noise(gl_FragCoord.yx + 17.0);
    vec2 q = r * vec2(cos(a), sin(a)) * o, t = vec2(-q.y * size.y / size.x, q.x * size.x / size.y);
    vec4 far = vec4(Y(uv + q), Y(uv - q), Y(uv + t), Y(uv - t));
    vec4 d = abs(far - y);
    float most = max(max(d.x, d.y), max(d.z, d.w));
    y = mix(dot(far, vec4(0.25)), y, smoothstep(0.7, 1.0, most / smooth1));
  }
  float lowest = 0.0, highest = 1.0;
  if ((sharpen > 0.0 || clean > 0.0 || detail > 0.0) && still > 0.0) {
    vec4 d = vec4(Y(uv + vec2(o.x, 0.0)), Y(uv - vec2(o.x, 0.0)), Y(uv + vec2(0.0, o.y)), Y(uv - vec2(0.0, o.y))) - y;
    float high = -0.25 * dot(d, vec4(1.0));
    // Sharper, but hardly darker or brighter than what is around: more than that looks painted and closes dark eyes.
    float a = y + min(0.0, min(min(d.x, d.y), min(d.z, d.w))), b = y + max(0.0, max(max(d.x, d.y), max(d.z, d.w)));
    lowest = a - 0.15 * (b - a) - 0.02; highest = b + 0.15 * (b - a) + 0.02;
    if (clean > 0.0 && !plain) {
      // Each neighbour pulls by how close it already is, so edges stay; then only what is stronger is sharpened.
      vec4 w = max(vec4(0.0), 1.0 - abs(d) / clean);
      y += still * dot(w, d) / (1.0 + dot(w, vec4(1.0)));
      high *= smoothstep(0.25 * clean, clean, abs(high));
    }
    if (!plain) y += still * sharpen * high;
  }
#ifdef CHIP
  if (detail > 0.0 && !plain) y += detail * (texture(td, vec2(uv.x * cover, uv.y)).r - 128.0 / 255.0) * 255.0 / 219.0;
  if (!plain) y = clamp(y, lowest, highest);
#endif
#ifndef CHIP
  if (detail > 0.0 && !plain) y += detail * still * (texture(td, uv).r - 128.0 / 255.0);
  if (!plain) y = clamp(y, lowest, highest);
  y = light(y);
  vec2 c = vec2(dot(0.5 * (texture(tu, uv - cv).rg + texture(tu, uv + cv).rg), pick), dot(0.5 * (texture(tv, uv - cv).rg + texture(tv, uv + cv).rg), pick));
  if (direct) {
    c = (c - range.x) * range.y;
    y = dot(vec3(c.y, y, c.x), vec3(0.2126, 0.7152, 0.0722));
    c = (c - y) / vec2(1.8556, 1.5748);
  } else c = (c - 128.0 / 255.0) * range.z;
#endif
  vec4 k = plain ? vec4(0.0, 1.0, 1.0, 1.0) : look, a = plain ? vec4(0.0, 1.0, 0.0, 0.0) : fix;
  vec4 b = plain ? vec4(1.0, 1.0, 0.0, 0.0) : fix2;
  vec3 e = plain ? vec3(0.0, 0.0, 1.0) : fix3;
  vec2 own = c - a.zw; float light0 = y;
  vec3 area = b.z > 0.0 ? texture(ta, uv).rgb : vec3(0.0);
  if (e.x > 0.0 && b.z > 0.0) {
    // A veil adds the same light everywhere in an area. Taking it away brings back contrast and colour there. Around
    // the brightness of the area itself, so it does not simply become dark; white stays white.
    float veil = 0.55 * e.x * smoothstep(0.08, 0.5, area.g - a.x) * (1.0 - 0.6 * smoothstep(0.75, 0.95, area.r));
    float pivot = mix(area.r, 0.92, 0.35), part = veil * smoothstep(0.04, 0.24, y);  // what is dark has no veil to lose
    y = (y - pivot * part) / (1.0 - part);
    c /= 1.0 - veil;
  }
  float before = y;
  if (b.z > 0.0) {  // soft limit: strong edges get no halo, black and white stay
    float d = y - area.r;
    y += b.z * d * exp(-d * d * 24.0) * (d < 0.0 ? 0.6 * smoothstep(0.03, 0.3, y) : smoothstep(0.0, 0.12, y)) * smoothstep(1.0, 0.85, y);
  }
  y = (y - a.x) / (a.y - a.x);
  if (b.x != 1.0) y = pow(max(y, 0.0), b.x);
  c -= a.zw;
  if (b.z > 0.0) c *= clamp((y + 0.05) / (before + 0.05), 0.8, 1.35);  // colour follows brightness, as it does in real light
  c *= b.y;
  float s1 = length(c);
  if (s1 > 0.004 && (b.w > 0.0 || e.y > 0.0)) {
    vec2 way = c / s1;
    const vec2 SKIN = vec2(-0.53, 0.848);  // where faces of every tone lie, from very light to very dark
    float near = smoothstep(0.86, 0.97, dot(way, SKIN));
    // Dull colours gain most, the greens and blues of nature a little more, faces less so they never turn orange.
    float nature = smoothstep(0.1, 0.8, -way.y);
    c *= 1.0 + b.w * max(0.0, 1.0 - s1 / 0.3) * (1.0 - 0.65 * near) * (1.0 + 0.35 * nature) * smoothstep(0.02, 0.09, s1);
    float face = e.y * near * smoothstep(0.025, 0.05, s1) * (1.0 - smoothstep(0.2, 0.3, s1)) * smoothstep(0.12, 0.28, y) * (1.0 - smoothstep(0.88, 0.98, y));
    if (face > 0.0) {
      vec2 off = c - SKIN * dot(c, SKIN);   // greenish or purple towards the natural line
      c -= off * 0.45 * face;
      c *= 1.0 + 0.4 * face * max(0.0, 1.0 - length(c) / 0.12);  // pale faces get some blood
    }
  }
  if (b.z > 0.0) {
    // All of the above together. What is nearly grey is white, grey or black in life, with a hint of the light around
    // it; making that hint stronger paints white fur green and purple. Colour may follow brightness, but not run ahead.
    float have = length(own), now = length(c);
    float skin = smoothstep(0.8, 0.95, dot(own / max(have, 1e-4), vec2(-0.53, 0.848))) * smoothstep(0.05, 0.09, have);  // a face that has its colour already
    float most = mix(mix(1.0 + 0.4 * (e.z - 1.0), e.z, smoothstep(0.02, 0.09, have)), 1.0 + 0.3 * (e.z - 1.0), skin) * clamp((y + 0.02) / (light0 + 0.02), 0.8, 1.35);
    if (now > have * most) c *= have * most / now;
  }
  c *= k.z;
  if (s1 > 0.004 && e.y > 0.0) {
    float near = smoothstep(0.86, 0.97, dot(c / max(length(c), 1e-4), vec2(-0.53, 0.848)));
    if (wide && !plain) c *= 1.0 + 0.1 * (e.z - 1.0) * smoothstep(0.12, 0.32, length(c)) * (1.0 - near);  // strong colours use what P3 has beyond
  }
  y = (y - 0.5) * k.y + 0.5 + k.x;
#ifdef CHIP
  vec4 m = vec4(1.5748, 0.1873, 0.4681, 1.8556);
#else
  vec4 m = matrix;
#endif
  // P3 can show a little more than ordinary video, so what lies just outside is kept until the end.
  float beyond = wide ? 0.2 : 0.0;
  vec3 rgb = clamp(vec3(y + m.x * c.y, y - m.y * c.x - m.z * c.y, y + m.w * c.x), -beyond, 1.0 + beyond);
#ifndef CHIP
  if (curve > 0) rgb = toScreen(clamp(rgb, 0.0, 1.0));
#endif
  if (!plain) rgb = clamp(grade * rgb, -beyond, 1.0 + beyond);
  if (split > 0.0 && abs(gl_FragCoord.x - split) < 1.5) { color = vec4(1.0); return; }
  if (k.w != 1.0) rgb = sign(rgb) * pow(abs(rgb), vec3(1.0 / k.w));
  if (wide) {  // the same colours, written in the numbers of the P3 screen
    vec3 l = sign(rgb) * pow(abs(rgb), vec3(2.2));
    l = vec3(dot(l, vec3(0.8225, 0.1774, 0.0)), dot(l, vec3(0.0332, 0.9669, 0.0)), dot(l, vec3(0.0171, 0.0724, 0.9108)));
    rgb = pow(clamp(l, 0.0, 1.0), vec3(1.0 / 2.2));
  }
  if (smooth1 > 0.0 && !plain) rgb += (noise(gl_FragCoord.xy + 5.0) - 0.5) / 255.0;  // hides the last steps
  color = vec4(rgb, 1.0);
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
  EGLint want[] = {EGL_RENDERABLE_TYPE, 0x40 /* ES3 */, EGL_SURFACE_TYPE, offscreen_ ? EGL_PBUFFER_BIT : EGL_WINDOW_BIT | EGL_PBUFFER_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_NONE};
  EGLint n = 0;
  if (!eglChooseConfig(dpy_, want, &cfg_, 1, &n) || n < 1) return fail("no EGL config");
  const EGLint attr[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
  ctx_ = eglCreateContext(dpy_, cfg_, EGL_NO_CONTEXT, attr);
  return ctx_ != EGL_NO_CONTEXT || fail("no EGL context");
}

void Gpu::park() {
  if (ctx_ == EGL_NO_CONTEXT) return;
  eglMakeCurrent(dpy_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
  if (surf_ != EGL_NO_SURFACE) eglDestroySurface(dpy_, surf_);
  const EGLint size[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
  surf_ = eglCreatePbufferSurface(dpy_, cfg_, size);
  win_ = 0; parked_ = true;
  if (surf_ == EGL_NO_SURFACE || !eglMakeCurrent(dpy_, surf_, surf_, ctx_)) fail("no hidden surface");
}

bool Gpu::open() {
  if (ctx_ != EGL_NO_CONTEXT) return true;
  if (!setup()) return false;
  park();
  return ctx_ != EGL_NO_CONTEXT;
}

GLuint Gpu::chipTexture() {
  GLuint t = 0;
  glGenTextures(1, &t);
  return t;
}

bool Gpu::attach(EGLNativeWindowType window) {
  if (ctx_ == EGL_NO_CONTEXT && !setup()) return false;
  if (win_ != window || surf_ == EGL_NO_SURFACE || parked_) {
    eglMakeCurrent(dpy_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (surf_ != EGL_NO_SURFACE) eglDestroySurface(dpy_, surf_);
    const EGLint size[] = {EGL_WIDTH, offscreen_, EGL_HEIGHT, offscreen_, EGL_NONE};
    wide_ = false;
    if (offscreen_) { surf_ = eglCreatePbufferSurface(dpy_, cfg_, size); wide_ = wideTest; }
    else {
      // Display P3 where the phone offers it; Android then maps it to whatever the screen can do.
      const char* can = eglQueryString(dpy_, EGL_EXTENSIONS);
      const EGLint p3[] = {0x309D /* EGL_GL_COLORSPACE_KHR */, 0x3490 /* DISPLAY_P3_PASSTHROUGH_EXT */, EGL_NONE};
      surf_ = EGL_NO_SURFACE;
      if (can && std::strstr(can, "EGL_EXT_gl_colorspace_display_p3_passthrough")) surf_ = eglCreateWindowSurface(dpy_, cfg_, window, p3);
      wide_ = surf_ != EGL_NO_SURFACE;
      if (!wide_) surf_ = eglCreateWindowSurface(dpy_, cfg_, window, nullptr);
    }
    if (surf_ == EGL_NO_SURFACE) return fail("could not attach to the screen surface");
    win_ = window; parked_ = false;
  }
  if (!eglMakeCurrent(dpy_, surf_, surf_, ctx_)) return fail("could not use the screen surface");
  if (!vao_) {
    glGenVertexArrays(1, &vao_);
    glGenTextures(4, tex_);
    glGenTextures(5, small_);
    glGenFramebuffers(5, fbo_);
    glGenBuffers(1, &pbo_);
  }
  glBindVertexArray(vao_);
  EGLint sw = 0, sh = 0;
  eglQuerySurface(dpy_, surf_, EGL_WIDTH, &sw);
  eglQuerySurface(dpy_, surf_, EGL_HEIGHT, &sh);
  sw_ = sw; sh_ = sh;
  return true;
}

const Gpu::Program* Gpu::use(Pass pass, bool chip) {
  Program& p = prog_[pass * 2 + chip];
  if (!p.id) {
    std::string f = "#version 300 es\n";
    if (chip) f += plainTexture ? "#define CHIP\n#define PLAIN\n" : "#extension GL_OES_EGL_image_external_essl3 : require\n#define CHIP\n";
    f += "#define PASS " + std::to_string((int)pass) + "\n";
    f += kHead;
    f += pass == kScreen ? kScreenPass : kSmallPass;
    GLuint v = shader(GL_VERTEX_SHADER, kVertex, &err_), g = v ? shader(GL_FRAGMENT_SHADER, f.c_str(), &err_) : 0;
    if (!g) { std::string e = err_; release(); err_ = e; return nullptr; }
    p.id = glCreateProgram();
    glAttachShader(p.id, v); glAttachShader(p.id, g);
    glLinkProgram(p.id);
    glDeleteShader(v); glDeleteShader(g);
    GLint ok = 0;
    glGetProgramiv(p.id, GL_LINK_STATUS, &ok);
    if (!ok) { fail("shader link failed"); return nullptr; }
    glUseProgram(p.id);
    const char* names[] = {"ty", "tu", "tv", "td", "ta", "tc", "ts"};
    const int units[] = {0, 1, 2, 3, 4, 5, 4};
    for (int i = 0; i < 7; i++) glUniform1i(at(&p, names[i]), units[i]);
  }
  glUseProgram(p.id);
  return &p;
}

GLint Gpu::at(const Program* p, const char* name) {
  auto& m = const_cast<Program*>(p)->at;
  auto i = m.find(name);
  return i != m.end() ? i->second : m[name] = glGetUniformLocation(p->id, name);
}

// Draws into one of the small pictures from now on.
void Gpu::target(int i, int w, int h) {
  glBindFramebuffer(GL_FRAMEBUFFER, fbo_[i]);
  if (sizes_[i][0] != w || sizes_[i][1] != h) {
    sizes_[i][0] = w; sizes_[i][1] = h;
    glActiveTexture(GL_TEXTURE4);
    glBindTexture(GL_TEXTURE_2D, small_[i]);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
    for (GLenum k : {GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER}) glTexParameteri(GL_TEXTURE_2D, k, GL_LINEAR);
    for (GLenum k : {GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T}) glTexParameteri(GL_TEXTURE_2D, k, GL_CLAMP_TO_EDGE);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, small_[i], 0);
  }
  glViewport(0, 0, w, h);
}

void Gpu::source(const Program* p, bool chip, const ChipPicture* c) {
  // The small pictures are stored upside down for GL, so their first line is the top of the video.
  const float flip[4] = {1, 0, 0, -1};
  glUniformMatrix2fv(at(p, "turn"), 1, GL_FALSE, flip);
  glUniform4f(at(p, "crop"), 0, 0, 1, 1);
  if (!chip) return;
  glUniformMatrix4fv(at(p, "place"), 1, GL_FALSE, c->matrix);
}

// Brightness of the surroundings of every point: the picture made small, then blurred.
void Gpu::surroundings(bool chip, const ChipPicture* c, int w, int h) {
  const bool tall = h > w;
  int a = chip ? 480 : 240, b = chip ? 272 : 136;
  if (tall) std::swap(a, b);
  target(0, a, b);
  const Program* p = use(kSmall, chip);
  if (!p) return;
  source(p, chip, c);
  glUniform2f(at(p, "step1"), .25f / a, .25f / b);
  if (!chip) {
    glUniform4fv(at(p, "matrix"), 1, matrix_);
    glUniform1i(at(p, "direct"), direct_);
    glUniform3f(at(p, "range"), planeRange_.offset, planeRange_.luma, planeRange_.chroma);
    glUniform2f(at(p, "pick"), pick_[0], pick_[1]);
  }
  glDrawArrays(GL_TRIANGLES, 0, 3);
  if (chip && drawn_ % 12 == 0) read(1, a, b);
  for (int i = 1; i < 3; i++) {
    const int m = tall ? 36 : 64, n = tall ? 64 : 36;
    target(i, m, n);
    if (!(p = use(kBlur, false))) return;
    source(p, false, nullptr);
    glActiveTexture(GL_TEXTURE4);
    glBindTexture(GL_TEXTURE_2D, small_[i - 1]);
    glUniform1i(at(p, "first"), i == 1);
    // The first round gathers whole areas, the second smooths what is left.
    glUniform2f(at(p, "step1"), (i == 1 ? .4f : 1.6f) / m, (i == 1 ? .4f : 1.6f) / n);
    glDrawArrays(GL_TRIANGLES, 0, 3);
  }
  glActiveTexture(GL_TEXTURE4);
  glBindTexture(GL_TEXTURE_2D, small_[2]);
}

// Asks for the pixels of the current small picture without waiting for them.
void Gpu::read(int kind, int w, int h) {
  if (fence_) return;
  glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo_);
  glBufferData(GL_PIXEL_PACK_BUFFER, w * h * 4, nullptr, GL_STREAM_READ);
  glPixelStorei(GL_PACK_ALIGNMENT, 1);
  glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
  glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
  fence_ = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
  reading_ = kind;
}

// Takes what [read] asked for, once it is there.
void Gpu::collect() {
  if (!fence_) return;
  const GLenum r = glClientWaitSync(fence_, offscreen_ ? GL_SYNC_FLUSH_COMMANDS_BIT : 0, offscreen_ ? 1000000000ull : 0);
  if (r != GL_ALREADY_SIGNALED && r != GL_CONDITION_SATISFIED) return;
  glDeleteSync(fence_);
  fence_ = nullptr;
  const int from = reading_ == 1 ? 0 : 3, w = sizes_[from][0], h = sizes_[from][1], n = w * h;
  glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo_);
  if (auto* p = static_cast<const uint8_t*>(glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, n * 4, GL_MAP_READ_BIT))) {
    if (reading_ == 2) {
      piece_.resize(n);
      for (int i = 0; i < n; i++) piece_[i] = p[i * 4];
      pieceNew_ = true;
    } else {
      planes_.resize(n * 3);
      for (int i = 0; i < n; i++) { planes_[i] = p[i * 4 + 1]; planes_[n + i] = p[i * 4 + 2]; planes_[2 * n + i] = p[i * 4]; }
      Frame f;
      f.width = w; f.height = h; f.ssx = f.ssy = 0; f.colorspace = 4; f.fullRange = true;
      for (int i = 0; i < 3; i++) { f.plane[i] = planes_.data() + i * n; f.stride[i] = w; }
      auto_.look(f);
      borders_ = borders(f);
    }
    glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
  }
  glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
}

// The brightness of every pixel, for the network. Waits for the GPU; the picture is not due yet.
bool Gpu::pack(const ChipPicture& c) {
  const int w = (c.width + 3) / 4, h = c.height;
  target(4, w, h);
  const Program* p = use(kPack, true);
  if (!p) return false;
  source(p, true, &c);
  glUniform2f(at(p, "size"), (float)c.width, (float)c.height);
  glDrawArrays(GL_TRIANGLES, 0, 3);
  packed_.resize((size_t)w * 4 * h);
  const auto t = std::chrono::steady_clock::now();
  glPixelStorei(GL_PACK_ALIGNMENT, 1);
  glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, packed_.data());
  packMs_ = std::chrono::duration<float, std::milli>(std::chrono::steady_clock::now() - t).count();
  return glGetError() == GL_NO_ERROR;
}

void Gpu::addDetail(const uint8_t* data, int w, int h) {
  glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
  glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
  glActiveTexture(GL_TEXTURE3);
  glBindTexture(GL_TEXTURE_2D, tex_[3]);
  if (dw_ != w || dh_ != h) {
    dw_ = w; dh_ = h;
    glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, w, h, 0, GL_RED, GL_UNSIGNED_BYTE, data);
    for (GLenum k : {GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER}) glTexParameteri(GL_TEXTURE_2D, k, GL_LINEAR);
    for (GLenum k : {GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T}) glTexParameteri(GL_TEXTURE_2D, k, GL_CLAMP_TO_EDGE);
  } else glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED, GL_UNSIGNED_BYTE, data);
}

bool Gpu::tile(std::vector<uint8_t>* out) {
  if (!pieceNew_) return false;
  pieceNew_ = false;
  *out = piece_;
  return true;
}

// Everything that does not depend on where the picture came from.
bool Gpu::finish(const Program* p, float sharpen, const Look& look, const Correction& x, int64_t showAt) {
  faded_ += (clean - faded_) * .05f;  // never a visible jump
  glUniform1f(at(p, "sharpen"), sharpen);
  glUniform1f(at(p, "clean"), sharpen > 0 && faded_ > .03f ? faded_ * kReach * .6f : 0);
  // Four more samples per point are only spent where the video is not larger than Full HD.
  glUniform1f(at(p, "smooth1"), sharpen > 0 && (int64_t)w_ * h_ <= 2200000 ? (1.2f + 2 * faded_) / 255 : 0);
  glUniform4f(at(p, "look"), look.brightness, look.contrast, look.saturation, look.gamma);
  glUniform4f(at(p, "fix"), x.black, x.white, x.u, x.v);
  glUniform4f(at(p, "fix2"), x.gamma, x.saturation, x.clarity, x.vivid);
  glUniform3f(at(p, "fix3"), x.haze, x.care, x.most);
  glUniform1i(at(p, "wide"), wide_);
  glUniform1f(at(p, "split"), look.compare > 0 ? (float)(sw_ / 2) : 0.f);
  glUniformMatrix3fv(at(p, "grade"), 1, GL_TRUE, look.grade);
  glUniform4f(at(p, "crop"), look.left, look.top, 1 - look.left - look.right, 1 - look.top - look.bottom);
  glUniform2f(at(p, "size"), (float)w_, (float)h_);
  glDrawArrays(GL_TRIANGLES, 0, 3);
  drawn_++;
#ifdef __ANDROID__
  static const auto stamp = reinterpret_cast<EGLBoolean (*)(EGLDisplay, EGLSurface, int64_t)>(eglGetProcAddress("eglPresentationTimeANDROID"));
  if (showAt && stamp) stamp(dpy_, surf_, showAt);
#endif
  if (!eglSwapBuffers(dpy_, surf_)) return fail("the screen surface went away");
  return true;
}

bool Gpu::draw(const ChipPicture& c, EGLNativeWindowType window, float sharpen, const Look& look, bool extras, const Enlarge* enlarge) {
  if (!attach(window)) return false;
  // Pictures arrive ahead of time with the moment they are due, so none may replace another.
  eglSwapInterval(dpy_, 1);
  if (w_ != c.width || h_ != c.height) { w_ = c.width; h_ = c.height; depth_ = 0; }  // depth 0: the planes are not valid any more
  collect();
  const GLenum kind = plainTexture ? GL_TEXTURE_2D : 0x8D65;  // GL_TEXTURE_EXTERNAL_OES
  glActiveTexture(GL_TEXTURE5);
  glBindTexture(kind, c.texture);
  for (GLenum k : {GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER}) glTexParameteri(kind, k, GL_LINEAR);
  for (GLenum k : {GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T}) glTexParameteri(kind, k, GL_CLAMP_TO_EDGE);
  Correction x = look.automatic > 0 ? auto_.step() : Correction();
  if (!extras) x.clarity = x.haze = 0;
  if (extras || drawn_ % 12 == 0) surroundings(true, &c, c.width, c.height);
  if (extras && drawn_ % 24 == 6 && std::min(c.width, c.height) >= kTile) {
    target(3, kTile, kTile);
    if (const Program* p = use(kPiece, true)) {
      source(p, true, &c);
      glUniform2f(at(p, "size"), (float)c.width, (float)c.height);
      glUniform2f(at(p, "step1"), kTile, kTile);
      glDrawArrays(GL_TRIANGLES, 0, 3);
      read(2, kTile, kTile);
    }
  }
  bool larger = false;
  if (extras && enlarge && ctx_ != EGL_NO_CONTEXT && pack(c)) {
    const int w = (c.width + 3) / 4 * 4;
    larger = (*enlarge)(packed_.data(), w, c.height, &detail_) && detail_.size() == (size_t)w * 4 * c.height;
    if (larger) addDetail(detail_.data(), w * 2, c.height * 2);
  }
  const Program* p = ctx_ == EGL_NO_CONTEXT ? nullptr : use(kScreen, true);
  if (!p) return false;
  glUniform1f(at(p, "detail"), larger ? 1 - .6f * faded_ : 0.f);
  glUniform1f(at(p, "cover"), (float)c.width / ((c.width + 3) / 4 * 4));
  glBindFramebuffer(GL_FRAMEBUFFER, 0);
  glViewport(0, 0, sw_, sh_);
  const Turn t = turn(0);
  glUniformMatrix2fv(at(p, "turn"), 1, GL_FALSE, t.m);
  glUniformMatrix4fv(at(p, "place"), 1, GL_FALSE, c.matrix);
  return finish(p, sharpen, look, x, c.showAtNs);
}

bool Gpu::draw(const Frame& f, EGLNativeWindowType window, float sharpen, int degrees, const Look& look, int64_t showAtNs) {
  if (!attach(window)) return false;
  eglSwapInterval(dpy_, showAtNs ? 1 : 0);  // with a time to be shown at, no picture may replace the one before it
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
  if (f.detail) addDetail(f.detail, w_ * 2, h_ * 2);
  const float unit = 1.f / (1 << (f.depth - 8));
  pick_[0] = deep ? unit : 1.f; pick_[1] = deep ? 256 * unit : 0.f;
  planeRange_ = range(f.fullRange);
  const Correction x = look.automatic > 0 ? auto_.update(f) : Correction();
  const Matrix c = matrix(f.colorspace == 4 ? 2 : f.colorspace, f.width, f.height);
  matrix_[0] = c.rv; matrix_[1] = c.gu; matrix_[2] = c.gv; matrix_[3] = c.bu;
  direct_ = f.colorspace == 4;
  if (x.clarity > 0) surroundings(false, nullptr, f.width, f.height);
  if (drawn_ % 24 == 6 && std::min(f.width, f.height) >= kTile) {
    piece_.resize(kTile * kTile);
    const int left = (f.width - kTile) / 2, top = (f.height - kTile) / 2;
    for (int y = 0; y < kTile; y++) {
      const uint8_t* s = f.plane[0] + (size_t)(top + y) * f.stride[0] * (deep ? 2 : 1);
      for (int i = 0; i < kTile; i++) piece_[(size_t)y * kTile + i] = deep ? std::min(255, reinterpret_cast<const uint16_t*>(s)[left + i] >> (f.depth - 8)) : s[left + i];
    }
    pieceNew_ = true;
  }
  if (drawn_ % 12 == 0) borders_ = borders(f);
  const Program* p = ctx_ == EGL_NO_CONTEXT ? nullptr : use(kScreen, false);
  if (!p) return false;
  glBindFramebuffer(GL_FRAMEBUFFER, 0);
  glViewport(0, 0, sw_, sh_);
  const Turn t = turn(degrees);
  glUniform4fv(at(p, "matrix"), 1, matrix_);
  glUniform3f(at(p, "range"), planeRange_.offset, planeRange_.luma, planeRange_.chroma);
  glUniform2f(at(p, "pick"), pick_[0], pick_[1]);
  glUniform1i(at(p, "curve"), f.transfer == 16 ? 1 : f.transfer == 18 ? 2 : 0);
  glUniform1f(at(p, "detail"), f.detail ? 1 - .6f * faded_ : 0.f);
  glUniform1i(at(p, "weave"), f.interlaced);
  glUniform1i(at(p, "direct"), f.colorspace == 4);
  glUniformMatrix2fv(at(p, "turn"), 1, GL_FALSE, t.m);
  return finish(p, sharpen, look, x, showAtNs);
}

void Gpu::release() {
  if (dpy_ != EGL_NO_DISPLAY) {
    if (surf_ != EGL_NO_SURFACE && ctx_ != EGL_NO_CONTEXT && vao_ && eglMakeCurrent(dpy_, surf_, surf_, ctx_)) {
      if (fence_) glDeleteSync(fence_);
      glDeleteTextures(4, tex_);
      glDeleteTextures(5, small_);
      glDeleteFramebuffers(5, fbo_);
      glDeleteBuffers(1, &pbo_);
      glDeleteVertexArrays(1, &vao_);
      for (auto& p : prog_) if (p.id) glDeleteProgram(p.id);
    }
    eglMakeCurrent(dpy_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (surf_ != EGL_NO_SURFACE) eglDestroySurface(dpy_, surf_);
    if (ctx_ != EGL_NO_CONTEXT) eglDestroyContext(dpy_, ctx_);
  }
  dpy_ = EGL_NO_DISPLAY; ctx_ = EGL_NO_CONTEXT; surf_ = EGL_NO_SURFACE; win_ = 0;
  for (auto& p : prog_) p = Program();
  fence_ = nullptr; pieceNew_ = false; drawn_ = 0;
  for (auto& s : sizes_) s[0] = s[1] = 0;
  vao_ = 0; w_ = h_ = depth_ = dw_ = dh_ = sw_ = sh_ = 0;
}

}  // namespace aidx
