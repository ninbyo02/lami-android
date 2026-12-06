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

class Decoder {
 public:
  Decoder(const std::string& model_path, const std::string& runtime_directory, int accelerator, int frames, int threads,
          bool high_performance, bool require_full_gpu_delegation)
      : api_(runtime_directory.empty() ? "libLiteRt.so" : runtime_directory + "/libLiteRt.so"),
        environment_(nullptr, Deleter{api_.DestroyEnvironment}), model_(nullptr, Deleter{api_.DestroyModel}),
        compiled_(nullptr, Deleter{api_.DestroyCompiledModel}), input_(nullptr, Deleter{api_.DestroyTensorBuffer}),
        output_(nullptr, Deleter{api_.DestroyTensorBuffer}), frames_(frames) {
    if ((accelerator != kCpu && accelerator != kGpu && accelerator != kNpu) ||
        frames < 2 || frames > 256 || threads < 1 || (high_performance && accelerator != kNpu) ||
        (require_full_gpu_delegation && (accelerator != kGpu || runtime_directory.empty()))) {
      throw std::invalid_argument("Invalid LiteRT decoder hardware, window, or thread count");
    }
    if (require_full_gpu_delegation && api_.is_non_cpu_fully_accelerated == nullptr) {
      throw std::runtime_error("LiteRT runtime cannot verify full non-CPU waveform delegation");
    }
    // Qualcomm's dispatch loader looks up HTP by SONAME. Android namespaces
    // do not necessarily honor changes to LD_LIBRARY_PATH after process start.
    if (accelerator == kNpu && !runtime_directory.empty()) {
      htp_runtime_ = std::make_unique<Library>(runtime_directory + "/libQnnHtp.so");
    }
    std::vector<EnvironmentOption> environment_options;
    environment_options.push_back({kAutoRegisterAccelerators, {kInteger, {.integer = accelerator}}});
    if (!runtime_directory.empty()) {
      for (int tag : {kCompilerDirectory, kDispatchDirectory, kRuntimeDirectory}) {
        environment_options.push_back({tag, {kString, {.string = runtime_directory.c_str()}}});
      }
    }
    Handle environment = nullptr;
    Check(api_.CreateEnvironment(environment_options.size(), environment_options.data(), &environment), "environment creation");
    environment_.reset(environment);
    const auto names = FindAccelerators(accelerator);
    if (names.empty()) throw std::runtime_error("Requested LiteRT accelerator was not registered");

    Handle model = nullptr;
    Check(api_.CreateModelFromFile(environment, model_path.c_str(), &model), "model load");
    model_.reset(model);
    const auto tensor_types = GetTensorTypes();

    Handle options_value = nullptr;
    Check(api_.CreateOptions(&options_value), "options creation");
    Owned options(options_value, Deleter{api_.DestroyOptions});
    Check(api_.SetOptionsHardwareAccelerators(options.get(), accelerator), "accelerator selection");
    // Match the opaque TOML emitted by the pinned LiteRT 2.3.0 SDK.
    if (accelerator == kCpu) {
      SetAcceleratorOptions(api_, options.get(), "xnnpack", "num_threads = " + std::to_string(threads) + "\n");
    } else if (accelerator == kGpu) {
      SetAcceleratorOptions(api_, options.get(), "gpu_options", "precision = 2\n");  // kLiteRtDelegatePrecisionFp32
    } else if (high_performance) {
      // kLiteRtQualcommHtpPerformanceModeHighPerformance, with a manual vote for this session.
      SetAcceleratorOptions(api_, options.get(), "qualcomm", "htp_performance_mode = 3\nhtp_perf_ctrl_mode = 0\n");
    }
    Handle compiled = nullptr;
    Check(api_.CreateCompiledModel(environment, model, options.get(), &compiled), "model compilation");
    compiled_.reset(compiled);
    if (accelerator == kCpu) {
      hardware_evidence_ = "LiteRT CPU (" + names + "); threads=" + std::to_string(threads);
    } else {
      bool fully_accelerated = false;
      Check(api_.CompiledModelIsFullyAccelerated(compiled, &fully_accelerated), "delegation check");
      if (api_.is_non_cpu_fully_accelerated != nullptr) {
        bool non_cpu = false;
        Check(api_.is_non_cpu_fully_accelerated(compiled, &non_cpu), "non-CPU delegation check");
        fully_accelerated = fully_accelerated && non_cpu;
      }
      if (!fully_accelerated) throw std::runtime_error("LiteRT did not fully delegate Qwen waveform decoder to " + names);
      hardware_evidence_ = names + "; full delegation; CPU excluded";
      if (accelerator == kGpu) hardware_evidence_ += "; FP32 requested";
      if (accelerator == kNpu) {
        hardware_evidence_ += high_performance ? "; HTP high performance requested" : "; HTP default performance";
      }
    }

    CreateBuffer(true, tensor_types.first, kCodebooks * frames * sizeof(int32_t), input_);
    CreateBuffer(false, tensor_types.second, frames * kSamplesPerFrame * sizeof(float), output_);
  }

