// Host-only C ABI for a real Talker -> Code Predictor -> decoder feedback loop.
// Included inside the runner's private namespace, after kernel registration.
// Private serialized-owner ABI: do not close during step, call after close, or
// share one handle concurrently. On a failed step, close it or restart with
// position zero; callers must not continue the failed frame. The Python adapter
// owns each handle until all its calls have completed.
std::mutex host_delegate_mutex;
int host_delegate_threads = 0;
thread_local std::string host_error;

void configure_host_delegate(int threads) {
    if (threads < 1 || threads > 8) throw std::invalid_argument("Delegate threads must be 1-8");
    std::lock_guard<std::mutex> lock(host_delegate_mutex);
    if (host_delegate_threads != 0) {
        if (host_delegate_threads != threads) {
            throw std::runtime_error("Host delegate pool cannot be reconfigured in one process");
        }
        return;
    }
    auto* pool = get_threadpool();
    if (!pool || !pool->_unsafe_reset_threadpool(threads) ||
        pool->get_thread_count() != static_cast<size_t>(threads)) {
        throw std::runtime_error("Cannot configure host delegate pool");
    }
    register_bf16_kernel();
    host_delegate_threads = threads;
}

class HostPredictorSession {
public:
    HostPredictorSession(const char* path, size_t threads, lami::tts::bf16_runtime::Kernel mode,
                         lami::tts::quant_cache::Options cache_options = {})
        : pool_(threads), arithmetic_(mode, std::move(cache_options)), module_(path, Module::LoadMode::Mmap),
          keys_(kSlots * kRow), values_(kSlots * kRow),
          hidden_tensor_(make_tensor_ptr({1, 1, kWidth}, hidden_.data())),
          key_tensor_(make_tensor_ptr({kLayers, 1, kHeads, kSlots, kHeadWidth}, keys_.data())),
          value_tensor_(make_tensor_ptr({kLayers, 1, kHeads, kSlots, kHeadWidth}, values_.data())),
          cos_tensor_(make_tensor_ptr({1, 1, kHeadWidth}, cosine_.data())),
          sin_tensor_(make_tensor_ptr({1, 1, kHeadWidth}, sine_.data())),
          mask_tensor_(make_tensor_ptr({1, 1, 1, kSlots}, mask_.data())),
          slot_tensor_(make_tensor_ptr({1}, &slot_, ScalarType::Long)),
          inputs_{*hidden_tensor_, *key_tensor_, *value_tensor_, *cos_tensor_, *sin_tensor_, *mask_tensor_, *slot_tensor_} {
        if (pool_.get_thread_count() != threads) throw std::runtime_error("Cannot create host projection pool");
        if (module_.load_forward() != Error::Ok) throw std::runtime_error("Cannot load host Code Predictor");
    }

    ~HostPredictorSession() {
        if (arithmetic_.cache_access() == lami::tts::quant_cache::Access::Disabled) return;
        const auto& cache = arithmetic_.cache_stats();
        std::cerr << "{\"event\":\"quant_cache_summary\",\"linear_kernel\":\"" << arithmetic_.name()
                  << "\",\"cache_mode\":\"" << lami::tts::quant_cache::access_name(arithmetic_.cache_access())
                  << "\",\"cache_hits\":" << cache.hits << ",\"cache_misses\":" << cache.misses
                  << ",\"cache_invalid\":" << cache.invalid << ",\"cache_writes\":" << cache.writes
                  << ",\"cache_write_failures\":" << cache.write_failures
                  << ",\"cache_entries\":" << arithmetic_.pack_calls()
                  << ",\"packed_weight_bytes\":" << arithmetic_.packed_bytes()
                  << ",\"quantization_calls\":" << arithmetic_.quantization_calls()
                  << ",\"weight_packing_ms\":" << arithmetic_.packing_ms()
                  << ",\"weight_prepare_ms\":" << arithmetic_.prepare_ms()
                  << ",\"cache_hash_ms\":" << cache.hash_ms << ",\"cache_read_ms\":" << cache.read_ms
                  << ",\"cache_write_ms\":" << cache.write_ms << "}\n";
    }

