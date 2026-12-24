#include "lami_litert_gpu.h"

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl31.h>
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <string_view>

namespace {

using lami_litert::Api;
using lami_litert::Check;
using lami_litert::Handle;
using Owned = std::unique_ptr<void, void (*)(Handle)>;

constexpr int kCpu = 1, kGpu = 2;
constexpr int kFloat32 = 1, kInt32 = 2;
constexpr int kSamples = 160000, kMelFrames = 1000, kChannels = 128;
constexpr int kEncoderFrames = 125, kWidth = 640, kBlank = 3072, kDurations = 5;
constexpr int kLogits = kBlank + 1 + kDurations;
constexpr std::array<size_t, 4> kPredictorStateSizes{20480, 3840, 20480, 3840};

class EglContext {
 public:
  EglContext() {
    display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    const EGLint format[] = {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE,
                             EGL_OPENGL_ES3_BIT_KHR, EGL_RED_SIZE, 8, EGL_GREEN_SIZE,
                             8, EGL_BLUE_SIZE, 8, EGL_NONE};
    EGLConfig config{};
    EGLint count = 0;
    initialized_ = eglInitialize(display_, nullptr, nullptr) == EGL_TRUE;
    if (initialized_ && eglBindAPI(EGL_OPENGL_ES_API) &&
        eglChooseConfig(display_, format, &config, 1, &count) && count == 1) {
      const EGLint surface[] = {EGL_WIDTH, 8, EGL_HEIGHT, 8, EGL_NONE};
      const EGLint version[] = {EGL_CONTEXT_MAJOR_VERSION_KHR, 3, EGL_CONTEXT_MINOR_VERSION_KHR, 1, EGL_NONE};
      surface_ = eglCreatePbufferSurface(display_, config, surface);
      context_ = eglCreateContext(display_, config, EGL_NO_CONTEXT, version);
      if (surface_ != EGL_NO_SURFACE && context_ != EGL_NO_CONTEXT &&
          eglMakeCurrent(display_, surface_, surface_, context_)) return;
    }
    Close();
    throw std::runtime_error("Haas could not open OpenGL ES 3.1");
  }

  ~EglContext() { Close(); }
  intptr_t Display() const { return reinterpret_cast<intptr_t>(display_); }
  intptr_t Context() const { return reinterpret_cast<intptr_t>(context_); }

 private:
  void Close() {
    if (display_ == EGL_NO_DISPLAY) return;
    if (eglGetCurrentContext() == context_ && context_ != EGL_NO_CONTEXT) {
      eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    }
    if (context_ != EGL_NO_CONTEXT) eglDestroyContext(display_, context_);
    if (surface_ != EGL_NO_SURFACE) eglDestroySurface(display_, surface_);
    if (initialized_) eglTerminate(display_);
    display_ = EGL_NO_DISPLAY;
  }

  EGLDisplay display_ = EGL_NO_DISPLAY;
  EGLSurface surface_ = EGL_NO_SURFACE;
  EGLContext context_ = EGL_NO_CONTEXT;
  bool initialized_ = false;
};

Handle OpenEnvironment(Api& api, const std::string& directory, const EglContext* egl, bool cpu_encoder) {
  const lami_litert::EnvironmentOption options[] = {
      {22, {8, {.string = directory.c_str()}}},
      {24, {2, {.integer = cpu_encoder ? kCpu : (kGpu | kCpu)}}},
      {6, {2, {.integer = egl ? egl->Display() : 0}}},
      {7, {2, {.integer = egl ? egl->Context() : 0}}},
  };
  Handle environment = nullptr;
  Check(api.CreateEnvironment(egl ? 4 : 2, options, &environment), "Haas environment");
  return environment;
}

void AddToml(Api& api, Handle options, const char* name, const char* text) {
  std::unique_ptr<char, decltype(&free)> payload(strdup(text), free);
  if (!payload) throw std::bad_alloc();
  Handle opaque = nullptr;
  Check(api.CreateOpaqueOptions(name, payload.get(), free, &opaque), "Haas option payload");
  payload.release();
  Owned owned(opaque, api.DestroyOpaqueOptions);
  Check(api.AddOpaqueOptions(options, opaque), "Haas option attach");
  owned.release();
}

class Graph {
 public:
  Graph(Api& api, Handle environment, const std::string& path, int accelerator, bool open_gl = false)
      : source_(nullptr, api.DestroyModel), compiled_(nullptr, api.DestroyCompiledModel) {
    Handle source = nullptr;
    Check(api.CreateModelFromFile(environment, path.c_str(), &source), "Haas model file");
    source_.reset(source);
    Handle options = nullptr;
    Check(api.CreateOptions(&options), "Haas options");
    options_ = Owned(options, api.DestroyOptions);
    Check(api.SetOptionsHardwareAccelerators(options, accelerator), "Haas accelerator selection");
    if (accelerator == kGpu) {
      // The pinned emulator runtime uses OpenGL. The arm64 runtime uses its
      // OpenCL delegate with FP16 (precision enum 1), as on the NX733J.
      AddToml(api, options, "gpu_options", open_gl ? "backend = 3\nprecision = 2\n" : "precision = 1\n");
    } else {
      AddToml(api, options, "xnnpack", "num_threads = 4\n");
    }
    Handle compiled = nullptr;
    Check(api.CreateCompiledModel(environment, source, options, &compiled), "Haas compile");
    compiled_.reset(compiled);
    if (accelerator == kGpu) {
      bool fully = false;
      Check(api.CompiledModelIsNonCpuFullyAccelerated(compiled, &fully), "Haas GPU delegation");
      if (!fully) throw std::runtime_error("Haas encoder did not fully delegate to GPU");
    }
  }

