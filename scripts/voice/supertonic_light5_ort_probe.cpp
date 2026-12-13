// Current INT8 graphs, CPU only, using the same fixed inputs as the GPU replay.
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>
#include "onnxruntime_cxx_api.h"

using Clock = std::chrono::steady_clock;
double Milliseconds(Clock::time_point start) {
  return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
}
void Require(bool condition, const std::string& message) {
  if (!condition) throw std::runtime_error(message);
}
std::vector<int64_t> Shape(const std::string& path) {
  std::ifstream input(path);
  std::vector<int64_t> shape;
  int64_t dimension;
  while (input >> dimension) {
    Require(dimension > 0, "Invalid fixture shape");
    shape.push_back(dimension);
  }
  Require(input.eof() && !shape.empty() && shape.size() <= 8, "Cannot read fixture shape: " + path);
  return shape;
}
size_t Count(const std::vector<int64_t>& shape) {
  size_t count = 1;
  for (auto dimension : shape) {
    Require(count <= (1u << 26) / size_t(dimension), "Fixture is too large");
    count *= dimension;
  }
  return count;
}
std::vector<float> Load(const std::string& path, size_t count) {
  std::ifstream input(path, std::ios::binary | std::ios::ate);
  Require(input.good() && input.tellg() == std::streamoff(count * sizeof(float)), "Fixture size mismatch: " + path);
  std::vector<float> values(count);
  input.seekg(0); input.read(reinterpret_cast<char*>(values.data()), count * sizeof(float));
  Require(input.good(), "Cannot read fixture");
  for (float value : values) Require(std::isfinite(value), "Nonfinite fixture");
  return values;
}
struct Difference { double max_abs, relative_l2; };
Difference Compare(const std::vector<float>& actual, const std::vector<float>& expected) {
  Require(actual.size() == expected.size(), "PCM lengths differ");
  double maximum = 0, squared_delta = 0, squared_reference = 0;
  for (size_t i = 0; i < actual.size(); ++i) {
    Require(std::isfinite(actual[i]), "Nonfinite PCM");
    const double delta = double(actual[i]) - expected[i];
    maximum = std::max(maximum, std::abs(delta));
    squared_delta += delta * delta;
    squared_reference += double(expected[i]) * expected[i];
  }
  return {maximum, std::sqrt(squared_delta / std::max(squared_reference, 1e-24))};
}
int main(int argc, char** argv) {
  if (argc != 9) {
    std::cerr << "Usage: light5-ort-probe VECTOR_ONNX VOCODER_ONNX FIXTURE_DIR THREADS WARMUPS REPEATS OUTPUT_PCM_F32LE int8|int8-device-repeatability\n";
    return 2;
  }
  try {
    const uint32_t endian = 1;
    Require(*reinterpret_cast<const char*>(&endian) == 1, "Little-endian machine required");
    const std::string reference_mode = argv[8];
    const bool device_reference = reference_mode == "int8-device-repeatability";
    Require(reference_mode == "int8" || device_reference, "The baseline must use the staged INT8 graphs");
    const int threads = std::stoi(argv[4]), warmups = std::stoi(argv[5]), repeats = std::stoi(argv[6]);
    Require(threads >= 1 && threads <= 16 && warmups >= 0 && warmups <= 10 && repeats >= 2 && repeats <= 30, "Invalid benchmark options");
    const auto begin_load = Clock::now();
    Ort::Env environment(ORT_LOGGING_LEVEL_ERROR, "light5-cpu-probe");
    Ort::SessionOptions options;
    options.SetIntraOpNumThreads(threads);
    options.SetInterOpNumThreads(1);
    Ort::Session vector(environment, argv[1], options), vocoder(environment, argv[2], options);
    Require(vector.GetInputCount() == 7 && vector.GetOutputCount() == 1 && vocoder.GetInputCount() == 1 && vocoder.GetOutputCount() == 1, "Unexpected ONNX bindings");
    const double load_ms = Milliseconds(begin_load);
    const std::string directory = argv[3];
    const std::array<const char*, 7> names = {{"noisy_latent", "text_emb", "style_ttl", "latent_mask", "text_mask", "current_step", "total_step"}};
    std::array<std::vector<int64_t>, 7> shapes;
    std::array<std::vector<float>, 7> inputs;
    std::vector<Ort::Value> tensors;
    const auto memory = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
    for (size_t i = 0; i < names.size(); ++i) {
      shapes[i] = Shape(directory + "/" + names[i] + ".shape");
      inputs[i] = Load(directory + "/" + names[i] + ".f32le", Count(shapes[i]));
      tensors.push_back(Ort::Value::CreateTensor<float>(memory, inputs[i].data(), inputs[i].size(), shapes[i].data(), shapes[i].size()));
    }
    Require(inputs[5].size() == 1 && inputs[6].size() == 1 && inputs[6][0] == 5, "Expected five denoising steps");
    const auto initial_latent = inputs[0];
    const auto pcm_shape = Shape(directory + "/pcm_fp32.shape");
    const auto expected_int8 = Load(directory + "/pcm_int8.f32le", Count(pcm_shape));
    const auto expected_fp32 = Load(directory + "/pcm_fp32.f32le", Count(pcm_shape));
    std::vector<float> pcm(expected_fp32.size());
    std::vector<float> first_device_pcm;
    const char* vocoder_input = "latent";
    // Names are checked against the pinned source graphs before execution.
    Ort::AllocatorWithDefaultOptions allocator;
    auto vector_output_name = vector.GetOutputNameAllocated(0, allocator);
    auto vocoder_output_name = vocoder.GetOutputNameAllocated(0, allocator);
    const char* vector_output = vector_output_name.get();
    const char* vocoder_output = vocoder_output_name.get();
    std::cout << std::setprecision(12) << "{\"event\":\"open\",\"backend\":\"onnx_cpu_int8\",\"onnxruntime_version\":"
              << std::quoted(std::string(OrtGetApiBase()->GetVersionString())) << ",\"load_ms\":" << load_ms
              << ",\"threads\":" << threads << ",\"reference_mode\":" << std::quoted(reference_mode)
              << ",\"cpu_frontend_included\":false}" << std::endl;
    for (int trial = 0; trial <= warmups + repeats; ++trial) {
      const auto begin = Clock::now();
      std::copy(initial_latent.begin(), initial_latent.end(), inputs[0].begin());
      for (int step = 0; step < 5; ++step) {
        inputs[5][0] = float(step);
        auto output = vector.Run(Ort::RunOptions{nullptr}, names.data(), tensors.data(), tensors.size(), &vector_output, 1);
        Require(output[0].GetTensorTypeAndShapeInfo().GetElementCount() == inputs[0].size(), "Latent output shape differs");
        const float* result = output[0].GetTensorData<float>();
        std::copy(result, result + inputs[0].size(), inputs[0].begin());
      }
      const double vector_ms = Milliseconds(begin);
      const auto vocoder_begin = Clock::now();
      auto output = vocoder.Run(Ort::RunOptions{nullptr}, &vocoder_input, tensors.data(), 1, &vocoder_output, 1);
      Require(output[0].GetTensorTypeAndShapeInfo().GetElementCount() == pcm.size(), "PCM output shape differs");
      const float* result = output[0].GetTensorData<float>();
      std::copy(result, result + pcm.size(), pcm.begin());
      const double vocoder_ms = Milliseconds(vocoder_begin), total_ms = Milliseconds(begin);
      const auto own_difference = Compare(pcm, expected_int8), fp32_difference = Compare(pcm, expected_fp32);
      const bool host_parity = own_difference.max_abs <= 0.002 && own_difference.relative_l2 <= 0.01;
      if (trial == 0) first_device_pcm = pcm;
      const auto repeat_difference = Compare(pcm, first_device_pcm);
      if (!device_reference && !host_parity) {
        std::ofstream diagnostic(argv[7], std::ios::binary | std::ios::trunc);
        diagnostic.write(reinterpret_cast<const char*>(pcm.data()), pcm.size() * sizeof(float));
        Require(diagnostic.good(), "Cannot save diagnostic PCM");
        diagnostic.close();
        std::cout << "{\"event\":\"diagnostic_pcm\",\"host_int8_parity_passed\":false,\"pcm_vs_int8_max_abs\":"
                  << own_difference.max_abs << ",\"pcm_vs_int8_relative_l2\":" << own_difference.relative_l2
                  << ",\"pcm_vs_fp32_max_abs\":" << fp32_difference.max_abs
                  << ",\"offline_core_pcm_ms\":" << total_ms << "}" << std::endl;
      }
      if (device_reference) {
        Require(repeat_difference.max_abs <= 1e-6 && repeat_difference.relative_l2 <= 1e-5,
                "INT8 output is not reproducible on this device");
      } else {
        Require(host_parity, "INT8 output differs from the host INT8 reference");
      }
      const char* phase = trial == 0 ? "cold" : trial <= warmups ? "warmup" : "measured";
      std::cout << "{\"event\":\"trial\",\"trial\":" << trial << ",\"phase\":" << std::quoted(phase)
                << ",\"vector_5_steps_ms\":" << vector_ms << ",\"vocoder_ms\":" << vocoder_ms
                << ",\"offline_core_pcm_ms\":" << total_ms << ",\"pcm_vs_int8_max_abs\":" << own_difference.max_abs
                << ",\"pcm_vs_int8_relative_l2\":" << own_difference.relative_l2
                << ",\"host_int8_parity_passed\":" << (host_parity ? "true" : "false")
                << ",\"device_repeat_max_abs\":" << repeat_difference.max_abs
                << ",\"device_repeat_relative_l2\":" << repeat_difference.relative_l2
                << ",\"pcm_vs_fp32_max_abs\":" << fp32_difference.max_abs << ",\"parity_passed\":true}" << std::endl;
    }
    std::ofstream output(argv[7], std::ios::binary | std::ios::trunc);
    output.write(reinterpret_cast<const char*>(pcm.data()), pcm.size() * sizeof(float));
    Require(output.good(), "Cannot save PCM output");
    std::cout << "{\"event\":\"complete\",\"pcm_samples\":" << pcm.size() << ",\"audio_playback\":false}" << std::endl;
  } catch (const std::exception& error) {
    std::cerr << "{\"event\":\"error\",\"message\":" << std::quoted(std::string(error.what())) << "}" << std::endl;
    return 1;
  }
}
