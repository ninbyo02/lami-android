#include "bf16_dot_linear.h"
#include "../qwen3_tts_bf16_linear.h"

#include <chrono>
#include <cstdlib>
#include <cstring>
#include <iomanip>
#include <iostream>
#include <numeric>
#include <random>
#include <string_view>
#include <utility>

namespace dot = lami::tts::bf16_dot;
using Clock = std::chrono::steady_clock;

void require(bool condition, const char* message) {
    if (!condition) throw std::runtime_error(message);
}

template <class F> void rejects(F&& function) {
    bool rejected = false;
    try { function(); } catch (const std::exception&) { rejected = true; }
    require(rejected, "Expected invalid argument to be rejected");
}

void conversion_tests() {
    require(dot::round_bf16(0.0f) == 0, "Positive zero");
    require(dot::round_bf16(-0.0f) == 0x8000, "Negative zero");
    require(dot::round_bf16(std::bit_cast<float>(0x3f808000u)) == 0x3f80, "RNE even tie");
    require(dot::round_bf16(std::bit_cast<float>(0x3f818000u)) == 0x3f82, "RNE odd tie");
    require(dot::round_bf16(std::bit_cast<float>(0xbf808000u)) == 0xbf80, "Negative RNE tie");
    require(dot::round_bf16(std::bit_cast<float>(0x007f0000u)) == 0, "BF16 subnormal flush");
    require(dot::round_bf16(std::bit_cast<float>(0x807f0000u)) == 0x8000, "Signed subnormal flush");
    require(dot::round_bf16(std::bit_cast<float>(0x007fffffu)) == 0x0080, "Subnormal rounds to normal");
    require(dot::round_bf16(std::numeric_limits<float>::min()) == 0x0080, "Minimum normal");
    rejects([] { dot::round_bf16(std::numeric_limits<float>::max()); });
    rejects([] { dot::round_bf16(std::numeric_limits<float>::infinity()); });
    rejects([] { dot::round_bf16(std::numeric_limits<float>::quiet_NaN()); });
    std::array<uint16_t, 16> invalid{};
    invalid[0] = 0x7f80;
    rejects([&] { dot::PackedWeights ignored(invalid.data(), 1, 1); });
    rejects([&] { dot::PackedWeights ignored(invalid.data(), 0, 1); });
    rejects([&] { dot::PackedWeights ignored(invalid.data(), std::numeric_limits<size_t>::max(), 16); });
}

void scalar_exact(const float* input, const uint16_t* weights, float* output, size_t inputs, size_t outputs) {
    for (size_t row = 0; row < outputs; ++row) {
        float sum = 0;
        for (size_t k = 0; k < inputs; ++k) {
            sum = std::fma(dot::expand(weights[(row / 16 * inputs + k) * 16 + row % 16]), input[k], sum);
        }
        output[row] = sum;
    }
}

#if defined(__x86_64__) || defined(__i386__)
__attribute__((target("avx2,fma")))
void exact_avx2(const float* input, const uint16_t* weights, float* output, size_t inputs, size_t outputs) {
    for (size_t first = 0; first < outputs; first += 16) {
        __m256 a = _mm256_setzero_ps(), b = a;
        const uint16_t* block = weights + first * inputs;
        for (size_t k = 0; k < inputs; ++k) {
            const auto x = _mm256_broadcast_ss(input + k);
            const auto wa = _mm256_castsi256_ps(_mm256_slli_epi32(
                _mm256_cvtepu16_epi32(_mm_loadu_si128(reinterpret_cast<const __m128i*>(block + k * 16))), 16));
            const auto wb = _mm256_castsi256_ps(_mm256_slli_epi32(
                _mm256_cvtepu16_epi32(_mm_loadu_si128(reinterpret_cast<const __m128i*>(block + k * 16 + 8))), 16));
            a = _mm256_fmadd_ps(wa, x, a);
            b = _mm256_fmadd_ps(wb, x, b);
        }
        if (outputs - first >= 16) {
            _mm256_storeu_ps(output + first, a);
            _mm256_storeu_ps(output + first + 8, b);
        } else {
            std::array<float, 16> tail;
            _mm256_storeu_ps(tail.data(), a);
            _mm256_storeu_ps(tail.data() + 8, b);
            std::copy_n(tail.data(), outputs - first, output + first);
        }
    }
}

__attribute__((target("avx512f,avx512bw,fma")))
void exact_avx512(const float* input, const uint16_t* weights, float* output, size_t inputs, size_t outputs) {
    for (size_t first = 0; first < outputs; first += 16) {
        __m512 a = _mm512_setzero_ps();
        const uint16_t* block = weights + first * inputs;
        for (size_t k = 0; k < inputs; ++k) {
            const auto w = _mm512_castsi512_ps(_mm512_slli_epi32(
                _mm512_cvtepu16_epi32(_mm256_loadu_si256(reinterpret_cast<const __m256i*>(block + k * 16))), 16));
            a = _mm512_fmadd_ps(w, _mm512_set1_ps(input[k]), a);
        }
        if (outputs - first >= 16) {
            _mm512_storeu_ps(output + first, a);
        } else {
            std::array<float, 16> tail;
            _mm512_storeu_ps(tail.data(), a);
            std::copy_n(tail.data(), outputs - first, output + first);
        }
    }
}
#endif

