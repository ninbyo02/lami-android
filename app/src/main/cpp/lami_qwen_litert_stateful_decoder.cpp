// Isolated stateful FP32 GPU waveform adapter; not enabled by the app.
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <sys/file.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <initializer_list>
#include <memory>
#include <limits>
#include <stdexcept>
#include <string>
#include <utility>
#include <vector>

namespace {

// Stable LiteRT C ABI subset. Resolve it from a specific runtime at invocation
// time so the voice model uses its own LiteRT runtime alongside the chat runtime.
using Status = int;
using Handle = void*;
struct Layout {
  unsigned int rank : 7;
  unsigned int has_strides : 1;
  int32_t dimensions[8];
  uint32_t strides[8];
};
struct TensorType {
  int element_type;
  Layout layout;
};
struct Value {
  int type;
  union {
    int64_t integer;
    const char* string;
  };
};
struct EnvironmentOption {
  int tag;
  Value value;
};
static_assert(sizeof(TensorType) == 72);
static_assert(sizeof(EnvironmentOption) == 24);

constexpr int kCpu = 1;
constexpr int kGpu = 2;
constexpr int kNpu = 4;
constexpr int kInt32 = 2;
constexpr int kFloat32 = 1;
constexpr int kRead = 0;
constexpr int kWrite = 1;
constexpr int kString = 8;
constexpr int kInteger = 2;
constexpr int kCompilerDirectory = 0;
constexpr int kDispatchDirectory = 1;
constexpr int kRuntimeDirectory = 22;
constexpr int kAutoRegisterAccelerators = 24;
constexpr int kOpenClBufferPacked = 14;
constexpr int kCodebooks = 16;
constexpr int kSamplesPerFrame = 1920;

void Check(Status status, const char* operation) {
  if (status != 0) {
    throw std::runtime_error(std::string("LiteRT ") + operation + " failed, status=" + std::to_string(status));
  }
}

class Library {
 public:
  explicit Library(const std::string& path) : handle_(dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL)) {
    if (handle_ == nullptr) throw std::runtime_error(std::string("Cannot open LiteRT runtime: ") + dlerror());
  }
  ~Library() { dlclose(handle_); }

  template <typename Function>
  Function Symbol(const char* name, bool required = true) const {
    auto symbol = reinterpret_cast<Function>(dlsym(handle_, name));
    if (symbol == nullptr && required) throw std::runtime_error(std::string("Missing LiteRT C API: ") + name);
    return symbol;
  }

 private:
  Handle handle_;
};

