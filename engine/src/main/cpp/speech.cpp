// Bridge to whisper.cpp for automatic subtitles. Kept in its own library: it needs newer CPU features.
#include <jni.h>
#include <atomic>
#include <cmath>
#include <algorithm>
#include <string>
#include <vector>
#include "whisper.h"

namespace {
struct Speech { whisper_context* ctx; std::atomic<bool> stop{false}; };
std::string line(std::string s) {
  for (char& c : s) if (c == '\t' || c == '\n' || c == '\r') c = ' ';
  return s;
}
}  // namespace

#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_aidx_engine_SpeechNative_##name

FN(jlong, open)(JNIEnv* e, jobject, jstring path) {
  const char* p = e->GetStringUTFChars(path, nullptr);
  whisper_context_params c = whisper_context_default_params();
  c.use_gpu = false;
  whisper_log_set([](ggml_log_level, const char*, void*) {}, nullptr);
  whisper_context* ctx = whisper_init_from_file_with_params(p, c);
  e->ReleaseStringUTFChars(path, p);
  return ctx ? reinterpret_cast<jlong>(new Speech{ctx}) : 0;
}
FN(void, close)(JNIEnv*, jobject, jlong h) { auto* s = reinterpret_cast<Speech*>(h); whisper_free(s->ctx); delete s; }
FN(void, cancel)(JNIEnv*, jobject, jlong h) { reinterpret_cast<Speech*>(h)->stop = true; }

// 16 kHz mono samples in; one UTF-8 line per phrase out: start ms, end ms, no-speech percent, text. First line: language.
FN(jbyteArray, transcribe)(JNIEnv* e, jobject, jlong h, jfloatArray pcm, jint count, jint threads, jstring language, jboolean translate) {
  auto* s = reinterpret_cast<Speech*>(h);
  if (!s || !pcm || !language || count <= 0 || count > 24*16000 ||
      count > e->GetArrayLength(pcm) || threads < 1 || threads > 5) return nullptr;
  std::vector<float> x(count);
  e->GetFloatArrayRegion(pcm, 0, count, x.data());
  if (e->ExceptionCheck()) return nullptr;
  for (float& v : x) v = std::isfinite(v) ? std::clamp(v,-1.f,1.f) : 0.f;
  const char* lang = e->GetStringUTFChars(language, nullptr);
  if (!lang) return nullptr;
  whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
  p.n_threads = threads; p.language = lang; p.translate = translate; p.no_context = true;
  p.print_progress = p.print_realtime = p.print_special = p.print_timestamps = false;
  p.abort_callback = [](void* u) { return static_cast<Speech*>(u)->stop.load(); };
  p.abort_callback_user_data = s;
  int r = whisper_full(s->ctx, p, x.data(), count);
  e->ReleaseStringUTFChars(language, lang);
  if (r != 0 || s->stop) return nullptr;
  std::string out = whisper_lang_str(whisper_full_lang_id(s->ctx)) + std::string("\n");
  for (int i = 0; i < whisper_full_n_segments(s->ctx); i++)
    out += std::to_string(whisper_full_get_segment_t0(s->ctx, i) * 10) + "\t" + std::to_string(whisper_full_get_segment_t1(s->ctx, i) * 10) + "\t" +
           std::to_string((int)(whisper_full_get_segment_no_speech_prob(s->ctx, i) * 100)) + "\t" + line(whisper_full_get_segment_text(s->ctx, i)) + "\n";
  if (out.size() > 200000) return nullptr;
  jbyteArray a = e->NewByteArray((jsize)out.size());  // bytes, because JNI strings are not real UTF-8
  if (a) e->SetByteArrayRegion(a, 0, (jsize)out.size(), reinterpret_cast<const jbyte*>(out.data()));
  return a;
}
