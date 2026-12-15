// In-app bridge for lami-ozaki2's pinned SM8750 tile_q8out16 context.
// The base-16 packing follows benchmark/qnn_nibble_persistent_android.cpp.
#include <HTP/QnnHtpCommon.h>
#include <HTP/QnnHtpDevice.h>
#include <HTP/QnnHtpProfile.h>
#include <HTP/QnnHtpSystemContext.h>
#include <QnnInterface.h>
#include <QnnSdkBuildId.h>
#include <System/QnnSystemInterface.h>
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>

#include <algorithm>
#include <array>
#include <cstdlib>
#include <memory>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>

namespace {
constexpr char kTag[] = "Ozaki2Htp";
constexpr uint32_t kTile = 256;
constexpr uint32_t kElements = kTile * kTile;
constexpr jsize kContextLength = 45056;
constexpr char kGraph[] = "tile_q8out16";

void Require(bool condition, const char* message) {
    if (!condition) throw std::runtime_error(message);
}

void Check(Qnn_ErrorHandle_t result, const char* operation) {
    if (result != QNN_SUCCESS) {
        throw std::runtime_error(std::string(operation) + " (" + std::to_string(result) + ")");
    }
}

void SetDspPath(const std::string& directory) {
    Require(!directory.empty() && directory.find(';') == std::string::npos, "Invalid HTP library path");
    const char* previous = std::getenv("ADSP_LIBRARY_PATH");
    if (previous && (";" + std::string(previous) + ";").find(";" + directory + ";") != std::string::npos) return;
    const std::string path = previous && *previous ? directory + ";" + previous : directory;
    Require(setenv("ADSP_LIBRARY_PATH", path.c_str(), 1) == 0, "Could not set HTP library path");
}

// The HTP runtime is shared with other app features. Keep its DSOs resident;
// release the graph, device and backend handles at the end of each batch.
QNN_INTERFACE_VER_TYPE HtpApi() {
    static void* library = dlopen("libQnnHtp.so", RTLD_NOW | RTLD_LOCAL);
    Require(library != nullptr, "HTP library is unavailable");
    auto providersFn = reinterpret_cast<decltype(&QnnInterface_getProviders)>(
        dlsym(library, "QnnInterface_getProviders"));
    Require(providersFn != nullptr, "Missing HTP provider entry point");
    const QnnInterface_t** providers = nullptr;
    uint32_t count = 0;
    Check(providersFn(&providers, &count), "Enumerate HTP providers");
    for (uint32_t index = 0; providers && index < count; ++index) {
        const auto* provider = providers[index];
        if (provider && provider->backendId == QNN_BACKEND_ID_HTP &&
            provider->apiVersion.coreApiVersion.major == QNN_API_VERSION_MAJOR &&
            provider->apiVersion.coreApiVersion.minor == QNN_API_VERSION_MINOR &&
            provider->apiVersion.backendApiVersion.major == QNN_HTP_API_VERSION_MAJOR &&
            provider->apiVersion.backendApiVersion.minor == QNN_HTP_API_VERSION_MINOR) {
            const auto api = provider->QNN_INTERFACE_VER_NAME;
            const char* build = nullptr;
            Check(api.backendGetBuildId(&build), "Read HTP build ID");
            Require(build && std::string_view(build) == QNN_SDK_BUILD_ID, "HTP runtime and JNI build IDs differ");
            return api;
        }
    }
    throw std::runtime_error("No matching HTP provider");
}

bool TensorMatches(const Qnn_Tensor_t& tensor, uint32_t id, std::string_view name,
                   Qnn_TensorType_t type, Qnn_DataType_t dataType) {
    if (tensor.version != QNN_TENSOR_VERSION_2) return false;
    const auto& t = tensor.v2;
    return t.id == id && t.name && name == t.name && t.type == type && t.dataType == dataType &&
           t.dataFormat == QNN_TENSOR_DATA_FORMAT_FLAT_BUFFER && t.memType == QNN_TENSORMEMTYPE_RAW &&
           t.rank == 2 && t.dimensions && t.dimensions[0] == kTile && t.dimensions[1] == kTile &&
           (!t.isDynamicDimensions || (!t.isDynamicDimensions[0] && !t.isDynamicDimensions[1])) &&
           t.quantizeParams.encodingDefinition == QNN_DEFINITION_DEFINED &&
           t.quantizeParams.quantizationEncoding == QNN_QUANTIZATION_ENCODING_SCALE_OFFSET &&
           t.quantizeParams.scaleOffsetEncoding.scale == 1.0f && t.quantizeParams.scaleOffsetEncoding.offset == 0;
}

bool ContextMatches(const QnnSystemContext_BinaryInfo_t* info) {
    if (!info || info->version != QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_3) return false;
    const auto& ctx = info->contextBinaryInfoV3;
    if (ctx.backendId != QNN_BACKEND_ID_HTP || ctx.socModel != QNN_SOC_MODEL_SM8750 ||
        ctx.numGraphs != 1 || !ctx.graphs || ctx.graphs[0].version != QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_3 ||
        !ctx.contextMetadata || ctx.contextMetadataSize < sizeof(QnnHtpSystemContext_ContextBlobInfo_t)) return false;
    const auto* htp = static_cast<const QnnHtpSystemContext_ContextBlobInfo_t*>(ctx.contextMetadata);
    const auto& graph = ctx.graphs[0].graphInfoV3;
    return htp->version == QNN_SYSTEM_CONTEXT_HTP_CONTEXT_INFO_BLOB_VERSION_V1 &&
           htp->contextBinaryContextBlobInfoV1.dspArch == QNN_HTP_DEVICE_ARCH_V79 &&
           graph.graphName && std::string_view(graph.graphName) == kGraph &&
           graph.numGraphInputs == 2 && graph.graphInputs && graph.numGraphOutputs == 1 && graph.graphOutputs &&
           TensorMatches(graph.graphInputs[0], 1, "A", QNN_TENSOR_TYPE_APP_WRITE, QNN_DATATYPE_UFIXED_POINT_8) &&
           TensorMatches(graph.graphInputs[1], 2, "B", QNN_TENSOR_TYPE_APP_WRITE, QNN_DATATYPE_UFIXED_POINT_8) &&
           TensorMatches(graph.graphOutputs[0], 4, "Y", QNN_TENSOR_TYPE_APP_READ, QNN_DATATYPE_UFIXED_POINT_16);
}

void InspectContext(std::vector<jbyte>& binary) {
    static void* library = dlopen("libQnnSystem.so", RTLD_NOW | RTLD_LOCAL);
    Require(library != nullptr, "QNN System library is unavailable");
    auto providersFn = reinterpret_cast<decltype(&QnnSystemInterface_getProviders)>(
        dlsym(library, "QnnSystemInterface_getProviders"));
    Require(providersFn != nullptr, "Missing QNN System entry point");
    const QnnSystemInterface_t** providers = nullptr;
    uint32_t count = 0;
    Check(providersFn(&providers, &count), "Enumerate QNN System providers");
    Require(count && providers && providers[0] &&
                providers[0]->systemApiVersion.major == QNN_SYSTEM_API_VERSION_MAJOR &&
                providers[0]->systemApiVersion.minor == QNN_SYSTEM_API_VERSION_MINOR,
            "QNN System runtime and JNI versions differ");
    const auto api = providers[0]->QNN_SYSTEM_INTERFACE_VER_NAME;
    QnnSystemContext_Handle_t context = nullptr;
    Check(api.systemContextCreate(&context), "Create QNN System context");
    const QnnSystemContext_BinaryInfo_t* info = nullptr;
    Qnn_ContextBinarySize_t bytes = 0;
    const auto status = api.systemContextGetBinaryInfo(context, binary.data(), binary.size(), &info, &bytes);
    const bool matches = status == QNN_SUCCESS && ContextMatches(info);
    Check(api.systemContextFree(context), "Free QNN System context");
    Require(matches, "Ozaki2 context metadata differs from the SM8750 graph");
}

Qnn_Tensor_t Tensor(uint32_t id, const char* name, Qnn_TensorType_t type, Qnn_DataType_t dataType,
                    uint32_t* dimensions, void* buffer, uint32_t bytes) {
    Qnn_Tensor_t value{};
    value.version = QNN_TENSOR_VERSION_2;
    auto& t = value.v2;
    t.id = id;
    t.name = name;
    t.type = type;
    t.dataType = dataType;
    t.dataFormat = QNN_TENSOR_DATA_FORMAT_FLAT_BUFFER;
    t.quantizeParams.encodingDefinition = QNN_DEFINITION_DEFINED;
    t.quantizeParams.quantizationEncoding = QNN_QUANTIZATION_ENCODING_SCALE_OFFSET;
    t.quantizeParams.scaleOffsetEncoding = {1.0f, 0};
    t.rank = 2;
    t.dimensions = dimensions;
    t.memType = QNN_TENSORMEMTYPE_RAW;
    t.clientBuf = {buffer, bytes};
    return value;
}

class Session {
public:
    explicit Session(std::vector<jbyte> binary) : api_(HtpApi()), binary_(std::move(binary)) {}
    ~Session() {
        if (profile_) api_.profileFree(profile_);
        if (context_) api_.contextFree(context_, nullptr);
        if (device_) api_.deviceFree(device_);
        if (backend_) api_.backendFree(backend_);
        if (log_) api_.logFree(log_);
    }