  Handle Source() const { return source_.get(); }
  Handle Compiled() const { return compiled_.get(); }

 private:
  Owned source_;
  Owned options_{nullptr, nullptr};
  Owned compiled_;
};

struct Field {
  const char* name;
  size_t count;
  int type = kFloat32;
};

class Signature {
 public:
  Signature(Api& api, Handle environment, const Graph& graph, size_t index, const char* key,
            std::initializer_list<Field> inputs, std::initializer_list<Field> outputs)
      : api_(api), graph_(graph.Compiled()), index_(index) {
    Handle signature = nullptr;
    Check(api.GetModelSignature(graph.Source(), index, &signature), "Haas signature");
    const auto get_key = api.Symbol<int (*)(Handle, const char**)>("LiteRtGetSignatureKey");
    const char* actual_key = nullptr;
    Check(get_key(signature, &actual_key), "Haas signature key");
    if (!actual_key || std::string_view(actual_key) != key) throw std::runtime_error("Haas signature key mismatch");
    Bind(environment, signature, true, inputs, inputs_, input_handles_);
    Bind(environment, signature, false, outputs, outputs_, output_handles_);
  }

  template <typename T>
  void Write(size_t index, const T* data, size_t count) {
    const auto& buffer = inputs_.at(index);
    const auto bytes = count * sizeof(T);
    if (bytes != buffer.bytes) throw std::runtime_error("Haas input buffer length");
    void* map = nullptr;
    Check(api_.LockTensorBuffer(buffer.handle.get(), &map, 1), "Haas input lock");
    std::memcpy(map, data, bytes);
    Check(api_.UnlockTensorBuffer(buffer.handle.get()), "Haas input unlock");
  }

  void Read(size_t index, float* data, size_t count) {
    const auto& buffer = outputs_.at(index);
    const auto bytes = count * sizeof(float);
    if (bytes != buffer.bytes) throw std::runtime_error("Haas output buffer length");
    void* map = nullptr;
    Check(api_.LockTensorBuffer(buffer.handle.get(), &map, 0), "Haas output lock");
    std::memcpy(data, map, bytes);
    Check(api_.UnlockTensorBuffer(buffer.handle.get()), "Haas output unlock");
  }

  void Run() {
    Check(api_.RunCompiledModel(graph_, index_, input_handles_.size(), input_handles_.data(),
                                output_handles_.size(), output_handles_.data()), "Haas inference");
  }

 private:
  struct Buffer { Owned handle; size_t bytes; };

  void Bind(Handle environment, Handle signature, bool input, std::initializer_list<Field> fields,
            std::vector<Buffer>& buffers, std::vector<Handle>& handles) {
    size_t count = 0;
    Check((input ? api_.GetNumSignatureInputs : api_.GetNumSignatureOutputs)(signature, &count), "Haas buffer count");
    if (count != fields.size()) throw std::runtime_error("Haas signature buffer count mismatch");
    const auto get_name = input ? api_.GetSignatureInputName
        : api_.Symbol<int (*)(Handle, size_t, const char**)>("LiteRtGetSignatureOutputName");
    size_t binding = 0;
    for (const Field& field : fields) {
      const char* name = nullptr;
      Check(get_name(signature, binding, &name), "Haas tensor name");
      if (!name || std::string_view(name) != field.name) throw std::runtime_error("Haas tensor binding mismatch");
      Handle tensor = nullptr;
      Handle requirements = nullptr;
      Check((input ? api_.GetSignatureInputTensorByIndex : api_.GetSignatureOutputTensorByIndex)
            (signature, binding, &tensor), "Haas tensor");
      Check((input ? api_.GetCompiledModelInputBufferRequirements : api_.GetCompiledModelOutputBufferRequirements)
            (graph_, index_, binding, &requirements), "Haas buffer requirements");
      lami_litert::TensorType shape{};
      Check(api_.GetRankedTensorType(tensor, &shape), "Haas tensor type");
      size_t elements = 1;
      if (shape.element_type != field.type || shape.layout.rank > 8) throw std::runtime_error("Haas tensor type mismatch");
      for (size_t axis = 0; axis < shape.layout.rank; ++axis) {
        const auto dimension = shape.layout.dimensions[axis];
        if (dimension <= 0 || elements > field.count / size_t(dimension)) throw std::runtime_error("Haas tensor dimension");
        elements *= dimension;
      }
      if (elements != field.count) throw std::runtime_error("Haas tensor element count mismatch");
      Handle buffer = nullptr;
      Check(api_.CreateManagedTensorBufferFromRequirements(environment, &shape, requirements, &buffer), "Haas buffer");
      Owned owned(buffer, api_.DestroyTensorBuffer);
      size_t bytes = 0;
      Check(api_.GetTensorBufferPackedSize(buffer, &bytes), "Haas buffer bytes");
      if (bytes != field.count * sizeof(float)) throw std::runtime_error("Haas tensor buffer size mismatch");
      buffers.push_back({std::move(owned), bytes});
      handles.push_back(buffer);
      ++binding;
    }
  }

