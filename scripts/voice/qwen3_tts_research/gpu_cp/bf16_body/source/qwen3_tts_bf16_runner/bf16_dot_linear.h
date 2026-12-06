#pragma once

#include <algorithm>
#include <array>
#include <bit>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <stdexcept>
#include <vector>

#if defined(__x86_64__) || defined(__i386__)
#include <immintrin.h>
#elif defined(__aarch64__)
#include <arm_neon.h>
#if defined(__linux__)
#include <asm/hwcap.h>
#include <sys/auxv.h>
#endif
#endif

namespace lami::tts::bf16_dot {

// Approximate arithmetic: neither mode promises the original FP32 FMA order.
enum class Mode { Single, TwoTerm };
inline constexpr size_t kTile = 16;

inline bool supported() {
    if constexpr (std::endian::native != std::endian::little) return false;
    static const bool available = [] {
#if defined(__x86_64__) || defined(__i386__)
        __builtin_cpu_init();
        return __builtin_cpu_supports("avx512f") && __builtin_cpu_supports("avx512bf16");
#elif defined(__aarch64__) && defined(__linux__) && defined(HWCAP2_BF16)
        return (getauxval(AT_HWCAP2) & HWCAP2_BF16) != 0;
#else
        return false;
#endif
    }();
    return available;
}

inline const char* backend_name() {
    if (!supported()) return "unsupported";
#if defined(__x86_64__) || defined(__i386__)
    return "avx512_bf16";
#elif defined(__aarch64__)
    return "arm_bfdot";
#else
    return "unsupported";
#endif
}

inline float expand(uint16_t value) {
    return std::bit_cast<float>(static_cast<uint32_t>(value) << 16);
}

inline uint16_t flush_bf16_subnormal(uint16_t value) {
    return (value & 0x7f80u) == 0 ? static_cast<uint16_t>(value & 0x8000u) : value;
}

// Software RNE keeps conversion independent of a worker's rounding mode.
// BF16 subnormals are explicitly flushed, matching the dot instruction path.
// Reject non-finite values and finite FP32 values that overflow BF16.
inline uint16_t round_bf16(float value) {
    uint32_t bits = std::bit_cast<uint32_t>(value);
    if ((bits & 0x7f800000u) == 0x7f800000u) {
        throw std::invalid_argument("BF16 dot requires finite activations");
    }
    bits += 0x7fffu + ((bits >> 16) & 1u);
    const auto rounded = static_cast<uint16_t>(bits >> 16);
    if ((rounded & 0x7f80u) == 0x7f80u) {
        throw std::overflow_error("Finite activation overflows BF16 dot representation");
    }
    return flush_bf16_subnormal(rounded);
}

inline size_t checked_multiply(size_t a, size_t b) {
    if (b && a > std::numeric_limits<size_t>::max() / b) {
        throw std::overflow_error("BF16 dot packed size overflow");
    }
    return a * b;
}

struct PackedWeights {
    size_t inputs{}, outputs{}, tiles{}, pairs{};
    std::vector<uint16_t> data;

    // Input is the existing [ceil(outputs/16), inputs, 16] BF16 layout.
    // Output is [tile, ceil(inputs/2), output_lane, input_pair_lane].
    PackedWeights(const uint16_t* legacy, size_t input_channels, size_t output_channels)
        : inputs(input_channels), outputs(output_channels) {
        if (!legacy || !inputs || !outputs) throw std::invalid_argument("Invalid BF16 dot weights");
        tiles = outputs / kTile + (outputs % kTile != 0);
        pairs = inputs / 2 + (inputs % 2 != 0);
        checked_multiply(checked_multiply(tiles, inputs), kTile);
        data.resize(checked_multiply(checked_multiply(tiles, pairs), kTile * 2), 0);
        for (size_t tile = 0; tile < tiles; ++tile) {
            for (size_t pair = 0; pair < pairs; ++pair) {
                for (size_t lane = 0; lane < kTile && tile * kTile + lane < outputs; ++lane) {
                    for (size_t half = 0; half < 2; ++half) {
                        const size_t column = pair * 2 + half;
                        if (column >= inputs) continue;
                        const uint16_t value = legacy[(tile * inputs + column) * kTile + lane];
                        if ((value & 0x7f80u) == 0x7f80u) {
                            throw std::invalid_argument("BF16 dot requires finite weights");
                        }
                        data[((tile * pairs + pair) * kTile + lane) * 2 + half] =
                            flush_bf16_subnormal(value);
                    }
                }
            }
        }
    }
};

#if defined(__aarch64__)
namespace detail {
// Apply the scalar software RNE rule to four lanes, returning expanded BF16
// bits. An exceptional block falls back to scalar conversion so its first
// invalid/overflowing input raises the same exception in the same order.
inline bool round_bf16x4(float32x4_t values, uint32x4_t& expanded) {
    const auto bits = vreinterpretq_u32_f32(values);
    const auto exponent = vdupq_n_u32(0x7f800000u);
    const auto bias = vaddq_u32(vdupq_n_u32(0x7fffu),
                              vandq_u32(vshrq_n_u32(bits, 16), vdupq_n_u32(1u)));
    const auto rounded = vandq_u32(vaddq_u32(bits, bias), vdupq_n_u32(0xffff0000u));
    const auto invalid = vorrq_u32(vceqq_u32(vandq_u32(bits, exponent), exponent),
                                   vceqq_u32(vandq_u32(rounded, exponent), exponent));
    if (vmaxvq_u32(invalid)) return false;
    expanded = vbslq_u32(vceqq_u32(vandq_u32(rounded, exponent), vdupq_n_u32(0)),
                         vandq_u32(rounded, vdupq_n_u32(0x80000000u)), rounded);
    return true;
}
}  // namespace detail
#endif

struct Activations {
    size_t inputs{}, pairs{};
    Mode mode{Mode::Single};
    std::vector<uint32_t> high, low;

