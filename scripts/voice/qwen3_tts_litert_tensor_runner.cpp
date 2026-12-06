// Standalone LiteRT 2.3 tensor-signature probe for Android and Linux.
#include <algorithm>
#include <chrono>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

#include "litert/c/litert_compiled_model.h"
#include "litert/c/litert_environment.h"
#include "litert/c/litert_model.h"
#include "litert/c/litert_opaque_options.h"
#include "litert/c/litert_options.h"
#include "litert/c/litert_tensor_buffer.h"

namespace {

void Check(LiteRtStatus status, const char* operation) {
  if (status != kLiteRtStatusOk) {
    throw std::runtime_error(std::string(operation) + " failed, status=" + std::to_string(status));
  }
}

struct Buffer {
  std::string name;
  LiteRtTensorBuffer handle = nullptr;
  std::vector<char> bytes;
  Buffer() = default;
  Buffer(const Buffer&) = delete;
  Buffer& operator=(const Buffer&) = delete;
  ~Buffer() { if (handle != nullptr) LiteRtDestroyTensorBuffer(handle); }
};

struct Session {
  LiteRtEnvironment environment = nullptr;
  LiteRtModel model = nullptr;
  LiteRtOptions options = nullptr;
  LiteRtCompiledModel compiled = nullptr;
  ~Session() {
    if (compiled != nullptr) LiteRtDestroyCompiledModel(compiled);
    if (options != nullptr) LiteRtDestroyOptions(options);
    if (model != nullptr) LiteRtDestroyModel(model);
    if (environment != nullptr) LiteRtDestroyEnvironment(environment);
  }
};

void Configure(LiteRtOptions options, const char* identifier, const std::string& settings) {
  auto* payload = strdup(settings.c_str());
  if (payload == nullptr) throw std::bad_alloc();
  LiteRtOpaqueOptions opaque = nullptr;
  const auto created = LiteRtCreateOpaqueOptions(identifier, payload, free, &opaque);
  if (created != kLiteRtStatusOk) free(payload);
  Check(created, "CreateOpaqueOptions");
  const auto added = LiteRtAddOpaqueOptions(options, opaque);
  if (added != kLiteRtStatusOk) LiteRtDestroyOpaqueOptions(opaque);
  Check(added, "AddOpaqueOptions");
}

void Bind(const Session& session, LiteRtSignature signature, LiteRtParamIndex signature_index,
          bool input, std::vector<Buffer>& buffers, std::vector<LiteRtTensorBuffer>& handles) {
  for (size_t index = 0; index < buffers.size(); ++index) {
    auto& buffer = buffers[index];
    const char* name = nullptr;
    LiteRtTensor tensor = nullptr;
    LiteRtTensorBufferRequirements requirements = nullptr;
    LiteRtRankedTensorType type{};
    if (input) {
      Check(LiteRtGetSignatureInputName(signature, index, &name), "GetSignatureInputName");
      Check(LiteRtGetSignatureInputTensorByIndex(signature, index, &tensor), "GetSignatureInputTensorByIndex");
      Check(LiteRtGetCompiledModelInputBufferRequirements(session.compiled, signature_index, index, &requirements),
            "GetCompiledModelInputBufferRequirements");
    } else {
      Check(LiteRtGetSignatureOutputName(signature, index, &name), "GetSignatureOutputName");
      Check(LiteRtGetSignatureOutputTensorByIndex(signature, index, &tensor), "GetSignatureOutputTensorByIndex");
      Check(LiteRtGetCompiledModelOutputBufferRequirements(session.compiled, signature_index, index, &requirements),
            "GetCompiledModelOutputBufferRequirements");
    }
    buffer.name = name;
    Check(LiteRtGetRankedTensorType(tensor, &type), "GetRankedTensorType");
    Check(LiteRtCreateManagedTensorBufferFromRequirements(session.environment, &type, requirements, &buffer.handle),
          "CreateManagedTensorBufferFromRequirements");
    size_t count = 0;
    Check(LiteRtGetTensorBufferPackedSize(buffer.handle, &count), "GetTensorBufferPackedSize");
    buffer.bytes.resize(count);
    handles.push_back(buffer.handle);
    std::cout << (input ? "input " : "output ") << index << ' ' << name << ' ' << count << '\n';
  }
}

void Write(Buffer& buffer) {
  void* address = nullptr;
  Check(LiteRtLockTensorBuffer(buffer.handle, &address, kLiteRtTensorBufferLockModeWrite), "LockTensorBufferWrite");
  std::memcpy(address, buffer.bytes.data(), buffer.bytes.size());
  Check(LiteRtUnlockTensorBuffer(buffer.handle), "UnlockTensorBufferWrite");
}

void Read(Buffer& buffer) {
  void* address = nullptr;
  Check(LiteRtLockTensorBuffer(buffer.handle, &address, kLiteRtTensorBufferLockModeRead), "LockTensorBufferRead");
  std::memcpy(buffer.bytes.data(), address, buffer.bytes.size());
  Check(LiteRtUnlockTensorBuffer(buffer.handle), "UnlockTensorBufferRead");
}

}  // namespace