  const std::string& evidence() const { return hardware_evidence_; }

  jfloatArray Run(JNIEnv* env, jlongArray codes) {
    const int code_count = kCodebooks * frames_;
    if (env->GetArrayLength(codes) != code_count) throw std::invalid_argument("Unexpected LiteRT code input shape");
    std::vector<jlong> values(code_count);
    env->GetLongArrayRegion(codes, 0, code_count, values.data());
    if (env->ExceptionCheck()) return nullptr;
    std::vector<int32_t> narrowed;
    narrowed.reserve(code_count);
    for (const auto value : values) {
      if (value < 0 || value >= 2048) throw std::invalid_argument("Invalid LiteRT codec code");
      narrowed.push_back(static_cast<int32_t>(value));
    }

    void* data = nullptr;
    Check(api_.LockTensorBuffer(input_.get(), &data, kWrite), "input buffer lock");
    std::memcpy(data, narrowed.data(), narrowed.size() * sizeof(int32_t));
    Check(api_.UnlockTensorBuffer(input_.get()), "input buffer unlock");
    Handle input = input_.get();
    Handle output = output_.get();
    Check(api_.RunCompiledModel(compiled_.get(), 0, 1, &input, 1, &output), "decoder invocation");

    const int samples = frames_ * kSamplesPerFrame;
    auto result = env->NewFloatArray(samples);
    if (result == nullptr) return nullptr;
    Check(api_.LockTensorBuffer(output_.get(), &data, kRead), "output buffer lock");
    env->SetFloatArrayRegion(result, 0, samples, static_cast<float*>(data));
    Check(api_.UnlockTensorBuffer(output_.get()), "output buffer unlock");
    return result;
  }

 private:
  std::string FindAccelerators(int requested) {
    size_t count = 0;
    Check(api_.GetNumAccelerators(environment_.get(), &count), "accelerator enumeration");
    std::string names;
    for (size_t i = 0; i < count; ++i) {
      Handle accelerator = nullptr;
      int supported = 0;
      const char* name = nullptr;
      Check(api_.GetAccelerator(environment_.get(), i, &accelerator), "accelerator lookup");
      Check(api_.GetAcceleratorHardwareSupport(accelerator, &supported), "accelerator capabilities");
      if ((requested & supported) == 0) continue;
      Check(api_.GetAcceleratorName(accelerator, &name), "accelerator name");
      if (!names.empty()) names += ", ";
      names += name == nullptr ? "unnamed accelerator" : name;
    }
    return names;
  }

