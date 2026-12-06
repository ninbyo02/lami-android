namespace dual {

constexpr size_t kLanes = independent_pair::kLanes;
using LaneCaptures = independent_pair::RowInputs;
using LaneDraws = std::array<JavaFrameDraws, kLanes>;

struct FramePair {
    std::array<FrameTrialResult, kLanes> lanes;
    double elapsed_ms = 0;
};

class BatchTrial {
public:
    BatchTrial(const char* model, const FrameWeights& weights, ThreadPool& pool)
        : predictor_(model), weights_(weights), pool_(pool) {}

    FramePair run(const LaneCaptures& captures, LaneDraws& draws,
                  const std::array<std::ostream*, kLanes>& traces = {},
                  const std::array<std::vector<float>*, kLanes>& states = {}) {
        const auto started = Clock::now();
        FramePair result;
        predictor_.reset();
        forward(captures, captures, 0, states);

        LaneCaptures embeddings;
        for (size_t row = 0; row < kLanes; ++row) {
            draws[row].next();  // Production consumes one Talker draw per frame and per lane.
            embeddings[row] = captures[row] + kInputFloats;
            std::copy_n(embeddings[row], kWidth, result.lanes[row].embeddings.data());
        }
        const auto* state = forward(embeddings, captures, 1, states);
        for (int group = 0; group < kCodebooks; ++group) {
            for (size_t row = 0; row < kLanes; ++row) {
                const auto head_started = Clock::now();
                score_packed_head(weights_.heads[group].data(), state + row * kWidth, logits_.data(), &pool_);
                auto& lane = result.lanes[row];
                lane.head_ms += std::chrono::duration<double, std::milli>(Clock::now() - head_started).count();
                embeddings[row] = finish_frame_code(group, logits_, draws[row].next(), weights_, lane, traces[row]);
            }
            if (group < kCodebooks - 1) state = forward(embeddings, captures, group + 2, states);
        }
        result.elapsed_ms = std::chrono::duration<double, std::milli>(Clock::now() - started).count();
        return result;
    }

private:
    const float* forward(const LaneCaptures& activations, const LaneCaptures& captures, int position,
                         const std::array<std::vector<float>*, kLanes>& states) {
        LaneCaptures cosine, sine;
        for (size_t row = 0; row < kLanes; ++row) {
            cosine[row] = captures[row] + position * kInputFloats + kWidth;
            sine[row] = cosine[row] + kHeadWidth;
        }
        predictor_.prepare(activations, cosine, sine, position);
        const auto step = [&] {
            const BodyTimer timer(active_body_profile ? &active_body_profile->forward : nullptr);
            return predictor_.forward();
        }();
        for (size_t row = 0; row < kLanes; ++row) {
            if (!states[row]) continue;
            const auto* hidden = step.hidden_row(row);
            states[row]->insert(states[row]->end(), hidden, hidden + kWidth);
            for (const auto* delta : {step.keys, step.values}) {
                for (int layer = 0; layer < kLayers; ++layer) {
                    const auto* lane = delta + independent_pair::StepOutput::head_offset(layer, row, 0);
                    states[row]->insert(states[row]->end(), lane, lane + kHeads * kHeadWidth);
                }
            }
        }
        if (position < kSlots - 1) {
            const BodyTimer timer(active_body_profile ? &active_body_profile->cache : nullptr);
            predictor_.commit(step, position);
        }
        return step.hidden;
    }

    independent_pair::Predictor predictor_;
    const FrameWeights& weights_;
    ThreadPool& pool_;
    std::array<float, kCodes> logits_{};
};

}  // namespace dual

