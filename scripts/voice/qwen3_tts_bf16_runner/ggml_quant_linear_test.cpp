#include "ggml_quant_linear.h"

#include <algorithm>
#include <array>
#include <cstring>
#include <iomanip>
#include <iostream>
#include <random>
#include <utility>

namespace quant = lami::tts::ggml_quant;

void require(bool value, const char* message) {
    if (!value) throw std::runtime_error(message);
}

template<class Function> void rejects(Function&& function) {
    bool rejected = false;
    try { function(); } catch (const std::exception&) { rejected = true; }
    require(rejected, "Expected rejection");
}

uint16_t to_bf16(float value) {
    uint32_t bits = std::bit_cast<uint32_t>(value);
    return static_cast<uint16_t>((bits + 0x7fff + ((bits >> 16) & 1)) >> 16);
}

float expand(uint16_t value) {
    return std::bit_cast<float>(static_cast<uint32_t>(value) << 16);
}

std::vector<double> unpack_input(const quant::Activations& input) {
    std::vector<double> output(input.inputs);
    if (input.type == GGML_TYPE_Q8_K) {
        // Q8_K is an internal activation format with no public to_float trait.
        // Its block is float scale, 256 signed bytes, 16 signed sums (292B).
        require(ggml_blck_size(input.type) == 256 && ggml_type_size(input.type) == 292,
                "Unsupported GGML Q8_K storage version");
        for (size_t first = 0; first < input.inputs; first += 256) {
            const uint8_t* block = input.data.data() + first / 256 * 292;
            float scale;
            std::memcpy(&scale, block, sizeof(scale));
            for (size_t i = 0; i < 256; ++i) {
                int8_t value;
                std::memcpy(&value, block + 4 + i, 1);
                output[first + i] = static_cast<double>(scale) * value * input.output_scale;
            }
        }
    } else {
        const auto* trait = ggml_get_type_traits(input.type);
        require(trait->to_float != nullptr, "Missing activation dequantization");
        std::vector<float> unscaled(input.inputs);
        trait->to_float(input.data.data(), unscaled.data(), static_cast<int64_t>(input.inputs));
        for (size_t i = 0; i < input.inputs; ++i)
            output[i] = static_cast<double>(unscaled[i]) * input.output_scale;
    }
    return output;
}

