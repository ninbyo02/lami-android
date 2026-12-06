#include <android/log.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <array>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <stdexcept>
#include <string>
#include <string_view>

#include "HTP/QnnHtpCommon.h"
#include "HTP/QnnHtpSystemContext.h"
#include "QnnInterface.h"
#include "QnnSdkBuildId.h"
#include "System/QnnSystemInterface.h"

namespace {

constexpr char kLogTag[] = "LayaHtp";
constexpr char kGraphName[] = "laya_enc87_finite_qnn";
constexpr uint32_t kSm8750 = 69;
constexpr uint32_t kV79 = 79;
constexpr size_t kSequence = 256;
constexpr size_t kChoices = 5;
constexpr size_t kActions = 2;
constexpr jint kVocabulary = 256000;

// Keep the JNI, HTP runtime and compiled context on one tested QAIRT build.
static_assert(std::string_view(QNN_SDK_BUILD_ID) == "v2.50.40.260831140417",
              "Laya requires QAIRT 2.50.40.260831 headers");
static_assert(QNN_API_VERSION_MAJOR == 2 && QNN_API_VERSION_MINOR == 39);
static_assert(QNN_HTP_API_VERSION_MAJOR == 5 && QNN_HTP_API_VERSION_MINOR == 50);

static_assert(sizeof(jboolean) == sizeof(uint8_t));
static_assert(sizeof(jint) == sizeof(int32_t));

void Check(Qnn_ErrorHandle_t status, const char* operation) {
    if (status != QNN_SUCCESS) {
        throw std::runtime_error(std::string(operation) + " failed: " + std::to_string(status));
    }
}

void QnnLog(const char* format, QnnLog_Level_t level, uint64_t, va_list args) {
    __android_log_vprint(level == QNN_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR : ANDROID_LOG_WARN,
                         kLogTag, format, args);
}

class Library {
public:
    explicit Library(const std::string& path) : handle_(dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL)) {
        if (!handle_) {
            const char* message = dlerror();
            throw std::runtime_error("Could not load " + path + ": " + (message ? message : "unknown error"));
        }
    }

    ~Library() { dlclose(handle_); }

    template <typename Function>
    Function Symbol(const char* name) const {
        auto function = reinterpret_cast<Function>(dlsym(handle_, name));
        if (!function) throw std::runtime_error(std::string("Missing QNN API: ") + name);
        return function;
    }

    Library(const Library&) = delete;
    Library& operator=(const Library&) = delete;

private:
    void* handle_;
};

class MappedContext {
public:
    explicit MappedContext(const std::string& path) {
        const int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
        if (fd < 0) throw std::runtime_error("Could not open Laya context file");
        struct stat metadata {};
        if (fstat(fd, &metadata) != 0 || !S_ISREG(metadata.st_mode) || metadata.st_size <= 0) {
            close(fd);
            throw std::runtime_error("Invalid Laya context file");
        }
        size_ = static_cast<size_t>(metadata.st_size);
        address_ = mmap(nullptr, size_, PROT_READ, MAP_PRIVATE, fd, 0);
        close(fd);
        if (address_ == MAP_FAILED) throw std::runtime_error("Could not map Laya context file");
    }

    ~MappedContext() { munmap(address_, size_); }

    const void* data() const { return address_; }
    size_t size() const { return size_; }

    MappedContext(const MappedContext&) = delete;
    MappedContext& operator=(const MappedContext&) = delete;

private:
    void* address_;
    size_t size_;
};

const QnnInterface_t& HtpProvider(const Library& library) {
    const QnnInterface_t** providers = nullptr;
    uint32_t count = 0;
    Check(library.Symbol<decltype(&QnnInterface_getProviders)>("QnnInterface_getProviders")(
        &providers, &count), "QNN HTP provider enumeration");
    for (uint32_t index = 0; providers && index < count; ++index) {
        const auto* provider = providers[index];
        if (provider && provider->backendId == QNN_BACKEND_ID_HTP &&
            provider->apiVersion.coreApiVersion.major == QNN_API_VERSION_MAJOR &&
            provider->apiVersion.coreApiVersion.minor >= QNN_API_VERSION_MINOR &&
            provider->apiVersion.backendApiVersion.major == QNN_HTP_API_VERSION_MAJOR &&
            provider->apiVersion.backendApiVersion.minor == QNN_HTP_API_VERSION_MINOR) {
            return *provider;
        }
    }
    throw std::runtime_error("Laya requires the QAIRT 2.50.40 HTP provider");
}