struct Api {
  Library library;
  explicit Api(const std::string& path) : library(path) {}

#define API(name, return_type, ...) \
  return_type (*name)(__VA_ARGS__) = library.Symbol<return_type (*)(__VA_ARGS__)>("LiteRt" #name)
  API(CreateEnvironment, Status, int, const EnvironmentOption*, Handle*);
  API(DestroyEnvironment, void, Handle);
  API(GetNumAccelerators, Status, Handle, size_t*);
  API(GetAccelerator, Status, Handle, size_t, Handle*);
  API(GetAcceleratorName, Status, Handle, const char**);
  API(GetAcceleratorHardwareSupport, Status, Handle, int*);
  API(CreateModelFromFile, Status, Handle, const char*, Handle*);
  API(DestroyModel, void, Handle);
  API(GetNumModelSignatures, Status, Handle, size_t*);
  API(GetModelSignature, Status, Handle, size_t, Handle*);
  API(GetNumSignatureInputs, Status, Handle, size_t*);
  API(GetNumSignatureOutputs, Status, Handle, size_t*);
  API(GetSignatureInputTensorByIndex, Status, Handle, size_t, Handle*);
  API(GetSignatureOutputTensorByIndex, Status, Handle, size_t, Handle*);
  API(GetRankedTensorType, Status, Handle, TensorType*);
  API(CreateOptions, Status, Handle*);
  API(DestroyOptions, void, Handle);
  API(SetOptionsHardwareAccelerators, Status, Handle, int);
  API(CreateCompiledModel, Status, Handle, Handle, Handle, Handle*);
  API(DestroyCompiledModel, void, Handle);
  API(CompiledModelIsFullyAccelerated, Status, Handle, bool*);
  API(GetCompiledModelInputBufferRequirements, Status, Handle, size_t, size_t, Handle*);
  API(GetCompiledModelOutputBufferRequirements, Status, Handle, size_t, size_t, Handle*);
  API(CreateManagedTensorBufferFromRequirements, Status, Handle, const TensorType*, Handle, Handle*);
  API(DestroyTensorBuffer, void, Handle);
  API(GetTensorBufferType, Status, Handle, int*);
  API(GetTensorBufferPackedSize, Status, Handle, size_t*);
  API(LockTensorBuffer, Status, Handle, void**, int);
  API(UnlockTensorBuffer, Status, Handle);
  API(RunCompiledModel, Status, Handle, size_t, size_t, Handle*, size_t, Handle*);
  API(JoinTensorBufferRequirements, Status, Handle, Handle, Handle*);
  API(DestroyTensorBufferRequirements, void, Handle);
  API(GetNumTensorBufferRequirementsSupportedBufferTypes, Status, Handle, int*);
  API(GetTensorBufferRequirementsSupportedTensorBufferType, Status, Handle, int, int*);
  API(GetTensorBufferRequirementsBufferSize, Status, Handle, size_t*);
  API(GetTensorBufferRequirementsStrides, Status, Handle, int*, const uint32_t**);
  API(GetTensorBufferRequirementsAlignment, Status, Handle, size_t*);
  API(CreateTensorBufferRequirementsWithAlignment, Status, int, const int*, size_t, int, const uint32_t*, size_t, Handle*);
#undef API

  Status (*is_non_cpu_fully_accelerated)(Handle, bool*) = library.Symbol<Status (*)(Handle, bool*)>(
      "LiteRtCompiledModelIsNonCpuFullyAccelerated", false);
};

void SetAcceleratorOptions(const Api& api, Handle options, const char* identifier, const std::string& toml) {
  const auto create_opaque = api.library.Symbol<Status (*)(const char*, void*, void (*)(void*), Handle*)>(
      "LiteRtCreateOpaqueOptions");
  const auto add_opaque = api.library.Symbol<Status (*)(Handle, Handle)>("LiteRtAddOpaqueOptions");
  const auto destroy_opaque = api.library.Symbol<void (*)(Handle)>("LiteRtDestroyOpaqueOptions");
  auto payload = std::make_unique<char[]>(toml.size() + 1);
  std::memcpy(payload.get(), toml.c_str(), toml.size() + 1);
  Handle opaque = nullptr;
  Check(create_opaque(identifier, payload.get(), [](void* data) { delete[] static_cast<char*>(data); }, &opaque),
        "accelerator options creation");
  payload.release();
  const auto status = add_opaque(options, opaque);
  if (status != 0) destroy_opaque(opaque);
  Check(status, "accelerator options attachment");
}

struct Deleter {
  void (*destroy)(Handle);
  void operator()(Handle handle) const { destroy(handle); }
};
using Owned = std::unique_ptr<void, Deleter>;


class TensorLock {
 public:
  TensorLock(const Api& api, Handle buffer, int mode) : api_(api), buffer_(buffer) {
    Check(api_.LockTensorBuffer(buffer_, &data_, mode), "stateful tensor lock");
  }
  ~TensorLock() { if (buffer_ != nullptr) api_.UnlockTensorBuffer(buffer_); }
  void* data() const { return data_; }
  void Unlock() {
    Handle buffer = buffer_;
    buffer_ = nullptr;
    Check(api_.UnlockTensorBuffer(buffer), "stateful tensor unlock");
  }
 private:
  const Api& api_;
  Handle buffer_;
  void* data_ = nullptr;
};


// Remains alive until the compiled model, environment and runtime have died.
// The GPU delegate may flush its program cache during teardown.
class ProgramCacheLock {
 public:
  ProgramCacheLock(const std::string& directory, const std::string& key) {
    if (directory.empty()) {
      if (!key.empty()) throw std::invalid_argument("Cache key without directory");
      return;
    }
    if (directory.front() != '/' || directory.find_first_of("\"\\\r\n") != std::string::npos ||
        key.size() != 64 || key.find_first_not_of("0123456789abcdef") != std::string::npos) {
      throw std::invalid_argument("Invalid stateful GPU cache directory or key");
    }
    fd_ = open((directory + "/.lock").c_str(), O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd_ < 0) throw std::runtime_error("Cannot open stateful GPU cache lock");
    if (flock(fd_, LOCK_EX | LOCK_NB) != 0) {
      close(fd_);
      fd_ = -1;
      throw std::runtime_error("Stateful GPU program cache is already in use");
    }
  }
  ~ProgramCacheLock() { if (fd_ >= 0) close(fd_); }
  ProgramCacheLock(const ProgramCacheLock&) = delete;
  ProgramCacheLock& operator=(const ProgramCacheLock&) = delete;
 private:
  int fd_ = -1;
};

int64_t ElapsedMs(std::chrono::steady_clock::time_point started) {
  return std::chrono::duration_cast<std::chrono::milliseconds>(
      std::chrono::steady_clock::now() - started).count();
}


// Explicit cold-test-only diagnostic. This changes a process-global logger;
// callers enable it only when no other LiteRT models run concurrently.
class DiagnosticLoggerScope {
 public:
  DiagnosticLoggerScope(const Api& api, bool enabled) {
    if (!enabled) return;
    const auto get_logger = api.library.Symbol<Handle (*)()>("LiteRtGetDefaultLogger");
    const auto get_min = api.library.Symbol<Status (*)(Handle, int8_t*)>("LiteRtGetMinLoggerSeverity");
    set_min_ = api.library.Symbol<Status (*)(Handle, int8_t)>("LiteRtSetMinLoggerSeverity");
    logger_ = get_logger();
    Check(get_min(logger_, &old_), "diagnostic logger old severity");
    Check(set_min_(logger_, 0), "diagnostic logger verbose severity");
    enabled_ = true;
  }
  ~DiagnosticLoggerScope() { if (enabled_) set_min_(logger_, old_); }
  bool enabled() const { return enabled_; }
  DiagnosticLoggerScope(const DiagnosticLoggerScope&) = delete;
  DiagnosticLoggerScope& operator=(const DiagnosticLoggerScope&) = delete;
 private:
  Handle logger_ = nullptr;
  Status (*set_min_)(Handle, int8_t) = nullptr;
  int8_t old_ = 0;
  bool enabled_ = false;
};

class StatefulDecoder {
 public:
  static constexpr int kFrames = 8;
  static constexpr int kCapacity = 128;
  static constexpr int kHistory = 71;
  static constexpr int kHead = 64;
  static constexpr size_t kStateFloats = 2 * 8 * 16 * 71 * 64 + 132352 + 9120;

