#include "../qwen3_tts_bf16_linear.h"
#include "bf16_dot_runtime.h"

#include <executorch/extension/module/module.h>
#include <executorch/extension/tensor/tensor_ptr.h>
#include <executorch/extension/threadpool/threadpool.h>
#include <executorch/runtime/kernel/kernel_includes.h>
#include <executorch/runtime/kernel/operator_registry.h>

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <memory>
#include <mutex>
#include <sstream>
#include <stdexcept>
#include <string>
#include <utility>
#include <vector>
#ifdef LAMI_QWEN_BF16_JNI
#include <jni.h>
#endif

namespace {

namespace et = executorch;
namespace kernel = lami::tts::bf16_linear;
using et::aten::ScalarType;
using et::extension::make_tensor_ptr;
using et::extension::module::Module;
using et::extension::threadpool::get_threadpool;
using et::extension::threadpool::ThreadPool;
using et::runtime::Error;
using et::runtime::EValue;
using Clock = std::chrono::steady_clock;

constexpr int kWidth = 1024;
constexpr int kHeads = 8;
constexpr int kHeadWidth = 128;
constexpr int kLayers = 5;
constexpr int kSlots = 16;
constexpr int kRow = kLayers * kHeads * kHeadWidth;
constexpr size_t kInputFloats = kWidth + 2 * kHeadWidth;

#ifndef LAMI_QWEN_BF16_DIAGNOSTIC_JNI
#include "packed_head.h"
#include "paired_q1_linear.h"
#include "speculative_linear.h"
#include "independent_pair.h"
#endif

// Module::forward dispatches portable kernels synchronously on the calling thread.
// Keep the parallel linear work tied to the session running that invocation.
thread_local ThreadPool* linear_pool = nullptr;
#ifdef LAMI_QWEN_BF16_JNI
thread_local bool linear_paired_tiles = false;
thread_local bool linear_independent_pair = false;
#endif

class LinearPoolScope {
public:
#ifdef LAMI_QWEN_BF16_JNI
    LinearPoolScope(ThreadPool& pool, bool paired_tiles, bool independent_pair = false)
        : previous(std::exchange(linear_pool, &pool)), previous_paired(std::exchange(linear_paired_tiles, paired_tiles)),
          previous_batch(std::exchange(linear_independent_pair, independent_pair)) {}
    ~LinearPoolScope() {
        linear_pool = previous;
        linear_paired_tiles = previous_paired;
        linear_independent_pair = previous_batch;
    }
#else
    explicit LinearPoolScope(ThreadPool& pool) : previous(std::exchange(linear_pool, &pool)) {}
    ~LinearPoolScope() { linear_pool = previous; }
#endif
    LinearPoolScope(const LinearPoolScope&) = delete;
    LinearPoolScope& operator=(const LinearPoolScope&) = delete;

private:
    ThreadPool* previous;
#ifdef LAMI_QWEN_BF16_JNI
    bool previous_paired;
    bool previous_batch;
#endif
};

#ifndef LAMI_QWEN_BF16_JNI
#include "body_profile.h"
#endif

void bf16_linear_out(et::runtime::KernelRuntimeContext& context, et::runtime::Span<EValue*> values) {
    auto input = values[0]->toTensor();
    auto weights = values[1]->toTensor();
    auto output = values[2]->toTensor();
    if (input.scalar_type() != ScalarType::Float || output.scalar_type() != ScalarType::Float ||
        weights.scalar_type() != ScalarType::Short || weights.dim() != 3 || weights.size(2) != kernel::kOutputTile ||
        weights.size(0) == 0 || weights.size(1) == 0) {
        context.fail(Error::InvalidArgument);
        return;
    }
    const size_t inputs = weights.size(1);
    const size_t tiles = weights.size(0);
#ifdef LAMI_QWEN_BF16_JNI
    const size_t rows = linear_independent_pair ? 2 : 1;
    if (input.numel() != rows * inputs || output.numel() != rows * tiles * kernel::kOutputTile) {
#else
    const size_t rows = input.numel() / inputs;
    if (rows == 0 || rows > 4 || input.numel() != rows * inputs ||
        output.numel() != rows * tiles * kernel::kOutputTile) {
#endif
        context.fail(Error::InvalidArgument);
        return;
    }
    const auto* activation = input.const_data_ptr<float>();
    const auto* packed = reinterpret_cast<const uint16_t*>(weights.const_data_ptr<int16_t>());
    auto* result = output.mutable_data_ptr<float>();
    if (!linear_pool) {
        context.fail(Error::InvalidState);
        return;
    }
#ifndef LAMI_QWEN_BF16_JNI
    const auto profile = active_body_profile;
    const BodyTimer projection_timer(profile ? &profile->projection : nullptr);
    if (profile) {
        ++profile->projection_calls;
        profile->weight_bytes += weights.numel() * sizeof(uint16_t);
    }
#endif
    if (auto* arithmetic = lami::tts::bf16_runtime::active_context;
        arithmetic && arithmetic->mode() != lami::tts::bf16_runtime::Kernel::Exact) {
        try {
            arithmetic->compute(activation, packed, result, inputs,
                                tiles * kernel::kOutputTile, rows, *linear_pool);
        } catch (const std::exception& failure) {
            std::cerr << "Projection kernel " << arithmetic->name()
                      << " failed (K=" << inputs << " N=" << tiles * kernel::kOutputTile
                      << " rows=" << rows << "): " << failure.what() << '\n';
            context.fail(Error::InvalidArgument);
        }
        return;
    }
#ifndef LAMI_QWEN_BF16_DIAGNOSTIC_JNI
    if (rows > 1) {
        verifier_linear(activation, packed, result, inputs, tiles, rows, *linear_pool);
        return;
    }
#endif
#ifndef LAMI_QWEN_BF16_JNI
    const bool paired_tiles = profile && profile->paired_tiles;
    const auto matvec = paired_tiles ? paired_q1_linear : kernel::matvec<uint16_t>;
#elif !defined(LAMI_QWEN_BF16_DIAGNOSTIC_JNI)
    const auto matvec = linear_paired_tiles ? paired_q1_linear : kernel::matvec<uint16_t>;
#else
    const auto matvec = kernel::matvec<uint16_t>;
#endif
    const size_t partitions = std::min(tiles, linear_pool->get_thread_count());
    if (partitions == 1) {
        matvec(activation, packed, result, inputs, tiles * kernel::kOutputTile);
        return;
    }
    linear_pool->run([&](size_t partition) {
        const size_t begin = tiles * partition / partitions * kernel::kOutputTile;
        const size_t end = tiles * (partition + 1) / partitions * kernel::kOutputTile;
        matvec(activation, packed + begin * inputs, result + begin, inputs, end - begin);
    }, partitions);
}

void register_bf16_kernel() {
    static const et::runtime::Kernel operation("lami_voice::bf16_linear.out", bf16_linear_out);
    static const auto registration = et::runtime::register_kernel(operation);
    if (registration != Error::Ok) throw std::runtime_error("Cannot register BF16 Code Predictor kernel");
}

#if defined(LAMI_QWEN_BF16_HOST_CAPI)
#include "host_c_api.h"
}  // namespace
#elif !defined(LAMI_QWEN_BF16_JNI)
std::vector<float> read_inputs(const char* path) {
    std::ifstream file(path, std::ios::binary | std::ios::ate);
    const auto bytes = file.tellg();
    constexpr size_t frame_bytes = kSlots * kInputFloats * sizeof(float);
    if (bytes <= 0 || static_cast<size_t>(bytes) % frame_bytes != 0) {
        throw std::runtime_error("Invalid 16-step input capture");
    }
    std::vector<float> result(static_cast<size_t>(bytes) / sizeof(float));
    file.seekg(0);
    if (!file.read(reinterpret_cast<char*>(result.data()), bytes)) throw std::runtime_error("Cannot read input capture");
    return result;
}

struct Outputs {
    std::vector<float> data;
    std::vector<double> frame_ms;
};

Outputs replay(Module& module, const std::vector<float>& captured) {
    Outputs result;
    const size_t frames = captured.size() / (kSlots * kInputFloats);
    result.data.reserve(frames * kSlots * (kWidth + 2 * kRow));
    std::vector<float> key_cache(kSlots * kRow);
    std::vector<float> value_cache(kSlots * kRow);
    std::array<float, kSlots> mask{};
    int64_t position = 0;
    const auto keys = make_tensor_ptr({kLayers, 1, kHeads, kSlots, kHeadWidth}, key_cache.data());
    const auto values = make_tensor_ptr({kLayers, 1, kHeads, kSlots, kHeadWidth}, value_cache.data());
    const auto mask_tensor = make_tensor_ptr({1, 1, 1, kSlots}, mask.data());
    const auto slot = make_tensor_ptr({1}, &position, ScalarType::Long);
    for (size_t frame = 0; frame < frames; ++frame) {
        std::fill(key_cache.begin(), key_cache.end(), 0.0f);
        std::fill(value_cache.begin(), value_cache.end(), 0.0f);
        mask.fill(-1.0e9f);
        double frame_ms = 0.0;
        for (position = 0; position < kSlots; ++position) {
            mask[position] = 0.0f;
            auto* input = const_cast<float*>(captured.data() + (frame * kSlots + position) * kInputFloats);
            const auto hidden = make_tensor_ptr({1, 1, kWidth}, input);
            const auto cosine = make_tensor_ptr({1, 1, kHeadWidth}, input + kWidth);
            const auto sine = make_tensor_ptr({1, 1, kHeadWidth}, input + kWidth + kHeadWidth);
            const std::vector<EValue> inputs{*hidden, *keys, *values, *cosine, *sine, *mask_tensor, *slot};
            const auto started = Clock::now();
            const auto output = module.forward(inputs);
            frame_ms += std::chrono::duration<double, std::milli>(Clock::now() - started).count();
            if (!output.ok() || output->size() != 3) throw std::runtime_error("Code Predictor forward failed");
            for (int index = 0; index < 3; ++index) {
                const auto tensor = (*output)[index].toTensor();
                const int expected = index == 0 ? kWidth : kRow;
                if (tensor.numel() != expected) throw std::runtime_error("Invalid Code Predictor output size");
                const float* row = tensor.const_data_ptr<float>();
                result.data.insert(result.data.end(), row, row + expected);
                if (index > 0) {
                    auto& cache = index == 1 ? key_cache : value_cache;
                    for (int head = 0; head < kLayers * kHeads; ++head) {
                        std::copy_n(row + head * kHeadWidth, kHeadWidth,
                            cache.data() + (head * kSlots + position) * kHeadWidth);
                    }
                }
            }
        }
        result.frame_ms.push_back(frame_ms);
    }
    return result;
}

double median(std::vector<double> values) {
    std::sort(values.begin(), values.end());
    const auto middle = values.size() / 2;
    return values.size() % 2 ? values[middle] : (values[middle - 1] + values[middle]) / 2.0;
}

#include "frame_trial.h"
#include "body_frame_trial.h"
#include "thread_frame_trial.h"
#include "dual_frame_trial.h"
#include "speculative_frame.h"

}  // namespace

