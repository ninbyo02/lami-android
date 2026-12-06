// A single topology per process: the XNNPACK pool is configured before loading
// this model, never changed underneath a live delegate. Compare the two trace
// files across processes to establish parity; this mode does not claim it alone.
int run_thread_frame_trial(const char* model, const char* bundle, const char* token_path, const char* state_path,
                           const std::vector<float>& captures, ThreadPool& pool,
                           int delegate_threads, bool separate_pools, const lami::tts::bf16_runtime::Context& arithmetic) {
    // Reject existing entries before loading any model or opening either trace.
    // symlink_status deliberately inspects a dangling symlink itself; exists()
    // would incorrectly classify its missing target as a fresh output path.
    const auto fresh_destination = [](const char* path) {
        if (!path || !*path) throw std::runtime_error("Thread-trial trace path must not be empty");
        std::error_code error;
        const auto status = std::filesystem::symlink_status(path, error);
        if (error && error != std::errc::no_such_file_or_directory) {
            throw std::runtime_error("Cannot inspect thread-trial trace destination: " + error.message());
        }
        if (status.type() != std::filesystem::file_type::not_found) {
            throw std::runtime_error("Thread-trial traces require fresh nonexistent paths: " + std::string(path));
        }
        return std::filesystem::weakly_canonical(std::filesystem::absolute(path));
    };
    const auto token_destination = fresh_destination(token_path);
    const auto state_destination = fresh_destination(state_path);
    if (token_destination == state_destination) {
        throw std::runtime_error("Token and state traces require different canonical destinations");
    }
    const FrameWeights weights(bundle);
    FrameTrial trial(model, weights, pool);
    std::ofstream token_trace(token_destination, std::ios::binary);
    std::ofstream state_trace(state_destination, std::ios::binary);
    if (!token_trace || !state_trace) throw std::runtime_error("Cannot open thread-trial output traces");
    constexpr size_t stride = kSlots * kInputFloats;
    constexpr size_t states_per_frame = kSlots * (kWidth + 2 * kRow);
    const size_t frames = captures.size() / stride;
    JavaFrameDraws trace_draws;
    size_t projection_calls = 0, weight_bytes = 0;
    // This complete pass warms the model and saves all outputs. Timing reports
    // below exclude trace collection, filesystem writes, and trace comparison.
    for (size_t frame = 0; frame < frames; ++frame) {
        FrameBodyProfile profile;
        std::vector<float> states;
        states.reserve(states_per_frame);
        const auto result = [&] {
            const BodyProfileScope scope(profile);
            return trial.run(captures.data() + frame * stride, trace_draws, false, &token_trace, &states);
        }();
        if (states.size() != states_per_frame) throw std::runtime_error("Invalid thread-trial state count");
        const auto finite = [](float value) { return std::isfinite(value); };
        if (!std::all_of(states.begin(), states.end(), finite) ||
            !std::all_of(result.embeddings.begin(), result.embeddings.end(), finite)) {
            throw std::runtime_error("Non-finite thread-trial hidden state, K/V delta or embedding");
        }
        state_trace.write(reinterpret_cast<const char*>(states.data()), states.size() * sizeof(float));
        state_trace.write(reinterpret_cast<const char*>(result.embeddings.data()), sizeof(result.embeddings));
        projection_calls += profile.projection_calls;
        weight_bytes += profile.weight_bytes;
    }
    token_trace.close();
    state_trace.close();
    if (!token_trace || !state_trace) throw std::runtime_error("Cannot write thread-trial output traces");

    const size_t effective_weight_bytes = arithmetic.mode() == lami::tts::bf16_runtime::Kernel::Exact
        ? weight_bytes : arithmetic.effective_weight_bytes();
    BodyTrialTimes times;
    constexpr int repeats = 4;
    for (int repeat = 0; repeat < repeats; ++repeat) {
        JavaFrameDraws draws;
        for (size_t frame = 0; frame < frames; ++frame) {
            FrameBodyProfile profile;
            const BodyProfileScope scope(profile);
            times.add(trial.run(captures.data() + frame * stride, draws, false), profile);
        }
    }
    // Scalar fields name the pools explicitly: heads are serial, matching the
    // production default, even though they share the projection pool in other trials.
    const auto& cache = arithmetic.cache_stats();
    std::cout << "{\"trial\":\"thread_frame\",\"frames\":" << frames
              << ",\"timed_repeats\":" << repeats << ",\"timed_frames\":" << frames * repeats
              << ",\"thread_topology\":\"" << (separate_pools ? "separate_pools" : "shared_pool")
              << "\",\"delegate_threads\":" << delegate_threads
              << ",\"projection_threads\":" << pool.get_thread_count()
              << ",\"head_threads\":1,\"body_kernel\":\""
              << (arithmetic.mode() == lami::tts::bf16_runtime::Kernel::Exact ? "single_tile" : arithmetic.name()) << '"'
              << ",\"linear_kernel\":\"" << arithmetic.name()
              << "\",\"linear_backend\":\"" << arithmetic.backend()
              << "\",\"packed_weight_bytes\":" << arithmetic.packed_bytes()
              << ",\"weight_pack_calls\":" << arithmetic.pack_calls()
              << ",\"weight_packing_ms\":" << arithmetic.packing_ms()
              << ",\"weight_prepare_ms\":" << arithmetic.prepare_ms()
              << ",\"quantization_calls\":" << arithmetic.quantization_calls()
              << ",\"cache_entries\":" << arithmetic.pack_calls()
              << ",\"cache_mode\":\"" << lami::tts::quant_cache::access_name(arithmetic.cache_access()) << '"'
              << ",\"cache_hits\":" << cache.hits << ",\"cache_misses\":" << cache.misses
              << ",\"cache_invalid\":" << cache.invalid << ",\"cache_writes\":" << cache.writes
              << ",\"cache_write_failures\":" << cache.write_failures
              << ",\"cache_hash_ms\":" << cache.hash_ms << ",\"cache_read_ms\":" << cache.read_ms
              << ",\"cache_write_ms\":" << cache.write_ms
              << ",\"trace_format\":\"native_f32_i32_v1\",\"trace_tokens\":" << frames * kCodebooks
              << ",\"trace_state_floats\":" << frames * (states_per_frame + kWidth)
              << ",\"cross_topology_parity\":\"not_checked\""
              << ",\"projection_calls_per_frame\":" << projection_calls / frames
              << ",\"weight_bytes_per_frame\":" << weight_bytes / frames
              << ",\"weight_bytes_basis\":\"original_bf16_payload\""
              << ",\"effective_weight_bytes_per_frame\":" << effective_weight_bytes / frames
              << ",\"effective_weight_bytes_basis\":\"active_kernel_payload\",\"timings\":{";
    const std::array<std::pair<const char*, const std::vector<double>*>, 6> metrics{{
        {"frame", &times.total}, {"forward", &times.forward}, {"projection", &times.projection},
        {"other_graph", &times.other_graph}, {"kv_commit", &times.cache}, {"head", &times.head},
    }};
    bool first = true;
    for (const auto& [name, values] : metrics) {
        auto ranked = *values;
        std::sort(ranked.begin(), ranked.end());
        const size_t p95 = (ranked.size() * 95 + 99) / 100 - 1;
        if (!first) std::cout << ',';
        first = false;
        std::cout << '"' << name << "_median_ms\":" << median(*values)
                  << ",\"" << name << "_p95_ms\":" << ranked[p95];
    }
    std::cout << "}}\n";
    return 0;
}
