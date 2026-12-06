#include <QnnInterface.h>
#include <QnnSystemInterface.h>
#include <HTP/QnnHtpCommon.h>
#include <HTP/QnnHtpSystemContext.h>

#include <algorithm>
#include <array>
#include <chrono>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <fstream>
#include <iostream>
#include <limits>
#include <memory>
#include <numeric>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
using Clock = std::chrono::steady_clock;
constexpr int kLayers = 5, kHeads = 8, kDepth = 128, kSlots = 16, kWidth = 1024;
constexpr int kRows = kLayers * kHeads;
constexpr int kPast = kSlots - 1;
constexpr int kInputFrame = kWidth + 2 * kDepth;
constexpr int kDelta = kRows * kDepth;
constexpr int kState = kWidth + 2 * kDelta;

void check(Qnn_ErrorHandle_t status, const char* operation) {
    if (status != QNN_SUCCESS) {
        throw std::runtime_error(std::string(operation) + " failed, QNN status " + std::to_string(status));
    }
}
void logger(const char* format, QnnLog_Level_t, uint64_t, va_list args) {
    vfprintf(stderr, format, args);
    fputc('\n', stderr);
}

class Library {
public:
    explicit Library(const char* path) : handle_(dlopen(path, RTLD_LOCAL | RTLD_NOW)) {
        if (!handle_) throw std::runtime_error(dlerror());
    }
    ~Library() { dlclose(handle_); }
    Library(const Library&) = delete;
    Library& operator=(const Library&) = delete;

    template<class Fn> Fn symbol(const char* name) const {
        auto result = reinterpret_cast<Fn>(dlsym(handle_, name));
        if (!result) throw std::runtime_error(dlerror());
        return result;
    }
private:
    void* handle_;
};

template<class T>
std::vector<T> read_file(const char* path) {
    std::ifstream input(path, std::ios::binary | std::ios::ate);
    const auto bytes = input.tellg();
    if (bytes <= 0 || bytes % sizeof(T)) throw std::runtime_error(std::string("Invalid file ") + path);
    std::vector<T> data(static_cast<size_t>(bytes) / sizeof(T));
    input.seekg(0);
    if (!input.read(reinterpret_cast<char*>(data.data()), bytes)) {
        throw std::runtime_error(std::string("Cannot read ") + path);
    }
    return data;
}

struct Signature {
    const char* name;
    std::vector<uint32_t> shape;
};
const std::array<Signature, 6> input_signatures{{
    {"hidden", {1,kWidth}}, {"keys", {kLayers,kHeads,kPast,kDepth}},
    {"values", {kLayers,kHeads,kPast,kDepth}}, {"cosine", {1,1,kDepth}},
    {"sine", {1,1,kDepth}}, {"mask", {1,1,kSlots}},
}};
const std::array<Signature, 3> output_signatures{{
    {"next_hidden", {1,kWidth}}, {"next_keys", {kLayers,kHeads,1,kDepth}},
    {"next_values", {kLayers,kHeads,1,kDepth}},
}};

class Session {
public:
    explicit Session(const char* path)
        : htp_("libQnnHtp.so"), system_("libQnnSystem.so"), blob_(read_file<char>(path)) {}