  StatefulDecoder(const std::string& model_path, const std::string& runtime_directory,
                  std::vector<float> cosine, std::vector<float> sine,
                  const std::string& cache_directory = {}, const std::string& cache_key = {},
                  bool diagnostic_cache_logging = false)
      : cache_lock_(cache_directory, cache_key), api_(runtime_directory + "/libLiteRt.so"),
        diagnostic_logs_(api_, diagnostic_cache_logging),
        environment_(nullptr, Deleter{api_.DestroyEnvironment}),
        model_(nullptr, Deleter{api_.DestroyModel}),
        compiled_(nullptr, Deleter{api_.DestroyCompiledModel}),
        pcm_(nullptr, Deleter{api_.DestroyTensorBuffer}),
        cosine_(std::move(cosine)), sine_(std::move(sine)),
        cache_enabled_(!cache_directory.empty()), cache_key_(cache_key) {
    const auto environment_started = std::chrono::steady_clock::now();
    if (runtime_directory.empty() || cosine_.size() != kCapacity * kHead ||
        sine_.size() != kCapacity * kHead ||
        !std::all_of(cosine_.begin(), cosine_.end(), [](float v) { return std::isfinite(v); }) ||
        !std::all_of(sine_.begin(), sine_.end(), [](float v) { return std::isfinite(v); })) {
      throw std::invalid_argument("Invalid stateful waveform runtime or pinned rotary tables");
    }
    if (api_.is_non_cpu_fully_accelerated == nullptr) {
      throw std::runtime_error("LiteRT runtime cannot verify full non-CPU delegation");
    }
    const EnvironmentOption environment_options[] = {
        {kCompilerDirectory, {kString, {.string = runtime_directory.c_str()}}},
        {kDispatchDirectory, {kString, {.string = runtime_directory.c_str()}}},
        {kRuntimeDirectory, {kString, {.string = runtime_directory.c_str()}}},
        {kAutoRegisterAccelerators, {kInteger, {.integer = kGpu}}},
    };
    Handle environment = nullptr;
    Check(api_.CreateEnvironment(4, environment_options, &environment), "stateful environment");
    environment_.reset(environment);
    RequireGpu();
    environment_ms_ = ElapsedMs(environment_started);
    const auto model_started = std::chrono::steady_clock::now();
    Handle model = nullptr;
    Check(api_.CreateModelFromFile(environment, model_path.c_str(), &model), "stateful model load");
    model_.reset(model);
    model_load_ms_ = ElapsedMs(model_started);
    signature_ = FindSignature();
    size_t inputs = 0, outputs = 0;
    Check(api_.GetNumSignatureInputs(signature_, &inputs), "stateful input count");
    Check(api_.GetNumSignatureOutputs(signature_, &outputs), "stateful output count");
    if (inputs != 8 || outputs != 5) throw std::runtime_error("Expected eight stateful inputs and five outputs");

    Handle options = nullptr;
    Check(api_.CreateOptions(&options), "stateful options");
    Owned options_owner(options, Deleter{api_.DestroyOptions});
    Check(api_.SetOptionsHardwareAccelerators(options, kGpu), "stateful GPU selection");
    std::string gpu_options = "precision = 2\n";
    if (cache_enabled_) {
      gpu_options += "serialization_dir = \"" + cache_directory + "\"\n";
      gpu_options += "model_cache_key = \"" + cache_key + "\"\n";
      gpu_options += "serialize_program_cache = true\ncache_only_compiled_programs = true\n";
      gpu_options += "serialize_external_tensors = false\n";
    }
    SetAcceleratorOptions(api_, options, "gpu_options", gpu_options);
    Handle compiled = nullptr;
    const auto started = std::chrono::steady_clock::now();
    Check(api_.CreateCompiledModel(environment, model, options, &compiled), "stateful GPU compilation");
    compile_ms_ = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - started).count();
    compiled_.reset(compiled);
    bool fully_accelerated = false, non_cpu = false;
    Check(api_.CompiledModelIsFullyAccelerated(compiled, &fully_accelerated), "stateful full delegation");
    Check(api_.is_non_cpu_fully_accelerated(compiled, &non_cpu), "stateful non-CPU delegation");
    if (!fully_accelerated || !non_cpu) {
      throw std::runtime_error("LiteRT stateful waveform requires full GPU delegation; CPU fallback excluded");
    }