const QnnSystemInterface_t& SystemProvider(const Library& library) {
    const QnnSystemInterface_t** providers = nullptr;
    uint32_t count = 0;
    Check(library.Symbol<decltype(&QnnSystemInterface_getProviders)>("QnnSystemInterface_getProviders")(
        &providers, &count), "QNN System provider enumeration");
    for (uint32_t index = 0; providers && index < count; ++index) {
        const auto* provider = providers[index];
        if (provider && provider->systemApiVersion.major == QNN_SYSTEM_API_VERSION_MAJOR &&
            provider->systemApiVersion.minor >= QNN_SYSTEM_API_VERSION_MINOR) {
            return *provider;
        }
    }
    throw std::runtime_error("Laya requires the QAIRT 2.50.40 System provider");
}

class SystemContext {
public:
    explicit SystemContext(const QNN_SYSTEM_INTERFACE_VER_TYPE& api) : api_(api) {
        Check(api_.systemContextCreate(&handle_), "QNN System context creation");
    }

    ~SystemContext() { api_.systemContextFree(handle_); }

    const QnnSystemContext_BinaryInfo_t* Inspect(const MappedContext& binary) const {
        const QnnSystemContext_BinaryInfo_t* info = nullptr;
        Check(api_.systemContextGetMetaData(handle_, binary.data(), binary.size(), &info),
              "QNN context inspection");
        return info;
    }

private:
    const QNN_SYSTEM_INTERFACE_VER_TYPE& api_;
    QnnSystemContext_Handle_t handle_ = nullptr;
};

struct TensorShape {
    const char* name;
    Qnn_DataType_t dataType;
    uint32_t width;
};

constexpr std::array<TensorShape, 4> kInputShapes{{
    {"input_ids", QNN_DATATYPE_INT_32, kSequence},
    {"attention_mask", QNN_DATATYPE_INT_32, kSequence},
    {"marker_pos", QNN_DATATYPE_INT_32, kChoices},
    {"marker_mask", QNN_DATATYPE_BOOL_8, kChoices},
}};

constexpr std::array<TensorShape, 2> kOutputShapes{{
    {"logits", QNN_DATATYPE_UFIXED_POINT_16, kChoices},
    {"act_logits", QNN_DATATYPE_UFIXED_POINT_16, kActions},
}};

struct TensorInfo {
    Qnn_Tensor_t tensor;
    std::array<uint32_t, 2> dims;

    void Load(const Qnn_Tensor_t& source, const TensorShape& shape, Qnn_TensorType_t type) {
        if (source.version != QNN_TENSOR_VERSION_2) {
            throw std::runtime_error("Unexpected Laya tensor version");
        }
        const auto& value = source.v2;
        if (!value.name || std::strcmp(value.name, shape.name) != 0 || value.type != type ||
            value.dataType != shape.dataType || value.rank != dims.size() ||
            value.dataFormat != QNN_TENSOR_DATA_FORMAT_FLAT_BUFFER || !value.dimensions ||
            value.dimensions[0] != 1 || value.dimensions[1] != shape.width ||
            (value.isDynamicDimensions &&
                (value.isDynamicDimensions[0] != 0 || value.isDynamicDimensions[1] != 0))) {
            throw std::runtime_error(std::string("Unexpected Laya tensor: ") + shape.name);
        }
        if (type == QNN_TENSOR_TYPE_APP_READ &&
            (value.quantizeParams.encodingDefinition != QNN_DEFINITION_DEFINED ||
                value.quantizeParams.quantizationEncoding != QNN_QUANTIZATION_ENCODING_SCALE_OFFSET ||
                !std::isfinite(value.quantizeParams.scaleOffsetEncoding.scale) ||
                value.quantizeParams.scaleOffsetEncoding.scale <= 0.0f)) {
            throw std::runtime_error("Invalid Laya output quantization");
        }

        dims = {1, shape.width};
        tensor = source;
        tensor.v2.name = shape.name;
        tensor.v2.dimensions = dims.data();
        tensor.v2.isDynamicDimensions = nullptr;
    }

    template <typename Value, size_t Size>
    Qnn_Tensor_t Bind(std::array<Value, Size>& buffer) const {
        auto bound = tensor;
        bound.v2.memType = QNN_TENSORMEMTYPE_RAW;
        bound.v2.clientBuf = {buffer.data(), static_cast<uint32_t>(buffer.size() * sizeof(Value))};
        return bound;
    }
};

