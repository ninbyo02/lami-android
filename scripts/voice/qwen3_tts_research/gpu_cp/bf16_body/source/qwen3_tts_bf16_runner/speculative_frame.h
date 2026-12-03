// Included only by the standalone runner, after the single-position oracle.
class VerifierWindow {
public:
    VerifierWindow(const char* path, int width)
        : width_(width), module_(path, Module::LoadMode::Mmap),
          hidden_(make_tensor_ptr({1, width, kWidth}, activations_.data())),
          cos_(make_tensor_ptr({1, width, kHeadWidth}, cosine_.data())),
          sin_(make_tensor_ptr({1, width, kHeadWidth}, sine_.data())),
          mask_(make_tensor_ptr({1, 1, width, kSlots}, masks_.data())),
          slots_(make_tensor_ptr({width}, positions_.data(), ScalarType::Long)),
          inputs_{*hidden_, EValue(), EValue(), *cos_, *sin_, *mask_, *slots_} {
        if (module_.load_forward() != Error::Ok) throw std::runtime_error("Cannot load Code Predictor verifier");
    }

    int width() const { return width_; }

    void forward(const std::array<const float*, 4>& inputs, const float* capture, int first_position,
                 const EValue& keys, const EValue& values) {
        for (int row = 0; row < width_; ++row) {
            const auto position = first_position + row;
            const auto* rotary = capture + position * kInputFloats + kWidth;
            positions_[row] = position;
            std::copy_n(inputs[row], kWidth, activations_.data() + row * kWidth);
            std::copy_n(rotary, kHeadWidth, cosine_.data() + row * kHeadWidth);
            std::copy_n(rotary + kHeadWidth, kHeadWidth, sine_.data() + row * kHeadWidth);
            auto* mask_row = masks_.data() + row * kSlots;
            std::fill_n(mask_row, position + 1, 0.0f);
            std::fill(mask_row + position + 1, mask_row + kSlots, -1.0e9f);
        }
        inputs_[1] = keys;
        inputs_[2] = values;
        const auto output = module_.forward(inputs_);
        if (!output.ok() || output->size() != 3 || (*output)[0].toTensor().numel() != width_ * kWidth ||
            (*output)[1].toTensor().numel() != width_ * kRow || (*output)[2].toTensor().numel() != width_ * kRow) {
            throw std::runtime_error("Code Predictor verifier forward failed");
        }
        outputs_ = *output;
    }

    const float* state(int row) const {
        return outputs_[0].toTensor().const_data_ptr<float>() + row * kWidth;
    }

    void commit(int row, int position, std::vector<float>& keys, std::vector<float>& values,
                std::vector<float>* states) const {
        if (states) states->insert(states->end(), state(row), state(row) + kWidth);
        for (int index = 1; index < 3; ++index) {
            const auto* deltas = outputs_[index].toTensor().const_data_ptr<float>();
            auto& cache = index == 1 ? keys : values;
            for (int head = 0; head < kLayers * kHeads; ++head) {
                const auto* delta = deltas + (head * width_ + row) * kHeadWidth;
                if (states) states->insert(states->end(), delta, delta + kHeadWidth);
                if (position < kSlots - 1) {
                    std::copy_n(delta, kHeadWidth, cache.data() + (head * kSlots + position) * kHeadWidth);
                }
            }
        }
    }

private:
    int width_;
    Module module_;
    std::array<float, 4 * kWidth> activations_{};
    std::array<float, 4 * kHeadWidth> cosine_{}, sine_{};
    std::array<float, 4 * kSlots> masks_{};
    std::array<int64_t, 4> positions_{};
    et::extension::TensorPtr hidden_, cos_, sin_, mask_, slots_;
    std::vector<EValue> inputs_, outputs_;
};

struct SpeculativeFrameResult {
    FrameTrialResult frame;
    int single_calls = 0;
    int multi_calls = 0;
    int accepted_drafts = 0;
    int rejected_windows = 0;
    double draft_ms = 0;
    double verify_ms = 0;
};