int main(int argc, char** argv) {
  if (argc != 9) {
    std::cerr << "Usage: runner RUNTIME_DIR MODEL SIGNATURE cpu|gpu-fp32|gpu-fp16 THREADS REPEATS INPUT OUTPUT\n";
    return 2;
  }
  try {
    using Clock = std::chrono::steady_clock;
    const auto start = Clock::now();
    const std::string backend = argv[4];
    const bool gpu = backend == "gpu-fp32" || backend == "gpu-fp16";
    const int threads = std::stoi(argv[5]);
    const int repeats = std::stoi(argv[6]);
    if ((!gpu && backend != "cpu") || threads < 1 || repeats < 2) throw std::runtime_error("Invalid options");
    const LiteRtHwAccelerators requested = gpu ? kLiteRtHwAcceleratorGpu : kLiteRtHwAcceleratorCpu;
    LiteRtEnvOption env_options[2] = {};
    env_options[0].tag = kLiteRtEnvOptionTagRuntimeLibraryDir;
    env_options[0].value.type = kLiteRtAnyTypeString;
    env_options[0].value.str_value = argv[1];
    env_options[1].tag = kLiteRtEnvOptionTagAutoRegisterAccelerators;
    env_options[1].value.type = kLiteRtAnyTypeInt;
    env_options[1].value.int_value = requested;
    Session session;
    Check(LiteRtCreateEnvironment(2, env_options, &session.environment), "CreateEnvironment");
    Check(LiteRtCreateModelFromFile(session.environment, argv[2], &session.model), "CreateModelFromFile");
    Check(LiteRtCreateOptions(&session.options), "CreateOptions");
    Check(LiteRtSetOptionsHardwareAccelerators(session.options, requested), "SetOptionsHardwareAccelerators");
    if (gpu) Configure(session.options, "gpu_options", backend == "gpu-fp32" ? "precision = 2\n" : "precision = 1\n");
    else Configure(session.options, "xnnpack", "num_threads = " + std::to_string(threads) + "\n");
    Check(LiteRtCreateCompiledModel(session.environment, session.model, session.options, &session.compiled),
          "CreateCompiledModel");
    bool delegated = false;
    Check(LiteRtCompiledModelIsNonCpuFullyAccelerated(session.compiled, &delegated), "CheckFullDelegation");
    if (gpu && !delegated) throw std::runtime_error("Requested full GPU delegation was not obtained");
    LiteRtSignature signature = nullptr;
    LiteRtParamIndex signature_count = 0, signature_index = 0;
    Check(LiteRtGetNumModelSignatures(session.model, &signature_count), "GetNumModelSignatures");
    for (; signature_index < signature_count; ++signature_index) {
      const char* key = nullptr;
      Check(LiteRtGetModelSignature(session.model, signature_index, &signature), "GetModelSignature");
      Check(LiteRtGetSignatureKey(signature, &key), "GetSignatureKey");
      if (std::string(key) == argv[3]) break;
    }
    if (signature_index == signature_count) throw std::runtime_error("Unknown signature");
    LiteRtParamIndex in_count = 0, out_count = 0;
    Check(LiteRtGetNumSignatureInputs(signature, &in_count), "GetNumSignatureInputs");
    Check(LiteRtGetNumSignatureOutputs(signature, &out_count), "GetNumSignatureOutputs");
    std::vector<Buffer> inputs(in_count), outputs(out_count);
    std::vector<LiteRtTensorBuffer> in_handles, out_handles;
    Bind(session, signature, signature_index, true, inputs, in_handles);
    Bind(session, signature, signature_index, false, outputs, out_handles);
    std::cout << "backend " << backend << " non_cpu_fully_accelerated " << delegated << " load_ms "
              << std::chrono::duration<double, std::milli>(Clock::now() - start).count() << std::endl;

    std::ifstream fixture(argv[7], std::ios::binary);
    if (!fixture) throw std::runtime_error("Could not open fixture");
    for (auto& input : inputs) {
      if (!fixture.read(input.bytes.data(), input.bytes.size())) throw std::runtime_error("Fixture is truncated");
    }
    if (fixture.peek() != std::ifstream::traits_type::eof()) throw std::runtime_error("Fixture has trailing bytes");
    const bool resident = std::getenv("QWEN_RESIDENT_CACHE") != nullptr;
    std::vector<std::pair<size_t, size_t>> cache;
    if (resident) {
      for (size_t i = 0; i < inputs.size(); ++i) {
        if (inputs[i].name.rfind("kv_cache_", 0) != 0) continue;
        const auto found = std::find_if(outputs.begin(), outputs.end(), [&](const Buffer& output) {
          return output.name == inputs[i].name && output.bytes.size() == inputs[i].bytes.size();
        });
        if (found == outputs.end()) throw std::runtime_error("No matching cache output for " + inputs[i].name);
        cache.emplace_back(i, found - outputs.begin());
      }
      if (cache.empty()) throw std::runtime_error("No matching cache tensors");
      std::cout << "resident_cache_tensors " << cache.size() << std::endl;
    }
    for (int run = 0; run <= repeats; ++run) {
      const auto began = Clock::now();
      for (auto& input : inputs) {
        if (!resident || run == 0 || input.name.rfind("kv_cache_", 0) != 0) Write(input);
      }
      Check(LiteRtRunCompiledModel(session.compiled, signature_index, in_count, in_handles.data(),
                                  out_count, out_handles.data()), "RunCompiledModel");
      for (auto& output : outputs) {
        if (!resident || output.name.rfind("kv_cache_", 0) != 0) Read(output);
      }
      std::cout << (run == 0 ? "first_ms " : "warm_ms ")
                << std::chrono::duration<double, std::milli>(Clock::now() - began).count() << std::endl;
      if (run < repeats) {
        for (const auto& [input, output] : cache) std::swap(in_handles[input], out_handles[output]);
      }
    }
    if (resident) {
      for (const auto& [input, output] : cache) {
        Buffer& buffer = out_handles[output] == outputs[output].handle ? outputs[output] : inputs[input];
        Read(buffer);
        if (&buffer != &outputs[output]) outputs[output].bytes = buffer.bytes;
      }
    }
    std::ofstream result(argv[8], std::ios::binary | std::ios::trunc);
    for (const auto& output : outputs) result.write(output.bytes.data(), output.bytes.size());
    if (!result) throw std::runtime_error("Could not write results");
    return 0;
  } catch (const std::exception& error) {
    std::cerr << error.what() << '\n';
    return 1;
  }
}
