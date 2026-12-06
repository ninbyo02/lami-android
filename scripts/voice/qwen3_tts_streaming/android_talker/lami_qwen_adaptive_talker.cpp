// Android JNI bridge for the validated stateless Talker session implementation.
// The build supplies an include directory containing talker_capi.cpp. Sharing
// the core keeps KV ownership, growth, prefix and failure semantics identical
// to the independently validated PC path.
#include "talker_capi.cpp"
#include <jni.h>

namespace {
void* talker_handle(jlong value) {
    return reinterpret_cast<void*>(static_cast<uintptr_t>(value));
}

void throw_talker_error(JNIEnv* env, const char* message) {
    if (env->ExceptionCheck()) return;
    if (auto type = env->FindClass("java/lang/IllegalStateException")) {
        env->ThrowNew(type, message ? message : "Native Talker failure");
        env->DeleteLocalRef(type);
    }
}

template<class Result, class Work>
Result jni_talker_call(JNIEnv* env, Result failure, Work&& work) noexcept {
    try {
        return work();
    } catch (const std::exception& error) {
        throw_talker_error(env, error.what());
    } catch (...) {
        throw_talker_error(env, "Unknown native Talker failure");
    }
    return failure;
}

template<class Work>
void jni_talker_void(JNIEnv* env, Work&& work) noexcept {
    jni_talker_call(env, false, [&] { work(); return true; });
}

bool check_talker_status(JNIEnv* env, int status) {
    if (status == 0) return true;
    throw_talker_error(env, lami_talker_last_error());
    return false;
}

bool read_talker_array(JNIEnv* env, jfloatArray source, float* output, jsize size) {
    if (!source || env->GetArrayLength(source) != size) {
        throw_talker_error(env, "Unexpected native Talker input array length");
        return false;
    }
    env->GetFloatArrayRegion(source, 0, size, output);
    return !env->ExceptionCheck();
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenAdaptiveTalker_openNative(
        JNIEnv* env, jobject, jbyteArray path, jint threads, jint cache_mode) {
    try {
        if (!path || env->GetArrayLength(path) == 0 || env->GetArrayLength(path) > 32768) {
            throw_talker_error(env, "Invalid native Talker model path");
            return 0;
        }
        std::string value(env->GetArrayLength(path), '\0');
        env->GetByteArrayRegion(path, 0, value.size(), reinterpret_cast<jbyte*>(value.data()));
        if (env->ExceptionCheck()) return 0;
        if (value.find('\0') != std::string::npos) {
            throw_talker_error(env, "Native Talker model path contains a NUL byte");
            return 0;
        }
        void* handle = lami_talker_open(value.c_str(), threads, cache_mode);
        if (!handle) {
            throw_talker_error(env, lami_talker_last_error());
            return 0;
        }
        return static_cast<jlong>(reinterpret_cast<uintptr_t>(handle));
    } catch (const std::exception& error) {
        throw_talker_error(env, error.what());
        return 0;
    } catch (...) {
        throw_talker_error(env, "Unknown native Talker open failure");
        return 0;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenAdaptiveTalker_capacityNative(
        JNIEnv* env, jobject, jlong handle) {
    return jni_talker_call(env, jint(-1), [&] {
        int capacity = lami_talker_capacity(talker_handle(handle));
        if (capacity < 0) throw_talker_error(env, lami_talker_last_error());
        return jint(capacity);
    });
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenAdaptiveTalker_stepNative(
        JNIEnv* env, jobject, jlong handle, jfloatArray input,
        jfloatArray cosine, jfloatArray sine, jint position) {
    return jni_talker_call(env, jfloatArray(nullptr), [&]() -> jfloatArray {
    // No Java array is pinned across graph execution.
    std::array<float, 1024> hidden{}, output{};
    std::array<float, 128> rotary_cos{}, rotary_sin{};
    if (!read_talker_array(env, input, hidden.data(), hidden.size()) ||
        !read_talker_array(env, cosine, rotary_cos.data(), rotary_cos.size()) ||
        !read_talker_array(env, sine, rotary_sin.data(), rotary_sin.size())) return nullptr;
    if (!check_talker_status(env, lami_talker_step(talker_handle(handle),
            hidden.data(), rotary_cos.data(), rotary_sin.data(), position, output.data()))) return nullptr;
    jfloatArray result = env->NewFloatArray(output.size());
    if (result) env->SetFloatArrayRegion(result, 0, output.size(), output.data());
    return result;
    });
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenAdaptiveTalker_resetNative(
        JNIEnv* env, jobject, jlong handle) {
    jni_talker_void(env, [&] { check_talker_status(env, lami_talker_reset(talker_handle(handle))); });
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenAdaptiveTalker_savePrefixNative(
        JNIEnv* env, jobject, jlong handle, jint length) {
    jni_talker_void(env, [&] { check_talker_status(env, lami_talker_save_prefix(talker_handle(handle), length)); });
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenAdaptiveTalker_restorePrefixNative(
        JNIEnv* env, jobject, jlong handle) {
    jni_talker_void(env, [&] { check_talker_status(env, lami_talker_restore_prefix(talker_handle(handle))); });
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenAdaptiveTalker_growFromNative(
        JNIEnv* env, jobject, jlong destination, jlong source) {
    jni_talker_void(env, [&] { check_talker_status(env, lami_talker_grow_from(talker_handle(destination), talker_handle(source))); });
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenAdaptiveTalker_closeNative(
        JNIEnv* env, jobject, jlong handle) {
    jni_talker_void(env, [&] { check_talker_status(env, lami_talker_close(talker_handle(handle))); });
}
