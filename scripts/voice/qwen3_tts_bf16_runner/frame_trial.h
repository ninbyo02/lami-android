// Included by the standalone runner, inside its private namespace.
constexpr int kCodebooks = 15;
constexpr int kCodes = kHeadRows;
constexpr int kTop = 50;

class JavaFrameDraws {
public:
    double next() {
        const uint64_t high = bits(26);
        return ((high << 27) + bits(27)) * 0x1.0p-53;
    }

private:
    static constexpr uint64_t kMultiplier = 0x5deece66dULL;
    static constexpr uint64_t kMask = (1ULL << 48) - 1;
    uint64_t state = 42 ^ kMultiplier;

    uint64_t bits(int count) {
        state = (state * kMultiplier + 11) & kMask;
        return state >> (48 - count);
    }
};

std::vector<float> read_matrix(const std::string& path) {
    std::ifstream input(path, std::ios::binary | std::ios::ate);
    std::vector<float> matrix(kCodes * kWidth);
    const auto bytes = static_cast<std::streamsize>(matrix.size() * sizeof(float));
    if (input.tellg() != bytes) throw std::runtime_error("Invalid Code Predictor matrix: " + path);
    input.seekg(0);
    if (!input.read(reinterpret_cast<char*>(matrix.data()), bytes)) {
        throw std::runtime_error("Cannot read Code Predictor matrix: " + path);
    }
    return matrix;
}

struct FrameWeights {
    std::array<std::vector<float>, kCodebooks> heads, embeddings;

    explicit FrameWeights(const std::string& bundle) {
        for (int group = 0; group < kCodebooks; ++group) {
            const auto suffix = std::to_string(group) + ".f32";
            const auto matrix = read_matrix(bundle + "/cp.head." + suffix);
            auto& packed = heads[group];
            packed.resize(matrix.size());
            for (int row = 0; row < kCodes; row += kHeadTile) {
                for (int column = 0; column < kWidth; ++column) {
                    for (int lane = 0; lane < kHeadTile; ++lane) {
                        packed[row * kWidth + column * kHeadTile + lane] = matrix[(row + lane) * kWidth + column];
                    }
                }
            }
            embeddings[group] = read_matrix(bundle + "/cp.embedding." + suffix);
        }
    }
};

int sample_head(const std::array<float, kCodes>& logits, double draw) {
    std::array<int, kCodes> order{};
    for (int code = 0; code < kCodes; ++code) {
        if (!std::isfinite(logits[code])) throw std::runtime_error("Non-finite frame-trial logit");
        order[code] = code;
    }
    auto before = [&](int left, int right) {
        if (logits[left] != logits[right]) return logits[left] > logits[right];
        if (std::signbit(logits[left]) != std::signbit(logits[right])) return !std::signbit(logits[left]);
        return left < right;
    };
    std::partial_sort(order.begin(), order.begin() + kTop, order.end(), before);
    const auto scale = [&](int code) { return static_cast<double>(logits[code]) / 0.9; };
    const double peak = scale(order[0]);
    std::array<double, kTop> weights{};
    double total = 0;
    for (int i = 0; i < kTop; ++i) {
        weights[i] = std::exp(scale(order[i]) - peak);
        total += weights[i];
    }
    const double limit = draw * total;
    double cumulative = 0;
    for (int i = 0; i < kTop; ++i) {
        cumulative += weights[i];
        if (limit < cumulative) return order[i];
    }
    return order[kTop - 1];
}

struct FrameTrialResult {
    std::array<int, kCodebooks> codes{};
    std::array<float, kWidth> embeddings{};
    double ms{};
    double head_ms{};
};

const float* commit_frame_code(int group, const std::array<float, kCodes>& logits, int code,
                               const FrameWeights& weights, FrameTrialResult& result, std::ostream* token_trace) {
    if (group < 0 || group >= kCodebooks || code < 0 || code >= kCodes) {
        throw std::runtime_error("Invalid selected frame code");
    }
    result.codes[group] = code;
    const auto* embedding = weights.embeddings[group].data() + code * kWidth;
    for (int column = 0; column < kWidth; ++column) result.embeddings[column] += embedding[column];
    if (token_trace) {
        token_trace->write(reinterpret_cast<const char*>(logits.data()), logits.size() * sizeof(float));
        const int32_t token = code;
        token_trace->write(reinterpret_cast<const char*>(&token), sizeof(token));
    }
    return embedding;
}

