#pragma once

#include "bf16_dot_linear.h"
#include "ggml_quant_cache.h"
#if defined(LAMI_QWEN_ENABLE_GGML) && LAMI_QWEN_ENABLE_GGML
#include "ggml_quant_linear.h"
#endif
#include <algorithm>
#include <chrono>
#include <memory>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <utility>

namespace lami::tts::bf16_runtime {

enum class Kernel { Exact, Dot, Dot2, Q8_0, Q6_K, Q5_K, Q4_K };

inline Kernel parse_kernel(const std::string& name) {
    if (name == "exact") return Kernel::Exact;
    if (name == "bf16-dot") return Kernel::Dot;
    if (name == "bf16-dot2") return Kernel::Dot2;
    if (name == "q8_0") return Kernel::Q8_0;
    if (name == "q6_k") return Kernel::Q6_K;
    if (name == "q5_k") return Kernel::Q5_K;
    if (name == "q4_k") return Kernel::Q4_K;
    throw std::invalid_argument("Expected exact, bf16-dot, bf16-dot2, q8_0, q6_k, q5_k or q4_k");
}

inline const char* kernel_name(Kernel mode) {
    switch (mode) {
        case Kernel::Exact: return "exact";
        case Kernel::Dot: return "bf16-dot";
        case Kernel::Dot2: return "bf16-dot2";
        case Kernel::Q8_0: return "q8_0";
        case Kernel::Q6_K: return "q6_k";
        case Kernel::Q5_K: return "q5_k";
        case Kernel::Q4_K: return "q4_k";
    }
    return "invalid";
}

inline bool is_quantized(Kernel mode) {
    return mode == Kernel::Q8_0 || mode == Kernel::Q6_K ||
           mode == Kernel::Q5_K || mode == Kernel::Q4_K;
}

#if defined(LAMI_QWEN_ENABLE_GGML) && LAMI_QWEN_ENABLE_GGML
inline ggml_quant::Mode quantization_mode(Kernel mode) {
    switch (mode) {
        case Kernel::Q8_0: return ggml_quant::Mode::Q8_0;
        case Kernel::Q6_K: return ggml_quant::Mode::Q6_K;
        case Kernel::Q5_K: return ggml_quant::Mode::Q5_K;
        case Kernel::Q4_K: return ggml_quant::Mode::Q4_K;
        default: throw std::logic_error("Kernel is not a GGML quantization mode");
    }
}
#endif

// One context belongs to one loaded model. It must never be shared by models
// with independent or recycled mmap weight addresses. The calling session also
// serializes forwards; parallel work below only reads the prepared buffers.
class Context {
public:
    explicit Context(Kernel mode, quant_cache::Options cache_options = {})
        : mode_(mode), cache_options_(std::move(cache_options)) {
        if (cache_options_.access != quant_cache::Access::Disabled && !is_quantized(mode)) {
            throw std::invalid_argument("Sidecar cache requires a GGML quantized kernel");
        }
#if defined(LAMI_QWEN_ENABLE_GGML) && LAMI_QWEN_ENABLE_GGML
        cache_ = quant_cache::Cache(cache_options_);
#endif
        if ((mode == Kernel::Dot || mode == Kernel::Dot2) && !bf16_dot::supported()) {
            throw std::runtime_error("Requested BF16 dot kernel is unsupported on this CPU");
        }
        if (is_quantized(mode)) {
#if defined(LAMI_QWEN_ENABLE_GGML) && LAMI_QWEN_ENABLE_GGML
            ggml_quant::initialize();
#else
            throw std::runtime_error("Requested GGML kernel is unavailable: build with LAMI_QWEN_ENABLE_GGML=ON");
#endif
        }
    }