int main(int argc, char** argv) {
    // Prefixes are explicit process-local experimental choices. Without them,
    // existing positional commands retain their prior exact/shared-pool path.
    int delegate_threads = 0;
    auto linear_kernel = lami::tts::bf16_runtime::Kernel::Exact;
    bool saw_kernel = false, saw_cache_dir = false, saw_cache_mode = false;
    lami::tts::quant_cache::Options cache_options;
    int first_argument = 1;
    while (first_argument < argc) {
        const std::string option(argv[first_argument]);
        if (option != "--delegate-threads" && option != "--linear-kernel" &&
            option != "--quant-cache-dir" && option != "--quant-cache-mode") break;
        if (first_argument + 2 >= argc) {
            std::cerr << option << " requires a value followed by a replay command\n";
            return 2;
        }
        const char* value = argv[first_argument + 1];
        if (option == "--delegate-threads") {
            if (delegate_threads || std::strlen(value) != 1 || value[0] < '1' || value[0] > '8') {
                std::cerr << "--delegate-threads must occur once with an integer from 1 to 8\n";
                return 2;
            }
            delegate_threads = value[0] - '0';
        } else if (option == "--quant-cache-dir") {
            if (saw_cache_dir || !*value) {
                std::cerr << "--quant-cache-dir must occur once with a nonempty directory\n";
                return 2;
            }
            cache_options.directory = value;
            saw_cache_dir = true;
        } else if (option == "--quant-cache-mode") {
            if (saw_cache_mode || (std::string(value) != "read-only" && std::string(value) != "read-write")) {
                std::cerr << "--quant-cache-mode must occur once with read-only or read-write\n";
                return 2;
            }
            cache_options.access = std::string(value) == "read-only"
                ? lami::tts::quant_cache::Access::ReadOnly : lami::tts::quant_cache::Access::ReadWrite;
            saw_cache_mode = true;
        } else {
            try {
                if (saw_kernel) throw std::invalid_argument("--linear-kernel must occur only once");
                linear_kernel = lami::tts::bf16_runtime::parse_kernel(value);
                saw_kernel = true;
            } catch (const std::exception& failure) {
                std::cerr << failure.what() << '\n';
                return 2;
            }
        }
        first_argument += 2;
    }
    if (saw_cache_dir != saw_cache_mode ||
        (saw_cache_dir && !lami::tts::bf16_runtime::is_quantized(linear_kernel))) {
        std::cerr << "Both cache options require a GGML quantized kernel\n";
        return 2;
    }
    std::vector<char*> normalized_arguments{argv[0]};
    normalized_arguments.insert(normalized_arguments.end(), argv + first_argument, argv + argc);
    normalized_arguments.push_back(nullptr);
    argc = static_cast<int>(normalized_arguments.size()) - 1;
    argv = normalized_arguments.data();
    const bool thread_trial = argc == 8 && std::string(argv[1]) == "--thread-frame-trial";
    const bool frame_trial = argc == 7 && std::string(argv[1]) == "--frame-trial";
    const bool body_trial = (argc == 7 || argc == 8) && std::string(argv[1]) == "--body-frame-trial";
    const bool dual_trial = argc == 10 && std::string(argv[1]) == "--dual-frame-trial";
    const bool speculative_trial = argc == 9 && std::string(argv[1]) == "--speculative-frame-trial";
    const bool initial_only = argc == 9 && std::string(argv[1]) == "--batch-initial-frame-trial";
    const bool verifier_trial = speculative_trial || initial_only;
    if (!thread_trial && linear_kernel != lami::tts::bf16_runtime::Kernel::Exact) {
        std::cerr << "Approximate kernels require --thread-frame-trial; existing parity trials remain exact\n";
        return 2;
    }
    if (argc != 5 && !thread_trial && !frame_trial && !body_trial && !dual_trial && !verifier_trial) {
        std::cerr << "Usage: " << argv[0] << " [--delegate-threads 1..8] [--linear-kernel exact|bf16-dot|bf16-dot2|q8_0|q6_k|q5_k|q4_k] [--quant-cache-dir DIR --quant-cache-mode read-only|read-write] COMMAND...\n"
                  << "       " << argv[0] << " --thread-frame-trial BF16.pte captured-inputs.f32 BUNDLE THREADS TOKEN_TRACE STATE_TRACE\n"
                  << "       " << argv[0] << " FP32.pte BF16.pte captured-inputs.f32 THREADS\n"
                  << "       " << argv[0] << " --frame-trial BF16.pte captured-inputs.f32 BUNDLE THREADS TOKEN_TRACE\n"
                  << "       " << argv[0] << " --body-frame-trial BF16.pte captured-inputs.f32 BUNDLE THREADS TOKEN_TRACE [ALTERNATE.pte]\n"
                  << "       " << argv[0] << " --dual-frame-trial BF16.pte CAPTURE_A CAPTURE_B BUNDLE THREADS TRACE_A TRACE_B DUAL.pte\n"
                  << "       " << argv[0] << " --speculative-frame-trial BF16.pte captured-inputs.f32 BUNDLE THREADS TOKEN_TRACE WIDTH VERIFIER.pte\n"
                  << "       " << argv[0] << " --batch-initial-frame-trial BF16.pte captured-inputs.f32 BUNDLE THREADS TOKEN_TRACE 2 VERIFIER.pte\n";
        return 2;
    }
    try {
        if (thread_trial && (std::strlen(argv[5]) != 1 || argv[5][0] < '1' || argv[5][0] > '8')) {
            throw std::runtime_error("Thread-frame trial requires a projection thread count from 1 to 8");
        }
        const int threads = std::stoi(argv[dual_trial ? 6 : (thread_trial || frame_trial || body_trial || verifier_trial ? 5 : 4)]);
        if (threads < 1 || threads > 8) throw std::runtime_error("Expected 1–8 threads");
        register_bf16_kernel();
        const bool separate_pools = delegate_threads != 0;
        const int effective_delegate_threads = separate_pools ? delegate_threads : threads;
        auto* delegate_pool = get_threadpool();
        // Configure once before any Module is constructed or loaded. Delegates
        // may retain this pool; do not reset it while a model exists.
        if (!delegate_pool || !delegate_pool->_unsafe_reset_threadpool(effective_delegate_threads) ||
            delegate_pool->get_thread_count() != static_cast<size_t>(effective_delegate_threads)) {
            throw std::runtime_error("Cannot initialize Code Predictor delegate thread pool");
        }
        std::unique_ptr<ThreadPool> projection_pool;
        if (separate_pools) {
            projection_pool = std::make_unique<ThreadPool>(threads);
            if (projection_pool->get_thread_count() != static_cast<size_t>(threads)) {
                throw std::runtime_error("Cannot initialize independent Code Predictor projection thread pool");
            }
        }
        auto* benchmark_pool = projection_pool ? projection_pool.get() : delegate_pool;
        const LinearPoolScope linear_scope(*benchmark_pool);
        lami::tts::bf16_runtime::Context arithmetic(linear_kernel, cache_options);
        const lami::tts::bf16_runtime::Scope arithmetic_scope(arithmetic);
        if (separate_pools && !thread_trial) {
            std::cout << "{\"event\":\"thread_configuration\",\"thread_topology\":\"separate_pools\",\"delegate_threads\":"
                      << effective_delegate_threads << ",\"projection_threads\":" << threads
                      << ",\"parallel_head_threads\":" << threads << "}\n";
        }
        const auto captured = read_inputs(argv[3]);
        if (thread_trial) {
            return run_thread_frame_trial(argv[2], argv[4], argv[6], argv[7], captured, *benchmark_pool,
                                          effective_delegate_threads, separate_pools, arithmetic);
        }
        if (dual_trial) {
            const auto captured_b = read_inputs(argv[4]);
            return run_dual_frame_trial(argv[2], argv[9], argv[5], {argv[7], argv[8]}, captured, captured_b,
                                        *benchmark_pool);
        }
        if (frame_trial) return run_frame_trial(argv[2], argv[4], argv[6], captured, *benchmark_pool);
        if (body_trial) return run_body_frame_trial(argv[2], argv[4], argv[6], argc == 8 ? argv[7] : nullptr,
                                                   captured, *benchmark_pool);
        if (verifier_trial) {
            return run_speculative_frame_trial(argv[2], argv[8], std::stoi(argv[7]), argv[4], argv[6], captured,
                                               *benchmark_pool, initial_only);
        }
        Module reference(argv[1], Module::LoadMode::Mmap);
        Module candidate(argv[2], Module::LoadMode::Mmap);
        if (reference.load_forward() != Error::Ok || candidate.load_forward() != Error::Ok) {
            throw std::runtime_error("Cannot load Code Predictor");
        }
        replay(reference, captured);
        replay(candidate, captured);
        std::vector<double> fp32_ms;
        std::vector<double> bf16_ms;
        size_t equal[3]{};
        float max_abs[3]{};
        for (int repeat = 0; repeat < 2; ++repeat) {
            Outputs base;
            Outputs compact;
            if (repeat == 0) {
                base = replay(reference, captured);
                compact = replay(candidate, captured);
            } else {
                compact = replay(candidate, captured);
                base = replay(reference, captured);
            }
            fp32_ms.insert(fp32_ms.end(), base.frame_ms.begin(), base.frame_ms.end());
            bf16_ms.insert(bf16_ms.end(), compact.frame_ms.begin(), compact.frame_ms.end());
            if (repeat != 0) continue;
            constexpr size_t step = kWidth + 2 * kRow;
            constexpr size_t sizes[] = {kWidth, kRow, kRow};
            for (size_t offset = 0; offset < base.data.size(); offset += step) {
                size_t cursor = offset;
                for (int output = 0; output < 3; ++output) {
                    equal[output] += std::memcmp(base.data.data() + cursor, compact.data.data() + cursor,
                                                 sizes[output] * sizeof(float)) == 0;
                    for (size_t item = cursor; item < cursor + sizes[output]; ++item) {
                        const float delta = std::abs(base.data[item] - compact.data[item]);
                        if (!std::isfinite(delta)) throw std::runtime_error("Non-finite Code Predictor output");
                        max_abs[output] = std::max(max_abs[output], delta);
                    }
                    cursor += sizes[output];
                }
            }
        }
        const size_t steps = captured.size() / kInputFloats;
        std::cout << "{\"threads\":" << threads << ",\"steps\":" << steps
                  << ",\"equal_hidden\":" << equal[0] << ",\"equal_k\":" << equal[1] << ",\"equal_v\":" << equal[2]
                  << ",\"max_abs_hidden\":" << max_abs[0] << ",\"max_abs_k\":" << max_abs[1]
                  << ",\"max_abs_v\":" << max_abs[2] << ",\"fp32_median_ms_per_frame\":" << median(fp32_ms)
                  << ",\"bf16_median_ms_per_frame\":" << median(bf16_ms) << "}\n";
        return equal[0] == steps && equal[1] == steps && equal[2] == steps ? 0 : 3;
    } catch (const std::exception& failure) {
        std::cerr << failure.what() << '\n';
        return 1;
    }
}
#else