class Session {
public:
    void Open(const std::string& modelPath, const std::string& runtimePath) {
        // This runs in the dedicated service process, before its first FastRPC call.
        std::string dspPaths = runtimePath + ";/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;"
                                             "/system/lib/rfsa/adsp;/dsp";
        if (setenv("ADSP_LIBRARY_PATH", dspPaths.c_str(), 1) != 0) {
            throw std::runtime_error("Could not set the Laya HTP library path");
        }
        stub_ = std::make_unique<Library>(runtimePath + "/libQnnHtpV79Stub.so");
        htp_ = std::make_unique<Library>(runtimePath + "/libQnnHtp.so");
        api_ = &HtpProvider(*htp_).QNN_INTERFACE_VER_NAME;
        if (!api_->backendGetBuildId || !api_->logCreate || !api_->logFree ||
            !api_->backendCreate || !api_->backendFree ||
            !api_->deviceCreate || !api_->deviceFree || !api_->contextCreateFromBinary ||
            !api_->contextFree || !api_->graphRetrieve || !api_->graphExecute) {
            throw std::runtime_error("Incomplete QNN HTP API");
        }

        const char* buildId = nullptr;
        Check(api_->backendGetBuildId(&buildId), "QNN HTP build identification");
        if (!buildId || std::strcmp(buildId, QNN_SDK_BUILD_ID) != 0) {
            throw std::runtime_error("Laya HTP runtime must match " QNN_SDK_BUILD_ID);
        }
        __android_log_print(ANDROID_LOG_INFO, kLogTag, "QAIRT runtime %s", buildId);

        binary_ = std::make_unique<MappedContext>(modelPath);
        LoadMetadata(runtimePath);
        Check(api_->logCreate(QnnLog, QNN_LOG_LEVEL_WARN, &log_), "QNN log creation");
        Check(api_->backendCreate(log_, nullptr, &backend_), "QNN backend creation");
        Check(api_->deviceCreate(log_, nullptr, &device_), "QNN HTP device creation");
        Check(api_->contextCreateFromBinary(
            backend_, device_, nullptr, binary_->data(), binary_->size(), &context_, nullptr),
              "QNN HTP context creation");
        Check(api_->graphRetrieve(context_, kGraphName, &graph_), "QNN HTP graph retrieval");
    }

    ~Session() {
        if (context_) api_->contextFree(context_, nullptr);
        if (device_) api_->deviceFree(device_);
        if (backend_) api_->backendFree(backend_);
        if (log_) api_->logFree(log_);
    }

    std::array<jfloat, kChoices> Run(std::array<jint, kSequence>& ids,
                                    std::array<jint, kSequence>& attention,
                                    std::array<jint, kChoices>& positions,
                                    std::array<jboolean, kChoices>& markers) const {
        std::array<uint16_t, kChoices> logits{};
        std::array<uint16_t, kActions> actionLogits{};
        const std::array<Qnn_Tensor_t, 4> inputs{{
            inputs_[0].Bind(ids), inputs_[1].Bind(attention),
            inputs_[2].Bind(positions), inputs_[3].Bind(markers),
        }};
        std::array<Qnn_Tensor_t, 2> outputs{{outputs_[0].Bind(logits), outputs_[1].Bind(actionLogits)}};
        Check(api_->graphExecute(graph_, inputs.data(), inputs.size(), outputs.data(), outputs.size(),
                                 nullptr, nullptr), "QNN HTP graph execution");

        const auto encoding = outputs_[0].tensor.v2.quantizeParams.scaleOffsetEncoding;
        std::array<jfloat, kChoices> result{};
        for (size_t index = 0; index < logits.size(); ++index) {
            result[index] = encoding.scale * (static_cast<int64_t>(logits[index]) + encoding.offset);
        }
        return result;
    }

private:
    void LoadMetadata(const std::string& runtimePath) {
        Library system(runtimePath + "/libQnnSystem.so");
        const auto& api = SystemProvider(system).QNN_SYSTEM_INTERFACE_VER_NAME;
        if (!api.systemContextCreate || !api.systemContextGetMetaData || !api.systemContextFree) {
            throw std::runtime_error("Incomplete QNN System API");
        }
        SystemContext metadata(api);
        const auto* info = metadata.Inspect(*binary_);
        if (!info || info->version != QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_3) {
            throw std::runtime_error("Unexpected Laya context format");
        }
        const auto& binary = info->contextBinaryInfoV3;
        if (binary.backendId != QNN_BACKEND_ID_HTP || binary.socModel != kSm8750 ||
            !binary.buildId || std::strcmp(binary.buildId, QNN_SDK_BUILD_ID) != 0 ||
            binary.coreApiVersion.major != QNN_API_VERSION_MAJOR ||
            binary.coreApiVersion.minor != QNN_API_VERSION_MINOR ||
            binary.backendApiVersion.major != QNN_HTP_API_VERSION_MAJOR ||
            binary.backendApiVersion.minor != QNN_HTP_API_VERSION_MINOR ||
            binary.numGraphs != 1 || !binary.graphs ||
            binary.contextMetadataSize < sizeof(QnnHtpSystemContext_ContextBlobInfo_t) ||
            !binary.contextMetadata) {
            throw std::runtime_error("Laya context must be compiled for QAIRT 2.50.40 / SM8750 HTP V79");
        }
        const auto* htp = static_cast<const QnnHtpSystemContext_ContextBlobInfo_t*>(binary.contextMetadata);
        if (htp->version != QNN_SYSTEM_CONTEXT_HTP_CONTEXT_INFO_BLOB_VERSION_V1 ||
            htp->contextBinaryContextBlobInfoV1.dspArch != kV79 ||
            binary.graphs[0].version != QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_3) {
            throw std::runtime_error("Laya model requires an HTP V79 graph");
        }
        const auto& graph = binary.graphs[0].graphInfoV3;
        if (!graph.graphName || std::strcmp(graph.graphName, kGraphName) != 0 ||
            graph.numGraphInputs != inputs_.size() || graph.numGraphOutputs != outputs_.size() ||
            !graph.graphInputs || !graph.graphOutputs) {
            throw std::runtime_error("Unexpected Laya graph");
        }
        for (size_t index = 0; index < inputs_.size(); ++index) {
            inputs_[index].Load(graph.graphInputs[index], kInputShapes[index], QNN_TENSOR_TYPE_APP_WRITE);
        }
        for (size_t index = 0; index < outputs_.size(); ++index) {
            outputs_[index].Load(graph.graphOutputs[index], kOutputShapes[index], QNN_TENSOR_TYPE_APP_READ);
        }
    }