SpeculativeFrameResult FrameTrial::run_speculative(const float* capture, JavaFrameDraws& draws,
                                                   VerifierWindow& window, bool initial_only, std::ostream* token_trace,
                                                   std::vector<float>* states) {
    const auto start = Clock::now();
    SpeculativeFrameResult result;
    std::fill(keys_.begin(), keys_.end(), 0.0f);
    std::fill(values_.begin(), values_.end(), 0.0f);
    mask_.fill(-1.0e9f);
    draws.next();  // The Talker draw comes first; drafts never consume extra draws.
    std::array<double, kCodebooks> target_draws;
    for (auto& draw : target_draws) draw = draws.next();
    const auto* semantic_embedding = capture + kInputFloats;
    std::copy_n(semantic_embedding, kWidth, result.frame.embeddings.data());
    const float* state;
    if (initial_only) {
        const auto verify_started = Clock::now();
        window.forward({capture, semantic_embedding}, capture, 0, *key_tensor_, *value_tensor_);
        result.verify_ms = std::chrono::duration<double, std::milli>(Clock::now() - verify_started).count();
        for (int row = 0; row < 2; ++row) {
            window.commit(row, row, keys_, values_, states);
            mask_[row] = 0.0f;
        }
        state = window.state(1);
        result.multi_calls = 1;
    } else {
        forward(capture, capture, 0, states);
        state = forward(semantic_embedding, capture, 1, states);
        result.single_calls = 2;
    }

    int group = 0;
    const auto* embedding = finalize_code(group, state, target_draws[group], true, result.frame, token_trace);
    while (group < kCodebooks - 1) {
        const int position = group + 2;
        const int width = window.width();
        if (initial_only || kCodebooks - 1 - group < width) {
            state = forward(embedding, capture, position, states);
            ++result.single_calls;
            ++group;
            embedding = finalize_code(group, state, target_draws[group], true, result.frame, token_trace);
            continue;
        }

        const auto draft_started = Clock::now();
        std::array<int, 4> guesses{};
        std::array<const float*, 4> inputs{embedding};
        for (int row = 1; row < width; ++row) {
            const int draft_group = group + row;
            score_head(draft_group, state, true);
            guesses[row] = sample_head(logits_, target_draws[draft_group]);
            inputs[row] = weights_.embeddings[draft_group].data() + guesses[row] * kWidth;
        }
        result.draft_ms += std::chrono::duration<double, std::milli>(Clock::now() - draft_started).count();
        const auto verify_started = Clock::now();
        window.forward(inputs, capture, position, *key_tensor_, *value_tensor_);
        result.verify_ms += std::chrono::duration<double, std::milli>(Clock::now() - verify_started).count();
        ++result.multi_calls;

        for (int row = 0; row < width; ++row) {
            // Only this row has a verified input. A rejected guess never writes its slot.
            window.commit(row, position + row, keys_, values_, states);
            mask_[position + row] = 0.0f;
            state = window.state(row);
            ++group;
            embedding = finalize_code(group, state, target_draws[group], true, result.frame, token_trace);
            if (row + 1 == width) break;
            if (result.frame.codes[group] != guesses[row + 1]) {
                ++result.rejected_windows;
                break;
            }
            ++result.accepted_drafts;
        }
    }
    result.frame.ms = std::chrono::duration<double, std::milli>(Clock::now() - start).count();
    return result;
}

