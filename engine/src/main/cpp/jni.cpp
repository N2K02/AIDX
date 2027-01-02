// Bridge between com.aidx.engine.AidxNative and the C++ core.
#include <android/native_window_jni.h>
#include <jni.h>
#include <algorithm>
#include <chrono>
#include <mutex>
#include <memory>
#include <new>
#include <cstring>
#include "aidx.h"
#include "boost.h"
#include "gpu.h"
#include "npu.h"

using namespace aidx;

namespace {
struct Screen {
  Gpu gpu;
  Judge judge;
  Upscaler upscaler;
  float handing = 0;  // milliseconds to get a picture of the chip to the NPU, lately
  ANativeWindow* win = nullptr;
  std::vector<uint8_t> piece;
  // Between two pictures: the last verdict in, a new piece out.
  void consult(bool wanted) {
    gpu.clean = wanted ? std::max(0.f, judge.strength()) : 0;
    if (gpu.tile(&piece) && wanted) judge.submit(piece, Gpu::kTile);
  }
  void keep(ANativeWindow* w) { if (win) ANativeWindow_release(win); win = w; }  // so its address stays unique
};
struct NpuStage { Upscaler upscaler; std::vector<std::shared_ptr<std::vector<uint8_t>>> pool; };
template <class T> T* as(jlong h) { return reinterpret_cast<T*>(h); }
jstring str(JNIEnv* e, const std::string& s) { return e->NewStringUTF(s.c_str()); }
}  // namespace

#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_aidx_engine_AidxNative_##name

FN(jlong, create)(JNIEnv* e, jobject, jint codec, jint threads, jbyteArray config) {
  auto d = createDecoder(codec == 1 ? Codec::kMjpeg : codec == 2 ? Codec::kHevc : codec == 3 ? Codec::kVp9 : codec == 4 ? Codec::kAv1 : codec == 5 ? Codec::kMpeg2 : codec == 6 ? Codec::kMpeg4 : Codec::kH264, threads);
  if (config) {
    jsize n = e->GetArrayLength(config);
    std::vector<uint8_t> c(n);
    e->GetByteArrayRegion(config, 0, n, reinterpret_cast<jbyte*>(c.data()));
    d->configure(c.data(), c.size());
  }
  return reinterpret_cast<jlong>(d.release());
}
FN(void, destroy)(JNIEnv*, jobject, jlong h) { delete as<VideoDecoder>(h); }
FN(jboolean, decode)(JNIEnv* e, jobject, jlong h, jobject buf, jint offset, jint size, jlong pts) {
  auto* p = static_cast<uint8_t*>(e->GetDirectBufferAddress(buf));
  jlong cap = e->GetDirectBufferCapacity(buf);
  if (!p || offset < 0 || size < 0 || (jlong)offset + size > cap) return JNI_FALSE;
  return as<VideoDecoder>(h)->decode(p + offset, size, pts);
}
FN(void, setThreads)(JNIEnv*, jobject, jlong h, jint n) { as<VideoDecoder>(h)->setThreads(n); }
FN(void, setEase)(JNIEnv*, jobject, jlong h, jint n) { as<VideoDecoder>(h)->setEase(n); }
FN(void, work)(JNIEnv* e, jobject, jlong h, jlongArray out) {
  uint64_t v[2];
  as<VideoDecoder>(h)->work(&v[0], &v[1]);
  jlong o[2] = {(jlong)v[0], (jlong)v[1]};
  e->SetLongArrayRegion(out, 0, 2, o);
}
// Real nanoseconds per stage so far: reading, drawing.
FN(void, pace)(JNIEnv* e, jobject, jlong h, jlongArray out) {
  uint64_t v[2];
  as<VideoDecoder>(h)->pace(&v[0], &v[1]);
  jlong o[2] = {(jlong)v[0], (jlong)v[1]};
  e->SetLongArrayRegion(out, 0, 2, o);
}
FN(jlong, boostCreate)(JNIEnv*, jobject) { return reinterpret_cast<jlong>(new Boost); }
FN(void, boostDestroy)(JNIEnv*, jobject, jlong b) { delete as<Boost>(b); }
FN(void, boost)(JNIEnv*, jobject, jlong b, jlong h, jint placement, jlong target, jlong actual) {
  std::vector<int> readers, painters;
  as<VideoDecoder>(h)->crew(&readers, &painters);
  as<Boost>(b)->update(readers, painters, placement, target, actual);
}
FN(jint, fastCores)(JNIEnv*, jobject) { return Boost::fastCount(); }
FN(void, drain)(JNIEnv*, jobject, jlong h) { as<VideoDecoder>(h)->drain(); }
FN(void, flush)(JNIEnv*, jobject, jlong h) { as<VideoDecoder>(h)->flush(); }
FN(jstring, error)(JNIEnv* e, jobject, jlong h) { return str(e, as<VideoDecoder>(h)->error()); }
// out: width, height, pts, corrupt, bits per sample. Returns a frame handle, or 0 when nothing is ready.
FN(jlong, next)(JNIEnv* e, jobject, jlong h, jlongArray out) {
  auto f = std::make_unique<Frame>();
  if (!as<VideoDecoder>(h)->next(f.get())) return 0;
  jlong v[5] = {f->width, f->height, f->pts, f->corrupt, f->depth};
  e->SetLongArrayRegion(out, 0, 5, v);
  return reinterpret_cast<jlong>(f.release());
}
FN(void, freeFrame)(JNIEnv*, jobject, jlong f) { delete as<Frame>(f); }
FN(jstring, probeHevc)(JNIEnv* e, jobject, jbyteArray config) {
  jsize n = e->GetArrayLength(config);
  std::vector<uint8_t> c(n);
  e->GetByteArrayRegion(config, 0, n, reinterpret_cast<jbyte*>(c.data()));
  std::string s = probeHevc(c.data(), c.size());
  return s.empty() ? nullptr : str(e, s);
}
FN(jstring, probeAv1)(JNIEnv* e, jobject, jbyteArray config) {
  jsize n = e->GetArrayLength(config);
  std::vector<uint8_t> c(n);
  e->GetByteArrayRegion(config, 0, n, reinterpret_cast<jbyte*>(c.data()));
  std::string s = probeAv1(c.data(), c.size());
  return s.empty() ? nullptr : str(e, s);
}
// Null when the stream is covered, otherwise the reason.
FN(jstring, probeH264)(JNIEnv* e, jobject, jbyteArray config) {
  jsize n = e->GetArrayLength(config);
  std::vector<uint8_t> c(n);
  e->GetByteArrayRegion(config, 0, n, reinterpret_cast<jbyte*>(c.data()));
  Support s = probeH264(c.data(), c.size());
  return s.ok ? nullptr : str(e, s.reason);
}

