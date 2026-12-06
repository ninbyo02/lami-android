#pragma once

#include <dlfcn.h>

#include <algorithm>
#include <array>
#include <cstdint>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

#include "ort27/onnxruntime_c_api.h"

namespace lami_qwen_ort {
constexpr int kBooks = 16;
constexpr int kSamplesPerFrame = 1920;
constexpr int kMaximumFrames = 256;

// ORT's C ABI is append-only. The local QNN build exposes v23, while the
// bundled CPU runtime exposes v27. No C++ API global can be shared between them.
class Runtime {
 public:
  explicit Runtime(const std::string& path)
      : handle_(dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL), &dlclose) {
    if (!handle_) {
      const char* message = dlerror();
      throw std::runtime_error("ONNX Runtime unavailable: " + std::string(message ? message : path.c_str()));
    }
    using GetApiBase = const OrtApiBase*(ORT_API_CALL*)();
    auto get_api_base = reinterpret_cast<GetApiBase>(dlsym(handle_.get(), "OrtGetApiBase"));
    const auto* base = get_api_base == nullptr ? nullptr : get_api_base();
    api = base == nullptr ? nullptr : base->GetApi(23);
    if (api == nullptr) throw std::runtime_error("ONNX Runtime API 23 is unavailable");
    version = base->GetVersionString();
  }

  void Check(OrtStatus* status) const {
    if (status == nullptr) return;
    const std::string message = api->GetErrorMessage(status);
    api->ReleaseStatus(status);
    throw std::runtime_error(message);
  }

  const OrtApi* api;
  std::string version;

 private:
  std::unique_ptr<void, int (*)(void*)> handle_;
};

class Decoder {
 public:
  Decoder(const std::string& path, int threads, const std::string& backend,
          const std::string& runtime_path, const std::string& backend_path,
          const std::string& profile_prefix)
      : runtime(runtime_path), env_(nullptr, runtime.api->ReleaseEnv),
        session_(nullptr, runtime.api->ReleaseSession), backend_(backend), profiling_(!profile_prefix.empty()) {
    const auto* api = runtime.api;
    if (threads < 1 || threads > 8 || (backend != "cpu" && backend != "gpu" && backend != "npu")) {
      throw std::runtime_error("Invalid Qwen ORT configuration");
    }
    OrtEnv* env = nullptr;
    runtime.Check(api->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "LamiQwenOrtDecoder", &env));
    env_.reset(env);

    OrtSessionOptions* settings = nullptr;
    runtime.Check(api->CreateSessionOptions(&settings));
    std::unique_ptr<OrtSessionOptions, decltype(api->ReleaseSessionOptions)> options(
        settings, api->ReleaseSessionOptions);
    runtime.Check(api->SetIntraOpNumThreads(settings, threads));
    runtime.Check(api->SetInterOpNumThreads(settings, 1));
    if (profiling_) runtime.Check(api->EnableProfiling(settings, profile_prefix.c_str()));
    if (backend != "cpu") {
      const auto filename = backend_path.substr(backend_path.find_last_of('/') + 1);
      const auto expected = backend == "gpu" ? "libQnnGpu.so" : "libQnnHtp.so";
      if (filename != expected) throw std::runtime_error("Expected QNN backend library " + std::string(expected));
      runtime.Check(api->AddSessionConfigEntry(settings, "session.disable_cpu_ep_fallback", "1"));
      const char* keys[] = {"backend_path", "enable_htp_fp16_precision", "offload_graph_io_quantization"};
      const char* values[] = {backend_path.c_str(), "1", "0"};
      runtime.Check(api->SessionOptionsAppendExecutionProvider(settings, "QNN", keys, values,
                                                                backend == "npu" ? 3 : 1));
    }
    OrtSession* session = nullptr;
    runtime.Check(api->CreateSession(env, path.c_str(), settings, &session));
    session_.reset(session);

