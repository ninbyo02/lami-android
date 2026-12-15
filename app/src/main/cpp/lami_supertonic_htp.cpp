#include "lami_supertonic_htp.h"

// Optional Android bridge for the pinned Supertonic 3 velocity estimator.
#include <HTP/QnnHtpCommon.h>
#include <HTP/QnnHtpDevice.h>
#include <QnnInterface.h>
#include <QnnSdkBuildId.h>
#include <System/QnnSystemInterface.h>
#include <android/log.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <cerrno>
#include <chrono>
#include <cinttypes>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <vector>

static_assert(QNN_API_VERSION_MAJOR == 2 && QNN_SYSTEM_API_VERSION_MAJOR == 1 &&
                  ((QNN_API_VERSION_MINOR == 39 && QNN_SYSTEM_API_VERSION_MINOR == 14) ||
                   (QNN_API_VERSION_MINOR == 33 && QNN_SYSTEM_API_VERSION_MINOR == 8)),
              "Use the QAIRT 2.50.40 or legacy 2.44 headers matching the APK runtime");

namespace lami_supertonic {
namespace {
constexpr char kTag[] = "LamiSupertonicNpu";
constexpr std::string_view kContextBuildPrefix = "v2.44.0.260225";
constexpr int32_t kLatentChannels = 144;
constexpr int32_t kTextChannels = 256;
constexpr int32_t kStyleLength = 50;
constexpr off_t kMaxContextBytes = 512L * 1024L * 1024L;
constexpr size_t kInputCount = 7;

using Clock = std::chrono::steady_clock;

double Milliseconds(Clock::duration elapsed) {
  return std::chrono::duration<double, std::milli>(elapsed).count();
}

bool IsPinnedContextBuild(const char *build) {
  return build &&
         std::string_view(build).substr(0, kContextBuildPrefix.size()) == kContextBuildPrefix;
}

struct Result {
  const char *error = nullptr;
  Qnn_ErrorHandle_t status = QNN_SUCCESS;
};

struct Shape {
  uint32_t text;
  uint32_t latent;
};

std::string ContextPath(const std::string &directory, Shape shape) {
  return directory + "/ve-edge-t" +
         std::to_string(shape.text) + "-l" + std::to_string(shape.latent) +
         ".bin";
}

Shape SelectShape(Shape utterance) {
  if (utterance.text <= 32 && utterance.latent <= 64) return {32, 64};
  if (utterance.text <= 64 && utterance.latent <= 128) return {64, 128};
  return {};
}

void CopyRows(const float *source, size_t source_width, float *destination,
              size_t destination_width, size_t channels) {
  const size_t width = std::min(source_width, destination_width);
  for (size_t i = 0; i < channels; ++i) {
    std::copy_n(source + i * source_width, width,
                destination + i * destination_width);
  }
}

struct TensorSpec {
  const char *name;
  uint32_t rank;
  std::array<uint32_t, 3> dimensions;
};

struct Utterance {
  float *latent;
  const float *text_embedding;
  const float *style;
  const float *latent_mask;
  const float *text_mask;
  int32_t steps;
};

template <typename Tensor>
bool Matches(const Tensor &tensor, const TensorSpec &spec,
             Qnn_TensorType_t type) {
  return tensor.name && std::strcmp(tensor.name, spec.name) == 0 &&
         tensor.type == type && tensor.dataType == QNN_DATATYPE_FLOAT_32 &&
         tensor.dataFormat == QNN_TENSOR_DATA_FORMAT_FLAT_BUFFER &&
         tensor.rank == spec.rank && tensor.dimensions &&
         std::equal(spec.dimensions.begin(),
                    spec.dimensions.begin() + spec.rank, tensor.dimensions);
}

bool Matches(const Qnn_Tensor_t &tensor, const TensorSpec &spec,
             Qnn_TensorType_t type) {
  if (tensor.version == QNN_TENSOR_VERSION_1) {
    return Matches(tensor.v1, spec, type);
  }
  if (tensor.version != QNN_TENSOR_VERSION_2 ||
      !Matches(tensor.v2, spec, type)) {
    return false;
  }
  const auto *dynamic = tensor.v2.isDynamicDimensions;
  return !dynamic || std::none_of(dynamic, dynamic + spec.rank,
                                  [](uint8_t dim) { return dim != 0; });
}

void Bind(Qnn_Tensor_t &tensor, const float *data, size_t size) {
  Qnn_ClientBuffer_t buffer{const_cast<float *>(data),
                            static_cast<uint32_t>(size * sizeof(float))};
  if (tensor.version == QNN_TENSOR_VERSION_1) {
    tensor.v1.memType = QNN_TENSORMEMTYPE_RAW;
    tensor.v1.clientBuf = buffer;
  } else {
    tensor.v2.memType = QNN_TENSORMEMTYPE_RAW;
    tensor.v2.clientBuf = buffer;
  }
}

bool SetDspPath(const char *native_dir) {
  if (!native_dir || !native_dir[0]) {
    return false;
  }
  std::string path(native_dir);
  if (path.find(';') != std::string::npos) {
    return false;
  }
  if (const auto *previous = std::getenv("ADSP_LIBRARY_PATH");
      previous && *previous) {
    std::string_view remaining(previous);
    while (!remaining.empty()) {
      const auto separator = remaining.find(';');
      if (remaining.substr(0, separator) == path) {
        return true;
      }
      if (separator == std::string_view::npos) {
        break;
      }
      remaining.remove_prefix(separator + 1);
    }
    path += ";";
    path += previous;
  }
  return setenv("ADSP_LIBRARY_PATH", path.c_str(), 1) == 0;
}

class ScopedPerformanceVote {
 public:
  explicit ScopedPerformanceVote(const QNN_INTERFACE_VER_TYPE &api) {
    if (!api.deviceGetInfrastructure) return;
    QnnDevice_Infrastructure_t infrastructure = nullptr;
    const auto infrastructure_status = api.deviceGetInfrastructure(&infrastructure);
    if (infrastructure_status != QNN_SUCCESS || !infrastructure ||
        infrastructure->infraType != QNN_HTP_DEVICE_INFRASTRUCTURE_TYPE_PERF) {
      LogFailure("get_infrastructure", infrastructure_status);
      return;
    }
    const auto &perf = infrastructure->perfInfra;
    if (!perf.createPowerConfigId || !perf.setPowerConfig || !perf.destroyPowerConfigId) return;
    uint32_t id = 0;
    // The default logical device uses device 0, core 0. Never use a zero
    // power-client ID because QNN treats it as a process-wide override.
    const auto create_status = perf.createPowerConfigId(0, 0, &id);
    if (create_status != QNN_SUCCESS || id == 0) {
      LogFailure("create_client", create_status);
      return;
    }
    perf_ = perf;
    id_ = id;
    const auto status = SetHighPerformance(true);
    applied_ = status == QNN_SUCCESS;
    if (!applied_) LogFailure("apply_high", status);
  }