int run_dual_frame_trial(const char* serial_model, const char* batch_model, const char* bundle,
                         const std::array<const char*, dual::kLanes>& token_paths,
                         const std::vector<float>& captures_a, const std::vector<float>& captures_b, ThreadPool& pool) {
    constexpr size_t stride = kSlots * kInputFloats;
    constexpr size_t state_floats = kSlots * (kWidth + 2 * kRow);
    const std::array<size_t, 2> capture_frames{captures_a.size() / stride, captures_b.size() / stride};
    const auto pairs = std::min(capture_frames[0], capture_frames[1]);
    const auto pair_at = [&](size_t index) -> dual::LaneCaptures {
        return {captures_a.data() + index * stride, captures_b.data() + index * stride};
    };
    size_t distinct_pairs = 0;
    for (size_t index = 0; index < pairs; ++index) {
        const auto pair = pair_at(index);
        distinct_pairs += std::memcmp(pair[0], pair[1], 2 * kInputFloats * sizeof(float)) != 0;
    }
    if (!distinct_pairs || std::string(token_paths[0]) == token_paths[1]) {
        throw std::runtime_error("Use distinct capture inputs and token trace paths for the two lanes");
    }

    const FrameWeights weights(bundle);
    FrameTrial serial(serial_model, weights, pool);
    dual::BatchTrial batch(batch_model, weights, pool);
    std::array<std::ofstream, dual::kLanes> output{
        std::ofstream(token_paths[0], std::ios::binary), std::ofstream(token_paths[1], std::ios::binary)};
    dual::LaneDraws serial_oracle, batch_oracle;
    FrameBodyProfile serial_profile, batch_profile;
    for (size_t index = 0; index < pairs; ++index) {
        const auto pair = pair_at(index);
        std::array<std::ostringstream, dual::kLanes> serial_trace, batch_trace;
        std::array<std::vector<float>, dual::kLanes> serial_states, batch_states;
        const auto reference = [&] {
            const BodyProfileScope profile(serial_profile);
            return std::array{serial.run(pair[0], serial_oracle[0], true, &serial_trace[0], &serial_states[0]),
                              serial.run(pair[1], serial_oracle[1], true, &serial_trace[1], &serial_states[1])};
        }();
        const auto candidate = [&] {
            const BodyProfileScope profile(batch_profile);
            return batch.run(pair, batch_oracle, {&batch_trace[0], &batch_trace[1]}, {&batch_states[0], &batch_states[1]});
        }();
        for (size_t lane = 0; lane < dual::kLanes; ++lane) {
            if (serial_trace[lane].view() != batch_trace[lane].view() || serial_states[lane].size() != state_floats ||
                batch_states[lane].size() != state_floats ||
                std::memcmp(serial_states[lane].data(), batch_states[lane].data(), state_floats * sizeof(float)) != 0 ||
                std::memcmp(reference[lane].embeddings.data(), candidate.lanes[lane].embeddings.data(),
                            sizeof(reference[lane].embeddings)) != 0) {
                throw std::runtime_error("Independent Code Predictor parity failed at pair " + std::to_string(index) +
                                         ", lane " + std::to_string(lane));
            }
            output[lane].write(batch_trace[lane].view().data(), batch_trace[lane].view().size());
            if (!output[lane]) throw std::runtime_error("Cannot write independent Code Predictor token trace");
        }
    }

    BodyTrialTimes times[2];
    std::vector<double> serial_first_ms;
    for (size_t repeat = 0; repeat < 4; ++repeat) {
        dual::LaneDraws draws[2];
        for (size_t index = 0; index < pairs; ++index) {
            const auto pair = pair_at(index);
            const auto first = (index + repeat) % 2;
            for (auto mode : {first, 1 - first}) {
                FrameBodyProfile profile;
                const BodyProfileScope scope(profile);
                FrameTrialResult merged;
                if (mode == 0) {
                    const auto started = Clock::now();
                    const auto result_a = serial.run(pair[0], draws[0][0], true);
                    serial_first_ms.push_back(std::chrono::duration<double, std::milli>(Clock::now() - started).count());
                    const auto result_b = serial.run(pair[1], draws[0][1], true);
                    merged.ms = std::chrono::duration<double, std::milli>(Clock::now() - started).count();
                    merged.head_ms = result_a.head_ms + result_b.head_ms;
                } else {
                    const auto result = batch.run(pair, draws[1]);
                    merged.ms = result.elapsed_ms;
                    merged.head_ms = result.lanes[0].head_ms + result.lanes[1].head_ms;
                }
                times[mode].add(merged, profile);
            }
        }
    }
    std::cout << "{\"pairs\":" << pairs << ",\"capture_frames_a\":" << capture_frames[0]
              << ",\"capture_frames_b\":" << capture_frames[1] << ",\"distinct_pair_inputs\":" << distinct_pairs
              << ",\"threads\":" << pool.get_thread_count() << ",\"tokens_compared\":" << dual::kLanes * pairs * kCodebooks
              << ",\"logits_and_state_bit_exact\":true,\"serial_projection_calls_per_pair\":" << serial_profile.projection_calls / pairs
              << ",\"batch_projection_calls_per_pair\":" << batch_profile.projection_calls / pairs
              << ",\"serial_weight_bytes_per_pair\":" << serial_profile.weight_bytes / pairs
              << ",\"batch_weight_bytes_per_pair\":" << batch_profile.weight_bytes / pairs
              << ",\"serial_first_median_ms\":" << median(serial_first_ms)
              << ",\"batch_first_median_ms\":" << median(times[1].total)
              << ",\"serial_frames_per_sec\":" << 2000.0 / median(times[0].total)
              << ",\"batch_frames_per_sec\":" << 2000.0 / median(times[1].total)
              << ",\"serial_pair\":";
    times[0].describe(std::cout);
    std::cout << ",\"batch_pair\":";
    times[1].describe(std::cout);
    std::cout << "}\n";
    return 0;
}