const float* finish_frame_code(int group, const std::array<float, kCodes>& logits, double draw,
                               const FrameWeights& weights, FrameTrialResult& result, std::ostream* token_trace) {
    return commit_frame_code(group, logits, sample_head(logits, draw), weights, result, token_trace);
}

class VerifierWindow;
struct SpeculativeFrameResult;
struct ProbabilisticFrameResult;

class FrameTrial {
public:
    FrameTrial(const char* model, const FrameWeights& weights, ThreadPool& pool)
        : module_(model, Module::LoadMode::Mmap), weights_(weights), pool_(pool),
          keys_(kSlots * kRow), values_(kSlots * kRow),
          hidden_tensor_(make_tensor_ptr({1, 1, kWidth}, input_.data())),
          key_tensor_(make_tensor_ptr({kLayers, 1, kHeads, kSlots, kHeadWidth}, keys_.data())),
          value_tensor_(make_tensor_ptr({kLayers, 1, kHeads, kSlots, kHeadWidth}, values_.data())),
          mask_tensor_(make_tensor_ptr({1, 1, 1, kSlots}, mask_.data())),
          cos_tensor_(make_tensor_ptr({1, 1, kHeadWidth}, cosine_.data())),
          sin_tensor_(make_tensor_ptr({1, 1, kHeadWidth}, sine_.data())),
          slot_tensor_(make_tensor_ptr({1}, &slot_, ScalarType::Long)),
          inputs_{*hidden_tensor_, *key_tensor_, *value_tensor_, *cos_tensor_, *sin_tensor_, *mask_tensor_, *slot_tensor_} {
        if (module_.load_forward() != Error::Ok) throw std::runtime_error("Cannot load Code Predictor for frame trial");
    }

    FrameTrialResult run(const float* capture, JavaFrameDraws& draws, bool parallel,
                         std::ostream* token_trace = nullptr, std::vector<float>* states = nullptr) {
        const auto start = Clock::now();
        FrameTrialResult result;
        std::fill(keys_.begin(), keys_.end(), 0.0f);
        std::fill(values_.begin(), values_.end(), 0.0f);
        mask_.fill(-1.0e9f);
        draws.next();  // The Talker consumes one draw before the 15 residual codes.
        const auto* semantic_embedding = capture + kInputFloats;
        std::copy_n(semantic_embedding, kWidth, result.embeddings.data());
        forward(capture, capture, 0, states);
        const float* state = forward(semantic_embedding, capture, 1, states);
        for (int group = 0; group < kCodebooks; ++group) {
            const auto* embedding = finalize_code(group, state, draws.next(), parallel, result, token_trace);
            // Production uses the final hidden state but discards that step's cache updates.
            if (group < kCodebooks - 1) state = forward(embedding, capture, group + 2, states);
        }
        result.ms = std::chrono::duration<double, std::milli>(Clock::now() - start).count();
        return result;
    }

    SpeculativeFrameResult run_speculative(const float* capture, JavaFrameDraws& draws, VerifierWindow& window, bool initial_only,
                                           std::ostream* token_trace = nullptr, std::vector<float>* states = nullptr);

    ProbabilisticFrameResult run_probabilistic(const float* capture, lami::tts::speculative::Draws& draws,
                                               VerifierWindow& window, std::ostream* token_trace = nullptr,
                                               std::vector<float>* states = nullptr);
    FrameTrialResult replay_selected(const float* capture, const std::array<int, kCodebooks>& codes,
                                    std::ostream* token_trace, std::vector<float>* states);

private:
    void score_head(int group, const float* state, bool parallel) {
        score_packed_head(weights_.heads[group].data(), state, logits_.data(), parallel ? &pool_ : nullptr);
    }

    const float* finalize_code(int group, const float* state, double draw, bool parallel,
                               FrameTrialResult& result, std::ostream* token_trace) {
        const auto begin = Clock::now();
        score_head(group, state, parallel);
        result.head_ms += std::chrono::duration<double, std::milli>(Clock::now() - begin).count();
        return finish_frame_code(group, logits_, draw, weights_, result, token_trace);
    }