FN(jlong, screenCreate)(JNIEnv*, jobject) { return reinterpret_cast<jlong>(new Screen); }
FN(void, screenDestroy)(JNIEnv*, jobject, jlong h) {
  auto* s = as<Screen>(h);
  s->gpu.release();
  if (s->win) ANativeWindow_release(s->win);
  delete s;
}
FN(jstring, screenDraw)(JNIEnv* e, jobject, jlong h, jlong frame, jobject surface, jfloat sharpen, jint degrees, jfloatArray look, jint space, jint transfer, jlong showAt) {
  Look k;
  static_assert(sizeof(Look) == 19 * sizeof(float));
  e->GetFloatArrayRegion(look, 0, 19, &k.brightness);
  auto* s = as<Screen>(h);
  ANativeWindow* w = ANativeWindow_fromSurface(e, surface);
  if (!w) return str(e, "no screen surface");
  Frame f = *as<Frame>(frame);
  if (!f.colorspace) f.colorspace = space;  // some formats leave this to the file around them
  if (f.transfer == 0 || f.transfer == 2) f.transfer = transfer;
  s->consult(sharpen > 0);
  bool ok = s->gpu.draw(f, w, sharpen, degrees, k, showAt);
  s->keep(w);
  return ok ? nullptr : str(e, s->gpu.error());
}

