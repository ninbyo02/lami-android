// Standalone-only probability-ratio verification. Included after speculative_frame.h.
namespace probability = lami::tts::speculative;

struct ProbabilisticFrameResult {
    FrameTrialResult frame;
    int single_calls = 0, multi_calls = 0;
    int proposed_drafts = 0, examined_drafts = 0, accepted_drafts = 0;
    int rejected_windows = 0, bonus_codes = 0, direct_codes = 0;
    double draft_ms = 0.0, verify_ms = 0.0;
};

FrameTrialResult FrameTrial::replay_selected(const float* capture, const std::array<int, kCodebooks>& codes,
                                             std::ostream* token_trace, std::vector<float>* states) {
    FrameTrialResult result;
    std::fill(keys_.begin(), keys_.end(), 0.0f);
    std::fill(values_.begin(), values_.end(), 0.0f);
    mask_.fill(-1.0e9f);
    const auto* semantic_embedding = capture + kInputFloats;
    std::copy_n(semantic_embedding, kWidth, result.embeddings.data());
    forward(capture, capture, 0, states);
    const auto* state = forward(semantic_embedding, capture, 1, states);
    for (int group = 0; group < kCodebooks; ++group) {
        score_head(group, state, true);
        const auto* embedding = commit_frame_code(group, logits_, codes[group], weights_, result, token_trace);
        if (group < kCodebooks - 1) state = forward(embedding, capture, group + 2, states);
    }
    return result;
}

ProbabilisticFrameResult FrameTrial::run_probabilistic(const float* capture, probability::Draws& draws,
                                                       VerifierWindow& window, std::ostream* token_trace,
                                                       std::vector<float>* states) {
    const auto started = Clock::now();
    ProbabilisticFrameResult result;
    std::fill(keys_.begin(), keys_.end(), 0.0f);
    std::fill(values_.begin(), values_.end(), 0.0f);
    mask_.fill(-1.0e9f);
    const auto* semantic_embedding = capture + kInputFloats;
    std::copy_n(semantic_embedding, kWidth, result.frame.embeddings.data());
    forward(capture, capture, 0, states);
    const auto* state = forward(semantic_embedding, capture, 1, states);
    result.single_calls = 2;

    const auto target_distribution = [&](int group, const float* hidden) {
        const auto began = Clock::now();
        score_head(group, hidden, true);
        result.frame.head_ms += std::chrono::duration<double, std::milli>(Clock::now() - began).count();
        auto distribution = probability::top_k_distribution(logits_, kTop, 0.9);
        if (token_trace) {
            // Check the actual existing sampler, not a copy in the unit test.
            for (double draw : {0.0, 0.001, 0.125, 0.25, 0.5, 0.75, 0.875, 0.999, std::nextafter(1.0, 0.0)}) {
                if (distribution.sample(draw) != static_cast<size_t>(sample_head(logits_, draw))) {
                    throw std::runtime_error("Filtered target sampler differs from the existing sampler");
                }
            }
        }
        return distribution;
    };
    auto first = target_distribution(0, state);
    const auto* embedding = commit_frame_code(0, logits_, static_cast<int>(first.sample(draws.next())),
                                              weights_, result.frame, token_trace);
    result.direct_codes = 1;
    int group = 0;
    const int width = window.width();
    std::vector<probability::Distribution<kCodes>> drafts;
    drafts.reserve(width - 1);

    while (group < kCodebooks - 1) {
        const int position = group + 2;
        // There is no EOS in these 15 residual codebooks. Talker owns EOS.
        // A fixed-width graph must not produce an extra bonus beyond codebook 14.
        if (kCodebooks - 1 - group < width) {
            state = forward(embedding, capture, position, states);
            ++result.single_calls;
            ++group;
            auto target = target_distribution(group, state);
            embedding = commit_frame_code(group, logits_, static_cast<int>(target.sample(draws.next())),
                                           weights_, result.frame, token_trace);
            ++result.direct_codes;
            continue;
        }

        const auto draft_started = Clock::now();
        drafts.clear();
        std::array<int, 4> guesses{};
        std::array<const float*, 4> inputs{embedding};
        for (int row = 1; row < width; ++row) {
            const int draft_group = group + row;
            score_head(draft_group, state, true);
            drafts.push_back(probability::top_k_distribution(logits_, kTop, 0.9));
            guesses[row] = static_cast<int>(drafts.back().sample(draws.next()));
            inputs[row] = weights_.embeddings[draft_group].data() + guesses[row] * kWidth;
            ++result.proposed_drafts;
        }
        result.draft_ms += std::chrono::duration<double, std::milli>(Clock::now() - draft_started).count();
        const auto verify_started = Clock::now();
        window.forward(inputs, capture, position, *key_tensor_, *value_tensor_);
        result.verify_ms += std::chrono::duration<double, std::milli>(Clock::now() - verify_started).count();
        ++result.multi_calls;

        for (int row = 0; row < width; ++row) {
            // Row 0 consumes a committed code. A later row is reachable only if
            // its preceding proposal was accepted. Never commit the rejected
            // candidate's input or any of the verifier's later K/V deltas.
            window.commit(row, position + row, keys_, values_, states);
            mask_[position + row] = 0.0f;
            state = window.state(row);
            ++group;
            auto target = target_distribution(group, state);
            int code;
            bool accepted = true;
            if (row + 1 == width) {
                code = static_cast<int>(target.sample(draws.next()));
                ++result.bonus_codes;
            } else {
                ++result.examined_drafts;
                const auto& draft = drafts[row];
                code = guesses[row + 1];
                accepted = probability::accept_proposal(target, draft, code, draws.next());
                if (accepted) {
                    ++result.accepted_drafts;
                } else {
                    code = static_cast<int>(probability::residual_distribution(target, draft).sample(draws.next()));
                    ++result.rejected_windows;
                }
            }
            embedding = commit_frame_code(group, logits_, code, weights_, result.frame, token_trace);
            if (!accepted) break;  // The correction is the next round's known input.
        }
    }
    if (result.single_calls + result.multi_calls + result.accepted_drafts != kSlots ||
        result.direct_codes + result.accepted_drafts + result.rejected_windows + result.bonus_codes != kCodebooks) {
        throw std::runtime_error("Probability trial committed an incorrect number of positions or codes");
    }
    result.frame.ms = std::chrono::duration<double, std::milli>(Clock::now() - started).count();
    return result;
}