  ~ScopedPerformanceVote() {
    if (id_ == 0) return;
    const auto restore_status = SetHighPerformance(false);
    if (restore_status != QNN_SUCCESS) LogFailure("restore_adaptive", restore_status);
    const auto status = perf_.destroyPowerConfigId(id_);
    if (status != QNN_SUCCESS) LogFailure("destroy_client", status);
  }

  ScopedPerformanceVote(const ScopedPerformanceVote &) = delete;
  ScopedPerformanceVote &operator=(const ScopedPerformanceVote &) = delete;

  bool applied() const { return applied_; }

 private:
  Qnn_ErrorHandle_t SetHighPerformance(bool high) const {
    QnnHtpPerfInfrastructure_PowerConfig_t power{};
    power.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_DCVS_V3;
    auto &dcvs = power.dcvsV3Config;
    dcvs.contextId = id_;
    dcvs.powerMode = QNN_HTP_PERF_INFRASTRUCTURE_POWERMODE_ADJUST_UP_DOWN;
    dcvs.setDcvsEnable = 1;
    dcvs.dcvsEnable = high ? 0 : 1;
    dcvs.setSleepLatency = 1;
    dcvs.sleepLatency = high ? 100 : 2000;
    dcvs.setBusParams = 1;
    dcvs.setCoreParams = 1;
    dcvs.busVoltageCornerMin = dcvs.coreVoltageCornerMin =
        high ? DCVS_VOLTAGE_VCORNER_TURBO : DCVS_VOLTAGE_VCORNER_SVS2;
    dcvs.busVoltageCornerTarget = dcvs.coreVoltageCornerTarget =
        high ? DCVS_VOLTAGE_VCORNER_TURBO : DCVS_VOLTAGE_VCORNER_SVS;
    dcvs.busVoltageCornerMax = dcvs.coreVoltageCornerMax = DCVS_VOLTAGE_VCORNER_TURBO;
    const QnnHtpPerfInfrastructure_PowerConfig_t *configs[] = {&power, nullptr};
    return perf_.setPowerConfig(id_, configs);
  }