    void open() {
        const QnnInterface_t** htp = nullptr;
        uint32_t count = 0;
        check(htp_.symbol<decltype(&QnnInterface_getProviders)>("QnnInterface_getProviders")(&htp, &count),
              "HTP provider enumeration");
        for (uint32_t i = 0; i < count; ++i) {
            if (htp[i]->backendId == QNN_BACKEND_ID_HTP &&
                htp[i]->apiVersion.coreApiVersion.major == QNN_API_VERSION_MAJOR &&
                htp[i]->apiVersion.coreApiVersion.minor >= QNN_API_VERSION_MINOR) {
                api_ = &htp[i]->QNN_INTERFACE_VER_NAME;
                break;
            }
        }
        if (!api_) throw std::runtime_error("Compatible HTP provider missing");
        const QnnSystemInterface_t** systems = nullptr;
        check(system_.symbol<decltype(&QnnSystemInterface_getProviders)>("QnnSystemInterface_getProviders")(
                  &systems, &count), "System provider enumeration");
        for (uint32_t i = 0; i < count; ++i) {
            if (systems[i]->systemApiVersion.major == QNN_SYSTEM_API_VERSION_MAJOR &&
                systems[i]->systemApiVersion.minor >= QNN_SYSTEM_API_VERSION_MINOR) {
                sys_api_ = &systems[i]->QNN_SYSTEM_INTERFACE_VER_NAME;
                break;
            }
        }
        if (!sys_api_) throw std::runtime_error("Compatible System provider missing");
        check(sys_api_->systemContextCreate(&metadata_), "System creation");
        const QnnSystemContext_BinaryInfo_t* info = nullptr;
        check(sys_api_->systemContextGetMetaData(metadata_, blob_.data(), blob_.size(), &info), "Context metadata");
        if (info->version != QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_3) {
            throw std::runtime_error("Unexpected binary metadata version");
        }
        const auto& metadata = info->contextBinaryInfoV3;
        if (metadata.backendId != QNN_BACKEND_ID_HTP || metadata.socModel != 69 || metadata.numGraphs != 1 ||
            !metadata.graphs || metadata.graphs->version != QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_3 ||
            metadata.contextMetadataSize < sizeof(QnnHtpSystemContext_ContextBlobInfo_t) ||
            !metadata.contextMetadata) {
            throw std::runtime_error("Expected one SM8750 HTP graph");
        }
        const auto& dsp = *static_cast<const QnnHtpSystemContext_ContextBlobInfo_t*>(metadata.contextMetadata);
        if (dsp.version != QNN_SYSTEM_CONTEXT_HTP_CONTEXT_INFO_BLOB_VERSION_V1 ||
            dsp.contextBinaryContextBlobInfoV1.dspArch != 79) {
            throw std::runtime_error("Expected V79 HTP");
        }
        const auto& graph = metadata.graphs->graphInfoV3;
        if (!graph.graphName || std::strcmp(graph.graphName, "model") != 0) {
            throw std::runtime_error("Unexpected HTP graph name");
        }
        load_signature(graph.graphInputs, graph.numGraphInputs, input_signatures, inputs_, input_dimensions_);
        load_signature(graph.graphOutputs, graph.numGraphOutputs, output_signatures, outputs_, output_dimensions_);
        // Metadata fields are copied into owned tensors; release the source now.
        check(sys_api_->systemContextFree(metadata_), "Metadata release");
        metadata_ = nullptr;
        std::cerr << "metadata_owned=true, api_major=" << QNN_API_VERSION_MAJOR
                  << ", api_minor=" << QNN_API_VERSION_MINOR << '\n';
        const auto start = Clock::now();
        check(api_->logCreate(logger, QNN_LOG_LEVEL_WARN, &log_), "HTP log creation");
        check(api_->backendCreate(log_, nullptr, &backend_), "HTP backend creation");
        check(api_->deviceCreate(log_, nullptr, &device_), "HTP device creation");
        check(api_->contextCreateFromBinary(backend_, device_, nullptr, blob_.data(), blob_.size(),
                                            &context_, nullptr), "HTP context restore");
        check(api_->graphRetrieve(context_, "model", &graph_), "HTP graph retrieval");
        std::cerr << "backend=HTP_v79, context_open_ms="
                  << std::chrono::duration<double, std::milli>(Clock::now() - start).count() << '\n';
    }

    ~Session() {
        if (context_) api_->contextFree(context_, nullptr);
        if (device_) api_->deviceFree(device_);
        if (backend_) api_->backendFree(backend_);
        if (log_) api_->logFree(log_);
        if (metadata_) sys_api_->systemContextFree(metadata_);
    }

    double execute(const std::array<const float*, 6>& inputs, const std::array<float*, 3>& outputs) {
        bind(inputs_, inputs, input_signatures);
        bind(outputs_, outputs, output_signatures);
        const auto start = Clock::now();
        check(api_->graphExecute(graph_, inputs_.data(), inputs_.size(), outputs_.data(), outputs_.size(),
                                 nullptr, nullptr), "HTP graph execution");
        return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
    }

private:
    template<size_t N>
    static void load_signature(const Qnn_Tensor_t* graph_tensors, uint32_t count,
                               const std::array<Signature, N>& signatures, std::array<Qnn_Tensor_t, N>& dest,
                               std::array<std::vector<uint32_t>, N>& dimensions) {
        if (!graph_tensors || count != N) throw std::runtime_error("Unexpected tensor count");
        for (size_t i = 0; i < N; ++i) {
            const auto& wanted = signatures[i];
            const auto* found = std::find_if(graph_tensors, graph_tensors + count, [&](const Qnn_Tensor_t& tensor) {
                return tensor.version == QNN_TENSOR_VERSION_2 && tensor.v2.name &&
                       std::strcmp(tensor.v2.name, wanted.name) == 0;
            });
            if (found == graph_tensors + count || found->v2.dataType != QNN_DATATYPE_FLOAT_32 ||
                found->v2.rank != wanted.shape.size() ||
                !std::equal(wanted.shape.begin(), wanted.shape.end(), found->v2.dimensions)) {
                throw std::runtime_error(std::string("Unexpected FP32 tensor ") + wanted.name);
            }
            // Do not propagate metadata-owned pointers or runtime-only fields.
            dimensions[i] = wanted.shape;
            dest[i] = QNN_TENSOR_INIT;
            dest[i].version = QNN_TENSOR_VERSION_2;
            dest[i].v2 = QNN_TENSOR_V2_INIT;
            auto& out = dest[i].v2;
            out.id = found->v2.id;
            out.name = wanted.name;
            out.type = found->v2.type;
            out.dataFormat = found->v2.dataFormat;
            out.dataType = found->v2.dataType;
            out.rank = static_cast<uint32_t>(dimensions[i].size());
            out.dimensions = dimensions[i].data();
            out.memType = QNN_TENSORMEMTYPE_RAW;
            std::cerr << "tensor=" << out.name << ", id=" << out.id
                      << ", rank=" << out.rank << ", type=" << out.type << '\n';
        }
    }
    template<class Pointer, size_t N>
    static void bind(std::array<Qnn_Tensor_t, N>& tensors, const std::array<Pointer, N>& buffers,
                     const std::array<Signature, N>& signatures) {
        for (size_t i = 0; i < N; ++i) {
            const auto& dims = signatures[i].shape;
            const auto bytes = std::accumulate(dims.begin(), dims.end(), uint32_t(sizeof(float)),
                                               std::multiplies<uint32_t>());
            tensors[i].v2.memType = QNN_TENSORMEMTYPE_RAW;
            tensors[i].v2.clientBuf = {const_cast<float*>(buffers[i]), bytes};
        }
    }