    void step(const float* hidden, const float* cosine, const float* sine, int position,
              float* out_hidden, float* out_key, float* out_value) {
        std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
        if (!lock.owns_lock()) throw std::runtime_error("Concurrent use of one host predictor is forbidden");
        if (!hidden || !cosine || !sine || !out_hidden || !out_key || !out_value ||
            position < 0 || position >= kSlots) {
            throw std::invalid_argument("Invalid host predictor input/output buffers or position");
        }
        if (position == 0) {
            std::fill(keys_.begin(), keys_.end(), 0.0f);
            std::fill(values_.begin(), values_.end(), 0.0f);
            mask_.fill(-1.0e9f);
            next_position_ = 0;
        }
        if (position != next_position_) throw std::invalid_argument("Host predictor positions must be consecutive");
        const auto copy_finite = [](const float* source, auto& destination) {
            if (!std::all_of(source, source + destination.size(), [](float value) { return std::isfinite(value); })) {
                throw std::invalid_argument("Non-finite host predictor input");
            }
            std::copy_n(source, destination.size(), destination.data());
        };
        copy_finite(hidden, hidden_);
        copy_finite(cosine, cosine_);
        copy_finite(sine, sine_);
        slot_ = position;
        mask_[position] = 0;
        const LinearPoolScope pool_scope(pool_);
        const lami::tts::bf16_runtime::Scope arithmetic_scope(arithmetic_);
        const auto outputs = module_.forward(inputs_);
        if (!outputs.ok() || outputs->size() != 3) throw std::runtime_error("Host predictor forward failed");
        const size_t expected[] = {kWidth, kRow, kRow};
        float* destinations[] = {out_hidden, out_key, out_value};
        for (int output = 0; output < 3; ++output) {
            const auto tensor = outputs->at(output).toTensor();
            if (tensor.numel() != expected[output]) throw std::runtime_error("Unexpected host predictor output shape");
            const auto* data = tensor.const_data_ptr<float>();
            if (!std::all_of(data, data + expected[output], [](float value) { return std::isfinite(value); })) {
                throw std::runtime_error("Non-finite host predictor output");
            }
            std::copy_n(data, expected[output], destinations[output]);
        }
        if (position < kSlots - 1) {
            for (int head = 0; head < kLayers * kHeads; ++head) {
                const auto destination = (head * kSlots + position) * kHeadWidth;
                std::copy_n(out_key + head * kHeadWidth, kHeadWidth, keys_.data() + destination);
                std::copy_n(out_value + head * kHeadWidth, kHeadWidth, values_.data() + destination);
            }
        }
        next_position_ = position + 1;
    }

private:
    // Module is destroyed before its arithmetic cache and projection pool.
    ThreadPool pool_;
    lami::tts::bf16_runtime::Context arithmetic_;
    Module module_;
    std::mutex mutex_;
    std::vector<float> keys_, values_;
    std::array<float, kWidth> hidden_{};
    std::array<float, kHeadWidth> cosine_{}, sine_{};
    std::array<float, kSlots> mask_{};
    int64_t slot_ = 0;
    int next_position_ = 0;
    et::extension::TensorPtr hidden_tensor_, key_tensor_, value_tensor_, cos_tensor_, sin_tensor_, mask_tensor_, slot_tensor_;
    std::vector<EValue> inputs_;
};

#define LAMI_CP_API extern "C" __attribute__((visibility("default")))

LAMI_CP_API void* lami_cp_open(const char* path, int delegate_threads, int projection_threads, const char* kernel_name) {
    try {
        host_error.clear();
        if (!path || !*path || !kernel_name || projection_threads < 1 || projection_threads > 8) {
            throw std::invalid_argument("Invalid host predictor open parameters");
        }
        const auto mode = lami::tts::bf16_runtime::parse_kernel(kernel_name);
        configure_host_delegate(delegate_threads);
        return new HostPredictorSession(path, projection_threads, mode);
    } catch (const std::exception& failure) {
        host_error = failure.what();
        return nullptr;
    }
}

