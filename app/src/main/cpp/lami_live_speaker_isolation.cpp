#include <android/asset_manager_jni.h>
#include <dlfcn.h>
#include <jni.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <memory>
#include <stdexcept>
#include <string>
#include <utility>
#include <vector>

#define ORT_API_MANUAL_INIT
#include "ort27/onnxruntime_cxx_api.h"

namespace {

constexpr int kEnrollmentSamples = 48000;
constexpr int kMaxInputSamples = 51200;
constexpr int kWindow = 512;
constexpr int kHop = 128;
constexpr int kPad = kWindow / 2;
constexpr int kFramesPerRun = 100;
constexpr float kOutputGain = -0.5f;
constexpr std::array<int64_t, 2> kSpectrum{257, 376};
constexpr std::array<int64_t, 4> kKeys{32, 2, 64, 298};
constexpr std::array<int64_t, 4> kValues{32, 2, 298, 64};
constexpr std::array<int64_t, 3> kState{6, 32, 256};

void InitializeOrt() {
  static const bool initialized = [] {
    void* library = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_LOCAL);
    if (!library) throw std::runtime_error("Packaged ONNX Runtime unavailable");
    using GetApiBase = const OrtApiBase*(ORT_API_CALL*)();
    auto get = reinterpret_cast<GetApiBase>(dlsym(library, "OrtGetApiBase"));
    const OrtApi* api = get ? get()->GetApi(ORT_API_VERSION) : nullptr;
    if (!api) {
      dlclose(library);
      throw std::runtime_error("Speaker isolation ONNX Runtime API unavailable");
    }
    Ort::InitApi(api);
    return true;
  }();
  (void)initialized;
}

template <class T, class F>
T Call(JNIEnv* env, T failure, F work) {
  try {
    return work();
  } catch (const std::exception& error) {
    if (!env->ExceptionCheck()) {
      env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
    }
    return failure;
  }
}

std::vector<float> ReadAudio(JNIEnv* env, jfloatArray audio) {
  if (!audio) throw std::runtime_error("Missing speaker audio");
  const int size = env->GetArrayLength(audio);
  if (size <= kPad || size > kMaxInputSamples) throw std::runtime_error("Invalid speaker audio length");
  std::vector<float> samples(size);
  env->GetFloatArrayRegion(audio, 0, size, samples.data());
  if (env->ExceptionCheck()) throw std::runtime_error("Unable to read speaker audio");
  return samples;
}

template <size_t N>
void CheckTensor(const Ort::Value& tensor, const std::array<int64_t, N>& shape) {
  const auto info = tensor.GetTensorTypeAndShapeInfo();
  const auto actual = info.GetShape();
  if (info.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT ||
      !std::equal(actual.begin(), actual.end(), shape.begin(), shape.end())) {
    throw std::runtime_error("Unexpected speaker isolation tensor");
  }
}

class Isolation {
 public:
  explicit Isolation(AAssetManager* assets) {
    if (!assets) throw std::runtime_error("Asset manager unavailable");
    Ort::SessionOptions options;
    options.SetIntraOpNumThreads(2);
    options.SetInterOpNumThreads(1);
    options.AddConfigEntry("session.intra_op.allow_spinning", "0");
    options.DisableCpuMemArena();
    options.DisableMemPattern();
    enroll_ = Open(assets, "live_speaker/voxlock_enroll.onnx", 21024406, options);
    chunk_ = Open(assets, "live_speaker/voxlock_chunk_int8.onnx", 56561266, options);
    for (int i = 0; i < kWindow; ++i) {
      const float window = 0.5f - 0.5f * std::cos(6.283185307179586 * i / kWindow);
      window_power_[i] = window * window;
    }
  }

  ~Isolation() { Clear(); }

  void Clear() {
    for (auto& tensor : profile_) {
      std::fill_n(tensor.GetTensorMutableData<float>(), tensor.GetTensorTypeAndShapeInfo().GetElementCount(), 0.0f);
    }
    profile_.clear();
  }

  void Enroll(const std::vector<float>& audio) {
    Clear();
    std::vector<float> fitted(kEnrollmentSamples);
    const int length = static_cast<int>(audio.size());
    const int period = 2 * (length - 1);
    // Fill the fixed enrollment input from the current call, reflecting short samples.
    for (int i = 0; i < kEnrollmentSamples; ++i) {
      const int phase = i % period;
      fitted[i] = audio[std::min(phase, period - phase)];
    }
    const auto input = Tensor(fitted.data(), fitted.size(), std::array<int64_t, 2>{1, kEnrollmentSamples});
    const char* names[]{"enroll"};
    const char* outputs[]{"enroll_n", "k", "v"};
    auto profile = enroll_.Run(Ort::RunOptions{nullptr}, names, &input, 1, outputs, 3);
    std::fill(fitted.begin(), fitted.end(), 0.0f);
    CheckTensor(profile[0], kSpectrum);
    CheckTensor(profile[1], kKeys);
    CheckTensor(profile[2], kValues);
    profile_ = std::move(profile);
  }