    const auto allocation_started = std::chrono::steady_clock::now();
    AddParameter("args_0", {1, 16, 8}, kInt32);
    AddParameter("args_5", {1, 1, 8, 64});
    AddParameter("args_6", {1, 1, 8, 64});
    AddParameter("args_7", {1, 1, 8, 79});
    pcm_index_ = FindBinding(false, "output_0");
    const auto pcm_type = Describe(false, pcm_index_, {1, 1, 15360});
    pcm_ = Allocate(pcm_type.type, pcm_type.requirements, pcm_type.bytes, false);
    output_handles_[pcm_index_] = pcm_.get();
    AddState("args_1", "output_1", {8, 16, 71, 64});
    AddState("args_2", "output_2", {8, 16, 71, 64});
    AddState("args_3", "output_3", {132352});
    AddState("args_4", "output_4", {9120});
    Reset();
    allocation_ms_ = ElapsedMs(allocation_started);
    native_open_ms_ = ElapsedMs(open_started_);
  }

  std::string Evidence() const {
    return "LiteRT waveform GPU; full delegation; CPU excluded; FP32 requested; resident state; "
           "OpenCL packed state type=14; input/output requirements joined; state_payload_bytes=" +
           std::to_string(kStateFloats * sizeof(float)) + "; allocated_state_banks=3; native_compile_ms=" +
           std::to_string(compile_ms_) + "; native_environment_ms=" + std::to_string(environment_ms_) +
           "; native_model_load_ms=" + std::to_string(model_load_ms_) +
           "; native_buffer_allocation_ms=" + std::to_string(allocation_ms_) +
           "; native_open_ms=" + std::to_string(native_open_ms_) +
           "; program_cache=" + (cache_enabled_ ? "requested" : "disabled") +
           "; program_cache_key=" + cache_key_ + "; cache_hit=unobserved" +
           "; diagnostic_cache_logging=" + (diagnostic_logs_.enabled() ? "verbose" : "unchanged") +
           "; compile_scope=graph_prepare+GPU_compile+weight_upload";
  }