// The video chip's pictures. chipOpen returns the texture they arrive in, 0 when the GPU cannot be used.
FN(jint, chipOpen)(JNIEnv*, jobject, jlong h) { auto& g = as<Screen>(h)->gpu; return g.open() ? (jint)g.chipTexture() : 0; }
FN(jstring, chipDraw)(JNIEnv* e, jobject, jlong h, jint texture, jfloatArray place, jint width, jint height, jobject surface, jfloat sharpen, jfloatArray look, jlong showAt, jboolean extras, jint enlarge) {
  Look k;
  e->GetFloatArrayRegion(look, 0, 19, &k.brightness);
  ChipPicture p;
  e->GetFloatArrayRegion(place, 0, 16, p.matrix);
  p.texture = texture; p.width = width; p.height = height; p.showAtNs = showAt;
  auto* s = as<Screen>(h);
  ANativeWindow* w = ANativeWindow_fromSurface(e, surface);
  if (!w) return str(e, "no screen surface");
  s->consult(extras && sharpen > 0);
  const Enlarge up = [s, enlarge](const uint8_t* light, int pw, int ph, std::vector<uint8_t>* detail) {
    if (enlarge == 1) { s->upscaler.test(light, pw, pw, ph); return false; }
    detail->resize((size_t)pw * ph * 4);
    return s->upscaler.run(light, pw, pw, ph, detail->data());
  };
  const bool ok = s->gpu.draw(p, w, sharpen, k, extras, enlarge ? &up : nullptr);
  if (enlarge) s->handing = s->handing == 0 ? s->gpu.packMs() : s->handing * .8f + s->gpu.packMs() * .2f;
  s->keep(w);
  return ok ? nullptr : str(e, s->gpu.error());
}
// Lets go of the screen, so the chip or AIDX's decoder can use it.
FN(void, chipPark)(JNIEnv*, jobject, jlong h) { auto* s = as<Screen>(h); s->gpu.park(); s->keep(nullptr); }

// How strongly the picture is cleaned (-1: not judged yet), milliseconds the judge needed, and 1 when it ran on the NPU.
FN(void, screenJudge)(JNIEnv* e, jobject, jlong h, jfloatArray out) {
  const Judge& j = as<Screen>(h)->judge;
  const jfloat v[3] = {j.strength(), j.ms(), j.onNpu() ? 1.f : 0.f};
  e->SetFloatArrayRegion(out, 0, 3, v);
}

// Fills out with the upscaler's state (0 idle, 1 testing, 2 ready, 3 refused), its milliseconds per picture and the tests so far.
static void report(JNIEnv* e, const Upscaler& u, float extra, jfloatArray out) {
  const jfloat v[3] = {(jfloat)u.state(), u.ms() + extra, (jfloat)u.tests()};
  e->SetFloatArrayRegion(out, 0, 3, v);
}
FN(void, screenUpscaler)(JNIEnv* e, jobject, jlong h, jfloatArray out) { report(e, as<Screen>(h)->upscaler, as<Screen>(h)->handing, out); }

// What the repair of faded colours does right now (black, white, life, on), and how soft the video is.
FN(void, screenColour)(JNIEnv* e, jobject, jlong h, jfloatArray out) {
  const auto& g = as<Screen>(h)->gpu;
  e->SetFloatArrayRegion(out, 0, 4, &g.correction().black);
  const jfloat soft = g.soft();
  e->SetFloatArrayRegion(out, 4, 1, &soft);
}

// Fills size with the screen's pixels, scene with what the picture measured and bars with the black borders inside the
// video (left, top, right, bottom, and 1 when known). False before the first picture.
FN(jboolean, screenSeen)(JNIEnv* e, jobject, jlong h, jintArray size, jfloatArray scene, jfloatArray bars) {
  const Gpu& g = as<Screen>(h)->gpu;
  const jint s[2] = {g.screenWidth(), g.screenHeight()};
  e->SetIntArrayRegion(size, 0, 2, s);
  e->SetFloatArrayRegion(scene, 0, 11, g.seen().v);
  const Borders& b = g.framed();
  const jfloat v[5] = {b.left, b.top, b.right, b.bottom, b.ok ? 1.f : 0.f};
  e->SetFloatArrayRegion(bars, 0, 5, v);
  return g.seen().ok;
}

FN(jstring, npuName)(JNIEnv* e, jobject) { return str(e, Npu::find()); }
FN(jlong, npuOpen)(JNIEnv*, jobject) { return reinterpret_cast<jlong>(new NpuStage); }
FN(void, npuClose)(JNIEnv*, jobject, jlong h) { delete as<NpuStage>(h); }
FN(void, npuState)(JNIEnv* e, jobject, jlong h, jfloatArray out) { report(e, as<NpuStage>(h)->upscaler, 0, out); }
// Times the network with this picture, beside the playback.
FN(void, npuTest)(JNIEnv*, jobject, jlong h, jlong frame) {
  const Frame& f = *as<Frame>(frame);
  if (f.depth == 8) as<NpuStage>(h)->upscaler.test(f.plane[0], f.stride[0], f.width, f.height);
}
// Adds the detail for enlarging. Returns milliseconds, or -1 on failure.
FN(jfloat, npuRun)(JNIEnv*, jobject, jlong h, jlong frame) {
  auto* s = as<NpuStage>(h);
  Frame& f = *as<Frame>(frame);
  if (f.depth > 8) return -1;
  const size_t size = (size_t)f.width * f.height * 4;
  std::shared_ptr<std::vector<uint8_t>> out;
  for (auto& p : s->pool) if (p.use_count() == 1) { out = p; break; }
  if (!out) { out = std::make_shared<std::vector<uint8_t>>(); s->pool.push_back(out); }
  out->resize(size);
  auto t = std::chrono::steady_clock::now();
  if (!s->upscaler.run(f.plane[0], f.stride[0], f.width, f.height, out->data())) return -1;
  float ms = std::chrono::duration<float, std::milli>(std::chrono::steady_clock::now() - t).count();
  f.detail = out->data();
  f.owner = std::make_shared<std::pair<std::shared_ptr<void>, std::shared_ptr<void>>>(f.owner, out);
  return ms;
}


