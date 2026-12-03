#include <dlfcn.h>
#include <jni.h>
#include <cmath>
#include <cstring>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>
#define ORT_API_MANUAL_INIT
#include "ort27/onnxruntime_cxx_api.h"

namespace {
void InitializeOrt() {
  static const bool initialized = [] {
    void* library = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_LOCAL);
    if (!library) throw std::runtime_error("Packaged ONNX Runtime unavailable");
    using GetApiBase = const OrtApiBase*(ORT_API_CALL*)();
    auto get = reinterpret_cast<GetApiBase>(dlsym(library, "OrtGetApiBase"));
    if (!get || std::strcmp(get()->GetVersionString(), "1.27.1") != 0)
      throw std::runtime_error("Phoneme verification requires packaged ONNX Runtime 1.27.1");
    const OrtApi* api = get()->GetApi(ORT_API_VERSION);
    if (!api) throw std::runtime_error("ONNX Runtime API 27 unavailable");
    Ort::InitApi(api);
    return true;
  }();
  (void)initialized;
}
template <class T, class F> T Call(JNIEnv* env, T failure, F work) {
  try { return work(); } catch (const std::exception& e) {
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), e.what());
    return failure;
  }
}
struct Session {
  Ort::Env env{ORT_LOGGING_LEVEL_WARNING, "LamiSpeechPhonemes"};
  Ort::Session model{nullptr};
  explicit Session(const std::string& path) {
    Ort::SessionOptions options;
    options.SetIntraOpNumThreads(1); options.SetInterOpNumThreads(1);
    options.DisableCpuMemArena(); options.DisableMemPattern();
    model = Ort::Session(env, path.c_str(), options);
    if (model.GetInputNames() != std::vector<std::string>{"input_values"} ||
        model.GetOutputNames() != std::vector<std::string>{"logits"})
      throw std::runtime_error("Unexpected phoneme graph signature");
  }
};
}
extern "C" JNIEXPORT jlong JNICALL
Java_io_github_ninbyo02_lami_tts_SpeechQualityPhonemeRecognizer_nativeOpen(JNIEnv* env, jobject, jbyteArray input) {
  return Call<jlong>(env, 0, [&] {
    InitializeOrt();
    const int length = env->GetArrayLength(input);
    if (length < 1 || length > 4096) throw std::runtime_error("Invalid phoneme model path");
    std::string path(length, '\0'); env->GetByteArrayRegion(input, 0, length, reinterpret_cast<jbyte*>(path.data()));
    if (env->ExceptionCheck() || path.find('\0') != std::string::npos) throw std::runtime_error("Invalid phoneme model path");
    return reinterpret_cast<jlong>(new Session(path));
  });
}
extern "C" JNIEXPORT jfloatArray JNICALL
Java_io_github_ninbyo02_lami_tts_SpeechQualityPhonemeRecognizer_nativeRecognize(JNIEnv* env, jobject, jlong handle, jfloatArray input) {
  return Call<jfloatArray>(env, nullptr, [&] {
    if (!handle) throw std::runtime_error("Phoneme session closed");
    const int length = env->GetArrayLength(input);
    if (length < 1600 || length > 16000 * 17) throw std::runtime_error("Phoneme audio exceeds analysis bounds");
    std::vector<float> pcm(length); env->GetFloatArrayRegion(input, 0, length, pcm.data());
    if (env->ExceptionCheck()) throw std::runtime_error("Unable to read phoneme audio");
    for (float x : pcm) if (!std::isfinite(x)) throw std::runtime_error("Nonfinite phoneme input");
    auto memory = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
    const std::vector<int64_t> shape{1, length};
    auto tensor = Ort::Value::CreateTensor<float>(memory, pcm.data(), pcm.size(), shape.data(), shape.size());
    const char* inputs[]{"input_values"}; const char* outputs[]{"logits"};
    auto result = reinterpret_cast<Session*>(handle)->model.Run(Ort::RunOptions{nullptr}, inputs, &tensor, 1, outputs, 1);
    auto info = result[0].GetTensorTypeAndShapeInfo(); const auto dims = info.GetShape();
    if (info.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT || dims.size() != 3 || dims[0] != 1 ||
        dims[1] < 1 || dims[1] > 850 || dims[2] != 48) throw std::runtime_error("Unexpected phoneme output");
    const auto count = info.GetElementCount();
    jfloatArray output = env->NewFloatArray(static_cast<jsize>(count));
    if (output) env->SetFloatArrayRegion(output, 0, static_cast<jsize>(count), result[0].GetTensorData<float>());
    return output;
  });
}
extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_SpeechQualityPhonemeRecognizer_nativeClose(JNIEnv*, jobject, jlong handle) {
  delete reinterpret_cast<Session*>(handle);
}