    const float* forward(const float* activation, const float* capture, int position, std::vector<float>* states) {
        const auto* rotary = capture + position * kInputFloats + kWidth;
        std::copy_n(activation, kWidth, input_.data());
        std::copy_n(rotary, kHeadWidth, cosine_.data());
        std::copy_n(rotary + kHeadWidth, kHeadWidth, sine_.data());
        slot_ = position;
        mask_[position] = 0;
        const auto output = [&] {
            const BodyTimer timer(active_body_profile ? &active_body_profile->forward : nullptr);
            return module_.forward(inputs_);
        }();
        if (!output.ok() || output->size() != 3 || (*output)[0].toTensor().numel() != kWidth) {
            throw std::runtime_error("Code Predictor frame forward failed");
        }
        const auto* hidden = (*output)[0].toTensor().const_data_ptr<float>();
        std::copy_n(hidden, kWidth, state_.data());
        if (states) states->insert(states->end(), state_.begin(), state_.end());
        for (int index = 1; index < 3; ++index) {
            const auto tensor = (*output)[index].toTensor();
            if (tensor.numel() != kRow) throw std::runtime_error("Invalid frame cache delta size");
            const float* delta = tensor.const_data_ptr<float>();
            if (states) states->insert(states->end(), delta, delta + kRow);
            if (position == kSlots - 1) continue;
            const BodyTimer timer(active_body_profile ? &active_body_profile->cache : nullptr);
            auto& cache = index == 1 ? keys_ : values_;
            for (int head = 0; head < kLayers * kHeads; ++head) {
                std::copy_n(delta + head * kHeadWidth, kHeadWidth, cache.data() + (head * kSlots + position) * kHeadWidth);
            }
        }
        return state_.data();
    }

    Module module_;
    const FrameWeights& weights_;
    ThreadPool& pool_;
    std::vector<float> keys_, values_;
    std::array<float, kWidth> input_{}, state_{};
    std::array<float, kHeadWidth> cosine_{}, sine_{};
    std::array<float, kSlots> mask_{};
    std::array<float, kCodes> logits_{};
    int64_t slot_{};
    et::extension::TensorPtr hidden_tensor_, key_tensor_, value_tensor_, mask_tensor_, cos_tensor_, sin_tensor_, slot_tensor_;
    std::vector<EValue> inputs_;
};

int run_frame_trial(const char* model, const char* bundle, const char* trace_path, const std::vector<float>& captures,
                    ThreadPool& pool) {
    const FrameWeights weights(bundle);
    FrameTrial trial(model, weights, pool);
    std::ofstream token_trace(trace_path, std::ios::binary);
    if (!token_trace) throw std::runtime_error("Cannot open frame-trial token trace");
    const size_t stride = kSlots * kInputFloats;
    JavaFrameDraws serial_draws, candidate_draws;
    size_t frames = 0;
    for (size_t offset = 0; offset < captures.size(); offset += stride) {
        std::vector<float> serial_states, candidate_states;
        std::ostringstream serial_trace, candidate_trace;
        const auto serial = trial.run(captures.data() + offset, serial_draws, false, &serial_trace, &serial_states);
        const auto candidate = trial.run(captures.data() + offset, candidate_draws, true, &candidate_trace, &candidate_states);
        if (serial.codes != candidate.codes || serial_states.size() != candidate_states.size() ||
            serial_trace.view() != candidate_trace.view() ||
            std::memcmp(serial.embeddings.data(), candidate.embeddings.data(), sizeof(serial.embeddings)) != 0 ||
            std::memcmp(serial_states.data(), candidate_states.data(), serial_states.size() * sizeof(float)) != 0) {
            throw std::runtime_error("Frame-trial parity failure on frame " + std::to_string(frames));
        }
        token_trace.write(serial_trace.view().data(), serial_trace.view().size());
        ++frames;
    }
    if (!token_trace) throw std::runtime_error("Cannot write frame-trial token trace");
    std::vector<double> frame_ms[2], head_ms[2];
    for (int repeat = 0; repeat < 4; ++repeat) {
        for (int mode : {repeat % 2, (repeat + 1) % 2}) {
            JavaFrameDraws draws;
            for (size_t offset = 0; offset < captures.size(); offset += stride) {
                const auto result = trial.run(captures.data() + offset, draws, mode == 1);
                frame_ms[mode].push_back(result.ms);
                head_ms[mode].push_back(result.head_ms);
            }
        }
    }
    std::cout << "{\"frames\":" << frames << ",\"tokens_compared\":" << frames * kCodebooks
              << ",\"logits_bit_exact\":true,\"hidden_kv_embedding_bit_exact\":true,\"threads\":" << pool.get_thread_count()
              << ",\"serial_frame_median_ms\":" << median(frame_ms[0])
              << ",\"parallel_frame_median_ms\":" << median(frame_ms[1])
              << ",\"serial_head_median_ms\":" << median(head_ms[0])
              << ",\"parallel_head_median_ms\":" << median(head_ms[1]) << "}\n";
    return 0;
}