  static void LogFailure(const char *stage, Qnn_ErrorHandle_t status) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "perf_vote_stage=%s status=%" PRIu64,
                        stage, status);
  }

  QnnHtpDevice_PerfInfrastructure_t perf_{};
  uint32_t id_ = 0;
  bool applied_ = false;
};

class Session {
 public:
  Session() = default;
  Session(const Session &) = delete;
  Session &operator=(const Session &) = delete;

  ~Session() {
    if (context_) api_.contextFree(context_, nullptr);
    if (device_) api_.deviceFree(device_);
    if (backend_) api_.backendFree(backend_);
    if (system_context_) system_api_.systemContextFree(system_context_);
    if (binary_ != MAP_FAILED) munmap(binary_, binary_size_);
    if (backend_library_) dlclose(backend_library_);
    if (system_library_) dlclose(system_library_);
  }

  Result Open(const std::string &path, const char *native_dir, Shape shape) {
    const int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd == -1) {
      return {errno == ENOENT ? "context_missing" : "context_open"};
    }
    struct stat info {};
    if (fstat(fd, &info) != 0 || !S_ISREG(info.st_mode) || info.st_size <= 0 ||
        info.st_size > kMaxContextBytes) {
      close(fd);
      return {"context_size"};
    }
    binary_size_ = static_cast<size_t>(info.st_size);
    binary_ = mmap(nullptr, binary_size_, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (binary_ == MAP_FAILED) return {"context_map"};

    if (!SetDspPath(native_dir)) return {"dsp_path"};
    if (const auto result = LoadProviders(); result.error) return result;

    auto status = system_api_.systemContextCreate(&system_context_);
    if (status != QNN_SUCCESS) return {"system_context_create", status};

    const QnnSystemContext_BinaryInfo_t *metadata = nullptr;
    Qnn_ContextBinarySize_t metadata_size = 0;
    status = system_api_.systemContextGetBinaryInfo(
        system_context_, binary_, binary_size_, &metadata, &metadata_size);
    if (status != QNN_SUCCESS || !metadata) return {"context_metadata", status};

    switch (metadata->version) {
      case QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_1:
        if (!ReadMetadata(metadata->contextBinaryInfoV1, shape))
          return {"context_signature"};
        break;
      case QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_2:
        if (!ReadMetadata(metadata->contextBinaryInfoV2, shape))
          return {"context_signature"};
        break;
      case QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_3:
        if (!ReadMetadata(metadata->contextBinaryInfoV3, shape))
          return {"context_signature"};
        break;
      default:
        return {"context_metadata_version"};
    }

    status = api_.backendCreate(nullptr, nullptr, &backend_);
    if (status != QNN_SUCCESS) return {"backend_create", status};
    status = api_.deviceCreate(nullptr, nullptr, &device_);
    if (status != QNN_SUCCESS) return {"device_create", status};
    status = api_.contextCreateFromBinary(backend_, device_, nullptr, binary_,
                                          binary_size_, &context_, nullptr);
    if (status != QNN_SUCCESS) return {"context_create", status};
    status = api_.graphRetrieve(context_, graph_name_, &graph_);
    if (status != QNN_SUCCESS) return {"graph_retrieve", status};

    path_ = path;
    return {};
  }

