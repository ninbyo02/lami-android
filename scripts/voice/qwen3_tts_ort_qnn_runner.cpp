#include "lami_qwen_ort_runtime.h"

#include <chrono>
#include <cmath>
#include <fstream>
#include <iomanip>
#include <iostream>

namespace {
using Clock = std::chrono::steady_clock;

double Elapsed(Clock::time_point start) {
  return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
}

std::vector<int64_t> ReadCodes(const char* path) {
  std::ifstream file(path, std::ios::binary | std::ios::ate);
  const std::streamoff size = file.tellg();
  const size_t row_size = lami_qwen_ort::kBooks * sizeof(int64_t);
  if (!file || size < 0 || static_cast<size_t>(size) % row_size != 0 ||
      size < static_cast<std::streamoff>(2 * row_size) ||
      size > static_cast<std::streamoff>(lami_qwen_ort::kMaximumFrames * row_size)) {
    throw std::runtime_error("Invalid codec fixture file");
  }
  std::vector<int64_t> values(size / sizeof(int64_t));
  file.seekg(0);
  if (!file.read(reinterpret_cast<char*>(values.data()), size)) throw std::runtime_error("Could not read codec fixture");
  return values;
}
}  // namespace

int main(int argc, char** argv) {
  if (argc != 11) {
    std::cerr << "Usage: qwen-ort MODEL CODES PCM BACKEND ORT_LIBRARY QNN_LIBRARY THREADS WARMUP REPEATS PROFILE_PREFIX\n";
    return 2;
  }
  try {
    const int warmups = std::stoi(argv[8]);
    const int repeats = std::stoi(argv[9]);
    if (warmups < 1 || warmups > 20 || repeats < 2 || repeats > 100) throw std::runtime_error("Invalid repeat counts");
    const auto codes = ReadCodes(argv[2]);
    const int threads = std::stoi(argv[7]);
    const std::string backend_path = std::string(argv[6]) == "-" ? "" : argv[6];
    std::vector<float> pcm;
    {
      const auto load_started = Clock::now();
      lami_qwen_ort::Decoder decoder(argv[1], threads, argv[4], argv[5], backend_path, "");
      std::cout << std::fixed << std::setprecision(6) << "decoder " << decoder.Evidence()
                << " capacity=" << decoder.FrameCapacity() << " load_ms=" << Elapsed(load_started) << '\n';
      for (int index = 0; index < warmups + repeats; ++index) {
        const auto started = Clock::now();
        auto samples = decoder.Decode(codes);
        const auto duration = Elapsed(started);
        if (index >= warmups) std::cout << "warm_ms=" << duration << '\n';
        if (index == 0) pcm = std::move(samples);
      }
    }
    if (std::any_of(pcm.begin(), pcm.end(), [](float value) { return !std::isfinite(value) || std::abs(value) > 1.f; }) ||
        std::none_of(pcm.begin(), pcm.end(), [](float value) { return std::abs(value) > 1e-5f; })) {
      throw std::runtime_error("Invalid PCM waveform");
    }
    std::ofstream output(argv[3], std::ios::binary);
    if (!output.write(reinterpret_cast<const char*>(pcm.data()), pcm.size() * sizeof(float))) {
      throw std::runtime_error("Could not write PCM fixture");
    }
    // Per-node profiling can skew timings by different amounts for fused QNN and CPU.
    lami_qwen_ort::Decoder profiled(argv[1], threads, argv[4], argv[5], backend_path, argv[10]);
    profiled.Decode(codes);
    std::cout << "profile_path=" << profiled.EndProfiling() << '\n';
    return 0;
  } catch (const std::exception& error) {
    std::cerr << "Qwen ORT run failed: " << error.what() << '\n';
    return 1;
  }
}