int run_speculative_frame_trial(const char* model, const char* verifier, int width, const char* bundle,
                                const char* trace_path, const std::vector<float>& captures, ThreadPool& pool,
                                bool initial_only) {
    if (width < 2 || width > 4) throw std::runtime_error("Expected verifier width 2–4");
    if (initial_only && width != 2) throw std::runtime_error("Initial batch requires verifier width 2");
    const FrameWeights weights(bundle);
    FrameTrial trial(model, weights, pool);
    VerifierWindow window(verifier, width);
    std::ofstream trace(trace_path, std::ios::binary);
    if (!trace) throw std::runtime_error("Cannot open speculative token trace");

    constexpr size_t stride = kSlots * kInputFloats;
    constexpr size_t state_step = kWidth + 2 * kRow;
    const size_t frame_count = captures.size() / stride;
    JavaFrameDraws reference_draws, candidate_draws;
    size_t equal_codes = 0, equal_hidden = 0, equal_keys = 0, equal_values = 0, equal_embeddings = 0;
    size_t single_calls = 0, multi_calls = 0, accepted_drafts = 0, rejected_windows = 0;
    std::array<float, 3> max_abs{};
    for (size_t offset = 0; offset < captures.size(); offset += stride) {
        std::vector<float> reference_states, candidate_states;
        const auto reference = trial.run(captures.data() + offset, reference_draws, true, nullptr, &reference_states);
        const auto candidate = trial.run_speculative(captures.data() + offset, candidate_draws, window, initial_only,
                                                     &trace, &candidate_states);
        if (reference_states.size() != kSlots * state_step || candidate_states.size() != reference_states.size()) {
            throw std::runtime_error("Speculative cache validation has missing steps");
        }
        for (int code = 0; code < kCodebooks; ++code) equal_codes += reference.codes[code] == candidate.frame.codes[code];
        equal_embeddings += std::memcmp(reference.embeddings.data(), candidate.frame.embeddings.data(),
                                        sizeof(reference.embeddings)) == 0;
        for (size_t step = 0; step < reference_states.size(); step += state_step) {
            const auto* reference_row = reference_states.data() + step;
            const auto* candidate_row = candidate_states.data() + step;
            std::array<size_t*, 3> equal_counts{&equal_hidden, &equal_keys, &equal_values};
            size_t offset = 0;
            for (size_t index = 0; index < equal_counts.size(); ++index) {
                const size_t count = index == 0 ? kWidth : kRow;
                if (std::memcmp(reference_row + offset, candidate_row + offset, count * sizeof(float)) == 0) {
                    ++*equal_counts[index];
                } else {
                    for (size_t i = offset; i < offset + count; ++i) {
                        max_abs[index] = std::max(max_abs[index], std::abs(reference_row[i] - candidate_row[i]));
                    }
                }
                offset += count;
            }
        }
        const int extra_known_rows = initial_only ? 1 : 0;
        if (candidate.single_calls + candidate.multi_calls + candidate.accepted_drafts + extra_known_rows != kSlots) {
            throw std::runtime_error("Speculative cache commit accounting mismatch");
        }
        single_calls += candidate.single_calls;
        multi_calls += candidate.multi_calls;
        accepted_drafts += candidate.accepted_drafts;
        rejected_windows += candidate.rejected_windows;
    }
    if (!trace) throw std::runtime_error("Cannot write speculative token trace");

    std::vector<double> reference_ms, candidate_ms, draft_ms, verify_ms;
    for (int repeat = 0; repeat < 4; ++repeat) {
        for (int mode : {repeat % 2, (repeat + 1) % 2}) {
            JavaFrameDraws draws;
            for (size_t offset = 0; offset < captures.size(); offset += stride) {
                if (mode == 0) {
                    reference_ms.push_back(trial.run(captures.data() + offset, draws, true).ms);
                } else {
                    const auto result = trial.run_speculative(captures.data() + offset, draws, window, initial_only);
                    candidate_ms.push_back(result.frame.ms);
                    draft_ms.push_back(result.draft_ms);
                    verify_ms.push_back(result.verify_ms);
                }
            }
        }
    }
    std::sort(reference_ms.begin(), reference_ms.end());
    std::sort(candidate_ms.begin(), candidate_ms.end());
    const size_t p95_index = (reference_ms.size() * 95 + 99) / 100 - 1;
    const bool codes_match = equal_codes == frame_count * kCodebooks;
    std::cout << "{\"width\":" << width << ",\"initial_batch_only\":" << (initial_only ? "true" : "false")
              << ",\"frames\":" << frame_count
              << ",\"threads\":" << pool.get_thread_count() << ",\"tokens_compared\":" << frame_count * kCodebooks
              << ",\"equal_codes\":" << equal_codes << ",\"equal_embedding_frames\":" << equal_embeddings
              << ",\"state_rows\":" << frame_count * kSlots << ",\"equal_hidden_rows\":" << equal_hidden
              << ",\"equal_k_rows\":" << equal_keys << ",\"equal_v_rows\":" << equal_values
              << ",\"max_abs_hidden\":" << max_abs[0] << ",\"max_abs_k\":" << max_abs[1] << ",\"max_abs_v\":" << max_abs[2]
              << ",\"reference_calls\":" << frame_count * kSlots << ",\"candidate_single_calls\":" << single_calls
              << ",\"candidate_multi_calls\":" << multi_calls << ",\"accepted_drafts\":" << accepted_drafts
              << ",\"rejected_windows\":" << rejected_windows
              << ",\"reference_median_ms\":" << median(reference_ms)
              << ",\"candidate_median_ms\":" << median(candidate_ms)
              << ",\"reference_p95_ms\":" << reference_ms[p95_index] << ",\"candidate_p95_ms\":" << candidate_ms[p95_index]
              << ",\"median_draft_ms\":" << median(draft_ms) << ",\"median_verify_ms\":" << median(verify_ms) << "}\n";
    return codes_match && equal_embeddings == frame_count ? 0 : 3;
}