  bool MatchesPath(const std::string &path) const { return path_ == path; }

  Result Denoise(Shape shape, Shape actual, const Utterance &utterance,
                 Clock::duration &execute_time, bool &high_performance) {
    const size_t latent_size =
        static_cast<size_t>(kLatentChannels) * shape.latent;
    const size_t text_size = static_cast<size_t>(kTextChannels) * shape.text;
    constexpr size_t style_size = kStyleLength * kTextChannels;
    std::vector<float> current(latent_size);
    std::vector<float> next(latent_size);
    std::vector<float> text_embedding(text_size);
    std::vector<float> latent_mask(shape.latent);
    std::vector<float> text_mask(shape.text);
    CopyRows(utterance.latent, actual.latent, current.data(), shape.latent,
             kLatentChannels);
    CopyRows(utterance.text_embedding, actual.text, text_embedding.data(),
             shape.text, kTextChannels);
    std::copy_n(utterance.latent_mask, actual.latent, latent_mask.begin());
    std::copy_n(utterance.text_mask, actual.text, text_mask.begin());
    float step = 0.f;
    const float total_steps = static_cast<float>(utterance.steps);

    // Bind local descriptor copies. The runtime cache never stores caller
    // buffers.
    auto inputs = inputs_;
    auto output = output_;
    Bind(inputs[input_indices_[1]], text_embedding.data(), text_size);
    Bind(inputs[input_indices_[2]], utterance.style, style_size);
    Bind(inputs[input_indices_[3]], latent_mask.data(), shape.latent);
    Bind(inputs[input_indices_[4]], text_mask.data(), shape.text);
    Bind(inputs[input_indices_[5]], &step, 1);
    Bind(inputs[input_indices_[6]], &total_steps, 1);
    {
      const ScopedPerformanceVote vote(api_);
      high_performance = vote.applied();
      for (int32_t i = 0; i < utterance.steps; ++i) {
        step = static_cast<float>(i);
        Bind(inputs[input_indices_[0]], current.data(), latent_size);
        Bind(output, next.data(), latent_size);
        const auto start = Clock::now();
        const auto status = api_.graphExecute(
            graph_, inputs.data(), inputs.size(), &output, 1, nullptr, nullptr);
        execute_time += Clock::now() - start;
        if (status != QNN_SUCCESS) return {"graph_execute", status};
        if (shape.latent > actual.latent) {
          for (int32_t channel = 0; channel < kLatentChannels; ++channel) {
            // Discard the padded output on every iteration.
            const auto row = next.begin() + channel * shape.latent;
            std::fill(row + actual.latent, row + shape.latent, 0.f);
          }
        }
        current.swap(next);
      }
    }
    if (!std::all_of(current.begin(), current.end(),
                     [](float sample) { return std::isfinite(sample); })) {
      return {"nonfinite_output"};
    }
    CopyRows(current.data(), shape.latent, utterance.latent, actual.latent,
             kLatentChannels);
    return {};
  }