  Api& api_;
  Handle graph_;
  size_t index_;
  std::vector<Buffer> inputs_, outputs_;
  std::vector<Handle> input_handles_, output_handles_;
};

class Haas {
 public:
  explicit Haas(const std::string& root, bool open_gl, bool cpu_encoder)
      : api_(root + "/runtime", !cpu_encoder), egl_(open_gl && !cpu_encoder ? std::make_unique<EglContext>() : nullptr),
        env_(OpenEnvironment(api_, root + "/runtime", egl_.get(), cpu_encoder), api_.DestroyEnvironment),
        encoder_(api_, env_.get(), root + "/haas_ja_encoder_10s_f16.tflite", cpu_encoder ? kCpu : kGpu, open_gl),
        mel_(api_, env_.get(), root + "/haas_ja_mel_10s.tflite", kCpu),
        decoder_(api_, env_.get(), root + "/haas_ja_decoder_i8.tflite", kCpu),
        mel_sig_(api_, env_.get(), mel_, 0, "serving_default", {{"audio", kSamples}, {"n_valid", 1, kInt32}},
                 {{"features", kChannels * kMelFrames}, {"mel_mask", kMelFrames}, {"frame_mask", kEncoderFrames}}),
        enc_sig_(api_, env_.get(), encoder_, 0, "serving_default", {{"features", kChannels * kMelFrames}, {"mel_mask", kMelFrames}},
                 {{"enc", kEncoderFrames * kWidth}}),
        pred_sig_(api_, env_.get(), decoder_, 0, "predict",
                  {{"token", 1, kInt32}, {"kda0_rec", kPredictorStateSizes[0]}, {"kda0_conv", kPredictorStateSizes[1]},
                   {"kda1_rec", kPredictorStateSizes[2]}, {"kda1_conv", kPredictorStateSizes[3]}},
                  {{"dec_out", kWidth}, {"kda0_rec_out", kPredictorStateSizes[0]}, {"kda0_conv_out", kPredictorStateSizes[1]},
                   {"kda1_rec_out", kPredictorStateSizes[2]}, {"kda1_conv_out", kPredictorStateSizes[3]}}),
        joint_sig_(api_, env_.get(), decoder_, 1, "joint", {{"enc_frame", kWidth}, {"dec_out", kWidth}}, {{"logits", kLogits}}) {
    for (size_t i = 0; i < state_.size(); ++i) state_[i].resize(kPredictorStateSizes[i]);
    if (cpu_encoder) {
      __android_log_print(ANDROID_LOG_INFO, "LamiHaas", "encoder=cpu");
    } else if (egl_) {
      __android_log_print(ANDROID_LOG_INFO, "LamiHaas", "encoder=opengl fully_non_cpu=1 renderer=%s",
                          reinterpret_cast<const char*>(glGetString(GL_RENDERER)));
    } else {
      __android_log_print(ANDROID_LOG_INFO, "LamiHaas", "encoder=gpu fully_non_cpu=1 precision=fp16");
    }
  }