#ifndef LAMI_QWEN_BF16_LINEAR_KERNEL
#define LAMI_QWEN_BF16_LINEAR_KERNEL "exact"
#endif

void initialize_predictor_runtime() {
    // XNNPACK captures this library's private pool when it loads a delegate.
    // Every session goes through this initializer before constructing a Module.
    static const bool configured = [] {
#ifndef LAMI_QWEN_BF16_DELEGATE_THREADS
#define LAMI_QWEN_BF16_DELEGATE_THREADS 4
#endif
        constexpr size_t kDelegateThreads = LAMI_QWEN_BF16_DELEGATE_THREADS;
        static_assert(kDelegateThreads >= 1 && kDelegateThreads <= 8,
                      "Code Predictor delegate threads must be between 1 and 8");
        auto* pool = get_threadpool();
        return pool && pool->_unsafe_reset_threadpool(kDelegateThreads) &&
            pool->get_thread_count() == kDelegateThreads;
    }();
    if (!configured) throw std::runtime_error("Cannot configure BF16 XNNPACK thread pool");
    register_bf16_kernel();
}

class PredictorSession {
public:
    PredictorSession(const std::string& path, size_t threads)
        : pool(threads), arithmetic(lami::tts::bf16_runtime::parse_kernel(LAMI_QWEN_BF16_LINEAR_KERNEL),
                     lami::tts::bf16_runtime::model_cache_options(path)),
          module(path, Module::LoadMode::Mmap), keys(kSlots * kRow), values(kSlots * kRow),
          hidden_tensor(make_tensor_ptr({1, 1, kWidth}, hidden.data())),
          key_tensor(make_tensor_ptr({kLayers, 1, kHeads, kSlots, kHeadWidth}, keys.data())),
          value_tensor(make_tensor_ptr({kLayers, 1, kHeads, kSlots, kHeadWidth}, values.data())),
          cosine_tensor(make_tensor_ptr({1, 1, kHeadWidth}, cosine.data())),
          sine_tensor(make_tensor_ptr({1, 1, kHeadWidth}, sine.data())),
          mask_tensor(make_tensor_ptr({1, 1, 1, kSlots}, mask.data())),
          slot_tensor(make_tensor_ptr({1}, &position, ScalarType::Long)),
          inputs{*hidden_tensor, *key_tensor, *value_tensor, *cosine_tensor, *sine_tensor, *mask_tensor, *slot_tensor} {
        if (pool.get_thread_count() != threads) throw std::runtime_error("Cannot allocate BF16 thread pool");
        if (module.load_forward() != Error::Ok) throw std::runtime_error("Cannot load BF16 Code Predictor");
    }