// One small, checked batch per observed measurement, not per pixel or media byte.
// The original decoder JNI export contract stays unchanged.
extern "C" uint8_t aidx_learner_update(const float*, const float*, const float*, size_t,
    float, float, float, float*);
extern "C" JNIEXPORT jboolean JNICALL Java_com_aidx_engine_LearnerNative_stepNative(
    JNIEnv* env, jobject, jfloatArray weights, jfloatArray covariance, jfloatArray features,
    jfloat observed, jfloat noise, jfloat drift, jfloatArray output) {
  if (!weights || !covariance || !features || !output) return JNI_FALSE;
  const auto n = env->GetArrayLength(weights);
  if (n < 1 || n > 8 || env->GetArrayLength(covariance) != n*n ||
      env->GetArrayLength(features) != n || env->GetArrayLength(output) != n+n*n) return JNI_FALSE;
  float w[8]{}, p[64]{}, x[8]{}, result[72]{};
  env->GetFloatArrayRegion(weights, 0, n, w);
  env->GetFloatArrayRegion(covariance, 0, n*n, p);
  env->GetFloatArrayRegion(features, 0, n, x);
  if (env->ExceptionCheck()) return JNI_FALSE;
  if (!aidx_learner_update(w,p,x,static_cast<size_t>(n),observed,noise,drift,result)) return JNI_FALSE;
  env->SetFloatArrayRegion(output, 0, n+n*n, result);
  return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}


extern "C" int32_t aidx_speech_cut(const float*, size_t);
extern "C" JNIEXPORT jint JNICALL Java_com_aidx_engine_LearnerNative_speechCutNative(
    JNIEnv* env, jobject, jfloatArray pcm, jint count) {
  if (!pcm || count < 0 || count > 24*16000 || count > env->GetArrayLength(pcm)) return -1;
  if (count == 0) return 0;
  // Bounded sliding scan, no JNI calls or blocking while the array is pinned.
  auto* samples = static_cast<float*>(env->GetPrimitiveArrayCritical(pcm, nullptr));
  if (!samples) return -1;
  jint result = aidx_speech_cut(samples, static_cast<size_t>(count));
  env->ReleasePrimitiveArrayCritical(pcm, samples, JNI_ABORT);
  return result;
}

// Matching can scan tens of millions of pairs. Copy bounded signatures;
// do not pin the Java heap across the long native operation.
extern "C" int64_t aidx_intro_match(const int32_t*, size_t, const int32_t*, size_t, size_t, size_t);
extern "C" JNIEXPORT jlong JNICALL Java_com_aidx_engine_LearnerNative_introMatchNative(
    JNIEnv* env, jobject, jintArray a, jintArray b, jint need, jint max_frames) {
  if (!a || !b || need <= 0 || max_frames < 0) return -1;
  const auto na=env->GetArrayLength(a), nb=env->GetArrayLength(b);
  if (na > 10000 || nb > 10000) return -1;
  if (na < need || nb < need) return 0;
  auto x=std::unique_ptr<jint[]>(new (std::nothrow) jint[na]);
  auto y=std::unique_ptr<jint[]>(new (std::nothrow) jint[nb]);
  if (!x || !y) return -1;
  env->GetIntArrayRegion(a,0,na,x.get());
  if (env->ExceptionCheck()) return -1;
  env->GetIntArrayRegion(b,0,nb,y.get());
  if (env->ExceptionCheck()) return -1;
  return aidx_intro_match(x.get(),na,y.get(),nb,need,max_frames);
}

