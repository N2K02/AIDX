// Bounded local UTF-16 book lookup using the existing Rust archive.
#include <jni.h>
#include <cstddef>
#include <cstdint>

extern "C" int32_t aidx_intro_book_find(const uint16_t*, size_t, const uint16_t*, size_t, int64_t*);

extern "C" JNIEXPORT jlongArray JNICALL Java_com_aidx_app_IntroBookNative_findNative(
    JNIEnv* env, jclass, jstring book, jstring key) {
    if (!book || !key) return nullptr;
    const jsize n = env->GetStringLength(book);
    const jsize k = env->GetStringLength(key);
    if (env->ExceptionCheck() || n < 0 || n > 131072 || k < 0 || k > 4096) return nullptr;
    const jchar* b = env->GetStringChars(book, nullptr);
    if (!b) return nullptr;
    const jchar* s = env->GetStringChars(key, nullptr);
    if (!s) { env->ReleaseStringChars(book, b); return nullptr; }
    int64_t output[2]{};
    const auto status = aidx_intro_book_find(b, static_cast<size_t>(n), s, static_cast<size_t>(k), output);
    env->ReleaseStringChars(key, s);
    env->ReleaseStringChars(book, b);
    if (env->ExceptionCheck() || (status != 0 && status != 1)) return nullptr;
    const jsize size = status == 1 ? 2 : 0;
    jlongArray result = env->NewLongArray(size);
    if (result && size) {
        const jlong values[2]{static_cast<jlong>(output[0]), static_cast<jlong>(output[1])};
        env->SetLongArrayRegion(result, 0, size, values);
    }
    return result;
}