 private:
  Result LoadProviders() {
    backend_library_ = dlopen("libQnnHtp.so", RTLD_NOW | RTLD_LOCAL);
    system_library_ = dlopen("libQnnSystem.so", RTLD_NOW | RTLD_LOCAL);
    if (!backend_library_ || !system_library_) return {"qnn_library"};
    const auto get_backend =
        reinterpret_cast<decltype(&QnnInterface_getProviders)>(
            dlsym(backend_library_, "QnnInterface_getProviders"));
    const auto get_system =
        reinterpret_cast<decltype(&QnnSystemInterface_getProviders)>(
            dlsym(system_library_, "QnnSystemInterface_getProviders"));
    if (!get_backend || !get_system) return {"qnn_provider_symbol"};

    const QnnInterface_t **backends = nullptr;
    uint32_t count = 0;
    auto status = get_backend(&backends, &count);
    if (status != QNN_SUCCESS || !backends) return {"backend_provider", status};
    for (uint32_t i = 0; i < count; ++i) {
      const auto *provider = backends[i];
      if (provider && provider->backendId == QNN_BACKEND_ID_HTP &&
          provider->apiVersion.coreApiVersion.major == QNN_API_VERSION_MAJOR &&
          provider->apiVersion.coreApiVersion.minor == QNN_API_VERSION_MINOR) {
        api_ = provider->QNN_INTERFACE_VER_NAME;
        break;
      }
    }
    if (!api_.backendGetBuildId || !api_.backendCreate || !api_.backendFree ||
        !api_.deviceCreate || !api_.deviceFree ||
        !api_.contextCreateFromBinary || !api_.contextFree ||
        !api_.graphRetrieve || !api_.graphExecute) {
      return {"backend_api_version"};
    }
    const char *build = nullptr;
    status = api_.backendGetBuildId(&build);
    if (status != QNN_SUCCESS || !build || std::string_view(build) != QNN_SDK_BUILD_ID) {
      return {"backend_build", status};
    }

    const QnnSystemInterface_t **systems = nullptr;
    count = 0;
    status = get_system(&systems, &count);
    if (status != QNN_SUCCESS || !systems) return {"system_provider", status};
    for (uint32_t i = 0; i < count; ++i) {
      const auto *provider = systems[i];
      if (provider &&
          provider->systemApiVersion.major == QNN_SYSTEM_API_VERSION_MAJOR &&
          provider->systemApiVersion.minor == QNN_SYSTEM_API_VERSION_MINOR) {
        system_api_ = provider->QNN_SYSTEM_INTERFACE_VER_NAME;
        break;
      }
    }
    if (!system_api_.systemContextCreate ||
        !system_api_.systemContextGetBinaryInfo ||
        !system_api_.systemContextFree) {
      return {"system_api_version"};
    }
    return {};
  }

  template <typename Metadata>
  bool ReadMetadata(const Metadata &metadata, Shape shape) {
    if (metadata.backendId != QNN_BACKEND_ID_HTP ||
        !IsPinnedContextBuild(metadata.buildId) || metadata.numGraphs != 1 ||
        !metadata.graphs) {
      return false;
    }
    const auto &graph = metadata.graphs[0];
    switch (graph.version) {
      case QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_1:
        return ReadGraph(graph.graphInfoV1, shape);
      case QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_2:
        return ReadGraph(graph.graphInfoV2, shape);
      case QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_3:
        return ReadGraph(graph.graphInfoV3, shape);
      default:
        return false;
    }
  }

  template <typename Graph>
  bool ReadGraph(const Graph &graph, Shape shape) {
    const std::array<TensorSpec, kInputCount> specs{{
        {"noisy_latent", 3, {1, kLatentChannels, shape.latent}},
        {"text_emb", 3, {1, kTextChannels, shape.text}},
        {"style_ttl", 3, {1, kStyleLength, kTextChannels}},
        {"latent_mask", 3, {1, 1, shape.latent}},
        {"text_mask", 3, {1, 1, shape.text}},
        {"current_step", 1, {1}},
        {"total_step", 1, {1}},
    }};
    const TensorSpec output_spec{
        "denoised_latent", 3, {1, kLatentChannels, shape.latent}};
    if (!graph.graphName || std::strcmp(graph.graphName, "model") != 0 ||
        graph.numGraphInputs != specs.size() || graph.numGraphOutputs != 1 ||
        !graph.graphInputs || !graph.graphOutputs ||
        !Matches(graph.graphOutputs[0], output_spec,
                 QNN_TENSOR_TYPE_APP_READ)) {
      return false;
    }
    for (size_t i = 0; i < specs.size(); ++i) {
      const auto *first = graph.graphInputs;
      const auto *last = first + graph.numGraphInputs;
      const auto *tensor =
          std::find_if(first, last, [&](const auto &candidate) {
            return Matches(candidate, specs[i], QNN_TENSOR_TYPE_APP_WRITE);
          });
      if (tensor == last) return false;
      input_indices_[i] = static_cast<size_t>(tensor - first);
    }
    std::copy_n(graph.graphInputs, specs.size(), inputs_.begin());
    output_ = graph.graphOutputs[0];
    graph_name_ = graph.graphName;
    return true;
  }