    std::unique_ptr<Library> stub_;
    std::unique_ptr<Library> htp_;
    std::unique_ptr<MappedContext> binary_;
    const QNN_INTERFACE_VER_TYPE* api_ = nullptr;
    Qnn_LogHandle_t log_ = nullptr;
    Qnn_BackendHandle_t backend_ = nullptr;
    Qnn_DeviceHandle_t device_ = nullptr;
    Qnn_ContextHandle_t context_ = nullptr;
    Qnn_GraphHandle_t graph_ = nullptr;
    std::array<TensorInfo, 4> inputs_{};
    std::array<TensorInfo, 2> outputs_{};
};

std::string StringFromJava(JNIEnv* env, jstring value) {
    if (!value) throw std::runtime_error("Missing Laya model path");
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) throw std::runtime_error("Could not read Laya model path");
    const auto release = [env, value](const char* data) { env->ReleaseStringUTFChars(value, data); };
    const std::unique_ptr<const char, decltype(release)> buffer(chars, release);
    return std::string(buffer.get());
}

void ThrowJava(JNIEnv* env, const std::exception& error) {
    if (!env->ExceptionCheck()) {
        const auto type = env->FindClass("java/lang/IllegalStateException");
        if (type) env->ThrowNew(type, error.what());
    }
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_ninbyo02_lami_laya_LayaHtpNative_open(JNIEnv* env, jobject,
                                                   jstring model, jstring runtime) {
    try {
        auto session = std::make_unique<Session>();
        session->Open(StringFromJava(env, model), StringFromJava(env, runtime));
        return reinterpret_cast<jlong>(session.release());
    } catch (const std::exception& error) {
        ThrowJava(env, error);
        return 0;
    }
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_io_github_ninbyo02_lami_laya_LayaHtpNative_run(JNIEnv* env, jobject, jlong handle,
                                                  jintArray ids, jintArray attention,
                                                  jintArray positions, jbooleanArray markers) {
    try {
        auto* session = reinterpret_cast<Session*>(handle);
        if (!session || !ids || !attention || !positions || !markers ||
            env->GetArrayLength(ids) != kSequence || env->GetArrayLength(attention) != kSequence ||
            env->GetArrayLength(positions) != kChoices || env->GetArrayLength(markers) != kChoices) {
            throw std::runtime_error("Invalid Laya tensor shapes");
        }
        std::array<jint, kSequence> tokenValues{}, attentionValues{};
        std::array<jint, kChoices> positionValues{};
        std::array<jboolean, kChoices> markerValues{};
        env->GetIntArrayRegion(ids, 0, tokenValues.size(), tokenValues.data());
        env->GetIntArrayRegion(attention, 0, attentionValues.size(), attentionValues.data());
        env->GetIntArrayRegion(positions, 0, positionValues.size(), positionValues.data());
        env->GetBooleanArrayRegion(markers, 0, markerValues.size(), markerValues.data());
        if (env->ExceptionCheck()) return nullptr;

        for (const auto token : tokenValues) {
            if (token < 0 || token >= kVocabulary) throw std::runtime_error("Invalid Laya token ID");
        }
        for (const auto position : positionValues) {
            if (position < 0 || position >= static_cast<jint>(kSequence)) {
                throw std::runtime_error("Invalid Laya marker position");
            }
        }
        const auto logits = session->Run(tokenValues, attentionValues, positionValues, markerValues);
        const auto result = env->NewFloatArray(logits.size());
        if (result) env->SetFloatArrayRegion(result, 0, logits.size(), logits.data());
        return result;
    } catch (const std::exception& error) {
        ThrowJava(env, error);
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_laya_LayaHtpNative_close(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<Session*>(handle);
}