  // Four immutable zero buffers are the input state after reset. Neither
  // feedback bank is selected until this utterance has overwritten that bank.
  void Reset() { position_ = 0; steps_ = 0; ended_ = false; failed_ = false; }

  void Finish() {
    if (failed_) throw std::runtime_error("Stateful waveform failed; reset required");
    ended_ = true;
  }

  jfloatArray Append(JNIEnv* env, jlongArray codes, int real_frames, bool final_chunk) {
    if (failed_ || ended_) throw std::runtime_error("Stateful waveform ended or failed; reset required");
    if (codes == nullptr || real_frames < 1 || real_frames > kFrames ||
        (!final_chunk && real_frames != kFrames) ||
        env->GetArrayLength(codes) != kCodebooks * real_frames ||
        position_ + kFrames > kCapacity) {
      throw std::invalid_argument("Stateful waveform needs eight frames, or a final one-to-eight-frame chunk");
    }
    std::vector<jlong> incoming(kCodebooks * real_frames);
    env->GetLongArrayRegion(codes, 0, incoming.size(), incoming.data());
    if (env->ExceptionCheck()) return nullptr;
    std::array<int32_t, kCodebooks * kFrames> narrowed{};
    for (int book = 0; book < kCodebooks; ++book) {
      const int limit = 2048;
      for (int frame = 0; frame < real_frames; ++frame) {
        const jlong code = incoming[book * real_frames + frame];
        if (code < 0 || code >= limit) throw std::invalid_argument("Invalid stateful waveform code");
        narrowed[book * kFrames + frame] = static_cast<int32_t>(code);
      }
    }
    // Allocate the Java result before advancing any device state.
    const int samples = real_frames * kSamplesPerFrame;
    jfloatArray result = env->NewFloatArray(samples);
    if (result == nullptr) return nullptr;
    try {
      Write(parameters_[0].buffer.get(), narrowed.data(), narrowed.size());
      Write(parameters_[1].buffer.get(), cosine_.data() + position_ * kHead, kFrames * kHead);
      Write(parameters_[2].buffer.get(), sine_.data() + position_ * kHead, kFrames * kHead);
      std::array<float, kFrames * (kHistory + kFrames)> mask;
      for (int query = 0; query < kFrames; ++query) {
        const int query_position = position_ + query;
        for (int column = 0; column < kHistory + kFrames; ++column) {
          const int key_position = position_ - kHistory + column;
          const bool valid = key_position >= 0 && key_position <= query_position &&
                             key_position > query_position - 72;
          mask[query * (kHistory + kFrames) + column] =
              valid ? 0.0f : std::numeric_limits<float>::lowest();
        }
      }
      Write(parameters_[3].buffer.get(), mask.data(), mask.size());
      const size_t parity = steps_ % 2;
      for (const auto& state : states_) {
        input_handles_[state.input] = steps_ == 0 ? state.zero.get() : state.output[1 - parity].get();
        output_handles_[state.output_index] = state.output[parity].get();
      }
      Check(api_.RunCompiledModel(compiled_.get(), signature_index_,
                                  input_handles_.size(), input_handles_.data(),
                                  output_handles_.size(), output_handles_.data()),
            "stateful waveform GPU invocation");
      TensorLock output(api_, pcm_.get(), kRead);
      const float* data = static_cast<const float*>(output.data());
      // Check the full graph output, including the padded suffix, before
      // returning only real-prefix PCM. No renormalization or filler is used.
      if (!std::all_of(data, data + kFrames * kSamplesPerFrame,
                       [](float v) { return std::isfinite(v) && v >= -1.0f && v <= 1.0f; })) {
        throw std::runtime_error("Invalid stateful waveform PCM");
      }
      env->SetFloatArrayRegion(result, 0, samples, data);
      output.Unlock();
      if (env->ExceptionCheck()) { failed_ = true; return nullptr; }
      position_ += kFrames;
      ++steps_;
      ended_ = final_chunk || position_ == kCapacity;
      return result;
    } catch (...) {
      // A failed dispatch or readback may have advanced the output bank.
      failed_ = true;
      throw;
    }
  }