    void reset() {
        std::fill(keys.begin(), keys.end(), 0.0f);
        std::fill(values.begin(), values.end(), 0.0f);
        mask.fill(-1.0e9f);
        position = 0;
    }

    jfloatArray step(JNIEnv* env, jfloatArray input, jfloatArray rotary_cos, jfloatArray rotary_sin,
                     int slot, bool retain_cache) {
        if (slot < 0 || slot >= kSlots || slot != position || !input || !rotary_cos || !rotary_sin ||
            env->GetArrayLength(input) != kWidth || env->GetArrayLength(rotary_cos) != kHeadWidth ||
            env->GetArrayLength(rotary_sin) != kHeadWidth) {
            throw std::runtime_error("Invalid BF16 Code Predictor inputs");
        }
        env->GetFloatArrayRegion(input, 0, kWidth, hidden.data());
        env->GetFloatArrayRegion(rotary_cos, 0, kHeadWidth, cosine.data());
        env->GetFloatArrayRegion(rotary_sin, 0, kHeadWidth, sine.data());
        if (env->ExceptionCheck()) return nullptr;
        mask[slot] = 0.0f;
        const LinearPoolScope linear_scope(pool, paired_tiles);
        const lami::tts::bf16_runtime::Scope arithmetic_scope(arithmetic);
        const auto outputs = module.forward(inputs);
        if (!outputs.ok() || outputs->size() != 3) throw std::runtime_error("BF16 Code Predictor forward failed");
        const auto hidden_out = outputs->at(0).toTensor();
        if (hidden_out.numel() != kWidth) throw std::runtime_error("Invalid BF16 hidden state size");
        if (retain_cache) {
            store_cache(outputs->at(1), keys, slot);
            store_cache(outputs->at(2), values, slot);
        }
        ++position;
        const auto result = env->NewFloatArray(kWidth);
        if (result != nullptr) env->SetFloatArrayRegion(result, 0, kWidth, hidden_out.const_data_ptr<float>());
        return result;
    }

#ifndef LAMI_QWEN_BF16_DIAGNOSTIC_JNI
    void enable_paired_tiles() { paired_tiles = true; }

#ifdef LAMI_QWEN_REALTIME_JNI
    std::string diagnostics() const {
        const auto& stats = arithmetic.cache_stats();
        std::ostringstream out;
        out << "{\"kernel\":\"" << arithmetic.name()
            << "\",\"cache_mode\":\"" << lami::tts::quant_cache::access_name(arithmetic.cache_access())
            << "\",\"cache_hits\":" << stats.hits << ",\"cache_misses\":" << stats.misses
            << ",\"cache_invalid\":" << stats.invalid << ",\"quantization_calls\":" << arithmetic.quantization_calls()
            << ",\"cache_entries\":" << arithmetic.pack_calls()
            << ",\"packed_weight_bytes\":" << arithmetic.packed_bytes()
            << ",\"weight_prepare_ms\":" << arithmetic.prepare_ms()
            << ",\"weight_packing_ms\":" << arithmetic.packing_ms() << "}";
        return out.str();
    }
#endif