// Cache mode: 0 disabled, 1 read-only, 2 read-write. Options belong to this
// handle only; the legacy open entry point always leaves persistence disabled.
LAMI_CP_API void* lami_cp_open_cached(const char* path, int delegate_threads, int projection_threads,
                                    const char* kernel_name, const char* cache_directory, int cache_mode) {
    try {
        host_error.clear();
        if (!path || !*path || !kernel_name || projection_threads < 1 || projection_threads > 8 ||
            cache_mode < 0 || cache_mode > 2 ||
            (cache_mode != 0 && (!cache_directory || !*cache_directory))) {
            throw std::invalid_argument("Invalid cached host predictor open parameters");
        }
        const auto mode = lami::tts::bf16_runtime::parse_kernel(kernel_name);
        lami::tts::quant_cache::Options options;
        options.access = static_cast<lami::tts::quant_cache::Access>(cache_mode);
        if (cache_directory) options.directory = cache_directory;
        configure_host_delegate(delegate_threads);
        return new HostPredictorSession(path, projection_threads, mode, std::move(options));
    } catch (const std::exception& failure) {
        host_error = failure.what();
        return nullptr;
    }
}

LAMI_CP_API int lami_cp_step(void* handle, const float* hidden, const float* cosine, const float* sine, int position,
                           float* out_hidden, float* out_key, float* out_value) {
    try {
        host_error.clear();
        if (!handle) throw std::invalid_argument("Host predictor handle is null");
        static_cast<HostPredictorSession*>(handle)->step(hidden, cosine, sine, position, out_hidden, out_key, out_value);
        return 0;
    } catch (const std::exception& failure) {
        host_error = failure.what();
        return -1;
    }
}

// Same packed layout and ascending reduction as score_packed_head_tiles,
// but start from the first product like np.cumsum. This preserves negative
// zero too, while leaving the existing Android head kernel unchanged.
void score_python_head_tiles(const float* weights, const float* hidden, float* scores, int tiles) {
#if defined(__clang__)
#pragma clang fp contract(off)
#endif
    for (int tile = 0; tile < tiles; ++tile) {
        const auto* block = weights + tile * kHeadTile * kWidth;
#if defined(__aarch64__)
        float32x4_t sums = vmulq_n_f32(vld1q_f32(block), hidden[0]);
        for (int column = 1; column < kWidth; ++column) {
            const auto products = vmulq_n_f32(vld1q_f32(block + column * kHeadTile), hidden[column]);
            sums = vaddq_f32(sums, products);
        }
        vst1q_f32(scores + tile * kHeadTile, sums);
#else
        float sums[kHeadTile];
        for (int lane = 0; lane < kHeadTile; ++lane) sums[lane] = block[lane] * hidden[0];
        for (int column = 1; column < kWidth; ++column) {
            for (int lane = 0; lane < kHeadTile; ++lane)
                sums[lane] += block[column * kHeadTile + lane] * hidden[column];
        }
        std::copy_n(sums, kHeadTile, scores + tile * kHeadTile);
#endif
    }
}

// Ordered FP32 head projection for the Python streaming sampler. The caller
// owns contiguous weights packed as [rows/4, 1024, 4], hidden[1024], and
// scores[rows]; buffers must not overlap. Packing and weight validation happen
// once in the owning Python adapter. No model, thread pool or RNG is changed.
LAMI_CP_API int lami_cp_score_head(const float* packed_weights, int rows,
                                   const float* hidden, float* scores) {
    try {
        host_error.clear();
        if (!packed_weights || !hidden || !scores || (rows != 2048 && rows != 3072)) {
            throw std::invalid_argument("Invalid head buffers or row count; expected 2048 or 3072 rows");
        }
        if (!std::all_of(hidden, hidden + kWidth, [](float value) { return std::isfinite(value); })) {
            throw std::invalid_argument("Non-finite head activation");
        }
        score_python_head_tiles(packed_weights, hidden, scores, rows / kHeadTile);
        if (!std::all_of(scores, scores + rows, [](float value) { return std::isfinite(value); })) {
            throw std::runtime_error("Non-finite head projection output");
        }
        return 0;
    } catch (const std::exception& failure) {
        host_error = failure.what();
        return -1;
    }
}

LAMI_CP_API void lami_cp_close(void* handle) {
    delete static_cast<HostPredictorSession*>(handle);
}

LAMI_CP_API const char* lami_cp_last_error() { return host_error.c_str(); }
#undef LAMI_CP_API
