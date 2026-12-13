#include <android/asset_manager_jni.h>
#include <dlfcn.h>
#include <jni.h>
#include <memory>
#include <stdexcept>
#include <string>

#define ORT_API_MANUAL_INIT
#include "ort27/onnxruntime_cxx_api.h"
#include "lami_smart_turn_features.h"

namespace {

void InitializeOrt() {
  static const bool initialized = [] {
    void* library = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_LOCAL);
    if (!library) throw std::runtime_error("Packaged ONNX Runtime unavailable");
    using GetApiBase = const OrtApiBase*(ORT_API_CALL*)();
    auto get = reinterpret_cast<GetApiBase>(dlsym(library, "OrtGetApiBase"));
    const OrtApi* api = get ? get()->GetApi(ORT_API_VERSION) : nullptr;
    if (!api) {
      dlclose(library);
      throw std::runtime_error("Smart Turn ONNX Runtime API unavailable");
    }
    Ort::InitApi(api);
    return true;
  }();
  (void)initialized;
}

template <class T, class F> T Call(JNIEnv* env, T failure, F work) {
  try {
    return work();
  } catch (const std::exception& error) {
    if (!env->ExceptionCheck())
      env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
    return failure;
  }
}

struct Session {
  Ort::Env env{ORT_LOGGING_LEVEL_WARNING, "LamiSmartTurn"};
  Ort::Session model{nullptr};
  lami_smart_turn::WhisperFeatures features;

  explicit Session(AAssetManager* manager) {
    if (!manager) throw std::runtime_error("Asset manager unavailable");
    std::unique_ptr<AAsset, decltype(&AAsset_close)> asset(
        AAssetManager_open(manager, "smart_turn/smart-turn-v3.2-cpu.onnx", AASSET_MODE_BUFFER),
        AAsset_close);
    if (!asset) throw std::runtime_error("Smart Turn model missing");
    const auto size = AAsset_getLength64(asset.get());
    const void* buffer = AAsset_getBuffer(asset.get());
    if (!buffer || size != 8679182) throw std::runtime_error("Invalid Smart Turn asset");
    Ort::SessionOptions options;
    options.SetIntraOpNumThreads(1);
    options.SetInterOpNumThreads(1);
    options.DisableCpuMemArena();
    options.DisableMemPattern();
    model = Ort::Session(env, buffer, static_cast<size_t>(size), options);
    if (model.GetInputNames() != std::vector<std::string>{"input_features"} ||
        model.GetOutputNames() != std::vector<std::string>{"logits"})
      throw std::runtime_error("Unexpected Smart Turn graph signature");
  }

  float Predict(const int16_t* samples, int count) {
    using namespace lami_smart_turn;
    auto mel = features.Compute(samples, count);
    const std::array<int64_t, 3> shape{1, kMelBands, kFrames};
    auto memory = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
    auto tensor = Ort::Value::CreateTensor<float>(memory, mel.data(), mel.size(), shape.data(), shape.size());
    const char* inputs[]{"input_features"};
    const char* outputs[]{"logits"};
    auto result = model.Run(Ort::RunOptions{nullptr}, inputs, &tensor, 1, outputs, 1);
    const auto info = result[0].GetTensorTypeAndShapeInfo();
    if (info.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT || info.GetElementCount() != 1)
      throw std::runtime_error("Unexpected Smart Turn result");
    const float probability = result[0].GetTensorData<float>()[0];
    if (!std::isfinite(probability) || probability < 0 || probability > 1)
      throw std::runtime_error("Invalid Smart Turn probability");
    return probability;
  }
};

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_ninbyo02_lami_ui_screens_home_LiveSmartTurnModel_nativeOpen(
    JNIEnv* env, jobject, jobject assets) {
  return Call<jlong>(env, 0, [&] {
    InitializeOrt();
    return reinterpret_cast<jlong>(new Session(AAssetManager_fromJava(env, assets)));
  });
}

extern "C" JNIEXPORT jfloat JNICALL
Java_io_github_ninbyo02_lami_ui_screens_home_LiveSmartTurnModel_nativePredict(
    JNIEnv* env, jobject, jlong handle, jbyteArray pcm) {
  return Call<jfloat>(env, -1.0f, [&] {
    if (!handle || !pcm) throw std::runtime_error("Smart Turn session closed");
    const int bytes = env->GetArrayLength(pcm);
    if (bytes < 2 || bytes % 2 != 0 || bytes > 2 * lami_smart_turn::kSamples)
      throw std::runtime_error("Invalid Smart Turn PCM length");
    // Both Android ABIs built by LAMI use little-endian PCM16.
    std::vector<int16_t> samples(bytes / 2);
    env->GetByteArrayRegion(pcm, 0, bytes, reinterpret_cast<jbyte*>(samples.data()));
    if (env->ExceptionCheck()) throw std::runtime_error("Unable to read turn audio");
    return reinterpret_cast<Session*>(handle)->Predict(samples.data(), samples.size());
  });
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_ui_screens_home_LiveSmartTurnModel_nativeClose(
    JNIEnv*, jobject, jlong handle) {
  delete reinterpret_cast<Session*>(handle);
}
