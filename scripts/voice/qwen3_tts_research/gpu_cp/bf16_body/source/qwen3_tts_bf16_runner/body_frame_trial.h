struct BodyTrialTimes {
    std::vector<double> total, forward, projection, other_graph, cache, head;

    void add(const FrameTrialResult& result, const FrameBodyProfile& profile) {
        const auto ms = [](auto duration) { return std::chrono::duration<double, std::milli>(duration).count(); };
        total.push_back(result.ms);
        forward.push_back(ms(profile.forward));
        projection.push_back(ms(profile.projection));
        other_graph.push_back(ms(profile.forward - profile.projection));
        cache.push_back(ms(profile.cache));
        head.push_back(result.head_ms);
    }

    void describe(std::ostream& out) const {
        auto ranked = total;
        std::sort(ranked.begin(), ranked.end());
        const size_t p95 = (ranked.size() * 95 + 99) / 100 - 1;
        out << "{\"frame_median_ms\":" << median(total) << ",\"frame_p95_ms\":" << ranked[p95]
            << ",\"forward_median_ms\":" << median(forward)
            << ",\"projection_median_ms\":" << median(projection)
            << ",\"other_graph_median_ms\":" << median(other_graph)
            << ",\"kv_commit_median_ms\":" << median(cache)
            << ",\"head_median_ms\":" << median(head) << '}';
    }
};

int run_body_frame_trial(const char* model, const char* bundle, const char* trace_path, const char* alternate_model,
                          const std::vector<float>& captures, ThreadPool& pool) {
    const FrameWeights weights(bundle);
    FrameTrial baseline(model, weights, pool);
    const auto alternate = alternate_model ? std::make_unique<FrameTrial>(alternate_model, weights, pool) : nullptr;
    FrameTrial& candidate_trial = alternate ? *alternate : baseline;
    std::ofstream token_trace(trace_path, std::ios::binary);
    if (!token_trace) throw std::runtime_error("Cannot open Code Predictor body token trace");
    constexpr size_t stride = kSlots * kInputFloats;
    JavaFrameDraws serial_draws, candidate_draws;
    size_t frames = 0;
    size_t projection_calls[2]{}, weight_bytes[2]{};
    for (size_t offset = 0; offset < captures.size(); offset += stride) {
        std::ostringstream reference_trace, candidate_trace;
        std::vector<float> reference_rows, candidate_rows;
        FrameBodyProfile reference_profile;
        FrameBodyProfile candidate_profile;
        candidate_profile.paired_tiles = !alternate;
        const auto run_with_trace = [&](FrameTrial& trial, JavaFrameDraws& draws, FrameBodyProfile& profile,
                                        std::ostream& trace, std::vector<float>& state) {
            const BodyProfileScope scope(profile);
            return trial.run(captures.data() + offset, draws, true, &trace, &state);
        };
        const auto reference = run_with_trace(baseline, serial_draws, reference_profile, reference_trace, reference_rows);
        const auto candidate = run_with_trace(candidate_trial, candidate_draws, candidate_profile, candidate_trace, candidate_rows);
        if (reference_trace.view() != candidate_trace.view() || reference_rows.size() != candidate_rows.size() ||
            std::memcmp(reference.embeddings.data(), candidate.embeddings.data(), sizeof(reference.embeddings)) != 0 ||
            std::memcmp(reference_rows.data(), candidate_rows.data(), reference_rows.size() * sizeof(float)) != 0) {
            throw std::runtime_error("Code Predictor body parity failed at frame " + std::to_string(frames));
        }
        token_trace.write(candidate_trace.view().data(), candidate_trace.view().size());
        projection_calls[0] += reference_profile.projection_calls;
        projection_calls[1] += candidate_profile.projection_calls;
        weight_bytes[0] += reference_profile.weight_bytes;
        weight_bytes[1] += candidate_profile.weight_bytes;
        ++frames;
    }
    if (!token_trace) throw std::runtime_error("Cannot write Code Predictor body token trace");

    BodyTrialTimes times[2];
    for (int repeat = 0; repeat < 4; ++repeat) {
        JavaFrameDraws draws[2];
        for (size_t frame = 0; frame < frames; ++frame) {
            const int first = (frame + repeat) % 2;
            for (int mode : {first, 1 - first}) {
                auto& trial = mode == 0 ? baseline : candidate_trial;
                FrameBodyProfile profile;
                profile.paired_tiles = mode == 1 && !alternate;
                const BodyProfileScope scope(profile);
                times[mode].add(trial.run(captures.data() + frame * stride, draws[mode], true), profile);
            }
        }
    }
    std::cout << "{\"candidate\":\"" << (alternate ? "alternate_pte" : "paired_q1") << "\",\"frames\":" << frames
              << ",\"threads\":" << pool.get_thread_count() << ",\"tokens_compared\":" << frames * kCodebooks
              << ",\"logits_and_state_bit_exact\":true,\"baseline_projection_calls_per_frame\":" << projection_calls[0] / frames
              << ",\"candidate_projection_calls_per_frame\":" << projection_calls[1] / frames
              << ",\"baseline_weight_bytes_per_frame\":" << weight_bytes[0] / frames
              << ",\"candidate_weight_bytes_per_frame\":" << weight_bytes[1] / frames << ",\"baseline\":";
    times[0].describe(std::cout);
    std::cout << ",\"candidate_timings\":";
    times[1].describe(std::cout);
    std::cout << "}\n";
    return 0;
}