  std::string path_;
  void *backend_library_ = nullptr;
  void *system_library_ = nullptr;
  void *binary_ = MAP_FAILED;
  size_t binary_size_ = 0;
  QNN_INTERFACE_VER_TYPE api_{};
  QNN_SYSTEM_INTERFACE_VER_TYPE system_api_{};
  Qnn_BackendHandle_t backend_ = nullptr;
  Qnn_DeviceHandle_t device_ = nullptr;
  Qnn_ContextHandle_t context_ = nullptr;
  QnnSystemContext_Handle_t system_context_ = nullptr;
  Qnn_GraphHandle_t graph_ = nullptr;
  const char *graph_name_ = nullptr;
  std::array<Qnn_Tensor_t, kInputCount> inputs_{};
  std::array<size_t, kInputCount> input_indices_{};
  Qnn_Tensor_t output_{};
};

std::mutex session_mutex;
std::unique_ptr<Session> session;
const void *session_owner = nullptr;

bool Fallback(Result result, int64_t text, int32_t latent, int32_t steps) {
  __android_log_print(ANDROID_LOG_WARN, kTag,
                      "backend=cpu latent_frames=%d text_tokens=%" PRId64
                      " steps=%d reason=%s status=%" PRIu64,
                      latent, text, steps, result.error, result.status);
  return false;
}
}  // namespace

bool Denoise(const void *owner, const char *context_dir, const char *native_dir,
             int32_t text, int32_t latent, int32_t steps, float *noisy_latent,
             const float *text_embedding, const float *style,
             const float *latent_mask, const float *text_mask) noexcept {
  if (!owner || !context_dir || !*context_dir || text <= 0 || latent <= 0 ||
      steps != 5 || !noisy_latent || !text_embedding || !style || !latent_mask ||
      !text_mask) {
    return Fallback({"unsupported_input"}, text, latent, steps);
  }
  try {
    const Shape actual{static_cast<uint32_t>(text),
                       static_cast<uint32_t>(latent)};
    const Shape shape = SelectShape(actual);
    if (shape.text == 0) return Fallback({"unsupported_shape"}, text, latent, steps);

    // Boundary-corrected contexts use zero padding outside the actual masks.
    const auto valid = [](float mask) { return mask == 1.f; };
    if (!std::all_of(latent_mask, latent_mask + latent, valid) ||
        !std::all_of(text_mask, text_mask + text, valid)) {
      return Fallback({"edge_mask"}, text, latent, steps);
    }

    const Utterance utterance{noisy_latent, text_embedding, style,
                              latent_mask,  text_mask,      steps};
    const auto started = Clock::now();
    const auto path = ContextPath(context_dir, shape);
    std::lock_guard<std::mutex> guard(session_mutex);
    const auto open_start = Clock::now();
    const bool warm = session && session_owner == owner && session->MatchesPath(path);
    if (!warm) {
      session.reset();
      session_owner = nullptr;
      auto candidate = std::make_unique<Session>();
      if (const auto result =
              candidate->Open(path, native_dir, shape);
          result.error) {
        return Fallback(result, text, latent, steps);
      }
      session = std::move(candidate);
      session_owner = owner;
    }
    const auto run_start = Clock::now();
    Clock::duration execute_time{};
    bool high_performance = false;
    if (const auto result =
            session->Denoise(shape, actual, utterance, execute_time, high_performance);
        result.error) {
      session.reset();
      session_owner = nullptr;
      return Fallback(result, text, latent, steps);
    }
    __android_log_print(
        ANDROID_LOG_INFO, kTag,
        "backend=npu latent_frames=%d text_tokens=%d bucket_latent=%u "
        "bucket_text=%u steps=%d warm=%d load_ms=%.3f execute_ms=%.3f total_ms=%.3f "
        "perf_vote=%s",
        latent, text, shape.latent, shape.text, steps, warm,
        Milliseconds(run_start - open_start), Milliseconds(execute_time),
        Milliseconds(Clock::now() - started), high_performance ? "high" : "default");
    return true;
  } catch (...) {
    return Fallback({"native_exception"}, text, latent, steps);
  }
}