using ExactKernel = void (*)(const float*, const uint16_t*, float*, size_t, size_t);

ExactKernel baseline_kernel() {
#if defined(__x86_64__) || defined(__i386__)
    __builtin_cpu_init();
    if (__builtin_cpu_supports("avx2") && __builtin_cpu_supports("fma")) return exact_avx2;
#elif defined(__aarch64__)
    return lami::tts::bf16_linear::matvec<uint16_t>;
#endif
    return scalar_exact;
}

struct Fixture {
    size_t inputs, outputs;
    std::vector<float> x;
    std::vector<uint16_t> legacy;

    Fixture(size_t k, size_t n, uint32_t seed) : inputs(k), outputs(n), x(k), legacy(((n + 15) / 16) * k * 16) {
        std::mt19937 random(seed);
        // Normal-range finite weights; diverse signs, cancellation and scales.
        std::normal_distribution<float> distribution(0.0f, 0.125f);
        for (auto& v : x) v = distribution(random) * 8;
        for (size_t row = 0; row < n; ++row) {
            for (size_t column = 0; column < k; ++column) {
                legacy[(row / 16 * k + column) * 16 + row % 16] = dot::round_bf16(distribution(random));
            }
        }
    }
};

struct Error {
    double max_abs{}, rms{}, relative_l2{};
};

Error error_against(const std::vector<float>& expected, const std::vector<float>& actual) {
    Error e;
    double squared = 0, norm = 0;
    require(expected.size() == actual.size(), "Error comparison shape");
    for (size_t i = 0; i < expected.size(); ++i) {
        require(std::isfinite(actual[i]), "Non-finite dot output");
        const double difference = static_cast<double>(actual[i]) - expected[i];
        e.max_abs = std::max(e.max_abs, std::abs(difference));
        squared += difference * difference;
        norm += static_cast<double>(expected[i]) * expected[i];
    }
    e.rms = std::sqrt(squared / expected.size());
    e.relative_l2 = std::sqrt(squared / std::max(norm, 1e-30));
    return e;
}

void print_error(const Error& e) {
    std::cout << "{\"max_abs\":" << e.max_abs << ",\"rms\":" << e.rms
              << ",\"relative_l2\":" << e.relative_l2 << '}';
}

void verify_fixture(const Fixture& f) {
    dot::PackedWeights packed(f.legacy.data(), f.inputs, f.outputs);
    dot::Activations input;
    std::vector<float> expected(f.outputs), single(f.outputs), two(f.outputs);
    baseline_kernel()(f.x.data(), f.legacy.data(), expected.data(), f.inputs, f.outputs);
    if (f.inputs * f.outputs <= 1024) {
        std::vector<float> scalar(f.outputs);
        scalar_exact(f.x.data(), f.legacy.data(), scalar.data(), f.inputs, f.outputs);
        require(std::memcmp(scalar.data(), expected.data(), scalar.size() * sizeof(float)) == 0,
                "Exact SIMD baseline differs from scalar FMA chain");
    }
    input.prepare(f.x.data(), f.inputs, dot::Mode::Single);
    dot::matvec_range(packed, input, single.data(), 0, packed.tiles);
    input.prepare(f.x.data(), f.inputs, dot::Mode::TwoTerm);
    dot::matvec_range(packed, input, two.data(), 0, packed.tiles);
    if (f.inputs % 2) {
        require((input.high.back() >> 16) == 0 && (input.low.back() >> 16) == 0, "Odd input padding");
    }
    // A disjoint partitioned execution must produce exactly the same values,
    // while respecting output-tail boundaries (canaries surround the output).
    std::vector<float> partitioned(f.outputs + 2, -123456.0f);
    const size_t middle = packed.tiles / 2;
    dot::matvec_range(packed, input, partitioned.data() + 1, 0, middle);
    dot::matvec_range(packed, input, partitioned.data() + 1, middle, packed.tiles);
    require(partitioned.front() == -123456.0f && partitioned.back() == -123456.0f, "Output tail overwrote canary");
    require(std::memcmp(two.data(), partitioned.data() + 1, two.size() * sizeof(float)) == 0,
            "Partitioned output mismatch");
    rejects([&] { dot::matvec_range(packed, input, two.data(), 0, packed.tiles + 1); });
    const auto e1 = error_against(expected, single), e2 = error_against(expected, two);
    // This checks the synthetic numerical fixture, not a speech-quality gate.
    require(e1.relative_l2 < 0.02 && e2.relative_l2 < 0.0005, "Unexpected projection approximation error");
#if defined(__x86_64__) || defined(__i386__)
    if (__builtin_cpu_supports("avx512f") && __builtin_cpu_supports("avx512bw") && __builtin_cpu_supports("fma")) {
        std::vector<float> wide(f.outputs);
        exact_avx512(f.x.data(), f.legacy.data(), wide.data(), f.inputs, f.outputs);
        require(std::memcmp(expected.data(), wide.data(), wide.size() * sizeof(float)) == 0,
                "Wider exact SIMD changed the FMA order");
    }
#endif
    std::cout << "{\"test\":\"projection\",\"inputs\":" << f.inputs << ",\"outputs\":" << f.outputs
              << ",\"single\":"; print_error(e1);
    std::cout << ",\"two_term\":"; print_error(e2);
    std::cout << ",\"tail_and_partition_checks\":true}\n";
}