 private:
  struct Binding { size_t index; Owned buffer; };
  struct Description { TensorType type; Handle requirements; size_t bytes; };
  struct State { size_t input; size_t output_index; Owned zero; std::array<Owned, 2> output; };

  void RequireGpu() {
    size_t count = 0;
    Check(api_.GetNumAccelerators(environment_.get(), &count), "stateful accelerator count");
    for (size_t i = 0; i < count; ++i) {
      Handle accelerator = nullptr;
      int hardware = 0;
      Check(api_.GetAccelerator(environment_.get(), i, &accelerator), "stateful accelerator");
      Check(api_.GetAcceleratorHardwareSupport(accelerator, &hardware), "stateful accelerator hardware");
      if ((hardware & kGpu) != 0) return;
    }
    throw std::runtime_error("LiteRT GPU accelerator unavailable");
  }

  Handle FindSignature() {
    size_t count = 0;
    Check(api_.GetNumModelSignatures(model_.get(), &count), "stateful signature count");
    if (count != 1) throw std::runtime_error("Stateful waveform requires exactly one signature");
    Handle signature = nullptr;
    Check(api_.GetModelSignature(model_.get(), 0, &signature), "stateful signature");
    const auto get_key = api_.library.Symbol<Status (*)(Handle, const char**)>("LiteRtGetSignatureKey");
    const char* key = nullptr;
    Check(get_key(signature, &key), "stateful signature key");
    if (key == nullptr || std::strcmp(key, "serving_default") != 0) {
      throw std::runtime_error("Missing stateful serving_default signature");
    }
    return signature;
  }

  size_t FindBinding(bool input, const char* expected) {
    const auto get_count = input ? api_.GetNumSignatureInputs : api_.GetNumSignatureOutputs;
    using GetName = Status (*)(Handle, size_t, const char**);
    const auto get_name = api_.library.Symbol<GetName>(
        input ? "LiteRtGetSignatureInputName" : "LiteRtGetSignatureOutputName");
    size_t count = 0;
    Check(get_count(signature_, &count), "stateful binding count");
    for (size_t i = 0; i < count; ++i) {
      const char* name = nullptr;
      Check(get_name(signature_, i, &name), "stateful binding name");
      if (name != nullptr && std::strcmp(name, expected) == 0) return i;
    }
    throw std::runtime_error(std::string("Missing stateful binding: ") + expected);
  }

  Description Describe(bool input, size_t index, std::initializer_list<int> shape,
                       int element_type = kFloat32) {
    const auto get_tensor = input ? api_.GetSignatureInputTensorByIndex : api_.GetSignatureOutputTensorByIndex;
    const auto get_requirements = input ? api_.GetCompiledModelInputBufferRequirements
                                       : api_.GetCompiledModelOutputBufferRequirements;
    TensorType type{};
    Handle tensor = nullptr, requirements = nullptr;
    Check(get_tensor(signature_, index, &tensor), "stateful tensor lookup");
    Check(api_.GetRankedTensorType(tensor, &type), "stateful tensor type");
    if (type.element_type != element_type || type.layout.rank != shape.size() ||
        !std::equal(shape.begin(), shape.end(), type.layout.dimensions)) {
      throw std::runtime_error("Unexpected stateful waveform tensor shape or dtype");
    }
    Check(get_requirements(compiled_.get(), signature_index_, index, &requirements),
          "stateful tensor requirements");
    size_t bytes = sizeof(float);
    for (int dimension : shape) bytes *= dimension;
    return {type, requirements, bytes};
  }