  std::pair<TensorType, TensorType> GetTensorTypes() {
    size_t signatures = 0;
    size_t inputs = 0;
    size_t outputs = 0;
    Handle signature = nullptr;
    Handle input = nullptr;
    Handle output = nullptr;
    TensorType input_type{};
    TensorType output_type{};
    Check(api_.GetNumModelSignatures(model_.get(), &signatures), "signature count");
    if (signatures != 1) throw std::runtime_error("LiteRT Qwen decoder needs one model signature");
    Check(api_.GetModelSignature(model_.get(), 0, &signature), "signature lookup");
    Check(api_.GetNumSignatureInputs(signature, &inputs), "signature inputs");
    Check(api_.GetNumSignatureOutputs(signature, &outputs), "signature outputs");
    if (inputs != 1 || outputs != 1) throw std::runtime_error("LiteRT Qwen decoder needs one input and output");
    Check(api_.GetSignatureInputTensorByIndex(signature, 0, &input), "input tensor lookup");
    Check(api_.GetSignatureOutputTensorByIndex(signature, 0, &output), "output tensor lookup");
    Check(api_.GetRankedTensorType(input, &input_type), "input tensor type");
    Check(api_.GetRankedTensorType(output, &output_type), "output tensor type");
    if (input_type.element_type != kInt32 || input_type.layout.rank != 3 ||
        input_type.layout.dimensions[0] != 1 || input_type.layout.dimensions[1] != kCodebooks ||
        input_type.layout.dimensions[2] != frames_ || output_type.element_type != kFloat32) {
      throw std::runtime_error("Unexpected LiteRT Qwen decoder tensor type or input shape");
    }
    return {input_type, output_type};
  }

  void CreateBuffer(bool is_input, const TensorType& type, size_t expected, Owned& destination) {
    Handle requirements = nullptr;
    auto get_requirements = is_input ? api_.GetCompiledModelInputBufferRequirements
                                     : api_.GetCompiledModelOutputBufferRequirements;
    Check(get_requirements(compiled_.get(), 0, 0, &requirements), "tensor buffer requirements");
    Handle value = nullptr;
    Check(api_.CreateManagedTensorBufferFromRequirements(environment_.get(), &type, requirements, &value),
          "tensor buffer allocation");
    destination.reset(value);
    size_t size = 0;
    Check(api_.GetTensorBufferPackedSize(value, &size), "tensor buffer size");
    if (size != expected) throw std::runtime_error("Unexpected LiteRT Qwen decoder buffer size");
  }

  Api api_;
  std::unique_ptr<Library> htp_runtime_;
  Owned environment_;
  Owned model_;
  Owned compiled_;
  Owned input_;
  Owned output_;
  int frames_;
  std::string hardware_evidence_;
};

class ProgramCacheLock {
 public:
  explicit ProgramCacheLock(const std::string& directory) {
    if (directory.empty()) return;
    const std::string path = directory + "/.lock";
    fd_ = open(path.c_str(), O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd_ < 0) throw std::runtime_error("Cannot lock the LiteRT Talker program cache");
    if (flock(fd_, LOCK_EX | LOCK_NB) != 0) {
      close(fd_);
      throw std::runtime_error("LiteRT Talker program cache is already in use");
    }
  }

  ~ProgramCacheLock() {
    if (fd_ >= 0) close(fd_);
  }

  ProgramCacheLock(const ProgramCacheLock&) = delete;
  ProgramCacheLock& operator=(const ProgramCacheLock&) = delete;

 private:
  int fd_ = -1;
};