    jfloatArray packed_head(JNIEnv* env, jobject buffer, jfloatArray input) {
        const auto* weights = buffer ? static_cast<const float*>(env->GetDirectBufferAddress(buffer)) : nullptr;
        if (!weights || env->GetDirectBufferCapacity(buffer) != kHeadRows * kWidth ||
            !input || env->GetArrayLength(input) != kWidth) {
            throw std::runtime_error("Invalid BF16 Code Predictor packed head inputs");
        }
        std::array<float, kWidth> activation;
        std::array<float, kHeadRows> logits;
        env->GetFloatArrayRegion(input, 0, kWidth, activation.data());
        if (env->ExceptionCheck()) return nullptr;
        score_packed_head(weights, activation.data(), logits.data(), &pool);
        const auto result = env->NewFloatArray(kHeadRows);
        if (result) env->SetFloatArrayRegion(result, 0, kHeadRows, logits.data());
        return result;
    }
#endif

private:
    static void store_cache(const EValue& update, std::vector<float>& cache, size_t slot) {
        auto tensor = update.toTensor();
        if (tensor.numel() != kRow) throw std::runtime_error("Invalid BF16 cache delta size");
        const auto* row = tensor.const_data_ptr<float>();
        for (int head = 0; head < kLayers * kHeads; ++head) {
            std::copy_n(row + head * kHeadWidth, kHeadWidth,
                        cache.data() + (head * kSlots + slot) * kHeadWidth);
        }
    }

