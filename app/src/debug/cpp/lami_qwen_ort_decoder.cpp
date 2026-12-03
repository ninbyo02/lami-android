#include <jni.h>

#include "lami_qwen_ort_runtime.h"

namespace {
using lami_qwen_ort::Decoder;

std::string ReadString(JNIEnv* env, jbyteArray bytes) {
  if (bytes == nullptr) return {};
  std::string value(env->GetArrayLength(bytes), '\0');
  env->GetByteArrayRegion(bytes, 0, value.size(), reinterpret_cast<jbyte*>(value.data()));
  if (env->ExceptionCheck() || value.find('\0') != std::string::npos) {
    throw std::runtime_error("Invalid Qwen decoder path");
  }
  return value;
}

Decoder& Handle(jlong handle) {
  if (handle == 0) throw std::runtime_error("Qwen decoder is closed");
  return *reinterpret_cast<Decoder*>(handle);
}

template <typename T, typename Work>
T Call(JNIEnv* env, T failure, Work work) {
  try {
    return work();
  } catch (const std::exception& error) {
    if (!env->ExceptionCheck()) {
      env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
    }
    return failure;
  }
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenOrtDecoder_openNative(
    JNIEnv* env, jobject, jbyteArray model, jint threads, jbyteArray backend,
    jbyteArray runtime_library, jbyteArray backend_library, jbyteArray profile_prefix) {
  return Call<jlong>(env, 0, [&] {
    return reinterpret_cast<jlong>(new Decoder(ReadString(env, model), threads, ReadString(env, backend),
        ReadString(env, runtime_library), ReadString(env, backend_library), ReadString(env, profile_prefix)));
  });
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenOrtDecoder_frameCapacityNative(JNIEnv* env, jobject, jlong handle) {
  return Call<jint>(env, 0, [&] { return Handle(handle).FrameCapacity(); });
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenOrtDecoder_hardwareEvidenceNative(JNIEnv* env, jobject, jlong handle) {
  return Call<jstring>(env, nullptr, [&] { return env->NewStringUTF(Handle(handle).Evidence().c_str()); });
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenOrtDecoder_endProfilingNative(JNIEnv* env, jobject, jlong handle) {
  return Call<jstring>(env, nullptr, [&] { return env->NewStringUTF(Handle(handle).EndProfiling().c_str()); });
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenOrtDecoder_runNative(
    JNIEnv* env, jobject, jlong handle, jlongArray codes) {
  return Call<jfloatArray>(env, nullptr, [&]() -> jfloatArray {
    const jsize size = env->GetArrayLength(codes);
    if (size > lami_qwen_ort::kBooks * lami_qwen_ort::kMaximumFrames) {
      throw std::runtime_error("Qwen decoder input exceeds its frame limit");
    }
    std::vector<jlong> java_codes(size);
    env->GetLongArrayRegion(codes, 0, size, java_codes.data());
    if (env->ExceptionCheck()) return nullptr;
    const auto pcm = Handle(handle).Decode({java_codes.begin(), java_codes.end()});
    auto output = env->NewFloatArray(pcm.size());
    if (output != nullptr) env->SetFloatArrayRegion(output, 0, pcm.size(), pcm.data());
    return output;
  });
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenOrtDecoder_closeNative(JNIEnv*, jobject, jlong handle) {
  delete reinterpret_cast<Decoder*>(handle);
}