  Owned Allocate(const TensorType& type, Handle requirements, size_t expected_bytes, bool state) {
    Handle buffer = nullptr;
    Check(api_.CreateManagedTensorBufferFromRequirements(environment_.get(), &type, requirements, &buffer),
          "stateful buffer allocation");
    Owned owner(buffer, Deleter{api_.DestroyTensorBuffer});
    size_t bytes = 0;
    Check(api_.GetTensorBufferPackedSize(buffer, &bytes), "stateful buffer packed size");
    if (bytes != expected_bytes) throw std::runtime_error("Unexpected stateful waveform buffer packed size");
    if (state) {
      int actual_type = 0;
      Check(api_.GetTensorBufferType(buffer, &actual_type), "stateful resident buffer type");
      if (actual_type != kOpenClBufferPacked) {
        throw std::runtime_error("Stateful waveform requires resident OpenCL packed state buffers");
      }
    }
    return owner;
  }

  void AddParameter(const char* name, std::initializer_list<int> shape, int type = kFloat32) {
    const size_t index = FindBinding(true, name);
    const auto description = Describe(true, index, shape, type);
    auto buffer = Allocate(description.type, description.requirements, description.bytes, false);
    input_handles_[index] = buffer.get();
    parameters_.push_back({index, std::move(buffer)});
  }

  void AddState(const char* input_name, const char* output_name, std::initializer_list<int> shape) {
    const size_t input = FindBinding(true, input_name);
    const size_t output = FindBinding(false, output_name);
    const auto in = Describe(true, input, shape);
    const auto out = Describe(false, output, shape);
    Handle joined_value = nullptr;
    Check(api_.JoinTensorBufferRequirements(in.requirements, out.requirements, &joined_value),
          "stateful input/output requirements join");
    Owned joined(joined_value, Deleter{api_.DestroyTensorBufferRequirements});
    int count = 0;
    bool supports_opencl = false;
    Check(api_.GetNumTensorBufferRequirementsSupportedBufferTypes(joined.get(), &count),
          "stateful joined buffer type count");
    for (int i = 0; i < count; ++i) {
      int type = 0;
      Check(api_.GetTensorBufferRequirementsSupportedTensorBufferType(joined.get(), i, &type),
            "stateful joined buffer type");
      supports_opencl = supports_opencl || type == kOpenClBufferPacked;
    }
    if (!supports_opencl) throw std::runtime_error("State feedback has no common OpenCL packed buffer type");
    size_t size = 0, alignment = 0;
    int num_strides = 0;
    const uint32_t* strides = nullptr;
    Check(api_.GetTensorBufferRequirementsBufferSize(joined.get(), &size), "stateful joined buffer size");
    Check(api_.GetTensorBufferRequirementsStrides(joined.get(), &num_strides, &strides),
          "stateful joined buffer strides");
    Check(api_.GetTensorBufferRequirementsAlignment(joined.get(), &alignment),
          "stateful joined buffer alignment");
    const int type = kOpenClBufferPacked;
    Handle restricted_value = nullptr;
    Check(api_.CreateTensorBufferRequirementsWithAlignment(1, &type, size, num_strides, strides,
                                                           alignment, &restricted_value),
          "stateful OpenCL requirements");
    Owned restricted(restricted_value, Deleter{api_.DestroyTensorBufferRequirements});
    auto zero = Allocate(in.type, restricted.get(), in.bytes, true);
    auto even = Allocate(out.type, restricted.get(), out.bytes, true);
    auto odd = Allocate(out.type, restricted.get(), out.bytes, true);
    std::vector<float> initial(in.bytes / sizeof(float), 0.0f);
    Write(zero.get(), initial.data(), initial.size());
    states_.push_back({input, output, std::move(zero), {std::move(even), std::move(odd)}});
  }

  template <typename T>
  void Write(Handle buffer, const T* values, size_t count) {
    TensorLock lock(api_, buffer, kWrite);
    std::memcpy(lock.data(), values, count * sizeof(T));
    lock.Unlock();
  }