    ThreadPool pool;
    lami::tts::bf16_runtime::Context arithmetic;
    Module module;
    std::vector<float> keys;
    std::vector<float> values;
    std::array<float, kWidth> hidden{};
    std::array<float, kSlots> mask{};
    std::array<float, kHeadWidth> cosine{};
    std::array<float, kHeadWidth> sine{};
    int64_t position = 0;
    bool paired_tiles = false;
    et::extension::TensorPtr hidden_tensor, key_tensor, value_tensor, cosine_tensor, sine_tensor, mask_tensor, slot_tensor;
    std::vector<EValue> inputs;
};

std::string predictor_model_path(JNIEnv* env, jbyteArray utf8) {
    if (!utf8) throw std::runtime_error("Missing BF16 model path");
    std::string path(env->GetArrayLength(utf8), '\0');
    env->GetByteArrayRegion(utf8, 0, path.size(), reinterpret_cast<jbyte*>(path.data()));
    if (env->ExceptionCheck() || path.empty() || path.find('\0') != std::string::npos) {
        throw std::runtime_error("Invalid BF16 model path");
    }
    return path;
}

void report_error(JNIEnv* env, const std::exception& failure) {
    if (env->ExceptionCheck()) return;
    if (const auto type = env->FindClass("java/lang/IllegalStateException")) env->ThrowNew(type, failure.what());
}

#ifndef LAMI_QWEN_BF16_DIAGNOSTIC_JNI
class PairSession {
public:
    PairSession(const std::string& model, size_t threads)
        : pool_(threads), arithmetic_(lami::tts::bf16_runtime::parse_kernel(LAMI_QWEN_BF16_LINEAR_KERNEL),
                      lami::tts::bf16_runtime::model_cache_options(model)),
          predictor_(model.c_str()) {
        if (pool_.get_thread_count() != threads) throw std::runtime_error("Cannot allocate two-row BF16 thread pool");
    }

    void reset() {
        predictor_.reset();
        position_ = 0;
    }

    jfloatArray step(JNIEnv* env, jfloatArray left, jfloatArray right, jfloatArray cosine, jfloatArray sine,
                     int slot, bool retain_cache) {
        if (slot < 0 || slot >= kSlots || slot != position_ || !left || !right || !cosine || !sine ||
            env->GetArrayLength(left) != kWidth || env->GetArrayLength(right) != kWidth ||
            env->GetArrayLength(cosine) != kHeadWidth || env->GetArrayLength(sine) != kHeadWidth) {
            throw std::runtime_error("Invalid independent Code Predictor inputs");
        }
        std::array<float, kWidth> left_input, right_input;
        std::array<float, kHeadWidth> cos_input, sin_input;
        env->GetFloatArrayRegion(left, 0, kWidth, left_input.data());
        env->GetFloatArrayRegion(right, 0, kWidth, right_input.data());
        env->GetFloatArrayRegion(cosine, 0, kHeadWidth, cos_input.data());
        env->GetFloatArrayRegion(sine, 0, kHeadWidth, sin_input.data());
        if (env->ExceptionCheck()) return nullptr;
        // Both lanes are advancing the same Code Predictor position, so their RoPE rows are the same.
        predictor_.prepare({left_input.data(), right_input.data()}, {cos_input.data(), cos_input.data()},
                           {sin_input.data(), sin_input.data()}, slot);
        const LinearPoolScope scope(pool_, false, true);
        const lami::tts::bf16_runtime::Scope arithmetic_scope(arithmetic_);
        const auto step = predictor_.forward();
        constexpr int output_size = independent_pair::kLanes * kWidth;
        const auto result = env->NewFloatArray(output_size);
        if (!result) return nullptr;
        env->SetFloatArrayRegion(result, 0, output_size, step.hidden);
        if (env->ExceptionCheck()) return nullptr;
        if (retain_cache) predictor_.commit(step, slot);
        ++position_;
        return result;
    }

private:
    ThreadPool pool_;
    lami::tts::bf16_runtime::Context arithmetic_;
    independent_pair::Predictor predictor_;
    int position_ = 0;
};

jlong JNICALL open_pair_jni(JNIEnv* env, jobject, jbyteArray utf8, jint threads) {
    try {
        if (threads < 1 || threads > 4) throw std::runtime_error("Invalid independent Code Predictor thread count");
        const auto path = predictor_model_path(env, utf8);
        initialize_predictor_runtime();
        return reinterpret_cast<jlong>(new PairSession(path, threads));
    } catch (const std::exception& failure) {
        report_error(env, failure);
        return 0;
    }
}

void JNICALL reset_pair_jni(JNIEnv* env, jobject, jlong handle) {
    if (!handle) {
        report_error(env, std::runtime_error("Independent Code Predictor is closed"));
        return;
    }
    reinterpret_cast<PairSession*>(handle)->reset();
}

