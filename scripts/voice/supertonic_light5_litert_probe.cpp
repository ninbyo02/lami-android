// Silent, isolated five-step Light5 replay. No app settings or audio devices.
// Every GPU output is read back; transfers/synchronization are inside timing.
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

#include "litert/c/internal/litert_accelerator.h"
#include "litert/c/litert_compiled_model.h"
#include "litert/c/litert_environment.h"
#include "litert/c/litert_model.h"
#include "litert/c/litert_opaque_options.h"
#include "litert/c/litert_options.h"
#include "litert/c/litert_tensor_buffer.h"

using Clock = std::chrono::steady_clock;
double Milliseconds(Clock::time_point start) {
  return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
}
void Check(LiteRtStatus status, const char* operation) {
  if (status != kLiteRtStatusOk) {
    throw std::runtime_error(std::string(operation) + " failed, status=" + std::to_string(status));
  }
}
void Require(bool condition, const std::string& message) {
  if (!condition) throw std::runtime_error(message);
}
void Configure(LiteRtOptions options, const char* identifier, const std::string& toml) {
  char* data = strdup(toml.c_str());
  if (!data) throw std::bad_alloc();
  LiteRtOpaqueOptions opaque = nullptr;
  auto status = LiteRtCreateOpaqueOptions(identifier, data, free, &opaque);
  if (status != kLiteRtStatusOk) free(data);
  Check(status, "create accelerator options");
  status = LiteRtAddOpaqueOptions(options, opaque);
  if (status != kLiteRtStatusOk) LiteRtDestroyOpaqueOptions(opaque);
  Check(status, "attach accelerator options");
}
size_t Elements(const LiteRtRankedTensorType& type) {
  Require(type.element_type == kLiteRtElementTypeFloat32, "Only FP32 fixtures are supported");
  size_t count = 1;
  for (unsigned int axis = 0; axis < type.layout.rank; ++axis) {
    const auto dimension = type.layout.dimensions[axis];
    Require(dimension > 0 && count <= (1u << 26) / size_t(dimension), "Invalid static tensor shape");
    count *= dimension;
  }
  return count;
}
struct Buffer {
  LiteRtTensorBuffer handle = nullptr;
  size_t count = 0;
  std::string name;
  Buffer() = default;
  Buffer(const Buffer&) = delete;
  Buffer& operator=(const Buffer&) = delete;
  ~Buffer() { if (handle) LiteRtDestroyTensorBuffer(handle); }

  void Write(const float* values, size_t size) {
    Require(size == count, "Input length mismatch: " + name);
    void* pointer = nullptr;
    Check(LiteRtLockTensorBuffer(handle, &pointer, kLiteRtTensorBufferLockModeWrite), "input lock");
    std::memcpy(pointer, values, size * sizeof(float));
    Check(LiteRtUnlockTensorBuffer(handle), "input unlock");
  }
  void Read(std::vector<float>& values) {
    Require(values.size() == count, "Output length mismatch");
    void* pointer = nullptr;
    Check(LiteRtLockTensorBuffer(handle, &pointer, kLiteRtTensorBufferLockModeRead), "output lock");
    std::memcpy(values.data(), pointer, count * sizeof(float));
    Check(LiteRtUnlockTensorBuffer(handle), "output unlock");
  }
};
struct Session {
  LiteRtEnvironment environment = nullptr;
  LiteRtModel model = nullptr;
  LiteRtOptions options = nullptr;
  LiteRtCompiledModel compiled = nullptr;
  std::vector<Buffer> inputs, outputs;
  std::vector<LiteRtTensorBuffer> input_handles, output_handles;
  bool fully_non_cpu = false;
  double load_ms = 0;
  std::string accelerator_names;