    Kernel mode() const { return mode_; }
    const char* name() const { return kernel_name(mode_); }
    const char* backend() const {
        if (mode_ == Kernel::Exact) return "fp32_fma";
#if defined(LAMI_QWEN_ENABLE_GGML) && LAMI_QWEN_ENABLE_GGML
        if (is_quantized(mode_)) return ggml_quant::mode_name(quantization_mode(mode_));
#endif
        return bf16_dot::backend_name();
    }
    size_t packed_bytes() const { return packed_bytes_; }
    size_t pack_calls() const {
#if defined(LAMI_QWEN_ENABLE_GGML) && LAMI_QWEN_ENABLE_GGML
        return packed_.size() + quantized_.size();
#else
        return packed_.size();
#endif
    }
    double packing_ms() const { return packing_ms_; }
    size_t effective_weight_bytes() const { return effective_weight_bytes_; }
    size_t quantization_calls() const { return quantization_calls_; }
    double prepare_ms() const { return prepare_ms_; }
    quant_cache::Access cache_access() const { return cache_options_.access; }
    const quant_cache::Stats& cache_stats() const {
#if defined(LAMI_QWEN_ENABLE_GGML) && LAMI_QWEN_ENABLE_GGML
        return cache_.stats();
#else
        static const quant_cache::Stats empty;
        return empty;
#endif
    }

