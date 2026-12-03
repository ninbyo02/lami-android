#pragma once

#include <ggml.h>
#include <ggml-cpu.h>

#include <bit>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <stdexcept>
#include <string>
#include <utility>
#include <vector>

#if defined(__aarch64__) && defined(__linux__)
#include <sys/auxv.h>
#include <asm/hwcap.h>
#endif

// Experimental lossy weight and activation quantization. The CPU library must
// match the host ISA. Android builds use armv8.2-a+dotprod and are checked before
// calling any GGML function. A host-native library is a host-only artifact.
namespace lami::tts::ggml_quant {

enum class Mode { Q4_K, Q5_K, Q6_K, Q8_0 };

inline const char* mode_name(Mode mode) {
    switch (mode) {
        case Mode::Q4_K: return "ggml-q4-k";
        case Mode::Q5_K: return "ggml-q5-k";
        case Mode::Q6_K: return "ggml-q6-k";
        case Mode::Q8_0: return "ggml-q8-0";
    }
    throw std::invalid_argument("Unknown GGML quantization mode");
}

inline ggml_type weight_type(Mode mode) {
    switch (mode) {
        case Mode::Q4_K: return GGML_TYPE_Q4_K;
        case Mode::Q5_K: return GGML_TYPE_Q5_K;
        case Mode::Q6_K: return GGML_TYPE_Q6_K;
        case Mode::Q8_0: return GGML_TYPE_Q8_0;
    }
    throw std::invalid_argument("Unknown GGML quantization mode");
}

inline bool supported() {
#if defined(__aarch64__) && defined(__linux__) && defined(HWCAP_ASIMDDP)
    static const bool available = (getauxval(AT_HWCAP) & HWCAP_ASIMDDP) != 0;
    return available;
#elif defined(__aarch64__)
    return false;
#else
    return true;
#endif
}

inline void initialize() {
    if (!supported()) throw std::runtime_error("GGML ARM dot-product CPU support is unavailable");
    static const bool initialized = [] { ggml_cpu_init(); return true; }();
    (void)initialized;
}

inline const ggml_type_traits_cpu* traits(Mode mode) {
    initialize();
    const auto* result = ggml_get_type_traits_cpu(weight_type(mode));
    if (!result || !result->vec_dot) throw std::runtime_error("GGML quantized dot product is unavailable");
    return result;
}

inline void check_inputs(size_t inputs, Mode mode) {
    initialize();
    const auto block = static_cast<size_t>(ggml_blck_size(weight_type(mode)));
    if (!inputs || inputs > static_cast<size_t>(std::numeric_limits<int>::max()) || inputs % block)
        throw std::invalid_argument("GGML linear input count must be a nonzero quantization block multiple");
}

struct PackedWeights {
    size_t inputs = 0, outputs = 0, row_bytes = 0;
    Mode mode = Mode::Q4_K;
    std::vector<uint8_t> data;

    // The cache reader verifies the payload checksum and source-weight identity.
    // This constructor independently validates dimensions and byte count.
    PackedWeights(size_t input_channels, size_t output_channels,
                  Mode quantization_mode, std::vector<uint8_t>&& payload)
        : inputs(input_channels), outputs(output_channels), mode(quantization_mode) {
        check_inputs(inputs, mode);
        row_bytes = ggml_row_size(weight_type(mode), static_cast<int64_t>(inputs));
        if (!outputs || outputs > std::numeric_limits<size_t>::max() / row_bytes)
            throw std::invalid_argument("Invalid cached GGML linear dimensions");
        if (payload.size() != outputs * row_bytes)
            throw std::invalid_argument("Cached GGML weight payload size mismatch");
        data = std::move(payload);
    }