class CodeGenerator {
 public:
  CodeGenerator(const std::string& model_path, const std::string& runtime_directory, bool use_fp16, bool talker,
                const std::string& cache_directory = {}, const std::string& cache_key = {})
      : cache_lock_(cache_directory), api_(runtime_directory + "/libLiteRt.so"),
        environment_(nullptr, Deleter{api_.DestroyEnvironment}),
        model_(nullptr, Deleter{api_.DestroyModel}), compiled_(nullptr, Deleter{api_.DestroyCompiledModel}),
        use_fp16_(use_fp16), talker_(talker), cache_length_(talker ? 256 : 32) {
    const EnvironmentOption environment_options[] = {
        {kRuntimeDirectory, {kString, {.string = runtime_directory.c_str()}}},
        {kAutoRegisterAccelerators, {kInteger, {.integer = kGpu}}},
    };
    Handle environment = nullptr;
    Check(api_.CreateEnvironment(2, environment_options, &environment), "code generator environment");
    environment_.reset(environment);
    Handle model = nullptr;
    Check(api_.CreateModelFromFile(environment, model_path.c_str(), &model), "code generator model load");
    model_.reset(model);
    Handle options = nullptr;
    Check(api_.CreateOptions(&options), "code generator options");
    Owned options_owner(options, Deleter{api_.DestroyOptions});
    Check(api_.SetOptionsHardwareAccelerators(options, kGpu), "code generator GPU selection");
    std::string gpu_options = use_fp16 ? "precision = 1\n" : "precision = 2\n";
    const bool use_cache = !cache_directory.empty();
    if (use_cache) {
      if (!talker || use_fp16 || cache_directory.front() != '/' ||
          cache_directory.find_first_of("\"\\\r\n") != std::string::npos ||
          cache_key.size() != 64 || cache_key.find_first_not_of("0123456789abcdef") != std::string::npos) {
        throw std::invalid_argument("Invalid LiteRT Talker program cache");
      }
      gpu_options += "serialization_dir = \"" + cache_directory + "\"\n";
      gpu_options += "model_cache_key = \"" + cache_key + "\"\n";
      gpu_options += "serialize_program_cache = true\ncache_only_compiled_programs = true\n";
    }
    SetAcceleratorOptions(api_, options, "gpu_options", gpu_options);
    Handle compiled = nullptr;
    const auto compile_started = std::chrono::steady_clock::now();
    Check(api_.CreateCompiledModel(environment, model, options, &compiled), "code generator GPU compilation");
    compile_ms_ = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - compile_started).count();
    compiled_.reset(compiled);
    bool fully_on_gpu = false;
    if (api_.is_non_cpu_fully_accelerated == nullptr) {
      throw std::runtime_error("LiteRT runtime cannot verify full non-CPU delegation");
    }
    Check(api_.is_non_cpu_fully_accelerated(compiled, &fully_on_gpu), "code generator delegation check");
    if (!fully_on_gpu) throw std::runtime_error("LiteRT did not fully delegate the Qwen code generator to GPU");