  ~Session() {
    inputs.clear(); outputs.clear();
    if (compiled) LiteRtDestroyCompiledModel(compiled);
    if (options) LiteRtDestroyOptions(options);
    if (model) LiteRtDestroyModel(model);
    if (environment) LiteRtDestroyEnvironment(environment);
  }
  void Open(const char* runtime, const char* path, bool gpu, int threads, size_t input_count) {
    const auto begin = Clock::now();
#ifdef LAMI_HOST_CPU_ONLY
    Require(!gpu, "The host validation binary only permits CPU execution");
#endif
    const auto hardware = gpu ? kLiteRtHwAcceleratorGpu : kLiteRtHwAcceleratorCpu;
    LiteRtEnvOption env[2]{};
    env[0].tag = kLiteRtEnvOptionTagRuntimeLibraryDir;
    env[0].value.type = kLiteRtAnyTypeString;
    env[0].value.str_value = runtime;
    env[1].tag = kLiteRtEnvOptionTagAutoRegisterAccelerators;
    env[1].value.type = kLiteRtAnyTypeInt;
    env[1].value.int_value = hardware;
    Check(LiteRtCreateEnvironment(2, env, &environment), "environment");
    size_t accelerator_count = 0;
    Check(LiteRtGetNumAccelerators(environment, &accelerator_count), "accelerator count");
    for (size_t i = 0; i < accelerator_count; ++i) {
      LiteRtAccelerator accelerator = nullptr;
      const char* name = nullptr;
      LiteRtHwAcceleratorSet support = 0;
      Check(LiteRtGetAccelerator(environment, i, &accelerator), "accelerator");
      Check(LiteRtGetAcceleratorHardwareSupport(accelerator, &support), "accelerator hardware");
      if ((support & hardware) == 0) continue;
      Check(LiteRtGetAcceleratorName(accelerator, &name), "accelerator name");
      if (!accelerator_names.empty()) accelerator_names += ", ";
      accelerator_names += name;
    }
    Require(!accelerator_names.empty(), "Requested accelerator was not registered");
    Check(LiteRtCreateModelFromFile(environment, path, &model), "load model");
    Check(LiteRtCreateOptions(&options), "options");
    Check(LiteRtSetOptionsHardwareAccelerators(options, hardware), "select hardware");
    Configure(options, gpu ? "gpu_options" : "xnnpack",
              gpu ? "precision = 2\n" : "num_threads = " + std::to_string(threads) + "\n");
    Check(LiteRtCreateCompiledModel(environment, model, options, &compiled), "compile model");
#ifndef LAMI_HOST_CPU_ONLY
    if (gpu) {
      Check(LiteRtCompiledModelIsNonCpuFullyAccelerated(compiled, &fully_non_cpu), "non-CPU delegation");
      Require(fully_non_cpu, "Partial GPU delegation: this run cannot be reported as fully GPU");
    }
#endif
    LiteRtParamIndex signatures = 0;
    Check(LiteRtGetNumModelSignatures(model, &signatures), "signature count");
    Require(signatures == 1, "Exactly one model signature is required");
    LiteRtSignature signature = nullptr;
    Check(LiteRtGetModelSignature(model, 0, &signature), "model signature");
    LiteRtParamIndex ni = 0, no = 0;
    Check(LiteRtGetNumSignatureInputs(signature, &ni), "input count");
    Check(LiteRtGetNumSignatureOutputs(signature, &no), "output count");
    Require(ni == input_count && no == 1, "Unexpected model bindings");
    inputs = std::vector<Buffer>(ni);
    outputs = std::vector<Buffer>(no);
    Describe(signature, true, inputs, input_handles);
    Describe(signature, false, outputs, output_handles);
    load_ms = Milliseconds(begin);
  }
  void Describe(LiteRtSignature signature, bool input, std::vector<Buffer>& buffers,
                std::vector<LiteRtTensorBuffer>& handles) {
    for (size_t i = 0; i < buffers.size(); ++i) {
      auto& buffer = buffers[i];
      const char* name = nullptr;
      LiteRtTensor tensor = nullptr;
      LiteRtTensorBufferRequirements requirements = nullptr;
      if (input) {
        Check(LiteRtGetSignatureInputName(signature, i, &name), "input name");
        Check(LiteRtGetSignatureInputTensorByIndex(signature, i, &tensor), "input tensor");
        Check(LiteRtGetCompiledModelInputBufferRequirements(compiled, 0, i, &requirements), "input requirements");
      } else {
        Check(LiteRtGetSignatureOutputName(signature, i, &name), "output name");
        Check(LiteRtGetSignatureOutputTensorByIndex(signature, i, &tensor), "output tensor");
        Check(LiteRtGetCompiledModelOutputBufferRequirements(compiled, 0, i, &requirements), "output requirements");
      }
      buffer.name = name;
      if (input) Require(buffer.name == "args_" + std::to_string(i), "Unexpected converted input name");
      LiteRtRankedTensorType type{};
      Check(LiteRtGetRankedTensorType(tensor, &type), "tensor type");
      buffer.count = Elements(type);
      Check(LiteRtCreateManagedTensorBufferFromRequirements(environment, &type, requirements, &buffer.handle), "allocate buffer");
      size_t packed_size = 0;
      Check(LiteRtGetTensorBufferPackedSize(buffer.handle, &packed_size), "packed size");
      Require(packed_size == buffer.count * sizeof(float), "Unexpected buffer storage layout");
      handles.push_back(buffer.handle);
    }
  }
  void Run() {
    Check(LiteRtRunCompiledModel(compiled, 0, input_handles.size(), input_handles.data(),
                                output_handles.size(), output_handles.data()), "inference");
  }
};
std::vector<float> Load(const std::string& path, size_t count) {
  std::ifstream file(path, std::ios::binary | std::ios::ate);
  Require(file.good() && file.tellg() == std::streamoff(count * sizeof(float)), "Fixture size mismatch: " + path);
  std::vector<float> values(count);
  file.seekg(0); file.read(reinterpret_cast<char*>(values.data()), count * sizeof(float));
  Require(file.good(), "Cannot read fixture: " + path);
  for (float value : values) Require(std::isfinite(value), "Nonfinite fixture");
  return values;
}
struct Difference { double max_abs, relative_l2; };
Difference Compare(const std::vector<float>& actual, const std::vector<float>& expected) {
  Require(actual.size() == expected.size(), "Comparison shape differs");
  double maximum = 0, squared_delta = 0, squared_reference = 0;
  for (size_t i = 0; i < actual.size(); ++i) {
    Require(std::isfinite(actual[i]), "Nonfinite inference output");
    const double delta = double(actual[i]) - expected[i];
    maximum = std::max(maximum, std::abs(delta));
    squared_delta += delta * delta;
    squared_reference += double(expected[i]) * expected[i];
  }
  const auto relative = std::sqrt(squared_delta / std::max(squared_reference, 1e-24));
  Require(maximum <= 0.002 && relative <= 0.01, "FP32 numerical parity failed: max_abs=" +
          std::to_string(maximum) + ", relative_l2=" + std::to_string(relative));
  return {maximum, relative};
}
int main(int argc, char** argv) {
  if (argc != 10) {
    std::cerr << "Usage: light5-probe RUNTIME_DIR VECTOR_TFLITE VOCODER_TFLITE FIXTURE_DIR cpu|gpu-fp32 THREADS WARMUPS REPEATS OUTPUT_PCM_F32LE\n";
    return 2;
  }
  try {
    const uint32_t endian = 1;
    Require(*reinterpret_cast<const char*>(&endian) == 1, "Little-endian machine required");
    const std::string backend = argv[5], directory = argv[4];
    const bool gpu = backend == "gpu-fp32";
    Require(gpu || backend == "cpu", "Invalid backend");
    const int threads = std::stoi(argv[6]), warmups = std::stoi(argv[7]), repeats = std::stoi(argv[8]);
    Require(threads >= 1 && threads <= 16 && warmups >= 0 && warmups <= 10 && repeats >= 2 && repeats <= 30, "Invalid benchmark options");
    Session vector, vocoder;
    vector.Open(argv[1], argv[2], gpu, threads, 7);
    vocoder.Open(argv[1], argv[3], gpu, threads, 1);
    const std::array<const char*, 7> roles = {{"noisy_latent", "text_emb", "style_ttl", "latent_mask", "text_mask", "current_step", "total_step"}};
    std::array<std::vector<float>, 7> inputs;
    for (size_t i = 0; i < inputs.size(); ++i) inputs[i] = Load(directory + "/" + roles[i] + ".f32le", vector.inputs[i].count);
    Require(inputs[5].size() == 1 && inputs[6].size() == 1 && inputs[6][0] == 5, "Expected five-step Light5 fixture");
    Require(vector.outputs[0].count == inputs[0].size() && vocoder.inputs[0].count == inputs[0].size(), "Latent shapes do not connect");
    std::array<std::vector<float>, 5> references, latent_outputs;
    for (int step = 0; step < 5; ++step) {
      references[step] = Load(directory + "/vector-step" + std::to_string(step) + ".f32le", inputs[0].size());
      latent_outputs[step].resize(inputs[0].size());
    }
    auto expected_pcm = Load(directory + "/pcm_fp32.f32le", vocoder.outputs[0].count);
    std::vector<float> pcm(expected_pcm.size());
    std::cout << std::setprecision(12) << "{\"event\":\"open\",\"backend\":" << std::quoted(backend)
              << ",\"vector_accelerator\":" << std::quoted(vector.accelerator_names)
              << ",\"vocoder_accelerator\":" << std::quoted(vocoder.accelerator_names)
              << ",\"fully_non_cpu\":" << (vector.fully_non_cpu && vocoder.fully_non_cpu ? "true" : "false")
              << ",\"vector_load_ms\":" << vector.load_ms << ",\"vocoder_load_ms\":" << vocoder.load_ms
              << ",\"threads\":" << threads << ",\"host_roundtrip_per_step\":true,\"cpu_frontend_included\":false}" << std::endl;
    for (int trial = 0; trial <= warmups + repeats; ++trial) {
      const auto begin = Clock::now();
      for (size_t i = 0; i < inputs.size(); ++i) vector.inputs[i].Write(inputs[i].data(), inputs[i].size());
      for (int step = 0; step < 5; ++step) {
        const float current_step = float(step);
        vector.inputs[5].Write(&current_step, 1);
        if (step > 0) vector.inputs[0].Write(latent_outputs[step - 1].data(), inputs[0].size());
        vector.Run();
        vector.outputs[0].Read(latent_outputs[step]);
      }
      const double vector_ms = Milliseconds(begin);
      const auto vocoder_begin = Clock::now();
      vocoder.inputs[0].Write(latent_outputs[4].data(), inputs[0].size());
      vocoder.Run();
      vocoder.outputs[0].Read(pcm);
      const double vocoder_ms = Milliseconds(vocoder_begin), total_ms = Milliseconds(begin);
      double vector_max = 0;
      for (int step = 0; step < 5; ++step) vector_max = std::max(vector_max, Compare(latent_outputs[step], references[step]).max_abs);
      const auto difference = Compare(pcm, expected_pcm);
      const char* phase = trial == 0 ? "cold" : trial <= warmups ? "warmup" : "measured";
      std::cout << "{\"event\":\"trial\",\"trial\":" << trial << ",\"phase\":" << std::quoted(phase)
                << ",\"vector_5_steps_ms\":" << vector_ms << ",\"vocoder_ms\":" << vocoder_ms
                << ",\"offline_core_pcm_ms\":" << total_ms << ",\"vector_max_abs\":" << vector_max
                << ",\"pcm_max_abs\":" << difference.max_abs << ",\"pcm_relative_l2\":" << difference.relative_l2
                << ",\"parity_passed\":true}" << std::endl;
    }
    std::ofstream output(argv[9], std::ios::binary | std::ios::trunc);
    output.write(reinterpret_cast<const char*>(pcm.data()), pcm.size() * sizeof(float));
    Require(output.good(), "Cannot save PCM output");
    std::cout << "{\"event\":\"complete\",\"pcm_samples\":" << pcm.size() << ",\"audio_playback\":false}" << std::endl;
  } catch (const std::exception& error) {
    std::cerr << "{\"event\":\"error\",\"message\":" << std::quoted(std::string(error.what())) << "}" << std::endl;
    return 1;
  }
}
