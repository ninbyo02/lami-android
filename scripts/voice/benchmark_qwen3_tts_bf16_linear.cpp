#include "qwen3_tts_bf16_linear.h"

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <limits>
#include <random>
#include <stdexcept>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

#if defined(LAMI_COMPARE_XNNPACK)
#include "src/xnnpack/microparams.h"

extern "C" void xnn_f32_gemm_minmax_ukernel_1x16__aarch64_neonfma_lane_ld128(
    size_t, size_t, size_t, const float*, size_t, const float*, float*, size_t, size_t,
    const struct xnn_f32_minmax_params*);

extern "C" void xnn_f32_gemm_minmax_ukernel_1x8__asm_aarch64_neonfma_ld128_2(
    size_t, size_t, size_t, const float*, size_t, const float*, float*, size_t, size_t,
    const struct xnn_f32_minmax_params*);
#endif

namespace {

using Clock = std::chrono::steady_clock;
using lami::tts::bf16_linear::expand;
using lami::tts::bf16_linear::kOutputTile;
using lami::tts::bf16_linear::matvec;

struct Projection {
    size_t inputs;
    size_t outputs;
    std::vector<float> input;
    std::vector<uint16_t> bf16;
    std::vector<float> fp32;
    std::vector<float> result;
};

Projection make_projection(size_t inputs, size_t outputs, std::mt19937& random) {
    const size_t tiles = (outputs + kOutputTile - 1) / kOutputTile;
    const size_t packed_size = tiles * inputs * kOutputTile;
    Projection projection{
        inputs, outputs, std::vector<float>(inputs), std::vector<uint16_t>(packed_size),
        std::vector<float>(packed_size), std::vector<float>(outputs),
    };
    // Deterministic, finite, mixed-sign weights with a range of BF16 exponents.
    for (size_t tile = 0; tile < tiles; ++tile) {
        for (size_t column = 0; column < inputs; ++column) {
            for (size_t lane = 0; lane < kOutputTile && tile * kOutputTile + lane < outputs; ++lane) {
                const auto bits = static_cast<uint16_t>((random() & 0x807f) | ((105 + (random() % 16)) << 7));
                const size_t offset = (tile * inputs + column) * kOutputTile + lane;
                projection.bf16[offset] = bits;
                projection.fp32[offset] = expand(bits);
            }
        }
    }
    for (float& value : projection.input) {
        value = static_cast<float>(static_cast<int>(random() % 65536) - 32768) / 32768.0f;
    }
    return projection;
}

void require_same(const std::vector<float>& expected, const std::vector<float>& actual,
                  std::string_view label) {
    for (size_t i = 0; i < expected.size(); ++i) {
        if (std::bit_cast<uint32_t>(expected[i]) != std::bit_cast<uint32_t>(actual[i])) {
            std::fprintf(stderr, "%.*s mismatch at %zu: expected %a, got %a\n",
                         static_cast<int>(label.size()), label.data(), i, expected[i], actual[i]);
            throw std::runtime_error("FP32 parity failed");
        }
    }
}

#if defined(LAMI_COMPARE_XNNPACK)
void compare_xnnpack(const Projection& projection, const std::vector<float>& expected) {
    using Kernel = decltype(&xnn_f32_gemm_minmax_ukernel_1x16__aarch64_neonfma_lane_ld128);
    const std::array<std::pair<size_t, Kernel>, 2> kernels{{
        {16, xnn_f32_gemm_minmax_ukernel_1x16__aarch64_neonfma_lane_ld128},
        {8, xnn_f32_gemm_minmax_ukernel_1x8__asm_aarch64_neonfma_ld128_2},
    }};
    const float infinity = std::numeric_limits<float>::infinity();
    const xnn_f32_minmax_params params{{-infinity, infinity}};
    for (const auto& [tile_channels, kernel] : kernels) {
        const size_t tile_count = (projection.outputs + tile_channels - 1) / tile_channels;
        std::vector<float> packed(tile_count * (projection.inputs + 1) * tile_channels);
        for (size_t start = 0; start < projection.outputs; start += tile_channels) {
            const size_t tile = start / tile_channels;
            const size_t end = std::min(tile_channels, projection.outputs - start);
            for (size_t column = 0; column < projection.inputs; ++column) {
                for (size_t lane = 0; lane < end; ++lane) {
                    const size_t index = start + lane;
                    const size_t old_element = (index / kOutputTile * projection.inputs + column) *
                        kOutputTile + index % kOutputTile;
                    packed[(tile * (projection.inputs + 1) + column + 1) * tile_channels + lane] =
                        projection.fp32[old_element];
                }
            }
        }
        std::vector<float> actual(projection.outputs);
        const size_t input_bytes = projection.inputs * sizeof(float);
        const size_t output_bytes = projection.outputs * sizeof(float);
        kernel(1, projection.outputs, input_bytes, projection.input.data(), input_bytes,
               packed.data(), actual.data(), output_bytes, tile_channels * sizeof(float), &params);
        require_same(expected, actual, "pinned XNNPACK ARM64");
    }
}
#endif

void verify(Projection& projection) {
    std::vector<float> expected(projection.outputs);
    for (size_t row = 0; row < projection.outputs; ++row) {
        float sum = 0.0f;
        for (size_t column = 0; column < projection.inputs; ++column) {
            const size_t offset = (row / kOutputTile * projection.inputs + column) * kOutputTile + row % kOutputTile;
            sum = std::fma(projection.fp32[offset], projection.input[column], sum);
        }
        expected[row] = sum;
    }
    matvec(projection.input.data(), projection.bf16.data(), projection.result.data(),
           projection.inputs, projection.outputs);
    require_same(expected, projection.result, "BF16 weights, FP32 arithmetic");
    matvec(projection.input.data(), projection.fp32.data(), projection.result.data(),
           projection.inputs, projection.outputs);
    require_same(expected, projection.result, "FP32 weights");
#if defined(LAMI_COMPARE_XNNPACK)
    compare_xnnpack(projection, expected);
#endif
}

template <class Weight>
double time_projections(std::vector<Projection>& projections, std::vector<Weight> Projection::* weights,
                        volatile float& sink) {
    const auto start = Clock::now();
    for (Projection& projection : projections) {
        matvec(projection.input.data(), (projection.*weights).data(), projection.result.data(),
               projection.inputs, projection.outputs);
        sink = projection.result.back();
    }
    return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
}

double median(std::vector<double> times) {
    std::sort(times.begin(), times.end());
    return (times[times.size() / 2] + times[(times.size() - 1) / 2]) / 2.0;
}

int run(int count, bool verify_only) {
    std::mt19937 random(541335373);
    auto tail = make_projection(27, 31, random);
    verify(tail);
    const std::array<std::pair<size_t, size_t>, 7> layer{{
        {1024, 2048},  // Query.
        {1024, 1024},  // Key.
        {1024, 1024},  // Value.
        {2048, 1024},  // Attention output.
        {1024, 3072},  // MLP gate.
        {1024, 3072},  // MLP up.
        {3072, 1024},  // MLP down.
    }};
    std::vector<Projection> projections;
    for (size_t i = 0; i < (verify_only ? 1u : 5u); ++i) {
        for (const auto& [inputs, outputs] : layer) {
            projections.push_back(make_projection(inputs, outputs, random));
            verify(projections.back());
        }
    }
    if (verify_only) {
        std::puts("FP32 and BF16-weight FP32 projection parity passed");
        return 0;
    }
    size_t weights = 0;
    for (const auto& projection : projections) weights += projection.fp32.size();
    volatile float sink = 0.0f;
    std::vector<double> fp32_times;
    std::vector<double> bf16_times;
    for (int i = -1; i < count; ++i) {
        const bool bf16_first = i % 2 != 0;
        double bf16_time = 0;
        if (bf16_first) bf16_time = time_projections(projections, &Projection::bf16, sink);
        const double fp32_time = time_projections(projections, &Projection::fp32, sink);
        if (!bf16_first) bf16_time = time_projections(projections, &Projection::bf16, sink);
        if (i >= 0) {
            fp32_times.push_back(fp32_time);
            bf16_times.push_back(bf16_time);
            std::printf("round=%d fp32_ms=%.4f bf16_weight_ms=%.4f\n", i + 1, fp32_time, bf16_time);
        }
    }
    std::printf("projections=%zu weights=%zu fp32_bytes=%zu bf16_bytes=%zu fp32_median_ms=%.4f "
                "bf16_weight_median_ms=%.4f bit_exact=true xnnpack_reference=%s\n",
                projections.size(), weights, weights * sizeof(float), weights * sizeof(uint16_t),
                median(fp32_times), median(bf16_times),
#if defined(LAMI_COMPARE_XNNPACK)
                "arm64_1x8_and_1x16"
#else
                "none"
#endif
    );
    return 0;
}

}  // namespace

int main(int argc, char** argv) {
    try {
        if (argc == 2 && std::string_view(argv[1]) == "--verify-only") return run(0, true);
        const int count = argc == 2 ? std::stoi(argv[1]) : 7;
        if (argc > 2 || count < 1 || count > 100) {
            std::fprintf(stderr, "Usage: %s [rounds (1-100) | --verify-only]\n", argv[0]);
            return 2;
        }
        return run(count, false);
    } catch (const std::exception& error) {
        std::fprintf(stderr, "%s\n", error.what());
        return 1;
    }
}