    template<class Pool>
    void compute(const float* input, const uint16_t* legacy, float* output,
                 size_t inputs, size_t outputs, size_t rows, Pool& pool) {
        if (mode_ == Kernel::Exact) throw std::logic_error("Exact kernel must use the reference path");
        if (is_quantized(mode_)) {
#if defined(LAMI_QWEN_ENABLE_GGML) && LAMI_QWEN_ENABLE_GGML
            compute_quantized(input, legacy, output, inputs, outputs, rows, pool);
            return;
#else
            throw std::runtime_error("GGML kernel support was not compiled");
#endif
        }
        auto entry = packed_.find(legacy);
        if (entry == packed_.end()) {
            const auto started = std::chrono::steady_clock::now();
            auto weights = std::make_unique<bf16_dot::PackedWeights>(legacy, inputs, outputs);
            const size_t bytes = weights->data.size() * sizeof(uint16_t);
            entry = packed_.emplace(legacy, std::move(weights)).first;
            packed_bytes_ += bytes;
            const double elapsed = std::chrono::duration<double, std::milli>(
                std::chrono::steady_clock::now() - started).count();
            packing_ms_ += elapsed;
            prepare_ms_ += elapsed;
        }
        const auto& weights = *entry->second;
        if (weights.inputs != inputs || weights.outputs != outputs) {
            throw std::runtime_error("Packed BF16 weights changed shape within one model");
        }
        effective_weight_bytes_ += rows * weights.data.size() * sizeof(uint16_t);
        const auto mode = mode_ == Kernel::Dot ? bf16_dot::Mode::Single : bf16_dot::Mode::TwoTerm;
        const size_t partitions = std::min(weights.tiles, pool.get_thread_count());
        if (partitions == 0) throw std::runtime_error("Empty BF16 projection worker pool");
        for (size_t row = 0; row < rows; ++row) {
            activation_.prepare(input + row * inputs, inputs, mode);
            auto* target = output + row * outputs;
            if (partitions == 1) {
                bf16_dot::matvec_range(weights, activation_, target, 0, weights.tiles);
            } else {
                pool.run([&](size_t partition) {
                    const size_t begin = weights.tiles * partition / partitions;
                    const size_t end = weights.tiles * (partition + 1) / partitions;
                    bf16_dot::matvec_range(weights, activation_, target, begin, end);
                }, partitions);
            }
        }
    }

private:
#if defined(LAMI_QWEN_ENABLE_GGML) && LAMI_QWEN_ENABLE_GGML
    template<class Pool>
    void compute_quantized(const float* input, const uint16_t* legacy, float* output,
                           size_t inputs, size_t outputs, size_t rows, Pool& pool) {
        const auto mode = quantization_mode(mode_);
        auto entry = quantized_.find(legacy);
        if (entry == quantized_.end()) {
            const auto started = std::chrono::steady_clock::now();
            std::unique_ptr<ggml_quant::PackedWeights> weights;
            quant_cache::Key cache_key;
            if (cache_.enabled()) {
                ggml_quant::check_inputs(inputs, mode);
                if (!outputs || outputs > std::numeric_limits<size_t>::max() - 15) {
                    throw std::invalid_argument("Invalid cached quantized weight dimensions");
                }
                const size_t padded_outputs = (outputs + 15) / 16 * 16;
                const size_t row_bytes = ggml_row_size(ggml_quant::weight_type(mode), inputs);
                if (padded_outputs > std::numeric_limits<size_t>::max() / inputs / sizeof(uint16_t) ||
                    !row_bytes || outputs > std::numeric_limits<size_t>::max() / row_bytes) {
                    throw std::length_error("Cached quantized weight dimensions overflow");
                }
                cache_key = cache_.make_key(static_cast<uint32_t>(ggml_quant::weight_type(mode)),
                    inputs, outputs, legacy, padded_outputs * inputs * sizeof(uint16_t), outputs * row_bytes);
                std::vector<uint8_t> payload;
                if (cache_.load(cache_key, payload)) {
                    weights = std::make_unique<ggml_quant::PackedWeights>(inputs, outputs, mode, std::move(payload));
                }
            }
            if (!weights) {
                const auto packing_started = std::chrono::steady_clock::now();
                weights = std::make_unique<ggml_quant::PackedWeights>(legacy, inputs, outputs, mode);
                packing_ms_ += std::chrono::duration<double, std::milli>(
                    std::chrono::steady_clock::now() - packing_started).count();
                ++quantization_calls_;
                if (cache_.enabled()) cache_.save(cache_key, weights->data);
            }
            const size_t bytes = weights->data.size();
            entry = quantized_.emplace(legacy, std::move(weights)).first;
            packed_bytes_ += bytes;
            prepare_ms_ += std::chrono::duration<double, std::milli>(
                std::chrono::steady_clock::now() - started).count();
        }
        const auto& weights = *entry->second;
        if (weights.inputs != inputs || weights.outputs != outputs || weights.mode != mode) {
            throw std::runtime_error("Quantized weights changed shape or mode within one model");
        }
        effective_weight_bytes_ += rows * weights.data.size();
        const size_t partitions = std::min(outputs, pool.get_thread_count());
        if (partitions == 0) throw std::runtime_error("Empty quantized projection worker pool");
        for (size_t row = 0; row < rows; ++row) {
            // Quantize the activation once, then all workers read the same buffer.
            quantized_activation_.prepare(input + row * inputs, inputs, mode);
            auto* target = output + row * outputs;
            if (partitions == 1) {
                ggml_quant::matvec_range(weights, quantized_activation_, target, 0, outputs);
            } else {
                pool.run([&](size_t partition) {
                    const size_t begin = outputs * partition / partitions;
                    const size_t end = outputs * (partition + 1) / partitions;
                    ggml_quant::matvec_range(weights, quantized_activation_, target, begin, end);
                }, partitions);
            }
        }
    }
    std::unordered_map<const uint16_t*, std::unique_ptr<ggml_quant::PackedWeights>> quantized_;
    ggml_quant::Activations quantized_activation_;
    quant_cache::Cache cache_;
#endif
    Kernel mode_;
    quant_cache::Options cache_options_;
    std::unordered_map<const uint16_t*, std::unique_ptr<bf16_dot::PackedWeights>> packed_;
    bf16_dot::Activations activation_;
    size_t packed_bytes_ = 0;
    size_t effective_weight_bytes_ = 0;
    double packing_ms_ = 0;
    double prepare_ms_ = 0;
    size_t quantization_calls_ = 0;
};

inline quant_cache::Options model_cache_options(const std::string& model_path) {
#if defined(LAMI_QWEN_QUANT_CACHE) && LAMI_QWEN_QUANT_CACHE
    return {quant_cache::Access::ReadOnly, model_path + ".quant-cache"};
#else
    (void)model_path;
    return {};
#endif
}

inline thread_local Context* active_context = nullptr;

class Scope {
public:
    explicit Scope(Context& context) : previous_(std::exchange(active_context, &context)) {}
    ~Scope() { active_context = previous_; }
    Scope(const Scope&) = delete;
    Scope& operator=(const Scope&) = delete;
private:
    Context* previous_;
};

}  // namespace lami::tts::bf16_runtime