jfloatArray JNICALL step_pair_jni(JNIEnv* env, jobject, jlong handle, jfloatArray left, jfloatArray right,
                                  jfloatArray cosine, jfloatArray sine, jint position, jboolean retain_cache) {
    try {
        if (!handle) throw std::runtime_error("Independent Code Predictor is closed");
        return reinterpret_cast<PairSession*>(handle)->step(env, left, right, cosine, sine, position, retain_cache);
    } catch (const std::exception& failure) {
        report_error(env, failure);
        return nullptr;
    }
}

void JNICALL close_pair_jni(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<PairSession*>(handle);
}

jfloatArray JNICALL score_packed_head_jni(JNIEnv* env, jobject, jlong handle, jobject weights, jfloatArray hidden) {
    try {
        if (!handle) throw std::runtime_error("BF16 Code Predictor is closed");
        return reinterpret_cast<PredictorSession*>(handle)->packed_head(env, weights, hidden);
    } catch (const std::exception& failure) {
        report_error(env, failure);
        return nullptr;
    }
}

#ifdef LAMI_QWEN_REALTIME_JNI
jstring JNICALL realtime_diagnostics_jni(JNIEnv* env, jobject, jlong handle) {
    try {
        if (!handle) throw std::runtime_error("Realtime Code Predictor is closed");
        const auto text = reinterpret_cast<PredictorSession*>(handle)->diagnostics();
        return env->NewStringUTF(text.c_str());
    } catch (const std::exception& failure) {
        report_error(env, failure);
        return nullptr;
    }
}
#endif

void JNICALL enable_paired_body_jni(JNIEnv* env, jobject, jlong handle) {
    if (!handle) {
        report_error(env, std::runtime_error("BF16 Code Predictor is closed"));
        return;
    }
    reinterpret_cast<PredictorSession*>(handle)->enable_paired_tiles();
}

void clear_expected_lookup_error(JNIEnv* env, const char* expected_type, const char* alternative_type = nullptr) {
    if (const auto failure = env->ExceptionOccurred()) {
        env->ExceptionClear();
        const auto expected = env->FindClass(expected_type);
        if (!expected || env->IsInstanceOf(failure, expected)) return;
        if (alternative_type) {
            const auto alternative = env->FindClass(alternative_type);
            if (!alternative || env->IsInstanceOf(failure, alternative)) return;
        }
        env->Throw(failure);
    }
}

void register_optional_native(JNIEnv* env, jclass type, const char* name, const char* signature, void* function) {
    if (!env->GetMethodID(type, name, signature)) {
        // Older apps can still use the four public JNI methods.
        clear_expected_lookup_error(env, "java/lang/NoSuchMethodError");
        return;
    }
    const JNINativeMethod method = {name, signature, function};
    if (env->RegisterNatives(type, &method, 1) != JNI_OK) {
        throw std::runtime_error("Cannot register optional BF16 Code Predictor method");
    }
}

void register_optional_natives(JNIEnv* env, jobject stage) {
    const auto type = env->GetObjectClass(stage);
    if (!type) return;
    register_optional_native(env, type, "scorePackedHeadNative", "(JLjava/nio/FloatBuffer;[F)[F",
                             reinterpret_cast<void*>(score_packed_head_jni));
    if (env->ExceptionCheck()) return;
#ifdef LAMI_QWEN_REALTIME_JNI
    register_optional_native(env, type, "diagnosticsNative", "(J)Ljava/lang/String;",
                             reinterpret_cast<void*>(realtime_diagnostics_jni));
    // This private Q4 runtime must never replace natives on the original exact
    // predictor or its paired stage, which can coexist in the same app process.
    return;
#endif
    register_optional_native(env, type, "enablePairedBodyNative", "(J)V",
                             reinterpret_cast<void*>(enable_paired_body_jni));
    if (env->ExceptionCheck()) return;

    const auto pair_type = env->FindClass("io/github/ninbyo02/lami/tts/LamiQwenBf16PairStage");
    if (!pair_type) {
        clear_expected_lookup_error(env, "java/lang/NoClassDefFoundError", "java/lang/ClassNotFoundException");
        return;
    }
    const JNINativeMethod pair_methods[] = {
        {"openNative", "([BI)J", reinterpret_cast<void*>(open_pair_jni)},
        {"resetNative", "(J)V", reinterpret_cast<void*>(reset_pair_jni)},
        {"stepNative", "(J[F[F[F[FIZ)[F", reinterpret_cast<void*>(step_pair_jni)},
        {"closeNative", "(J)V", reinterpret_cast<void*>(close_pair_jni)},
    };
    for (const auto& method : pair_methods) {
        register_optional_native(env, pair_type, method.name, method.signature, method.fnPtr);
        if (env->ExceptionCheck()) return;
    }
}
#endif

}  // namespace

#if defined(LAMI_QWEN_REALTIME_JNI)
#define LAMI_BF16_STAGE_JNI(method) Java_io_github_ninbyo02_lami_tts_LamiQwenRealtimePredictorStage_##method
#elif defined(LAMI_QWEN_BF16_DIAGNOSTIC_JNI)
#define LAMI_BF16_STAGE_JNI(method) Java_io_github_ninbyo02_lami_tts_LamiQwenBf16DiagnosticStage_##method
#else
#define LAMI_BF16_STAGE_JNI(method) Java_io_github_ninbyo02_lami_tts_LamiQwenBf16Stage_##method
#endif