int run_probabilistic_frame_trial(const char* model, const char* verifier, int width, const char* bundle,
                                  const char* report_path, const std::vector<float>& captures,
                                  ThreadPool& pool, uint64_t seed) {
    if (width < 2 || width > 4) throw std::runtime_error("Expected verifier width 2-4");
    if (!report_path || !*report_path) throw std::runtime_error("A report path is required");
    std::error_code error;
    const auto status = std::filesystem::symlink_status(report_path, error);
    if ((error && error != std::errc::no_such_file_or_directory) ||
        status.type() != std::filesystem::file_type::not_found) {
        throw std::runtime_error("Probability trial requires a fresh nonexistent report path");
    }
    const FrameWeights weights(bundle);
    FrameTrial trial(model, weights, pool);
    VerifierWindow window(verifier, width);
    std::ofstream report(report_path);
    if (!report) throw std::runtime_error("Cannot open probability-trial report");

    constexpr size_t stride = kSlots * kInputFloats;
    constexpr size_t state_floats = kSlots * (kWidth + 2 * kRow);
    const size_t frames = captures.size() / stride;
    probability::Draws check_draws(seed);
    size_t proposals = 0, examined = 0, accepted = 0, rejections = 0, bonuses = 0;
    size_t single_calls = 0, multi_calls = 0;
    for (size_t frame = 0; frame < frames; ++frame) {
        const auto* capture = captures.data() + frame * stride;
        std::vector<float> candidate_states, oracle_states;
        std::ostringstream candidate_trace, oracle_trace;
        const auto candidate = trial.run_probabilistic(capture, check_draws, window, &candidate_trace, &candidate_states);
        const auto oracle = trial.replay_selected(capture, candidate.frame.codes, &oracle_trace, &oracle_states);
        const auto finite = [](float value) { return std::isfinite(value); };
        if (candidate_states.size() != state_floats || oracle_states.size() != state_floats ||
            candidate_trace.view() != oracle_trace.view() ||
            std::memcmp(candidate_states.data(), oracle_states.data(), state_floats * sizeof(float)) != 0 ||
            std::memcmp(candidate.frame.embeddings.data(), oracle.embeddings.data(), sizeof(oracle.embeddings)) != 0 ||
            !std::all_of(candidate_states.begin(), candidate_states.end(), finite) ||
            !std::all_of(candidate.frame.embeddings.begin(), candidate.frame.embeddings.end(), finite)) {
            throw std::runtime_error("Teacher-forced logits/hidden/KV/embedding mismatch at frame " + std::to_string(frame));
        }
        proposals += candidate.proposed_drafts;
        examined += candidate.examined_drafts;
        accepted += candidate.accepted_drafts;
        rejections += candidate.rejected_windows;
        bonuses += candidate.bonus_codes;
        single_calls += candidate.single_calls;
        multi_calls += candidate.multi_calls;
        report << "{\"event\":\"verified_frame\",\"frame\":" << frame
               << ",\"tokens\":" << kCodebooks << ",\"state_rows\":" << kSlots
               << ",\"teacher_forced_bit_exact\":true,\"proposed_drafts\":" << candidate.proposed_drafts
               << ",\"examined_drafts\":" << candidate.examined_drafts
               << ",\"accepted_drafts\":" << candidate.accepted_drafts
               << ",\"rejected_windows\":" << candidate.rejected_windows
               << ",\"bonus_codes\":" << candidate.bonus_codes << "}\n";
    }

    // Warm, untraced A/B/C passes; round-robin order reduces order bias.
    // Captured Talker conditions stay fixed: this is not a feedback utterance.
    struct Times { std::vector<double> frame, first_frame, corpus_sum, draft, verify; };
    std::array<Times, 3> times;
    constexpr int repeats = 4;
    for (int repeat = 0; repeat < repeats; ++repeat) {
        for (int turn = 0; turn < 3; ++turn) {
            const int mode = (repeat + turn) % 3;
            JavaFrameDraws legacy_draws;
            probability::Draws new_draws(seed);
            double sum = 0.0;
            for (size_t frame = 0; frame < frames; ++frame) {
                const auto* capture = captures.data() + frame * stride;
                double ms;
                if (mode == 0) {
                    ms = trial.run(capture, legacy_draws, true).ms;
                } else if (mode == 1) {
                    const auto value = trial.run_speculative(capture, legacy_draws, window, false);
                    ms = value.frame.ms;
                    times[mode].draft.push_back(value.draft_ms);
                    times[mode].verify.push_back(value.verify_ms);
                } else {
                    const auto value = trial.run_probabilistic(capture, new_draws, window);
                    ms = value.frame.ms;
                    times[mode].draft.push_back(value.draft_ms);
                    times[mode].verify.push_back(value.verify_ms);
                }
                times[mode].frame.push_back(ms);
                if (frame == 0) times[mode].first_frame.push_back(ms);
                sum += ms;
            }
            times[mode].corpus_sum.push_back(sum);
        }
    }
    std::ostringstream summary;
    summary << "{\"trial\":\"probabilistic_frame\",\"width\":" << width
            << ",\"seed\":" << seed << ",\"frames\":" << frames
            << ",\"threads\":" << pool.get_thread_count() << ",\"temperature\":0.9,\"top_k\":50"
            << ",\"timed_repeats\":" << repeats
            << ",\"teacher_forced_tokens\":" << frames * kCodebooks
            << ",\"teacher_forced_state_rows\":" << frames * kSlots
            << ",\"teacher_forced_bit_exact\":true,\"target_sampler_draw_checks\":" << frames * kCodebooks * 9
            << ",\"same_seed_output_parity\":\"not_expected\""
            << ",\"eos_scope\":\"fixed_15_residual_codes_talker_eos_not_run\""
            << ",\"proposed_drafts\":" << proposals << ",\"examined_drafts\":" << examined
            << ",\"accepted_drafts\":" << accepted << ",\"rejected_windows\":" << rejections
            << ",\"bonus_codes\":" << bonuses << ",\"candidate_single_calls\":" << single_calls
            << ",\"candidate_multi_calls\":" << multi_calls << ",\"reference_calls\":" << frames * kSlots
            << ",\"accepted_per_examined\":" << (examined ? static_cast<double>(accepted) / examined : 0.0)
            << ",\"accepted_per_proposed\":" << (proposals ? static_cast<double>(accepted) / proposals : 0.0)
            << ",\"timing_scope\":\"warm_CP_only_no_Talker_no_PCM_no_playback\",\"timings\":{";
    const char* names[] = {"sequential", "same_draw_match", "probabilistic"};
    for (int mode = 0; mode < 3; ++mode) {
        if (mode) summary << ',';
        auto ranked = times[mode].frame;
        std::sort(ranked.begin(), ranked.end());
        const auto p95 = (ranked.size() * 95 + 99) / 100 - 1;
        summary << '"' << names[mode] << "\":{\"frame_median_ms\":" << median(times[mode].frame)
                << ",\"frame_p95_ms\":" << ranked[p95]
                << ",\"first_frame_median_ms\":" << median(times[mode].first_frame)
                << ",\"corpus_sum_median_ms\":" << median(times[mode].corpus_sum);
        if (mode) summary << ",\"draft_median_ms\":" << median(times[mode].draft)
                          << ",\"verify_median_ms\":" << median(times[mode].verify);
        summary << '}';
    }
    summary << "}}";
    report << summary.str() << '\n';
    report.close();
    if (!report) throw std::runtime_error("Cannot write probability-trial report");
    std::cout << summary.str() << '\n';
    return 0;
}
