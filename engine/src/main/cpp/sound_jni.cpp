// Bridge for the sound decoders. Handles belong to one thread at a time.
#include <jni.h>
#include <algorithm>
#include "sound.h"
#include "voice.h"
using aidx::Sound;

namespace { struct Handle { std::unique_ptr<Sound> sound; std::vector<int16_t> out; }; }

#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_aidx_engine_SoundNative_##name

FN(jlong, open)(JNIEnv* e, jobject, jstring name, jbyteArray config, jint rate, jint channels) {
  std::vector<uint8_t> c;
  if (config) { c.resize(e->GetArrayLength(config)); e->GetByteArrayRegion(config, 0, (jsize)c.size(), reinterpret_cast<jbyte*>(c.data())); }
  const char* n = e->GetStringUTFChars(name, nullptr);
  auto s = n ? Sound::open(n, c.data(), c.size(), rate, channels) : nullptr;
  if (n) e->ReleaseStringUTFChars(name, n);
  return s ? reinterpret_cast<jlong>(new Handle{std::move(s), {}}) : 0;
}
// Number of 16-bit samples waiting for [take], -1 when the packet was damaged.
FN(jint, decode)(JNIEnv* e, jobject, jlong h, jobject data, jint offset, jint size) {
  auto* s = reinterpret_cast<Handle*>(h);
  auto* p = static_cast<uint8_t*>(e->GetDirectBufferAddress(data));
  s->out.clear();
  if (!p || offset < 0 || size < 0 || (jlong)offset + size > e->GetDirectBufferCapacity(data)) return -1;
  return s->sound->decode(p + offset, size, &s->out) || !s->out.empty() ? (jint)s->out.size() : -1;
}
FN(void, take)(JNIEnv* e, jobject, jlong h, jobject to) {
  auto* s = reinterpret_cast<Handle*>(h);
  auto* p = static_cast<uint8_t*>(e->GetDirectBufferAddress(to));
  if (p) std::copy_n(reinterpret_cast<const uint8_t*>(s->out.data()), std::min<jlong>(e->GetDirectBufferCapacity(to), (jlong)s->out.size() * 2), p);
}
FN(jint, rate)(JNIEnv*, jobject, jlong h) { return reinterpret_cast<Handle*>(h)->sound->rate(); }
FN(jint, channels)(JNIEnv*, jobject, jlong h) { return reinterpret_cast<Handle*>(h)->sound->channels(); }
FN(void, flush)(JNIEnv*, jobject, jlong h) { reinterpret_cast<Handle*>(h)->sound->flush(); }
FN(void, close)(JNIEnv*, jobject, jlong h) { delete reinterpret_cast<Handle*>(h); }

// Voices in the sound (voice.h). One thread at a time as well.
#define VFN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_aidx_engine_VoiceNative_##name
namespace { struct Lift { aidx::VoiceLift lift; std::vector<int16_t> in, out; explicit Lift(int rate) : lift(rate) {} }; }

VFN(jlong, open)(JNIEnv*, jobject, jint rate) { return rate >= 16000 && rate <= 192000 ? reinterpret_cast<jlong>(new Lift(rate)) : 0; }
// Returns how many 16-bit samples wait for [take]. count 0: the sound has ended, give the rest.
VFN(jint, process)(JNIEnv* e, jobject, jlong h, jshortArray in, jint count, jfloat strength, jboolean automatic, jboolean listen) {
  auto* s = reinterpret_cast<Lift*>(h);
  s->out.clear();
  if (count <= 0) { s->lift.finish(strength, automatic, listen, &s->out); return (jint)s->out.size(); }
  count = std::min(count, e->GetArrayLength(in)) / 2 * 2;
  s->in.resize(count);
  e->GetShortArrayRegion(in, 0, count, s->in.data());
  s->lift.process(s->in.data(), count / 2, strength, automatic, listen, &s->out);
  return (jint)s->out.size();
}
VFN(void, take)(JNIEnv* e, jobject, jlong h, jshortArray to) {
  auto& o = reinterpret_cast<Lift*>(h)->out;
  e->SetShortArrayRegion(to, 0, std::min(e->GetArrayLength(to), (jint)o.size()), o.data());
}
VFN(jfloat, talk)(JNIEnv*, jobject, jlong h) { return reinterpret_cast<Lift*>(h)->lift.talk(); }
VFN(void, reset)(JNIEnv*, jobject, jlong h) { reinterpret_cast<Lift*>(h)->lift.reset(); }
VFN(void, close)(JNIEnv*, jobject, jlong h) { delete reinterpret_cast<Lift*>(h); }