// Strict validation in Rust using private 32 KiB chunks; no whole-file JNI
// copy, Java heap pinning, decoded buffer or persistent native state.
extern "C" int32_t aidx_utf8_prefix(const uint8_t*, size_t);
extern "C" JNIEXPORT jint JNICALL Java_com_aidx_engine_Utf8Native_validateNative(
    JNIEnv* env, jobject, jbyteArray bytes) {
  if (!bytes) return -1;
  const jsize length = env->GetArrayLength(bytes);
  if (length < 0 || length > 5000000) return -1;
  constexpr jsize chunk = 32768;
  uint8_t scratch[chunk + 3];
  jsize offset = 0, carry = 0;
  bool ascii = true;
  while (offset < length) {
    const jsize count = std::min(chunk, length - offset);
    env->GetByteArrayRegion(bytes, offset, count, reinterpret_cast<jbyte*>(scratch + carry));
    if (env->ExceptionCheck()) return -1;
    offset += count;
    const jsize total = count + carry;
    const int32_t packed = aidx_utf8_prefix(scratch, total);
    if (packed < 0) return 0;
    constexpr int32_t ascii_flag = 1 << 17;
    ascii = ascii && (packed & ascii_flag) != 0;
    const int32_t consumed = packed & ~ascii_flag;
    if (consumed > total || total - consumed > 3) return -1;
    carry = total - consumed;
    for (jsize i = 0; i < carry; ++i) scratch[i] = scratch[consumed + i];
  }
  return carry == 0 ? (ascii ? 2 : 1) : 0;
}

// Source spans only. The bounded heap buffer is call-local; no critical
// Java heap pinning, network I/O, retained source or native state.
extern "C" int32_t aidx_playlist_index(const uint16_t*,size_t,int32_t*,size_t);
extern "C" JNIEXPORT jintArray JNICALL Java_com_aidx_engine_PlaylistNative_scanNative(
    JNIEnv* env,jobject,jstring input) {
  if (!input) return nullptr;
  const auto length=env->GetStringLength(input);
  if (length<0||length>8000000) return nullptr;
  if (length==0) return env->NewIntArray(0);
  const auto* chars=env->GetStringChars(input,nullptr);
  if (!chars) return nullptr;
  const auto* units=reinterpret_cast<const uint16_t*>(chars);
  // Typical metadata lines are much wider than eight UTF-16 units.
  // A capped proportional buffer avoids a second full scan; unusually
  // dense input safely falls back to the original managed parser.
  const auto capacity=std::min(400000,std::max(64,(length/4+3)&~3));
  std::unique_ptr<int32_t[]> result(new(std::nothrow) int32_t[capacity]);
  const int32_t count=result ? aidx_playlist_index(units,length,result.get(),capacity) : -1;
  env->ReleaseStringChars(input,chars);
  if (count<0||count>capacity||count%4) return nullptr;
  auto output=env->NewIntArray(count);
  if (output&&count) env->SetIntArrayRegion(output,0,count,result.get());
  return output;
}

// Scene analysis: app-owned downsampled RGB and numeric descriptors only.
// Bounded copies, no pinned heap during the batch, no retained pointers.
extern "C" uint8_t aidx_scene_describe(const int32_t*,size_t,size_t,size_t,float*);
extern "C" int32_t aidx_scene_starts(const int64_t*,const float*,size_t,int64_t,int64_t*);
extern "C" JNIEXPORT jfloatArray JNICALL Java_com_aidx_app_SceneNative_describeNative(
    JNIEnv* env,jobject,jintArray pixels,jint w,jint h){
    if(!pixels||w<=0||h<=0)return nullptr;
    const jsize n=env->GetArrayLength(pixels);
    if(n<=0||n>65536||static_cast<int64_t>(w)*h!=n)return nullptr;
    auto* src=env->GetIntArrayElements(pixels,nullptr);
    if(!src)return nullptr;
    float out[70];
    const bool ok=aidx_scene_describe(src,n,w,h,out);
    env->ReleaseIntArrayElements(pixels,src,JNI_ABORT);
    if(!ok)return nullptr;
    auto result=env->NewFloatArray(70);
    if(result)env->SetFloatArrayRegion(result,0,70,out);
    return result;
}
extern "C" JNIEXPORT jlongArray JNICALL Java_com_aidx_app_SceneNative_startsNative(
    JNIEnv* env,jobject,jlongArray times,jfloatArray samples,jlong duration){
    if(!times||!samples)return nullptr;
    const auto n=env->GetArrayLength(times);
    if(n<12||n>1024||env->GetArrayLength(samples)!=n*70)return nullptr;
    auto t=std::unique_ptr<int64_t[]>(new(std::nothrow) int64_t[n]);
    auto f=std::unique_ptr<float[]>(new(std::nothrow) float[n*70]);
    if(!t||!f)return nullptr;
    jlong javaTimes[1024];
    env->GetLongArrayRegion(times,0,n,javaTimes);
    for(jsize i=0;i<n;++i)t[i]=javaTimes[i];
    env->GetFloatArrayRegion(samples,0,n*70,f.get());
    if(env->ExceptionCheck())return nullptr;
    int64_t out[24];
    int32_t used=aidx_scene_starts(t.get(),f.get(),n,duration,out);
    if(used<0||used>24)return nullptr;
    auto result=env->NewLongArray(used);
    jlong javaOut[24];
    for(int32_t i=0;i<used;++i)javaOut[i]=out[i];
    if(result&&used)env->SetLongArrayRegion(result,0,used,javaOut);
    return result;
}