    // Reusing this object retains capacity: no allocation at steady-state shape.
    void prepare(const float* input, size_t count, Mode requested) {
        if (!input || !count) throw std::invalid_argument("Invalid BF16 dot activations");
        inputs = count;
        pairs = inputs / 2 + (inputs % 2 != 0);
        mode = requested;
        high.resize(pairs);
        if (mode == Mode::TwoTerm) low.resize(pairs);
        size_t pair = 0;
#if defined(__aarch64__)
        // Keep the prepared pair-major representation and dot accumulation
        // unchanged. Each NEON block packs two pairs; scalar code handles an
        // exceptional block and the final partial pair, including zero padding.
        for (; pair + 1 < count / 2; pair += 2) {
            const auto values = vld1q_f32(input + pair * 2);
            uint32x4_t hi{}, lo{};
            if (!detail::round_bf16x4(values, hi)) break;
            if (mode == Mode::TwoTerm &&
                !detail::round_bf16x4(vsubq_f32(values, vreinterpretq_f32_u32(hi)), lo)) break;
            vst1_u32(high.data() + pair, vreinterpret_u32_u16(vshrn_n_u32(hi, 16)));
            if (mode == Mode::TwoTerm) {
                vst1_u32(low.data() + pair, vreinterpret_u32_u16(vshrn_n_u32(lo, 16)));
            }
        }
#endif
        for (; pair < pairs; ++pair) {
            uint32_t hi_pair = 0, lo_pair = 0;
            for (size_t half = 0; half < 2; ++half) {
                const size_t column = pair * 2 + half;
                if (column >= count) continue;
                const float value = input[column];
                const uint16_t hi = round_bf16(value);
                hi_pair |= static_cast<uint32_t>(hi) << (half * 16);
                if (mode == Mode::TwoTerm) {
                    const uint16_t lo = round_bf16(value - expand(hi));
                    lo_pair |= static_cast<uint32_t>(lo) << (half * 16);
                }
            }
            high[pair] = hi_pair;
            if (mode == Mode::TwoTerm) low[pair] = lo_pair;
        }
    }
};

namespace detail {

#if defined(__x86_64__) || defined(__i386__)
template <bool TwoTerm>
__attribute__((target("avx512f,avx512bf16")))
inline void dot_tiles(const PackedWeights& weights, const Activations& input, float* output,
                      size_t begin_tile, size_t end_tile) {
    for (size_t tile = begin_tile; tile < end_tile; ++tile) {
        __m512 high = _mm512_setzero_ps();
        __m512 low = _mm512_setzero_ps();
        const uint16_t* block = weights.data.data() + tile * weights.pairs * kTile * 2;
        for (size_t pair = 0; pair < weights.pairs; ++pair) {
            const auto w = (__m512bh)_mm512_loadu_si512(block + pair * kTile * 2);
            const auto xh = (__m512bh)_mm512_set1_epi32(std::bit_cast<int32_t>(input.high[pair]));
            high = _mm512_dpbf16_ps(high, w, xh);
            if constexpr (TwoTerm) {
                const auto xl = (__m512bh)_mm512_set1_epi32(std::bit_cast<int32_t>(input.low[pair]));
                low = _mm512_dpbf16_ps(low, w, xl);
            }
        }
        if constexpr (TwoTerm) high = _mm512_add_ps(high, low);
        const size_t first = tile * kTile;
        if (weights.outputs - first >= kTile) {
            _mm512_storeu_ps(output + first, high);
        } else {
            std::array<float, kTile> tail;
            _mm512_storeu_ps(tail.data(), high);
            std::copy_n(tail.data(), weights.outputs - first, output + first);
        }
    }
}
#elif defined(__aarch64__)
template <bool TwoTerm>
__attribute__((target("bf16")))
inline void dot_tiles_one(const PackedWeights& weights, const Activations& input, float* output,
                      size_t begin_tile, size_t end_tile) {
    for (size_t tile = begin_tile; tile < end_tile; ++tile) {
        float32x4_t high[4]{vdupq_n_f32(0), vdupq_n_f32(0), vdupq_n_f32(0), vdupq_n_f32(0)};
        float32x4_t low[4]{vdupq_n_f32(0), vdupq_n_f32(0), vdupq_n_f32(0), vdupq_n_f32(0)};
        const uint16_t* block = weights.data.data() + tile * weights.pairs * kTile * 2;
        for (size_t pair = 0; pair < weights.pairs; ++pair) {
            const auto xh = vreinterpretq_bf16_u32(vdupq_n_u32(input.high[pair]));
            bfloat16x8_t xl{};
            if constexpr (TwoTerm) xl = vreinterpretq_bf16_u32(vdupq_n_u32(input.low[pair]));
            for (size_t group = 0; group < 4; ++group) {
                const auto w = vreinterpretq_bf16_u16(vld1q_u16(block + pair * kTile * 2 + group * 8));
                high[group] = vbfdotq_f32(high[group], w, xh);
                if constexpr (TwoTerm) low[group] = vbfdotq_f32(low[group], w, xl);
            }
        }
        const size_t first = tile * kTile;
        std::array<float, kTile> tail;
        float* destination = weights.outputs - first >= kTile ? output + first : tail.data();
        for (size_t group = 0; group < 4; ++group) {
            if constexpr (TwoTerm) high[group] = vaddq_f32(high[group], low[group]);
            vst1q_f32(destination + group * 4, high[group]);
        }
        if (destination == tail.data()) std::copy_n(tail.data(), weights.outputs - first, output + first);
    }
}

// Two independent tiles retain the original per-output dot order, sharing
// activation broadcasts while exposing two contiguous weight streams.
template <bool TwoTerm>
__attribute__((target("bf16")))
inline void dot_tiles(const PackedWeights& weights, const Activations& input, float* output,
                      size_t begin_tile, size_t end_tile) {
    size_t tile = begin_tile;
    for (; end_tile - tile >= 2; tile += 2) {
        float32x4_t high[2][4], low[2][4];
        for (size_t t = 0; t < 2; ++t) for (size_t g = 0; g < 4; ++g) {
            high[t][g] = vdupq_n_f32(0);
            if constexpr (TwoTerm) low[t][g] = vdupq_n_f32(0);
        }
        const uint16_t* block0 = weights.data.data() + tile * weights.pairs * kTile * 2;
        const uint16_t* block1 = block0 + weights.pairs * kTile * 2;
        for (size_t pair = 0; pair < weights.pairs; ++pair) {
            const auto xh = vreinterpretq_bf16_u32(vdupq_n_u32(input.high[pair]));
            bfloat16x8_t xl{};
            if constexpr (TwoTerm) xl = vreinterpretq_bf16_u32(vdupq_n_u32(input.low[pair]));
            for (size_t group = 0; group < 4; ++group) {
                const auto w0 = vreinterpretq_bf16_u16(vld1q_u16(block0 + pair * kTile * 2 + group * 8));
                const auto w1 = vreinterpretq_bf16_u16(vld1q_u16(block1 + pair * kTile * 2 + group * 8));
                high[0][group] = vbfdotq_f32(high[0][group], w0, xh);
                high[1][group] = vbfdotq_f32(high[1][group], w1, xh);
                if constexpr (TwoTerm) {
                    low[0][group] = vbfdotq_f32(low[0][group], w0, xl);
                    low[1][group] = vbfdotq_f32(low[1][group], w1, xl);
                }
            }
        }
        for (size_t t = 0; t < 2; ++t) {
            const size_t first = (tile + t) * kTile;
            std::array<float, kTile> tail;
            float* destination = weights.outputs - first >= kTile ? output + first : tail.data();
            for (size_t group = 0; group < 4; ++group) {
                if constexpr (TwoTerm) high[t][group] = vaddq_f32(high[t][group], low[t][group]);
                vst1q_f32(destination + group * 4, high[t][group]);
            }
            if (destination == tail.data()) std::copy_n(tail.data(), weights.outputs - first, output + first);
        }
    }
    if (tile < end_tile) dot_tiles_one<TwoTerm>(weights, input, output, tile, end_tile);
}

#endif

}  // namespace detail

// output is the full layer output, not the start of this partition.
// Weights and prepared activations are read-only and can be shared by workers.
inline void matvec_range(const PackedWeights& weights, const Activations& input, float* output,
                         size_t begin_tile, size_t end_tile) {
    if (!output || input.inputs != weights.inputs || input.pairs != weights.pairs ||
        input.high.size() != weights.pairs ||
        (input.mode == Mode::TwoTerm && input.low.size() != weights.pairs) ||
        begin_tile > end_tile || end_tile > weights.tiles) {
        throw std::invalid_argument("Invalid BF16 dot matrix/vector range");
    }
    if (!supported()) throw std::runtime_error("BF16 dot instructions are unavailable on this CPU");
#if defined(__x86_64__) || defined(__i386__) || defined(__aarch64__)
    if (input.mode == Mode::TwoTerm) detail::dot_tiles<true>(weights, input, output, begin_tile, end_tile);
    else detail::dot_tiles<false>(weights, input, output, begin_tile, end_tile);
#endif
}

}  // namespace lami::tts::bf16_dot