void shape_test(size_t inputs, size_t outputs, quant::Mode mode) {
    std::mt19937 random(108 + static_cast<unsigned>(inputs + outputs));
    std::normal_distribution<float> distribution(0.0f, 1.0f);
    std::vector<uint16_t> legacy((outputs + 15) / 16 * inputs * 16, 0x7fc0);
    std::vector<float> input(inputs), reference(outputs);
    const float scale = 1.0f / std::sqrt(static_cast<float>(inputs));
    for (size_t row = 0; row < outputs; ++row)
        for (size_t k = 0; k < inputs; ++k)
            legacy[(row / 16 * inputs + k) * 16 + row % 16] = to_bf16(distribution(random) * scale);
    for (float& value : input) value = distribution(random);

    quant::PackedWeights weights(legacy.data(), inputs, outputs, mode);
    quant::Activations activations;
    activations.prepare(input.data(), inputs, mode);
    const auto unpacked_input = unpack_input(activations);
    std::vector<float> guarded(outputs + 2, 123456.0f), split(outputs, 0.0f);
    quant::matvec_range(weights, activations, guarded.data() + 1, 0, outputs);
    const size_t first = std::min(outputs, size_t{3}), second = std::min(outputs, size_t{17});
    quant::matvec_range(weights, activations, split.data(), 0, first);
    quant::matvec_range(weights, activations, split.data(), first, second);
    quant::matvec_range(weights, activations, split.data(), second, outputs);
    require(guarded.front() == 123456.0f && guarded.back() == 123456.0f, "Output canary modified");
    require(std::equal(split.begin(), split.end(), guarded.begin() + 1), "Partitioned outputs differ");
    std::vector<uint8_t> payload = weights.data;
    const auto* payload_storage = payload.data();
    quant::PackedWeights cached(inputs, outputs, mode, std::move(payload));
    require(cached.data.data() == payload_storage, "Cached weights were copied instead of moved");
    quant::matvec_range(cached, activations, split.data(), 0, outputs);
    require(std::equal(split.begin(), split.end(), guarded.begin() + 1), "Cached-weight outputs differ");

    std::vector<float> unpacked_row(inputs);
    const auto* weight_traits = ggml_get_type_traits(quant::weight_type(mode));
    require(weight_traits->to_float != nullptr, "Missing weight dequantization");
    double error_squared = 0.0, reference_squared = 0.0, worst_kernel_error = 0.0;
    for (size_t row = 0; row < outputs; ++row) {
        weight_traits->to_float(weights.data.data() + row * weights.row_bytes,
                               unpacked_row.data(), static_cast<int64_t>(inputs));
        double expected = 0.0, exact = 0.0, absolute_sum = 0.0;
        for (size_t k = 0; k < inputs; ++k) {
            const double product = static_cast<double>(unpacked_row[k]) * unpacked_input[k];
            expected += product;
            absolute_sum += std::abs(product);
            exact += static_cast<double>(expand(legacy[(row / 16 * inputs + k) * 16 + row % 16])) * input[k];
        }
        const double actual = guarded[row + 1];
        require(std::isfinite(actual), "Nonfinite matvec result");
        worst_kernel_error = std::max(worst_kernel_error, std::abs(actual - expected));
        require(std::abs(actual - expected) <= 2e-6 * std::max(1.0, absolute_sum),
                "GGML dot does not match scalar dequantized reference");
        error_squared += (actual - exact) * (actual - exact);
        reference_squared += exact * exact;
    }
    const double relative_l2 = std::sqrt(error_squared / std::max(reference_squared, 1e-30));
    const double threshold = mode == quant::Mode::Q4_K ? 0.20 : mode == quant::Mode::Q5_K ? 0.10 :
                             mode == quant::Mode::Q6_K ? 0.06 : 0.03;
    require(relative_l2 < threshold, "Unexpected quantization error");
    std::cout << "{\"mode\":\"" << quant::mode_name(mode) << "\",\"inputs\":" << inputs
              << ",\"outputs\":" << outputs << ",\"weight_bytes\":" << weights.data.size()
              << ",\"bf16_weight_bytes\":" << inputs * outputs * 2
              << ",\"activation_bytes\":" << activations.data.size()
              << ",\"relative_l2\":" << relative_l2
              << ",\"max_kernel_absolute_error\":" << worst_kernel_error << "}\n";

    rejects([&] { quant::matvec_range(weights, activations, split.data(), outputs, outputs + 1); });
    rejects([&] { quant::matvec_range(weights, activations, split.data(), 1, 0); });
    rejects([&] { quant::matvec_range(weights, activations, nullptr, 0, outputs); });
    const auto capacity = activations.data.capacity();
    const auto* storage = activations.data.data();
    activations.prepare(input.data(), inputs, mode);
    require(activations.data.capacity() == capacity && activations.data.data() == storage,
            "Steady state activation buffer reallocated");
    std::fill(input.begin(), input.end(), 0.0f);
    activations.prepare(input.data(), inputs, mode);
    quant::matvec_range(weights, activations, split.data(), 0, outputs);
    require(std::all_of(split.begin(), split.end(), [](float value) { return value == 0.0f; }),
            "Zero activation output is not zero");
}

void invalid_input_tests() {
    std::array<uint16_t, 256 * 16> weight{};
    std::array<float, 256> input{};
    for (const auto mode : {quant::Mode::Q4_K, quant::Mode::Q5_K, quant::Mode::Q6_K, quant::Mode::Q8_0}) {
        rejects([&] { quant::PackedWeights ignored(weight.data(), 255, 1, mode); });
        rejects([&] { quant::PackedWeights ignored(weight.data(), 0, 1, mode); });
        rejects([&] { quant::PackedWeights ignored(weight.data(), 256, 0, mode); });
        rejects([&] { quant::PackedWeights ignored(nullptr, 256, 1, mode); });
        rejects([&] { quant::PackedWeights ignored(255, 1, mode, std::vector<uint8_t>(4096)); });
        rejects([&] { quant::PackedWeights ignored(256, 0, mode, std::vector<uint8_t>()); });
        rejects([&] { quant::PackedWeights ignored(256, 1, mode, std::vector<uint8_t>(1)); });
        rejects([&] { quant::PackedWeights ignored(256, std::numeric_limits<size_t>::max(), mode,
                                                  std::vector<uint8_t>()); });
        rejects([&] { quant::PackedWeights ignored(weight.data(), 256, std::numeric_limits<size_t>::max(), mode); });
        weight[0] = 0x7f80;
        rejects([&] { quant::PackedWeights ignored(weight.data(), 256, 1, mode); });
        weight[0] = 0;
        quant::Activations activation;
        input[0] = std::numeric_limits<float>::quiet_NaN();
        rejects([&] { activation.prepare(input.data(), 256, mode); });
        input[0] = std::numeric_limits<float>::infinity();
        rejects([&] { activation.prepare(input.data(), 256, mode); });
        input[0] = 0;
        rejects([&] { activation.prepare(nullptr, 256, mode); });
        rejects([&] { activation.prepare(input.data(), 255, mode); });
    }
}