    void Prepare() {
        InspectContext(binary_);
        const auto log = [](const char*, QnnLog_Level_t, uint64_t, va_list) {};
        Check(api_.logCreate(log, QNN_LOG_LEVEL_ERROR, &log_), "Create HTP log");
        Check(api_.backendCreate(log_, nullptr, &backend_), "Create HTP backend");
        Check(api_.deviceCreate(log_, nullptr, &device_), "Create HTP device");
        Check(api_.contextCreateFromBinary(backend_, device_, nullptr, binary_.data(), binary_.size(), &context_, nullptr),
              "Load Ozaki2 HTP graph context");
        Check(api_.graphRetrieve(context_, kGraph, &graph_), "Retrieve Ozaki2 HTP graph");
        if (api_.propertyHasCapability(QNN_PROPERTY_GRAPH_SUPPORT_FINALIZE_DESERIALIZED_GRAPH) == QNN_PROPERTY_SUPPORTED) {
            Check(api_.graphFinalize(graph_, nullptr, nullptr), "Finalize Ozaki2 HTP graph");
        }
    }

    std::vector<jint> Multiply(const std::vector<jint>& a, const std::vector<jint>& b, jint n, jint modulus) {
        std::vector<jint> sums(n);
        const auto maximumPartial = a.size() * 15 * 15;
        for (unsigned i = 0; i < 2; ++i) {
            const auto aNonzero = FillDigits(a, static_cast<uint32_t>(a.size()), i, left_);
            for (unsigned j = 0; j < 2; ++j) {
                const auto bNonzero = FillDigits(b, n, j, right_);
                if ((i != 0 || j != 0) && (!aNonzero || !bNonzero)) continue;
                Execute();
                const auto weight = 1U << (4 * (i + j));
                for (jint col = 0; col < n; ++col) {
                    Require(output_[col] <= maximumPartial, "HTP output is outside the exact digit bound");
                    sums[col] = (sums[col] + weight * output_[col]) % modulus;
                }
            }
        }
        return sums;
    }

private:
    static bool FillDigits(const std::vector<jint>& source, uint32_t width, unsigned digit,
                           std::vector<uint8_t>& buffer) {
        std::fill(buffer.begin(), buffer.end(), 0);
        bool nonzero = false;
        for (size_t k = 0; k < source.size(); ++k) {
            const auto value = static_cast<uint8_t>((source[k] >> (4 * digit)) & 15);
            buffer[(k / width) * kTile + k % width] = value;
            nonzero |= value != 0;
        }
        return nonzero;
    }