void Release(const void *owner) noexcept {
  const std::lock_guard<std::mutex> guard(session_mutex);
  if (session_owner == owner) {
    session.reset();
    session_owner = nullptr;
  }
}

void LogFallback(const char *reason, int64_t text, int32_t latent,
                 int32_t steps) noexcept {
  Fallback({reason}, text, latent, steps);
}

#ifdef LAMI_SUPERTONIC_WARMUP
bool Prepare(const void *owner, const char *context_dir, const char *native_dir,
             bool run_graph) noexcept {
  if (!owner || !context_dir || !*context_dir || !native_dir || !*native_dir) return false;
  constexpr Shape fixture{15, 22};
  constexpr int32_t steps = 5;
  const Shape bucket = SelectShape(fixture);
  const auto started = Clock::now();
  const char *mode = run_graph ? "warm_run" : "open_only";
  try {
    const auto path = ContextPath(context_dir, bucket);
    std::lock_guard<std::mutex> guard(session_mutex);
    if (session && (session_owner != owner || !session->MatchesPath(path))) {
      __android_log_print(ANDROID_LOG_INFO, kTag, "prepare mode=%s status=busy", mode);
      return false;
    }
    const bool was_open = session != nullptr;
    if (!was_open) {
      auto candidate = std::make_unique<Session>();
      if (const auto result = candidate->Open(path, native_dir, bucket); result.error) {
        __android_log_print(ANDROID_LOG_WARN, kTag, "prepare mode=%s status=failed reason=%s", mode, result.error);
        return false;
      }
      session = std::move(candidate);
      session_owner = owner;
    }
    const auto opened = Clock::now();
    Clock::duration execute_time{};
    bool high_performance = false;
    if (run_graph) {
      // Only initialize the execution path. These tensors do not contain speech or user data.
      std::vector<float> latent(kLatentChannels * fixture.latent, 0.01f);
      const std::vector<float> embedding(kTextChannels * fixture.text, 0.01f);
      const std::vector<float> style(kStyleLength * kTextChannels, 0.01f);
      const std::vector<float> latent_mask(fixture.latent, 1.f);
      const std::vector<float> text_mask(fixture.text, 1.f);
      const Utterance input{latent.data(), embedding.data(), style.data(), latent_mask.data(), text_mask.data(), steps};
      if (const auto result = session->Denoise(bucket, fixture, input, execute_time, high_performance); result.error) {
        session.reset();
        session_owner = nullptr;
        __android_log_print(ANDROID_LOG_WARN, kTag, "prepare mode=%s status=failed reason=%s", mode, result.error);
        return false;
      }
    }
    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "prepare mode=%s status=ready reused=%d load_ms=%.3f execute_ms=%.3f total_ms=%.3f perf_vote=%s",
                        mode, was_open, Milliseconds(opened - started), Milliseconds(execute_time),
                        Milliseconds(Clock::now() - started), high_performance ? "high" : "default");
    return true;
  } catch (...) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "prepare mode=%s status=failed reason=native_exception", mode);
    return false;
  }
}
#endif

}  // namespace lami_supertonic