void large_activation_tests() {
    constexpr size_t inputs = 256, outputs = 17;
    std::vector<uint16_t> legacy(32 * inputs, 0);
    for (size_t row = 0; row < outputs; ++row)
        for (size_t k = 0; k < inputs; ++k)
            legacy[(row / 16 * inputs + k) * 16 + row % 16] =
                to_bf16(static_cast<float>(1 + k % 4) / (8 * inputs));
    constexpr float limit = 65504.0f * 127.0f;
    for (const auto mode : {quant::Mode::Q4_K, quant::Mode::Q5_K, quant::Mode::Q6_K, quant::Mode::Q8_0}) {
        quant::PackedWeights weights(legacy.data(), inputs, outputs, mode);
        quant::Activations activation;
        std::vector<float> input(inputs), output(outputs), dequantized_weights(inputs);
        ggml_get_type_traits(quant::weight_type(mode))->to_float(weights.data.data(), dequantized_weights.data(), inputs);
        for (const float maximum : {146309.90625f, limit, std::nextafter(limit, INFINITY),
                                   1e20f, std::numeric_limits<float>::max()}) {
            for (size_t k = 0; k < inputs; ++k)
                input[k] = maximum * (static_cast<float>(1 + k % 4) / 4.0f);
            activation.prepare(input.data(), inputs, mode);
            const bool needs_rescale = mode == quant::Mode::Q8_0 && maximum > limit;
            require((activation.output_scale > 1.0f) == needs_rescale, "Unexpected activation rescaling");
            const auto dequantized_input = unpack_input(activation);
            double reference = 0.0;
            for (size_t k = 0; k < inputs; ++k)
                reference += dequantized_weights[k] * dequantized_input[k];
            quant::matvec_range(weights, activation, output.data(), 0, outputs);
            for (const float actual : output) {
                require(std::isfinite(actual), "Large finite activation produced nonfinite bounded output");
                require(std::abs(actual - reference) <= 2e-6 * reference,
                        "Large activation result differs from dequantized scalar reference");
            }
            std::cout << "{\"test\":\"large_activation\",\"mode\":\"" << quant::mode_name(mode)
                      << "\",\"maximum\":" << maximum << ",\"output_scale\":" << activation.output_scale << "}\n";
        }
        // A later ordinary input must not retain the previous rescaling factor.
        std::fill(input.begin(), input.end(), 1.0f);
        activation.prepare(input.data(), inputs, mode);
        require(activation.output_scale == 1.0f, "Stale activation rescaling");
    }
}

int main() {
    try {
        quant::initialize();
        std::cout << std::setprecision(10);
        invalid_input_tests();
        large_activation_tests();
        for (const auto mode : {quant::Mode::Q4_K, quant::Mode::Q5_K, quant::Mode::Q6_K, quant::Mode::Q8_0})
            for (const auto& [inputs, outputs] : std::array<std::pair<size_t, size_t>, 7>{
                    {{256, 1}, {256, 33}, {1024, 1024}, {1024, 2048}, {2048, 1024}, {1024, 3072}, {3072, 1024}}})
                shape_test(inputs, outputs, mode);
        shape_test(32, 17, quant::Mode::Q8_0);
        std::cout << "{\"status\":\"passed\"}\n";
        return 0;
    } catch (const std::exception& exception) {
        std::cerr << exception.what() << '\n';
        return 1;
    }
}