  std::vector<float> Isolate(const std::vector<float>& audio) {
    if (profile_.empty()) throw std::runtime_error("Speaker isolation reference unavailable");
    const int length = static_cast<int>(audio.size());
    std::vector<float> padded(length + 2 * kPad);
    std::copy(audio.begin(), audio.end(), padded.begin() + kPad);
    for (int i = 0; i < kPad; ++i) {
      padded[kPad - 1 - i] = audio[i + 1];
      padded[kPad + length + i] = audio[length - 2 - i];
    }
    std::vector<float> output(padded.size()), power(padded.size());
    std::vector<float> h(kState[0] * kState[1] * kState[2]), c(h.size());
    const int total_frames = 1 + length / kHop;
    for (int first = 0; first < total_frames; first += kFramesPerRun) {
      const int frames = std::min(kFramesPerRun, total_frames - first);
      const int start = first * kHop;
      const int span = kWindow + (frames - 1) * kHop;
      const std::array<Ort::Value, 6> inputs{
          Tensor(padded.data() + start, span, std::array<int64_t, 2>{1, span}),
          ReferenceTensor(0, kSpectrum), ReferenceTensor(1, kKeys), ReferenceTensor(2, kValues),
          Tensor(h.data(), h.size(), kState), Tensor(c.data(), c.size(), kState),
      };
      const char* names[]{"wav", "enroll_n", "k", "v", "h", "c"};
      const char* outputs[]{"frames", "h_out", "c_out"};
      const auto result = chunk_.Run(Ort::RunOptions{nullptr}, names, inputs.data(), inputs.size(), outputs, 3);
      CheckTensor(result[0], std::array<int64_t, 3>{1, frames, kWindow});
      CheckTensor(result[1], kState);
      CheckTensor(result[2], kState);
      std::copy_n(result[1].GetTensorData<float>(), h.size(), h.begin());
      std::copy_n(result[2].GetTensorData<float>(), c.size(), c.begin());
      const auto* windows = result[0].GetTensorData<float>();
      // VoxLock returns Hann-windowed frames. Sum overlapping frames and undo the window power.
      for (int frame = 0; frame < frames; ++frame) {
        const int at = start + frame * kHop;
        for (int i = 0; i < kWindow; ++i) {
          output[at + i] += windows[frame * kWindow + i];
          power[at + i] += window_power_[i];
        }
      }
    }
    for (int i = 0; i < length; ++i) {
      output[i] = kOutputGain * output[i + kPad] / std::max(power[i + kPad], 1e-11f);
    }
    output.resize(length);
    std::fill(padded.begin(), padded.end(), 0.0f);
    return output;
  }

 private:
  Ort::Session Open(AAssetManager* assets, const char* path, int size, const Ort::SessionOptions& options) {
    std::unique_ptr<AAsset, decltype(&AAsset_close)> asset(
        AAssetManager_open(assets, path, AASSET_MODE_BUFFER), AAsset_close);
    if (!asset || AAsset_getLength64(asset.get()) != size) throw std::runtime_error("Invalid speaker isolation asset");
    const void* buffer = AAsset_getBuffer(asset.get());
    if (!buffer) throw std::runtime_error("Unable to open speaker isolation asset");
    return Ort::Session(env_, buffer, size, options);
  }

  template <size_t N>
  Ort::Value Tensor(float* data, size_t count, const std::array<int64_t, N>& shape) {
    return Ort::Value::CreateTensor<float>(memory_, data, count, shape.data(), shape.size());
  }

  template <size_t N>
  Ort::Value ReferenceTensor(int index, const std::array<int64_t, N>& shape) {
    auto& tensor = profile_[index];
    return Tensor(tensor.GetTensorMutableData<float>(), tensor.GetTensorTypeAndShapeInfo().GetElementCount(), shape);
  }

  Ort::Env env_{ORT_LOGGING_LEVEL_WARNING, "LamiLiveSpeakerIsolation"};
  Ort::MemoryInfo memory_{Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault)};
  Ort::Session enroll_{nullptr};
  Ort::Session chunk_{nullptr};
  std::array<float, kWindow> window_power_{};
  std::vector<Ort::Value> profile_;
};

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_ninbyo02_lami_ui_screens_home_LiveSpeakerIsolation_nativeOpen(
    JNIEnv* env, jobject, jobject assets) {
  return Call<jlong>(env, 0, [&] {
    InitializeOrt();
    return reinterpret_cast<jlong>(new Isolation(AAssetManager_fromJava(env, assets)));
  });
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_ui_screens_home_LiveSpeakerIsolation_nativeEnroll(
    JNIEnv* env, jobject, jlong handle, jfloatArray audio) {
  Call<bool>(env, false, [&] {
    auto* engine = reinterpret_cast<Isolation*>(handle);
    if (!audio) {
      engine->Clear();
    } else {
      auto samples = ReadAudio(env, audio);
      engine->Enroll(samples);
      std::fill(samples.begin(), samples.end(), 0.0f);
    }
    return true;
  });
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_io_github_ninbyo02_lami_ui_screens_home_LiveSpeakerIsolation_nativeIsolate(
    JNIEnv* env, jobject, jlong handle, jfloatArray audio) {
  return Call<jfloatArray>(env, nullptr, [&] {
    auto samples = ReadAudio(env, audio);
    auto isolated = reinterpret_cast<Isolation*>(handle)->Isolate(samples);
    jfloatArray result = env->NewFloatArray(isolated.size());
    if (result) env->SetFloatArrayRegion(result, 0, isolated.size(), isolated.data());
    std::fill(samples.begin(), samples.end(), 0.0f);
    std::fill(isolated.begin(), isolated.end(), 0.0f);
    return result;
  });
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_ui_screens_home_LiveSpeakerIsolation_nativeClose(
    JNIEnv*, jobject, jlong handle) {
  delete reinterpret_cast<Isolation*>(handle);
}