    size_t inputs = 0;
    size_t outputs = 0;
    runtime.Check(api->SessionGetInputCount(session, &inputs));
    runtime.Check(api->SessionGetOutputCount(session, &outputs));
    if (inputs != 1 || outputs != 1 || Name(true) != "codes" || Name(false) != "pcm") {
      throw std::runtime_error("Unexpected Qwen ONNX decoder signature");
    }
    OrtTypeInfo* input_type = nullptr;
    runtime.Check(api->SessionGetInputTypeInfo(session, 0, &input_type));
    std::unique_ptr<OrtTypeInfo, decltype(api->ReleaseTypeInfo)> type(input_type, api->ReleaseTypeInfo);
    const OrtTensorTypeAndShapeInfo* info = nullptr;
    runtime.Check(api->CastTypeInfoToTensorInfo(input_type, &info));
    if (info == nullptr) throw std::runtime_error("Qwen ONNX decoder input must be a tensor");
    size_t rank = 0;
    runtime.Check(api->GetDimensionsCount(info, &rank));
    ONNXTensorElementDataType element_type;
    runtime.Check(api->GetTensorElementType(info, &element_type));
    std::array<int64_t, 3> shape{};
    if (rank != shape.size() || (element_type != ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64 &&
                                 element_type != ONNX_TENSOR_ELEMENT_DATA_TYPE_INT32)) {
      throw std::runtime_error("Expected rank-3 integer codes input");
    }
    runtime.Check(api->GetDimensions(info, shape.data(), rank));
    if (shape[0] != 1 || shape[1] != kBooks || shape[2] > kMaximumFrames ||
        (shape[2] < 2 && shape[2] != -1) || (backend != "cpu" && shape[2] == -1)) {
      throw std::runtime_error("Unexpected Qwen ONNX decoder input shape");
    }
    input_type_ = element_type;
    frames_ = shape[2] > 0 ? static_cast<int>(shape[2]) : 0;
  }

  int FrameCapacity() const { return frames_; }

  std::string Evidence() const {
    return "onnxruntime=" + runtime.version + " backend=" + backend_ +
           (backend_ == "cpu" ? " provider=CPUExecutionProvider" : " provider=QNNExecutionProvider cpu_fallback=disabled");
  }

  std::string EndProfiling() {
    if (!profiling_) throw std::runtime_error("ORT profiling was not enabled");
    OrtAllocator* allocator = Allocator();
    char* value = nullptr;
    runtime.Check(runtime.api->SessionEndProfiling(session_.get(), allocator, &value));
    profiling_ = false;
    return ConsumeString(allocator, value);
  }

  std::vector<float> Decode(const std::vector<int64_t>& codes) const {
    const auto* api = runtime.api;
    const int64_t frames = codes.size() / kBooks;
    if (codes.size() % kBooks != 0 || frames < 2 || frames > kMaximumFrames ||
        (frames_ != 0 && frames > frames_) ||
        std::any_of(codes.begin(), codes.end(), [](int64_t value) { return value < 0 || value >= 2048; })) {
      throw std::runtime_error("Invalid Qwen decoder codes or frame count");
    }
    const int64_t input_frames = frames_ == 0 ? frames : frames_;
    std::vector<int64_t> input(kBooks * input_frames, 0);
    for (int book = 0; book < kBooks; ++book) {
      std::copy_n(codes.begin() + book * frames, frames, input.begin() + book * input_frames);
    }
    const std::array<int64_t, 3> shape{1, kBooks, input_frames};
    OrtMemoryInfo* memory = nullptr;
    runtime.Check(api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &memory));
    std::unique_ptr<OrtMemoryInfo, decltype(api->ReleaseMemoryInfo)> memory_owner(memory, api->ReleaseMemoryInfo);
    std::vector<int32_t> input_i32;
    if (input_type_ == ONNX_TENSOR_ELEMENT_DATA_TYPE_INT32) input_i32.assign(input.begin(), input.end());
    void* input_data = input_i32.empty() ? static_cast<void*>(input.data()) : input_i32.data();
    size_t bytes = input.size() * (input_i32.empty() ? sizeof(int64_t) : sizeof(int32_t));
    OrtValue* input_value = nullptr;
    runtime.Check(api->CreateTensorWithDataAsOrtValue(memory, input_data, bytes, shape.data(), shape.size(),
                                                    input_type_, &input_value));
    std::unique_ptr<OrtValue, decltype(api->ReleaseValue)> input_owner(input_value, api->ReleaseValue);
    const OrtValue* inputs[] = {input_value};
    const char* input_names[] = {"codes"};
    const char* output_names[] = {"pcm"};
    OrtValue* output_value = nullptr;
    runtime.Check(api->Run(session_.get(), nullptr, input_names, inputs, 1, output_names, 1, &output_value));
    std::unique_ptr<OrtValue, decltype(api->ReleaseValue)> output_owner(output_value, api->ReleaseValue);
    OrtTensorTypeAndShapeInfo* shape_info = nullptr;
    runtime.Check(api->GetTensorTypeAndShape(output_value, &shape_info));
    std::unique_ptr<OrtTensorTypeAndShapeInfo, decltype(api->ReleaseTensorTypeAndShapeInfo)> output_type(
        shape_info, api->ReleaseTensorTypeAndShapeInfo);
    size_t count = 0;
    ONNXTensorElementDataType element_type;
    runtime.Check(api->GetTensorElementType(shape_info, &element_type));
    runtime.Check(api->GetTensorShapeElementCount(shape_info, &count));
    if (element_type != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT ||
        count != static_cast<size_t>(input_frames) * kSamplesPerFrame) {
      throw std::runtime_error("Unexpected Qwen decoder PCM shape");
    }
    void* data = nullptr;
    runtime.Check(api->GetTensorMutableData(output_value, &data));
    const auto* pcm = static_cast<const float*>(data);
    return {pcm, pcm + frames * kSamplesPerFrame};
  }

 private:
  OrtAllocator* Allocator() const {
    OrtAllocator* allocator = nullptr;
    runtime.Check(runtime.api->GetAllocatorWithDefaultOptions(&allocator));
    return allocator;
  }

  std::string ConsumeString(OrtAllocator* allocator, char* value) const {
    const auto free_string = [allocator](char* text) { allocator->Free(allocator, text); };
    std::unique_ptr<char, decltype(free_string)> owner(value, free_string);
    if (value == nullptr) throw std::runtime_error("ONNX Runtime returned no string");
    return value;
  }

  std::string Name(bool input) const {
    OrtAllocator* allocator = Allocator();
    char* value = nullptr;
    const auto* api = runtime.api;
    runtime.Check(input ? api->SessionGetInputName(session_.get(), 0, allocator, &value)
                        : api->SessionGetOutputName(session_.get(), 0, allocator, &value));
    return ConsumeString(allocator, value);
  }

  Runtime runtime;
  std::unique_ptr<OrtEnv, decltype(OrtApi::ReleaseEnv)> env_;
  std::unique_ptr<OrtSession, decltype(OrtApi::ReleaseSession)> session_;
  std::string backend_;
  bool profiling_;
  ONNXTensorElementDataType input_type_ = ONNX_TENSOR_ELEMENT_DATA_TYPE_UNDEFINED;
  int frames_ = 0;
};
}  // namespace lami_qwen_ort