    void Execute() {
        uint32_t dimensions[]{kTile, kTile};
        const std::array inputs{
            Tensor(1, "A", QNN_TENSOR_TYPE_APP_WRITE, QNN_DATATYPE_UFIXED_POINT_8, dimensions, left_.data(), kElements),
            Tensor(2, "B", QNN_TENSOR_TYPE_APP_WRITE, QNN_DATATYPE_UFIXED_POINT_8, dimensions, right_.data(), kElements),
        };
        auto output = Tensor(4, "Y", QNN_TENSOR_TYPE_APP_READ, QNN_DATATYPE_UFIXED_POINT_16,
                             dimensions, output_.data(), kElements * sizeof(uint16_t));
        std::fill(output_.begin(), output_.end(), UINT16_MAX);
        Check(api_.profileCreate(backend_, QNN_PROFILE_LEVEL_BASIC, &profile_), "Create HTP profile");
        Check(api_.graphExecute(graph_, inputs.data(), inputs.size(), &output, 1, profile_, nullptr), "Execute HTP MatMul");
        const QnnProfile_EventId_t* events = nullptr;
        uint32_t count = 0;
        Check(api_.profileGetEvents(profile_, &events, &count), "Read HTP profile");
        size_t budget = 4096;
        Require(HasAcceleratorEvent(events, count, 0, budget), "Profile did not confirm HTP execution");
        Check(api_.profileFree(profile_), "Free HTP profile");
        profile_ = nullptr;
    }