  const std::chrono::steady_clock::time_point open_started_ = std::chrono::steady_clock::now();
  ProgramCacheLock cache_lock_;
  Api api_;
  DiagnosticLoggerScope diagnostic_logs_;
  Owned environment_;
  Owned model_;
  Owned compiled_;
  Owned pcm_;
  std::vector<Binding> parameters_;
  std::vector<State> states_;
  std::vector<float> cosine_, sine_;
  std::array<Handle, 8> input_handles_{};
  std::array<Handle, 5> output_handles_{};
  Handle signature_ = nullptr;
  size_t signature_index_ = 0, pcm_index_ = 0;
  int position_ = 0, steps_ = 0;
  bool ended_ = false, failed_ = false;
  int64_t compile_ms_ = 0, environment_ms_ = 0, model_load_ms_ = 0;
  int64_t allocation_ms_ = 0, native_open_ms_ = 0;
  const bool cache_enabled_;
  const std::string cache_key_;
};

std::string Path(JNIEnv* env, jbyteArray bytes) {
  if (bytes == nullptr) throw std::invalid_argument("Missing stateful LiteRT path");
  std::string path(env->GetArrayLength(bytes), '\0');
  env->GetByteArrayRegion(bytes, 0, path.size(), reinterpret_cast<jbyte*>(path.data()));
  if (path.empty() || path.find('\0') != std::string::npos || env->ExceptionCheck()) {
    throw std::invalid_argument("Invalid stateful LiteRT path");
  }
  return path;
}

std::vector<float> Table(JNIEnv* env, jfloatArray input) {
  if (input == nullptr || env->GetArrayLength(input) != 128 * 64) {
    throw std::invalid_argument("Expected exact 128x64 FP32 rotary table");
  }
  std::vector<float> table(128 * 64);
  env->GetFloatArrayRegion(input, 0, table.size(), table.data());
  if (env->ExceptionCheck()) throw std::runtime_error("Cannot read rotary table");
  return table;
}

void Throw(JNIEnv* env, const std::exception& error) {
  if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
}

StatefulDecoder& From(jlong handle) {
  if (handle == 0) throw std::runtime_error("Stateful waveform is closed");
  return *reinterpret_cast<StatefulDecoder*>(handle);
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtStatefulDecoder_openNative(
    JNIEnv* env, jobject, jbyteArray model, jbyteArray runtime, jfloatArray cosine, jfloatArray sine,
    jboolean diagnostic_logging) {
  try {
    return reinterpret_cast<jlong>(new StatefulDecoder(Path(env, model), Path(env, runtime),
        Table(env, cosine), Table(env, sine), {}, {}, diagnostic_logging == JNI_TRUE));
  } catch (const std::exception& error) { Throw(env, error); return 0; }
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtStatefulDecoder_openCachedNative(
    JNIEnv* env, jobject, jbyteArray model, jbyteArray runtime, jfloatArray cosine, jfloatArray sine,
    jbyteArray cache_directory, jbyteArray cache_key, jboolean diagnostic_logging) {
  try {
    return reinterpret_cast<jlong>(new StatefulDecoder(Path(env, model), Path(env, runtime),
        Table(env, cosine), Table(env, sine), Path(env, cache_directory), Path(env, cache_key),
        diagnostic_logging == JNI_TRUE));
  } catch (const std::exception& error) { Throw(env, error); return 0; }
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtStatefulDecoder_hardwareEvidenceNative(
    JNIEnv* env, jobject, jlong handle) {
  try { return env->NewStringUTF(From(handle).Evidence().c_str()); }
  catch (const std::exception& error) { Throw(env, error); return nullptr; }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtStatefulDecoder_resetNative(
    JNIEnv* env, jobject, jlong handle) {
  try { From(handle).Reset(); } catch (const std::exception& error) { Throw(env, error); }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtStatefulDecoder_finishNative(
    JNIEnv* env, jobject, jlong handle) {
  try { From(handle).Finish(); } catch (const std::exception& error) { Throw(env, error); }
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtStatefulDecoder_appendNative(
    JNIEnv* env, jobject, jlong handle, jlongArray codes, jint real_frames, jboolean final_chunk) {
  try { return From(handle).Append(env, codes, real_frames, final_chunk == JNI_TRUE); }
  catch (const std::exception& error) { Throw(env, error); return nullptr; }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtStatefulDecoder_closeNative(
    JNIEnv*, jobject, jlong handle) {
  delete reinterpret_cast<StatefulDecoder*>(handle);
}