    PackedWeights(const uint16_t* legacy, size_t input_channels,
                  size_t output_channels, Mode quantization_mode)
        : inputs(input_channels), outputs(output_channels), mode(quantization_mode) {
        check_inputs(inputs, mode);
        if (!legacy || !outputs || outputs > std::numeric_limits<size_t>::max() - 15)
            throw std::invalid_argument("Invalid GGML linear weights");
        const size_t padded_outputs = (outputs + 15) / 16 * 16;
        if (padded_outputs > std::numeric_limits<size_t>::max() / inputs / sizeof(uint16_t) ||
            outputs > std::numeric_limits<size_t>::max() / inputs / sizeof(float))
            throw std::length_error("GGML linear weights are too large");
        row_bytes = ggml_row_size(weight_type(mode), static_cast<int64_t>(inputs));
        if (outputs > std::numeric_limits<size_t>::max() / row_bytes)
            throw std::length_error("GGML quantized weights are too large");
        data.resize(outputs * row_bytes);
        std::vector<float> row_major(inputs);
        for (size_t row = 0; row < outputs; ++row) {
            for (size_t column = 0; column < inputs; ++column) {
                const auto bits = static_cast<uint32_t>(legacy[(row / 16 * inputs + column) * 16 + row % 16]) << 16;
                const float value = std::bit_cast<float>(bits);
                // GGML's block scales use FP16. Model weights are small; reject
                // exceptional input instead of silently producing infinite scales.
                if (!std::isfinite(value) || std::abs(value) > 65504.0f)
                    throw std::invalid_argument("GGML linear requires finite, FP16-range weights");
                row_major[column] = value;
            }
            const size_t written = ggml_quantize_chunk(weight_type(mode), row_major.data(),
                data.data() + row * row_bytes, 0, 1, static_cast<int64_t>(inputs), nullptr);
            if (written != row_bytes) throw std::runtime_error("GGML weight quantization size mismatch");
        }
    }
};

struct Activations {
    size_t inputs = 0;
    Mode mode = Mode::Q4_K;
    ggml_type type = GGML_TYPE_Q8_K;
    float output_scale = 1.0f;
    std::vector<uint8_t> data;
    std::vector<float> scaled_input;

    void prepare(const float* input, size_t input_channels, Mode quantization_mode) {
        check_inputs(input_channels, quantization_mode);
        if (!input) throw std::invalid_argument("Null GGML linear activation");
        const auto* weight_traits = traits(quantization_mode);
        const auto next_type = weight_traits->vec_dot_type;
        const auto* input_traits = ggml_get_type_traits_cpu(next_type);
        if (!input_traits || !input_traits->from_float)
            throw std::runtime_error("GGML activation quantization is unavailable");
        float maximum = 0.0f;
        for (size_t i = 0; i < input_channels; ++i) {
            if (!std::isfinite(input[i]))
                throw std::invalid_argument("Nonfinite GGML activation index=" + std::to_string(i) +
                                            " value=" + std::to_string(input[i]));
            if (std::abs(input[i]) > maximum) maximum = std::abs(input[i]);
        }
        // Q8_0 stores max(abs(block))/127 in FP16; the activations themselves
        // need not fit FP16. Q8_K stores its block scale in FP32.
        float restore_scale = 1.0f;
        const float* quantization_input = input;
        constexpr float q8_0_maximum = 65504.0f * 127.0f;
        if (next_type == GGML_TYPE_Q8_0 && maximum > q8_0_maximum) {
            int shift = 0;
            do { maximum *= 0.5f; ++shift; } while (maximum > q8_0_maximum);
            restore_scale = std::ldexp(1.0f, shift);
            scaled_input.resize(input_channels);
            for (size_t i = 0; i < input_channels; ++i)
                scaled_input[i] = std::ldexp(input[i], -shift);
            quantization_input = scaled_input.data();
        }
        const size_t bytes = ggml_row_size(next_type, static_cast<int64_t>(input_channels));
        data.resize(bytes);
        input_traits->from_float(quantization_input, data.data(), static_cast<int64_t>(input_channels));
        inputs = input_channels;
        mode = quantization_mode;
        type = next_type;
        output_scale = restore_scale;
    }
};

inline void matvec_range(const PackedWeights& weights, const Activations& input,
                         float* output, size_t begin_row, size_t end_row) {
    if (!output || input.inputs != weights.inputs || input.mode != weights.mode ||
        begin_row > end_row || end_row > weights.outputs)
        throw std::invalid_argument("Invalid GGML linear row range or activation shape");
    const auto* weight_traits = traits(weights.mode);
    if (input.type != weight_traits->vec_dot_type ||
        input.data.size() != ggml_row_size(input.type, static_cast<int64_t>(input.inputs)))
        throw std::invalid_argument("Invalid GGML activation storage");
    // nrc=1 is valid even when an ARM i8mm variant advertises nrows=2.
    const auto kernel = weight_traits->vec_dot;
    for (size_t row = begin_row; row < end_row; ++row) {
        kernel(static_cast<int>(weights.inputs), output + row, 0,
               weights.data.data() + row * weights.row_bytes, 0,
               input.data.data(), 0, 1);
        if (input.output_scale != 1.0f) output[row] *= input.output_scale;
    }
}

}  // namespace lami::tts::ggml_quant
