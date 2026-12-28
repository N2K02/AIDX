// The voice network against the numbers of the original model, and the promise that nothing else changes in the sound.
#include "../../engine/src/main/cpp/voice.h"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <random>
using namespace aidx;

static int bad = 0;
static void check(const char* name, bool ok) { printf("%s %s\n", ok ? "ok  " : "FAIL", name); bad += !ok; }

// A sung vowel, four syllables a second, with a whistle beside it.
static float vowel(double t) {
  double x = 0;
  for (int k = 1; k < 24; k++) { const double f = 130 * k; x += std::sin(2 * M_PI * f * t) * (std::exp(-(f - 600) * (f - 600) / 62500) + .6 * std::exp(-(f - 1500) * (f - 1500) / 90000) + .1); }
  return (float)(.12 * x * (.5 - .5 * std::cos(2 * M_PI * 4 * t)));
}
static const float kWant[] = {-0.005085f,0.000038f,0.000091f,-0.000767f,0.000254f,0.139231f,0.000617f,0.029789f,0.003775f,-0.025856f,-0.174721f,-0.006816f,-0.641392f,0.010199f,0.110065f,0.019768f,0.003741f,0.150775f,-0.001852f,-0.059147f,-0.001024f,-0.002859f,-0.000530f,-0.000059f,0.000094f,-0.000067f,-0.006676f,0.001262f,-0.009073f,-0.085369f,0.000178f,-0.055600f,0.000797f,0.193425f,0.034778f,-0.020557f,0.173060f,-0.003320f,-0.247359f,0.002042f};

using Pcm = std::vector<int16_t>;
static Pcm play(const Pcm& in, int rate, int block, float strength, bool automatic, bool listen, float* talk = nullptr) {
  VoiceLift v(rate);
  Pcm out;
  for (size_t i = 0; i < in.size() / 2; i += block) v.process(&in[i * 2], (int)std::min<size_t>(block, in.size() / 2 - i), strength, automatic, listen, &out);
  if (talk) *talk = v.talk();
  v.finish(strength, automatic, listen, &out);
  return out;
}

int main() {
  VoiceNet net;
  std::vector<float> x(256 * 60), y(256 * 60);
  for (size_t i = 0; i < x.size(); i++) x[i] = vowel(i / 16000.) + (float)(.05 * std::sin(2 * M_PI * 2750 * i / 16000.));
  for (int pass = 0; pass < 2; pass++) {
    for (int i = 0; i < 60; i++) net.run(&x[i * 256], &y[i * 256]);
    float worst = 0;
    for (int i = 0; i < 40; i++) worst = std::max(worst, std::fabs(y[8000 + i * 175] - kWant[i]));
    printf("     furthest from the original model: %.6f\n", worst);
    check(pass ? "the same again after a reset" : "same as the original model", worst < 2e-3f);
    net.reset();
  }
  for (int rate : {16000, 44100, 48000, 96000}) {
    Resampler down(rate, 16000), up(16000, rate);
    std::vector<float> a(rate), b, c;
    for (int i = 0; i < rate; i++) a[i] = .5f * (float)std::sin(2 * M_PI * 1000 * i / rate);
    for (int i = 0; i < rate; i += 1000) down.push(&a[i], std::min(1000, rate - i), &b);
    up.push(b.data(), (int)b.size(), &c);
    float worst = 0;
    for (size_t i = rate / 20; i + rate / 20 < c.size(); i++) worst = std::max(worst, std::fabs(c[i] - a[i]));
    printf("     %d Hz there and back: %.5f\n", rate, worst);
    check("another sampling rate, the same moment", worst < .004f && c.size() > (size_t)rate * 98 / 100);
  }
  std::mt19937 r(1);
  std::normal_distribution<float> n(0, 2500);
  Pcm film(48000 * 2 * 2);
  for (size_t i = 0; i < film.size() / 2; i++) { const float v = vowel(i / 48000.) * 9000; film[i * 2] = (int16_t)(v + n(r)); film[i * 2 + 1] = (int16_t)(v + n(r)); }
  for (int block : {1, 480, 1024, 5000}) { if (block == 1) { check("nothing asked, nothing changed", play(film, 48000, 997, 0, false, true) == film); continue; }
    check("no sample lost, whatever the blocks", play(film, 48000, block, 1, true, true).size() == film.size() && play(film, 48000, block, 0, false, false) == film); }
  check("the size of the blocks makes no difference", play(film, 48000, 480, 1, true, true) == play(film, 48000, 1153, 1, true, true));
  float talk = 0;
  Pcm noise(film.size());
  for (auto& s : noise) s = (int16_t)n(r);
  const Pcm same = play(noise, 48000, 1024, 1, true, true, &talk);
  double change = 0, all = 0;
  for (size_t i = 48000; i < noise.size(); i++) { change += std::pow(same[i] - noise[i], 2); all += std::pow(noise[i], 2); }
  printf("     noise alone: talk %.2f, changed by %.4f\n", talk, change / all);
  check("noise is no voice", talk < .2f && change / all < .01);
  Pcm loud(48000 * 2);
  for (size_t i = 0; i < loud.size(); i++) loud[i] = (i / 100) % 2 ? 32767 : -32768;
  const Pcm out = play(loud, 48000, 1024, 1, true, true);
  int turned = 0;
  for (size_t i = 0; i < out.size(); i++) turned += (out[i] > 0) != (loud[i] > 0) && std::abs(out[i]) > 16000;
  check("loud sound never wraps around", turned == 0);
  printf(bad ? "voice test FAILED\n" : "voice test passed\n");
  return bad != 0;
}
