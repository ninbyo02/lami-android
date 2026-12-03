#pragma once

#include <array>
#include <bit>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <type_traits>

#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__AVX2__) && defined(__FMA__)
#include <immintrin.h>
#endif

namespace lami::tts::bf16_linear {

inline constexpr size_t kOutputTile = 16;

inline float expand(uint16_t weight) {
    return std::bit_cast<float>(static_cast<uint32_t>(weight) << 16);
}

// Layout for one output tile is [input_channels, 16]. Each output has one
// FP32 FMA chain, in ascending input order, like XNNPACK's ARM64 1x16 kernel.
template <class Weight>
inline void accumulate_tile(const float* input, const Weight* packed_weights, float* output,
                            size_t input_channels) {
    static_assert(std::is_same_v<Weight, float> || std::is_same_v<Weight, uint16_t>);
#if defined(__aarch64__)
    float32x4_t output0 = vdupq_n_f32(0.0f);
    float32x4_t output1 = output0;
    float32x4_t output2 = output0;
    float32x4_t output3 = output0;
    auto step = [&]<int Lane>(const float32x4_t values) {
        float32x4_t weights0;
        float32x4_t weights1;
        float32x4_t weights2;
        float32x4_t weights3;
        if constexpr (std::is_same_v<Weight, uint16_t>) {
            const uint16x8_t first = vld1q_u16(packed_weights);
            const uint16x8_t second = vld1q_u16(packed_weights + 8);
            weights0 = vreinterpretq_f32_u32(vshll_n_u16(vget_low_u16(first), 16));
            weights1 = vreinterpretq_f32_u32(vshll_high_n_u16(first, 16));
            weights2 = vreinterpretq_f32_u32(vshll_n_u16(vget_low_u16(second), 16));
            weights3 = vreinterpretq_f32_u32(vshll_high_n_u16(second, 16));
        } else {
            weights0 = vld1q_f32(packed_weights);
            weights1 = vld1q_f32(packed_weights + 4);
            weights2 = vld1q_f32(packed_weights + 8);
            weights3 = vld1q_f32(packed_weights + 12);
        }
        output0 = vfmaq_laneq_f32(output0, weights0, values, Lane);
        output1 = vfmaq_laneq_f32(output1, weights1, values, Lane);
        output2 = vfmaq_laneq_f32(output2, weights2, values, Lane);
        output3 = vfmaq_laneq_f32(output3, weights3, values, Lane);
        packed_weights += kOutputTile;
    };
    size_t column = 0;
    for (; column + 4 <= input_channels; column += 4) {
        const float32x4_t values = vld1q_f32(input + column);
        step.template operator()<0>(values);
        step.template operator()<1>(values);
        step.template operator()<2>(values);
        step.template operator()<3>(values);
    }
    for (; column < input_channels; ++column) {
        step.template operator()<0>(vdupq_n_f32(input[column]));
    }
    vst1q_f32(output, output0);
    vst1q_f32(output + 4, output1);
    vst1q_f32(output + 8, output2);
    vst1q_f32(output + 12, output3);
#elif defined(__AVX2__) && defined(__FMA__)
    __m256 output0 = _mm256_setzero_ps();
    __m256 output1 = output0;
    for (size_t column = 0; column < input_channels; ++column) {
        const __m256 value = _mm256_broadcast_ss(input + column);
        __m256 weights0;
        __m256 weights1;
        if constexpr (std::is_same_v<Weight, uint16_t>) {
            const __m128i first = _mm_loadu_si128(reinterpret_cast<const __m128i*>(packed_weights));
            const __m128i second = _mm_loadu_si128(reinterpret_cast<const __m128i*>(packed_weights + 8));
            weights0 = _mm256_castsi256_ps(_mm256_slli_epi32(_mm256_cvtepu16_epi32(first), 16));
            weights1 = _mm256_castsi256_ps(_mm256_slli_epi32(_mm256_cvtepu16_epi32(second), 16));
        } else {
            weights0 = _mm256_loadu_ps(packed_weights);
            weights1 = _mm256_loadu_ps(packed_weights + 8);
        }
        output0 = _mm256_fmadd_ps(weights0, value, output0);
        output1 = _mm256_fmadd_ps(weights1, value, output1);
        packed_weights += kOutputTile;
    }
    _mm256_storeu_ps(output, output0);
    _mm256_storeu_ps(output + 8, output1);
#else
    std::array<float, kOutputTile> sums{};
    for (size_t column = 0; column < input_channels; ++column) {
        for (size_t lane = 0; lane < kOutputTile; ++lane) {
            float weight;
            if constexpr (std::is_same_v<Weight, uint16_t>) {
                weight = expand(packed_weights[lane]);
            } else {
                weight = packed_weights[lane];
            }
            sums[lane] = std::fma(weight, input[column], sums[lane]);
        }
        packed_weights += kOutputTile;
    }
    std::memcpy(output, sums.data(), sums.size() * sizeof(float));
#endif
}

// Pack row-major [output_channels, input_channels] into output tiles by
// input column. Zero-pad the final tile when output_channels is not a multiple of 16.
template <class Weight>
inline void matvec(const float* input, const Weight* packed_weights, float* output,
                   size_t input_channels, size_t output_channels) {
    size_t first_output = 0;
    for (; first_output + kOutputTile <= output_channels; first_output += kOutputTile) {
        accumulate_tile(input, packed_weights, output + first_output, input_channels);
        packed_weights += kOutputTile * input_channels;
    }
    if (first_output != output_channels) {
        std::array<float, kOutputTile> tail;
        accumulate_tile(input, packed_weights, tail.data(), input_channels);
        std::memcpy(output + first_output, tail.data(), (output_channels - first_output) * sizeof(float));
    }
}

}  // namespace lami::tts::bf16_linear