extern "C" JNIEXPORT jlong JNICALL
LAMI_BF16_STAGE_JNI(openNative)(
        JNIEnv* env, jobject stage, jbyteArray utf8, jint threads) {
    try {
        if (threads < 1 || threads > 4) throw std::runtime_error("Invalid BF16 Code Predictor configuration");
        const auto path = predictor_model_path(env, utf8);
#ifndef LAMI_QWEN_BF16_DIAGNOSTIC_JNI
        register_optional_natives(env, stage);
        if (env->ExceptionCheck()) return 0;
#endif
        initialize_predictor_runtime();
        return reinterpret_cast<jlong>(new PredictorSession(path, threads));
    } catch (const std::exception& failure) {
        report_error(env, failure);
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
LAMI_BF16_STAGE_JNI(resetNative)(JNIEnv* env, jobject, jlong handle) {
    if (!handle) {
        report_error(env, std::runtime_error("BF16 Code Predictor is closed"));
        return;
    }
    reinterpret_cast<PredictorSession*>(handle)->reset();
}

extern "C" JNIEXPORT jfloatArray JNICALL
LAMI_BF16_STAGE_JNI(stepNative)(
        JNIEnv* env, jobject, jlong handle, jfloatArray input, jfloatArray cosine, jfloatArray sine,
        jint position, jboolean retain_cache) {
    try {
        if (!handle) throw std::runtime_error("BF16 Code Predictor is closed");
        return reinterpret_cast<PredictorSession*>(handle)->step(env, input, cosine, sine, position, retain_cache);
    } catch (const std::exception& failure) {
        report_error(env, failure);
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
LAMI_BF16_STAGE_JNI(closeNative)(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<PredictorSession*>(handle);
}
#undef LAMI_BF16_STAGE_JNI
#endif

// Isolated replay driver: same production Context(Dot2) and current tile2 header.
// Captured teacher inputs, no head projection or sampling. Whole step() is timed.
#include <iomanip>
int main(int argc,char**argv) {
 if(argc!=7){std::cerr<<"Usage: bf16-body MODEL.pte INPUTS.f32 PROJECTION_THREADS REPEATS HIDDEN_OUT.f32 MODEL_SHA256\n";return 2;}
 try{
  const int threads=std::stoi(argv[3]),repeats=std::stoi(argv[4]);
  if(threads<1||threads>8||repeats<1||repeats>30)throw std::runtime_error("Invalid options");
  const std::string sha=argv[6];if(sha.size()!=64||sha.find_first_not_of("0123456789abcdef")!=std::string::npos)throw std::runtime_error("Externally verified SHA required");
  std::ifstream input(argv[2],std::ios::binary|std::ios::ate);auto bytes=input.tellg();
  constexpr size_t width=1024,step=1280,positions=16,row=5120;
  if(bytes<=0||size_t(bytes)%(step*positions*4)||size_t(bytes)>step*positions*4*1024)throw std::runtime_error("Invalid captured input");
  std::vector<float>captured(size_t(bytes)/4);input.seekg(0);input.read(reinterpret_cast<char*>(captured.data()),bytes);
  if(!input)throw std::runtime_error("Cannot read captured inputs");
  size_t frames=captured.size()/(step*positions);std::vector<float>hidden(frames*positions*width),first(hidden.size());
  std::array<float,row>key{},value{};
  const auto began=Clock::now();
  void* raw=lami_cp_open(argv[1],1,threads,"bf16-dot2");
  if(!raw)throw std::runtime_error(lami_cp_last_error());
  const auto close=[](void*p){lami_cp_close(p);};std::unique_ptr<void,decltype(close)>session(raw,close);
  auto elapsed=[](Clock::time_point t){return std::chrono::duration<double,std::milli>(Clock::now()-t).count();};
  std::cout<<std::setprecision(12)<<"{\"event\":\"open\",\"backend\":\"bf16-dot2-tile2\",\"model_sha256_asserted\":\""<<sha
   <<"\",\"delegate_threads\":1,\"projection_threads\":"<<threads<<",\"load_ms\":"<<elapsed(began)<<",\"frames\":"<<frames<<"}"<<std::endl;
  double repeat_max=0;
  for(int run=0;run<=repeats;++run){
   double total=0;std::vector<double>frame_times;
   for(size_t frame=0;frame<frames;++frame){
    auto start=Clock::now();
    for(int position=0;position<16;++position){
     const float*in=captured.data()+(frame*16+position)*step;
     if(lami_cp_step(session.get(),in,in+1024,in+1152,position,hidden.data()+(frame*16+position)*1024,key.data(),value.data()))
      throw std::runtime_error(lami_cp_last_error());
    }
    frame_times.push_back(elapsed(start));total+=frame_times.back();
   }
   if(run==0)first=hidden;
   else for(size_t i=0;i<hidden.size();++i)repeat_max=std::max(repeat_max,double(std::abs(hidden[i]-first[i])));
   std::sort(frame_times.begin(),frame_times.end());size_t mid=frame_times.size()/2;
   double median=frame_times.size()%2?frame_times[mid]:(frame_times[mid-1]+frame_times[mid])/2;
   std::cout<<"{\"event\":\"replay\",\"run\":"<<run<<",\"frames\":"<<frames<<",\"steps\":"<<frames*16
    <<",\"total_ms\":"<<total<<",\"median_frame_ms\":"<<median<<",\"mean_step_ms\":"<<total/(frames*16)
    <<",\"repeat_max_abs_hidden\":"<<repeat_max<<",\"head_projection_and_sampling\":false"
    <<",\"scope\":\"full CPU step including finite checks, input copies, inference, hidden and new-KV copies, CPU KV scatter; teacher-forced\"}"<<std::endl;
  }
  std::ofstream output(argv[5],std::ios::binary|std::ios::trunc);output.write(reinterpret_cast<char*>(hidden.data()),hidden.size()*4);
  if(!output)throw std::runtime_error("Cannot write hidden output");
  std::cout<<"{\"event\":\"complete\",\"hidden_floats\":"<<hidden.size()<<",\"repeat_max_abs_hidden\":"<<repeat_max<<"}"<<std::endl;
  return 0;
 }catch(const std::exception&e){std::cerr<<"ERROR "<<e.what()<<std::endl;return 1;}
}