  std::vector<jint> Recognize(const jshort* pcm, int32_t count) {
    if (count < 320 || count > kSamples) throw std::runtime_error("Haas PCM window length");
    std::transform(pcm, pcm + count, audio_.begin(), [](jshort sample) { return sample / 32768.0f; });
    std::fill(audio_.begin() + count, audio_.end(), 0);
    mel_sig_.Write(0, audio_.data(), audio_.size());
    mel_sig_.Write(1, &count, 1);
    mel_sig_.Run();
    mel_sig_.Read(0, features_.data(), features_.size());
    mel_sig_.Read(1, mel_mask_.data(), mel_mask_.size());
    mel_sig_.Read(2, frame_mask_.data(), frame_mask_.size());

    enc_sig_.Write(0, features_.data(), features_.size());
    enc_sig_.Write(1, mel_mask_.data(), mel_mask_.size());
    enc_sig_.Run();
    enc_sig_.Read(0, encoded_.data(), encoded_.size());
    const auto frames = std::count_if(frame_mask_.begin(), frame_mask_.end(), [](float value) { return value > 0.5f; });
    for (auto& state : state_) std::fill(state.begin(), state.end(), 0.0f);
    Predict(kBlank);

    std::vector<jint> tokens;
    int labels_at_frame = 0;
    for (int frame = 0; frame < frames;) {
      joint_sig_.Write(0, encoded_.data() + frame * kWidth, kWidth);
      joint_sig_.Write(1, predicted_.data(), predicted_.size());
      joint_sig_.Run();
      joint_sig_.Read(0, logits_.data(), logits_.size());
      if (!std::all_of(logits_.begin(), logits_.end(), [](float value) { return std::isfinite(value); })) {
        throw std::runtime_error("Haas decoder returned nonfinite logits");
      }
      const auto durations = logits_.begin() + kBlank + 1;
      const int token = std::max_element(logits_.begin(), durations) - logits_.begin();
      int advance = std::max_element(durations, logits_.end()) - durations;
      if (token != kBlank) {
        Predict(token);
        tokens.push_back(token);
      }
      if (advance == 0 && (token == kBlank || ++labels_at_frame == 10)) advance = 1;
      if (advance > 0) labels_at_frame = 0;
      frame += advance;
    }
    return tokens;
  }

 private:
  void Predict(int32_t token) {
    pred_sig_.Write(0, &token, 1);
    for (size_t i = 0; i < state_.size(); ++i) pred_sig_.Write(i + 1, state_[i].data(), state_[i].size());
    pred_sig_.Run();
    pred_sig_.Read(0, predicted_.data(), predicted_.size());
    for (size_t i = 0; i < state_.size(); ++i) pred_sig_.Read(i + 1, state_[i].data(), state_[i].size());
  }

  Api api_;
  std::unique_ptr<EglContext> egl_;
  Owned env_;
  Graph encoder_, mel_, decoder_;
  Signature mel_sig_, enc_sig_, pred_sig_, joint_sig_;
  std::array<float, kSamples> audio_{};
  std::array<float, kChannels * kMelFrames> features_{};
  std::array<float, kMelFrames> mel_mask_{};
  std::array<float, kEncoderFrames> frame_mask_{};
  std::array<float, kWidth * kEncoderFrames> encoded_{};
  std::array<float, kWidth> predicted_{};
  std::array<float, kLogits> logits_{};
  std::array<std::vector<float>, 4> state_;
};

void Throw(JNIEnv* env, const char* message) {
  const auto error = env->FindClass("java/lang/IllegalStateException");
  if (error) env->ThrowNew(error, message);
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_ninbyo02_lami_asr_platform_haas_LamiHaasAsr_openNative(JNIEnv* env, jobject, jstring root, jboolean cpu_encoder) {
  const char* directory = env->GetStringUTFChars(root, nullptr);
  if (!directory) return 0;
  try {
    #if defined(__aarch64__)
    constexpr bool open_gl = false;
#else
    constexpr bool open_gl = true;
#endif
    auto recognizer = std::make_unique<Haas>(directory, open_gl, cpu_encoder == JNI_TRUE);
    env->ReleaseStringUTFChars(root, directory);
    return reinterpret_cast<jlong>(recognizer.release());
  } catch (const std::exception& failure) {
    env->ReleaseStringUTFChars(root, directory);
    Throw(env, failure.what());
    return 0;
  }
}

extern "C" JNIEXPORT jintArray JNICALL
Java_io_github_ninbyo02_lami_asr_platform_haas_LamiHaasAsr_recognizeNative(
    JNIEnv* env, jobject, jlong handle, jshortArray input) {
  try {
    const auto count = env->GetArrayLength(input);
    if (!handle || count < 320 || count > kSamples) throw std::runtime_error("Haas input window is invalid");
    std::vector<jshort> pcm(count);
    env->GetShortArrayRegion(input, 0, count, pcm.data());
    if (env->ExceptionCheck()) return nullptr;
    auto tokens = reinterpret_cast<Haas*>(handle)->Recognize(pcm.data(), count);
    const auto length = static_cast<jsize>(tokens.size());
    auto output = env->NewIntArray(length);
    if (output && length > 0) env->SetIntArrayRegion(output, 0, length, tokens.data());
    return output;
  } catch (const std::exception& failure) {
    Throw(env, failure.what());
    return nullptr;
  }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_asr_platform_haas_LamiHaasAsr_closeNative(JNIEnv*, jobject, jlong handle) {
  delete reinterpret_cast<Haas*>(handle);
}