double median(std::vector<double> values) {
    std::sort(values.begin(), values.end());
    return (values[(values.size() - 1) / 2] + values[values.size() / 2]) * 0.5;
}

void benchmark_fixture(const Fixture& f, int repeats) {
    const auto before = Clock::now();
    dot::PackedWeights packed(f.legacy.data(), f.inputs, f.outputs);
    const double pack_ms = std::chrono::duration<double, std::milli>(Clock::now() - before).count();
    dot::Activations activation;
    std::vector<float> output(f.outputs);
    std::array<std::vector<double>, 4> elapsed;
    bool wide = false;
#if defined(__x86_64__) || defined(__i386__)
    wide = __builtin_cpu_supports("avx512f") && __builtin_cpu_supports("avx512bw") && __builtin_cpu_supports("fma");
#endif
    const size_t modes = wide ? 4 : 3;
    const auto exact = baseline_kernel();
    double checksum = 0;
    for (int repeat = -2; repeat < repeats; ++repeat) {
        // Reverse the per-round order; conversion cost is
        // included, weight repacking is measured separately above.
        for (size_t index = 0; index < modes; ++index) {
            const size_t mode = repeat % 2 ? modes - 1 - index : index;
            const auto start = Clock::now();
            if (mode == 0) {
                exact(f.x.data(), f.legacy.data(), output.data(), f.inputs, f.outputs);
            } else if (mode == 1 || mode == 2) {
                activation.prepare(f.x.data(), f.inputs, mode == 1 ? dot::Mode::Single : dot::Mode::TwoTerm);
                dot::matvec_range(packed, activation, output.data(), 0, packed.tiles);
            }
#if defined(__x86_64__) || defined(__i386__)
            else exact_avx512(f.x.data(), f.legacy.data(), output.data(), f.inputs, f.outputs);
#endif
            const double us = std::chrono::duration<double, std::micro>(Clock::now() - start).count();
            if (repeat >= 0) elapsed[mode].push_back(us);
            checksum += output[static_cast<size_t>(repeat + 2) % output.size()];
        }
    }
    std::cout << "{\"benchmark\":\"single_thread_projection\",\"inputs\":" << f.inputs
              << ",\"outputs\":" << f.outputs << ",\"repeats\":" << repeats
              << ",\"conversion_included\":true,\"packing_ms\":" << pack_ms
              << ",\"packed_bytes\":" << packed.data.size() * sizeof(uint16_t)
              << ",\"exact_baseline_median_us\":" << median(elapsed[0])
              << ",\"single_median_us\":" << median(elapsed[1])
              << ",\"two_term_median_us\":" << median(elapsed[2]);
    if (wide) std::cout << ",\"exact_avx512_median_us\":" << median(elapsed[3]);
    std::cout << ",\"checksum\":" << checksum << "}\n";
}

int main(int argc, char** argv) {
    try {
        std::cout << std::setprecision(10);
        bool benchmark = false;
        if (argc == 2 && std::string_view(argv[1]) == "--benchmark") benchmark = true;
        else if (argc != 1) throw std::invalid_argument("Usage: bf16_dot_linear_test [--benchmark]");
        conversion_tests();
        std::cout << "{\"backend\":\"" << dot::backend_name() << "\",\"conversion_tests\":\"passed\"}\n";
        if (!dot::supported()) {
            std::cout << "{\"native_dot_tests\":\"skipped_unsupported_cpu\"}\n";
            return 0;
        }
        const std::array<std::pair<size_t, size_t>, 9> shapes{{
            {1, 1}, {3, 5}, {27, 31}, {128, 16}, {1024, 2048},
            {1024, 1024}, {2048, 1024}, {1024, 3072}, {3072, 1024}}};
        for (const auto& [inputs, outputs] : shapes) {
            Fixture fixture(inputs, outputs, static_cast<uint32_t>(inputs + outputs * 541));
            verify_fixture(fixture);
            if (benchmark && inputs >= 1024) benchmark_fixture(fixture, 31);
        }
        std::cout << "{\"all_checks_passed\":true}\n";
        return 0;
    } catch (const std::exception& error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