    bool HasAcceleratorEvent(const QnnProfile_EventId_t* events, uint32_t count, unsigned depth, size_t& budget) {
        Require(depth < 16 && count <= budget && (events || count == 0), "Invalid HTP profile tree");
        budget -= count;
        for (uint32_t i = 0; i < count; ++i) {
            QnnProfile_EventData_t event{};
            Check(api_.profileGetEventData(events[i], &event), "Read HTP profile event");
            const bool time = event.unit == QNN_PROFILE_EVENTUNIT_MICROSEC &&
                (event.type == QNN_HTP_PROFILE_EVENTTYPE_GRAPH_EXECUTE_ACCEL_TIME_MICROSEC ||
                 event.type == QNN_HTP_PROFILE_EVENTTYPE_GRAPH_EXECUTE_ACCEL_EXCL_WAIT_TIME_MICROSEC);
            const bool cycles = event.unit == QNN_PROFILE_EVENTUNIT_CYCLES &&
                event.type == QNN_HTP_PROFILE_EVENTTYPE_GRAPH_EXECUTE_ACCEL_TIME_CYCLE;
            if (event.value > 0 && (time || cycles)) return true;
            const QnnProfile_EventId_t* children = nullptr;
            uint32_t childrenCount = 0;
            Check(api_.profileGetSubEvents(events[i], &children, &childrenCount), "Read HTP profile subevents");
            if (childrenCount && HasAcceleratorEvent(children, childrenCount, depth + 1, budget)) return true;
        }
        return false;
    }

    QNN_INTERFACE_VER_TYPE api_;
    std::vector<jbyte> binary_;
    std::vector<uint8_t> left_ = std::vector<uint8_t>(kElements);
    std::vector<uint8_t> right_ = std::vector<uint8_t>(kElements);
    std::vector<uint16_t> output_ = std::vector<uint16_t>(kElements);
    Qnn_LogHandle_t log_ = nullptr;
    Qnn_BackendHandle_t backend_ = nullptr;
    Qnn_DeviceHandle_t device_ = nullptr;
    Qnn_ContextHandle_t context_ = nullptr;
    Qnn_GraphHandle_t graph_ = nullptr;
    Qnn_ProfileHandle_t profile_ = nullptr;
};
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_ninbyo02_lami_drive_Ozaki2HtpNative_open(JNIEnv* env, jobject, jstring nativeDirectory, jbyteArray context) {
    try {
        Require(nativeDirectory && context && env->GetArrayLength(context) == kContextLength, "Invalid Ozaki2 context");
        const char* raw = env->GetStringUTFChars(nativeDirectory, nullptr);
        if (!raw) return 0;
        const std::string directory(raw);
        env->ReleaseStringUTFChars(nativeDirectory, raw);
        SetDspPath(directory);
        std::vector<jbyte> binary(kContextLength);
        env->GetByteArrayRegion(context, 0, kContextLength, binary.data());
        if (env->ExceptionCheck()) return 0;
        auto session = std::make_unique<Session>(std::move(binary));
        session->Prepare();
        return reinterpret_cast<jlong>(session.release());
    } catch (const std::exception& failure) {
        __android_log_print(ANDROID_LOG_WARN, kTag, "%s", failure.what());
        return 0;
    }
}

extern "C" JNIEXPORT jintArray JNICALL
Java_io_github_ninbyo02_lami_drive_Ozaki2HtpNative_multiply(JNIEnv* env, jobject, jlong handle, jintArray left,
                                                          jintArray right, jint columns, jint modulus) {
    try {
        Require(handle && left && right && columns > 0 && columns <= static_cast<jint>(kTile) &&
                modulus >= 2 && modulus <= 256, "Invalid Ozaki2 multiplication shape");
        const auto inner = env->GetArrayLength(left);
        Require(inner > 0 && inner <= static_cast<jsize>(kTile) && env->GetArrayLength(right) == inner * columns,
                "Ozaki2 operand length differs from shape");
        std::vector<jint> a(inner), b(inner * columns);
        env->GetIntArrayRegion(left, 0, inner, a.data());
        env->GetIntArrayRegion(right, 0, inner * columns, b.data());
        if (env->ExceptionCheck()) return nullptr;
        const auto outOfRange = [modulus](jint value) { return value < 0 || value >= modulus; };
        Require(std::none_of(a.begin(), a.end(), outOfRange) && std::none_of(b.begin(), b.end(), outOfRange),
                "Ozaki2 residue is outside the modulus");
        const auto values = reinterpret_cast<Session*>(handle)->Multiply(a, b, columns, modulus);
        auto result = env->NewIntArray(columns);
        if (result) env->SetIntArrayRegion(result, 0, columns, values.data());
        return result;
    } catch (const std::exception& failure) {
        __android_log_print(ANDROID_LOG_WARN, kTag, "%s", failure.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_drive_Ozaki2HtpNative_close(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<Session*>(handle);
}