// Local metadata-only hash/rank/series/timing numeric bridge.
extern "C" uint8_t aidx_subtitle_hash(uint64_t,const uint8_t*,const uint8_t*,uint64_t*);
extern "C" int32_t aidx_series_next(const int32_t*,const int32_t*,size_t);
extern "C" uint8_t aidx_subtitle_order(const int32_t*,const int32_t*,size_t,int32_t*);
extern "C" int64_t aidx_playback_rule(int32_t,int64_t,int64_t,int64_t,int32_t);
extern "C" JNIEXPORT jlongArray JNICALL Java_com_aidx_app_LocalMediaNative_hashNative(
    JNIEnv*env,jobject,jlong size,jbyteArray a,jbyteArray b){
    if(!a||!b||size<131072||env->GetArrayLength(a)!=65536||env->GetArrayLength(b)!=65536)return nullptr;
    auto x=env->GetByteArrayElements(a,nullptr);if(!x)return nullptr;
    auto y=env->GetByteArrayElements(b,nullptr);if(!y){env->ReleaseByteArrayElements(a,x,JNI_ABORT);return nullptr;}
    uint64_t out=0;
    bool ok=aidx_subtitle_hash(size,reinterpret_cast<const uint8_t*>(x),reinterpret_cast<const uint8_t*>(y),&out);
    env->ReleaseByteArrayElements(b,y,JNI_ABORT);env->ReleaseByteArrayElements(a,x,JNI_ABORT);
    if(!ok)return nullptr;
    auto result=env->NewLongArray(1);jlong value;static_assert(sizeof(value)==sizeof(out));std::memcpy(&value,&out,sizeof(value));
    if(result)env->SetLongArrayRegion(result,0,1,&value);
    return result;
}
extern "C" JNIEXPORT jintArray JNICALL Java_com_aidx_app_LocalMediaNative_orderNative(
    JNIEnv*env,jobject,jintArray flags,jintArray downloads){
    if(!flags||!downloads)return nullptr;
    auto n=env->GetArrayLength(flags);if(n<1||n>4096||env->GetArrayLength(downloads)!=n)return nullptr;
    int32_t f[4096],d[4096],out[4096];
    env->GetIntArrayRegion(flags,0,n,f);env->GetIntArrayRegion(downloads,0,n,d);
    if(env->ExceptionCheck()||!aidx_subtitle_order(f,d,n,out))return nullptr;
    auto result=env->NewIntArray(n);if(result)env->SetIntArrayRegion(result,0,n,out);return result;
}
extern "C" JNIEXPORT jint JNICALL Java_com_aidx_app_LocalMediaNative_nextNative(
    JNIEnv*env,jobject,jintArray watched,jintArray ranks){
    if(!watched||!ranks)return -2;
    auto n=env->GetArrayLength(watched);if(n<1||n>4096||env->GetArrayLength(ranks)!=n)return -2;
    int32_t w[4096],r[4096];env->GetIntArrayRegion(watched,0,n,w);env->GetIntArrayRegion(ranks,0,n,r);
    return env->ExceptionCheck()?-2:aidx_series_next(w,r,n);
}
extern "C" JNIEXPORT jlong JNICALL Java_com_aidx_app_LocalMediaNative_ruleNative(
    JNIEnv*,jobject,jint op,jlong a,jlong b,jlong c,jint flags){return aidx_playback_rule(op,a,b,c,flags);}