    Library htp_, system_;
    std::vector<char> blob_;
    const QNN_INTERFACE_VER_TYPE* api_ = nullptr;
    const QNN_SYSTEM_INTERFACE_VER_TYPE* sys_api_ = nullptr;
    QnnSystemContext_Handle_t metadata_ = nullptr;
    Qnn_LogHandle_t log_ = nullptr;
    Qnn_BackendHandle_t backend_ = nullptr;
    Qnn_DeviceHandle_t device_ = nullptr;
    Qnn_ContextHandle_t context_ = nullptr;
    Qnn_GraphHandle_t graph_ = nullptr;
    std::array<std::vector<uint32_t>, 6> input_dimensions_;
    std::array<std::vector<uint32_t>, 3> output_dimensions_;
    std::array<Qnn_Tensor_t, 6> inputs_{};
    std::array<Qnn_Tensor_t, 3> outputs_{};
};

int replay(const char* context, const char* capture_path, const char* teacher_path, const std::string& stem) {
    const auto capture = read_file<float>(capture_path);
    const auto teacher = read_file<float>(teacher_path);
    if (capture.size() % (kSlots * kInputFrame) || teacher.size() / kState != capture.size() / kInputFrame) {
        throw std::runtime_error("Unexpected capture or teacher shapes");
    }
    const size_t frames = capture.size() / (kSlots * kInputFrame);
    Session session(context);
    session.open();
    std::ofstream timings(stem + ".csv"), forced(stem + ".forced.f32", std::ios::binary),
                  stateful(stem + ".stateful.f32", std::ios::binary);
    timings << "repeat,mode,frame,position,graph_ms,step_ms\n";
    std::vector<float> keys(kRows * kPast * kDepth), values(kRows * kPast * kDepth);
    std::array<float, kSlots> mask;
    std::array<float, kState> output;
    const char* repetitions = std::getenv("LAMI_NPU_REPEATS");
    const int count = repetitions ? std::stoi(repetitions) : 2;
    if (count < 1 || count > 8) throw std::runtime_error("Expected 1..8 repetitions");
    for (int rep = 0; rep < count; ++rep) {
        for (size_t frame = 0; frame < frames; ++frame) {
            for (int j = 0; j < 2; ++j) {
                const int mode = (rep + frame + j) % 2;
                std::fill(keys.begin(), keys.end(), 0.0f);
                std::fill(values.begin(), values.end(), 0.0f);
                for (int position = 0; position < kSlots; ++position) {
                    const auto begin = Clock::now();
                    const size_t row = frame * kSlots + position;
                    const auto* input = capture.data() + row * kInputFrame;
                    mask.fill(-24.0f);
                    std::fill_n(mask.begin(), position, 0.0f);
                    mask.back() = 0.0f;
                    const double graph_ms = session.execute(
                        {input, keys.data(), values.data(), input + kWidth, input + kWidth + kDepth, mask.data()},
                        {output.data(), output.data() + kWidth, output.data() + kWidth + kDelta});
                    if (position < kPast) {
                        const float* supplied = mode == 0 ? teacher.data() + row * kState : output.data();
                        for (int head = 0; head < kRows; ++head) {
                            const size_t cache = (head * kPast + position) * kDepth;
                            std::copy_n(supplied + kWidth + head * kDepth, kDepth, keys.data() + cache);
                            std::copy_n(supplied + kWidth + kDelta + head * kDepth, kDepth, values.data() + cache);
                        }
                    }
                    const double step_ms = std::chrono::duration<double, std::milli>(Clock::now() - begin).count();
                    timings << rep << ',' << mode << ',' << frame << ',' << position << ','
                            << graph_ms << ',' << step_ms << '\n';
                    if (rep == 0) {
                        auto& destination = mode == 0 ? forced : stateful;
                        destination.write(reinterpret_cast<const char*>(output.data()), output.size() * sizeof(float));
                    }
                }
            }
        }
    }
    if (!forced || !stateful || !timings) throw std::runtime_error("Cannot write HTP replay outputs");
    return 0;
}
}
int main(int argc, char** argv) {
    try {
        if (argc != 5) {
            std::cerr << "Usage " << argv[0] << " CONTEXT REPLAY_INPUT TEACHER_STATE OUTPUT_STEM\n";
            return 2;
        }
        return replay(argv[1], argv[2], argv[3], argv[4]);
    } catch (const std::exception& e) {
        std::cerr << e.what() << '\n';
        return 1;
    }
}