    const auto signature = FindSignature(talker ? "decode" : "serving_default");
    signature_ = signature;
    const auto cache_shape = {1, 8, cache_length_, 128};
    const auto talker_value_shape = {1, 8, 128, cache_length_};
    const auto hidden_shape = {1, 1, kWidth};
    const auto rotary_shape = {1, 1, 1, 128};
    AddInput(signature, "embeddings", hidden_shape);
    AddInput(signature, "mask", {1, 1, 1, cache_length_});
    if (talker) {
      AddInput(signature, "input_pos", {1}, kInt32);
    } else {
      AddInput(signature, "cosine", rotary_shape);
      AddInput(signature, "sine", rotary_shape);
      AddInput(signature, "write_mask", {1, 1, cache_length_, 1});
    }
    hidden_index_ = FindBinding(signature, false, talker ? "logits" : "hidden");
    hidden_ = MakeBuffer(signature, false, hidden_index_, {1, 1, talker ? 4096 : kWidth});
    const std::vector<float> zero(8 * cache_length_ * 128);
    for (const char kind : {'k', 'v'}) {
      const bool transposed = talker && kind == 'v';
      const auto shape = transposed ? talker_value_shape : cache_shape;
      for (int layer = 0; layer < (talker ? 28 : 5); ++layer) {
        const auto name = std::string("kv_cache_") + kind + "_" + std::to_string(layer);
        const auto input = FindBinding(signature, true, name);
        const auto output = FindBinding(signature, false, name);
        auto initial = MakeBuffer(signature, true, input, shape);
        auto even = MakeBuffer(signature, false, output, shape);
        auto odd = MakeBuffer(signature, false, output, shape);
        int cache_type = 0;
        Check(api_.GetTensorBufferType(even.get(), &cache_type), "predictor KV buffer type");
        if (cache_type == 0) throw std::runtime_error("LiteRT returned an unknown Qwen KV buffer type");
        if (cache_buffer_type_ == 0) cache_buffer_type_ = cache_type;
        else if (cache_buffer_type_ != cache_type) cache_buffer_type_ = -1;
        Write(initial.get(), zero.data(), zero.size());
        cache_.push_back({input, output, transposed, std::move(initial)});
        primary_.outputs.push_back({std::move(even), std::move(odd)});
      }
    }
    size_t inputs = 0;
    size_t outputs = 0;
    Check(api_.GetNumSignatureInputs(signature, &inputs), "predictor input count");
    Check(api_.GetNumSignatureOutputs(signature, &outputs), "predictor output count");
    if (inputs != parameters_.size() + cache_.size() || outputs != 1 + cache_.size()) {
      throw std::runtime_error("Unexpected Qwen predictor signature counts");
    }
    if (use_cache && cache_buffer_type_ != kOpenClBufferPacked) {
      throw std::runtime_error("Cached LiteRT Talker must retain OpenCL packed KV buffers");
    }
    input_handles_.resize(inputs);
    output_handles_.resize(outputs);
    for (const auto& parameter : parameters_) input_handles_[parameter.index] = parameter.buffer.get();
    output_handles_[hidden_index_] = hidden_.get();
  }

  std::string Evidence() const {
    return std::string(talker_ ? "LiteRT Talker GPU" : "LiteRT Code Predictor GPU") +
           "; full delegation; CPU excluded; KV tensor-buffer feedback; " +
           (use_fp16_ ? "FP16 compute requested" : "FP32 compute requested") +
           "; KV buffer type=" + std::to_string(cache_buffer_type_) +
           "; native_compile_ms=" + std::to_string(compile_ms_);
  }

  void Reset() { primary_.next_position = 0; }

  void ResetSecondary() { secondary_.next_position = 0; }

  jfloatArray Step(JNIEnv* env, jfloatArray embedding, jfloatArray cosine, jfloatArray sine, int position) {
    return StepLane(env, embedding, cosine, sine, position, primary_);
  }

  jfloatArray StepSecondary(JNIEnv* env, jfloatArray embedding, int position) {
    if (!talker_ || position != secondary_.next_position) {
      throw std::invalid_argument("Invalid Qwen Talker secondary position");
    }
    if (secondary_.outputs.empty()) InitializeSecondary();
    return StepLane(env, embedding, nullptr, nullptr, position, secondary_);
  }

 private:
  static constexpr int kWidth = 1024;

  struct Binding { size_t index; Owned buffer; };
  struct Cache {
    size_t input;
    size_t output;
    bool transposed;
    Owned initial;
  };

  using CacheOutputs = std::array<Owned, 2>;
  struct Lane {
    std::vector<CacheOutputs> outputs;
    int next_position = 0;
  };

  void InitializeSecondary() {
    const auto cache_shape = {1, 8, cache_length_, 128};
    const auto value_shape = {1, 8, 128, cache_length_};
    std::vector<CacheOutputs> outputs;
    outputs.reserve(cache_.size());
    for (size_t index = 0; index < cache_.size(); ++index) {
      const auto& cache = cache_[index];
      const auto shape = cache.transposed ? value_shape : cache_shape;
      CacheOutputs buffers{MakeBuffer(signature_, false, cache.output, shape),
                           MakeBuffer(signature_, false, cache.output, shape)};
      for (size_t parity = 0; parity < buffers.size(); ++parity) {
        int primary_type = 0;
        int secondary_type = 0;
        Check(api_.GetTensorBufferType(primary_.outputs[index][parity].get(), &primary_type),
              "primary Talker KV buffer type");
        Check(api_.GetTensorBufferType(buffers[parity].get(), &secondary_type), "secondary Talker KV buffer type");
        if (primary_type == 0 || primary_type != secondary_type) {
          throw std::runtime_error("Incompatible secondary Talker KV buffer type");
        }
      }
      outputs.push_back(std::move(buffers));
    }
    secondary_.outputs = std::move(outputs);
  }

  // The caller serializes dispatch and reads the shared hidden buffer before a lane can run again.
  jfloatArray StepLane(JNIEnv* env, jfloatArray embedding, jfloatArray cosine, jfloatArray sine, int position, Lane& lane) {
    if (position != lane.next_position || position >= (talker_ ? cache_length_ : 16)) {
      throw std::invalid_argument("Invalid Qwen code generator position");
    }
    if (!WriteArray<kWidth>(env, parameters_[0].buffer.get(), embedding)) return nullptr;
    std::array<float, 256> mask{};
    std::fill(mask.begin() + position + 1, mask.begin() + cache_length_, -1.0e9f);
    Write(parameters_[1].buffer.get(), mask.data(), cache_length_);
    if (talker_) {
      const int32_t index = position;
      Write(parameters_[2].buffer.get(), &index, 1);
    } else {
      if (!WriteArray<128>(env, parameters_[2].buffer.get(), cosine) ||
          !WriteArray<128>(env, parameters_[3].buffer.get(), sine)) return nullptr;
      std::array<float, 32> write_mask{};
      write_mask[position] = 1;
      Write(parameters_[4].buffer.get(), write_mask.data(), write_mask.size());
    }
    const int parity = position % 2;
    for (size_t index = 0; index < cache_.size(); ++index) {
      const auto& cache = cache_[index];
      const auto& outputs = lane.outputs[index];
      input_handles_[cache.input] = position == 0 ? cache.initial.get() : outputs[1 - parity].get();
      output_handles_[cache.output] = outputs[parity].get();
    }
    Check(api_.RunCompiledModel(compiled_.get(), signature_index_, input_handles_.size(), input_handles_.data(),
                                output_handles_.size(), output_handles_.data()), "predictor GPU invocation");
    auto result = env->NewFloatArray(kWidth);
    if (result == nullptr) return nullptr;
    void* data = nullptr;
    Check(api_.LockTensorBuffer(hidden_.get(), &data, kRead), "predictor hidden read lock");
    const auto* hidden = static_cast<const float*>(data) + (talker_ ? 3072 : 0);
    const bool finite = std::all_of(hidden, hidden + kWidth, [](float value) { return std::isfinite(value); });
    if (finite) env->SetFloatArrayRegion(result, 0, kWidth, hidden);
    Check(api_.UnlockTensorBuffer(hidden_.get()), "predictor hidden unlock");
    if (!finite) throw std::runtime_error("LiteRT predictor returned nonfinite hidden state");
    ++lane.next_position;
    return result;
  }

  Handle FindSignature(const char* expected) {
    size_t count = 0;
    const auto get_key = api_.library.Symbol<Status (*)(Handle, const char**)>("LiteRtGetSignatureKey");
    Check(api_.GetNumModelSignatures(model_.get(), &count), "code generator signature count");
    for (size_t index = 0; index < count; ++index) {
      Handle signature = nullptr;
      const char* key = nullptr;
      Check(api_.GetModelSignature(model_.get(), index, &signature), "code generator signature lookup");
      Check(get_key(signature, &key), "code generator signature name");
      if (key != nullptr && std::strcmp(key, expected) == 0) {
        signature_index_ = index;
        return signature;
      }
    }
    throw std::runtime_error(std::string("Missing Qwen code generator signature: ") + expected);
  }

  size_t FindBinding(Handle signature, bool input, const std::string& name) {
    const auto get_count = input ? api_.GetNumSignatureInputs : api_.GetNumSignatureOutputs;
    using GetName = Status (*)(Handle, size_t, const char**);
    const auto get_name = api_.library.Symbol<GetName>(input ? "LiteRtGetSignatureInputName" : "LiteRtGetSignatureOutputName");
    size_t count = 0;
    Check(get_count(signature, &count), "predictor signature binding count");
    for (size_t index = 0; index < count; ++index) {
      const char* actual = nullptr;
      Check(get_name(signature, index, &actual), "predictor binding name");
      if (actual != nullptr && name == actual) return index;
    }
    throw std::runtime_error("Missing Qwen predictor binding: " + name);
  }

  Owned MakeBuffer(Handle signature, bool input, size_t index, std::initializer_list<int> shape,
                   int element_type = kFloat32) {
    const auto get_tensor = input ? api_.GetSignatureInputTensorByIndex : api_.GetSignatureOutputTensorByIndex;
    const auto get_requirements = input ? api_.GetCompiledModelInputBufferRequirements
                                        : api_.GetCompiledModelOutputBufferRequirements;
    TensorType type{};
    Handle tensor = nullptr;
    Check(get_tensor(signature, index, &tensor), "predictor tensor lookup");
    Check(api_.GetRankedTensorType(tensor, &type), "predictor tensor type");
    if (type.element_type != element_type || type.layout.rank != shape.size() ||
        !std::equal(shape.begin(), shape.end(), type.layout.dimensions)) {
      throw std::runtime_error("Unexpected Qwen predictor tensor type or shape");
    }
    Handle requirements = nullptr;
    Handle buffer = nullptr;
    Check(get_requirements(compiled_.get(), signature_index_, index, &requirements), "predictor tensor requirements");
    Check(api_.CreateManagedTensorBufferFromRequirements(environment_.get(), &type, requirements, &buffer),
          "predictor tensor allocation");
    Owned owned(buffer, Deleter{api_.DestroyTensorBuffer});
    size_t expected_bytes = sizeof(float);
    for (const int dimension : shape) expected_bytes *= dimension;
    size_t bytes = 0;
    Check(api_.GetTensorBufferPackedSize(buffer, &bytes), "predictor tensor packed size");
    if (bytes != expected_bytes) throw std::runtime_error("Unexpected LiteRT Qwen predictor buffer size");
    return owned;
  }

  void AddInput(Handle signature, const char* name, std::initializer_list<int> shape, int type = kFloat32) {
    const size_t index = FindBinding(signature, true, name);
    parameters_.push_back({index, MakeBuffer(signature, true, index, shape, type)});
  }

  template <typename T>
  void Write(Handle buffer, const T* values, size_t count) {
    void* data = nullptr;
    Check(api_.LockTensorBuffer(buffer, &data, kWrite), "predictor tensor write lock");
    std::memcpy(data, values, count * sizeof(T));
    Check(api_.UnlockTensorBuffer(buffer), "predictor tensor unlock");
  }

  template <size_t Size>
  bool WriteArray(JNIEnv* env, Handle buffer, jfloatArray input) {
    if (input == nullptr || env->GetArrayLength(input) != Size) {
      throw std::invalid_argument("Invalid Qwen predictor input array");
    }
    std::array<float, Size> values;
    env->GetFloatArrayRegion(input, 0, Size, values.data());
    if (env->ExceptionCheck()) return false;
    if (!std::all_of(values.begin(), values.end(), [](float value) { return std::isfinite(value); })) {
      throw std::invalid_argument("Nonfinite Qwen predictor input");
    }
    Write(buffer, values.data(), values.size());
    return true;
  }

  // Destroy last; the delegate may serialize program data during teardown.
  ProgramCacheLock cache_lock_;
  Api api_;
  Owned environment_;
  Owned model_;
  Owned compiled_;
  const bool use_fp16_;
  const bool talker_;
  const int cache_length_;
  std::vector<Binding> parameters_;
  std::vector<Cache> cache_;
  Lane primary_;
  Lane secondary_;
  Owned hidden_{nullptr, Deleter{nullptr}};
  size_t hidden_index_ = 0;
  Handle signature_ = nullptr;
  size_t signature_index_ = 0;
  int cache_buffer_type_ = 0;
  int64_t compile_ms_ = 0;
  std::vector<Handle> input_handles_;
  std::vector<Handle> output_handles_;
};

std::string Path(JNIEnv* env, jbyteArray bytes, bool may_be_empty) {
  std::string path(env->GetArrayLength(bytes), '\0');
  env->GetByteArrayRegion(bytes, 0, path.size(), reinterpret_cast<jbyte*>(path.data()));
  if ((!may_be_empty && path.empty()) || path.find('\0') != std::string::npos || env->ExceptionCheck()) {
    throw std::invalid_argument("Invalid LiteRT path");
  }
  return path;
}

void Throw(JNIEnv* env, const std::exception& error) {
  if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtDecoder_openNative(
    JNIEnv* env, jobject, jbyteArray model, jbyteArray runtime_directory, jint accelerator, jint frames, jint threads,
    jboolean high_performance, jboolean require_full_gpu_delegation) {
  try {
    return reinterpret_cast<jlong>(new Decoder(Path(env, model, false), Path(env, runtime_directory, true),
                                               accelerator, frames, threads, high_performance == JNI_TRUE,
                                               require_full_gpu_delegation == JNI_TRUE));
  } catch (const std::exception& error) {
    Throw(env, error);
    return 0;
  }
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtDecoder_hardwareEvidenceNative(JNIEnv* env, jobject, jlong handle) {
  return env->NewStringUTF(reinterpret_cast<Decoder*>(handle)->evidence().c_str());
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtDecoder_runNative(JNIEnv* env, jobject, jlong handle, jlongArray codes) {
  try {
    return reinterpret_cast<Decoder*>(handle)->Run(env, codes);
  } catch (const std::exception& error) {
    Throw(env, error);
    return nullptr;
  }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtDecoder_closeNative(JNIEnv*, jobject, jlong handle) {
  delete reinterpret_cast<Decoder*>(handle);
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtPredictor_openNative(
    JNIEnv* env, jobject, jbyteArray model, jbyteArray runtime_directory, jboolean use_fp16) {
  try {
    return reinterpret_cast<jlong>(new CodeGenerator(Path(env, model, false), Path(env, runtime_directory, false),
                                                     use_fp16 == JNI_TRUE, false));
  } catch (const std::exception& error) {
    Throw(env, error);
    return 0;
  }
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtPredictor_hardwareEvidenceNative(JNIEnv* env, jobject, jlong handle) {
  return env->NewStringUTF(reinterpret_cast<CodeGenerator*>(handle)->Evidence().c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtPredictor_resetNative(JNIEnv*, jobject, jlong handle) {
  reinterpret_cast<CodeGenerator*>(handle)->Reset();
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtPredictor_stepNative(
    JNIEnv* env, jobject, jlong handle, jfloatArray embedding, jfloatArray cosine, jfloatArray sine, jint position) {
  try {
    return reinterpret_cast<CodeGenerator*>(handle)->Step(env, embedding, cosine, sine, position);
  } catch (const std::exception& error) {
    Throw(env, error);
    return nullptr;
  }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtPredictor_closeNative(JNIEnv*, jobject, jlong handle) {
  delete reinterpret_cast<CodeGenerator*>(handle);
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtTalker_openNative(
    JNIEnv* env, jobject, jbyteArray model, jbyteArray runtime_directory, jboolean use_fp16) {
  try {
    return reinterpret_cast<jlong>(new CodeGenerator(Path(env, model, false), Path(env, runtime_directory, false),
                                                     use_fp16 == JNI_TRUE, true));
  } catch (const std::exception& error) {
    Throw(env, error);
    return 0;
  }
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtTalker_openCachedNative(
    JNIEnv* env, jobject, jbyteArray model, jbyteArray runtime_directory,
    jbyteArray cache_directory, jbyteArray cache_key) {
  try {
    return reinterpret_cast<jlong>(new CodeGenerator(Path(env, model, false), Path(env, runtime_directory, false),
                                                     false, true, Path(env, cache_directory, false),
                                                     Path(env, cache_key, false)));
  } catch (const std::exception& error) {
    Throw(env, error);
    return 0;
  }
}

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtTalker_hardwareEvidenceNative(JNIEnv* env, jobject, jlong handle) {
  return Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtPredictor_hardwareEvidenceNative(env, nullptr, handle);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtTalker_resetNative(JNIEnv* env, jobject, jlong handle) {
  Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtPredictor_resetNative(env, nullptr, handle);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtTalker_stepNative(
    JNIEnv* env, jobject, jlong handle, jfloatArray embedding, jint position) {
  return Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtPredictor_stepNative(env, nullptr, handle, embedding,
                                                                           nullptr, nullptr, position);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtTalker_resetSecondaryNative(JNIEnv*, jobject, jlong handle) {
  reinterpret_cast<CodeGenerator*>(handle)->ResetSecondary();
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtTalker_stepSecondaryNative(
    JNIEnv* env, jobject, jlong handle, jfloatArray embedding, jint position) {
  try {
    return reinterpret_cast<CodeGenerator*>(handle)->StepSecondary(env, embedding, position);
  } catch (const std::exception& error) {
    Throw(env, error);
    return nullptr;
  }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtTalker_closeNative(JNIEnv* env, jobject, jlong handle) {
  Java_io_github_ninbyo02_lami_tts_LamiQwenLiteRtPredictor_closeNative(env, nullptr, handle);
}
