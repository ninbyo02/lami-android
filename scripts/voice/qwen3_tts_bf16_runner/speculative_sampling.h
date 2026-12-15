#pragma once

// Standalone research helper. Production JNI and the host C API do not include it.
// The target and drafter must each apply their sampling filters before verification.
#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <random>
#include <stdexcept>

namespace lami::tts::speculative {

inline void check_draw(double draw) {
    if (!std::isfinite(draw) || draw < 0.0 || draw >= 1.0) {
        throw std::invalid_argument("A sampling draw must be finite and in [0, 1)");
    }
}

template <size_t N>
struct Distribution {
    std::array<double, N> weights{};
    std::array<size_t, N> order{};
    double total{};

    explicit Distribution(const std::array<double, N>& values) : weights(values) {
        for (size_t token = 0; token < N; ++token) order[token] = token;
        initialize();
    }

    Distribution(const std::array<double, N>& values, const std::array<size_t, N>& sampling_order)
        : weights(values), order(sampling_order) { initialize(); }

private:
    void initialize() {
        std::array<bool, N> seen{};
        for (size_t token : order) {
            if (token >= N || seen[token]) throw std::invalid_argument("Invalid categorical order");
            seen[token] = true;
            const double value = weights[token];
            if (!std::isfinite(value) || value < 0.0) {
                throw std::invalid_argument("Invalid categorical weight");
            }
            total += value;
        }
        if (!std::isfinite(total) || total <= 0.0) {
            throw std::invalid_argument("A categorical distribution needs positive finite mass");
        }
    }

public:
    double probability(size_t token) const {
        if (token >= N) throw std::out_of_range("Categorical token is outside the vocabulary");
        return weights[token] / total;
    }

    size_t sample(double draw) const {
        check_draw(draw);
        const double limit = draw * total;
        double cumulative = 0.0;
        size_t last_positive = 0;
        for (size_t token : order) {
            if (weights[token] == 0.0) continue;
            last_positive = token;
            cumulative += weights[token];
            if (limit < cumulative) return token;
        }
        // Rounding at the CDF boundary must never select a zero-probability token.
        return last_positive;
    }
};

template <size_t N>
Distribution<N> top_k_distribution(const std::array<float, N>& logits, size_t top_k, double temperature) {
    if (top_k == 0 || top_k > N || !std::isfinite(temperature) || temperature <= 0.0) {
        throw std::invalid_argument("Invalid top-k or temperature");
    }
    std::array<size_t, N> order{};
    for (size_t token = 0; token < N; ++token) {
        if (!std::isfinite(logits[token])) throw std::invalid_argument("Non-finite sampling logit");
        order[token] = token;
    }
    const auto before = [&](size_t left, size_t right) {
        if (logits[left] != logits[right]) return logits[left] > logits[right];
        if (std::signbit(logits[left]) != std::signbit(logits[right])) return !std::signbit(logits[left]);
        return left < right;
    };
    std::partial_sort(order.begin(), order.begin() + top_k, order.end(), before);
    const double peak = static_cast<double>(logits[order[0]]) / temperature;
    std::array<double, N> weights{};
    for (size_t i = 0; i < top_k; ++i) {
        weights[order[i]] = std::exp(static_cast<double>(logits[order[i]]) / temperature - peak);
    }
    // Preserve the existing target sampler's sorted accumulation and CDF order.
    return Distribution<N>(weights, order);
}

template <size_t N>
bool accept_proposal(const Distribution<N>& target, const Distribution<N>& draft,
                     size_t token, double independent_draw) {
    check_draw(independent_draw);
    const double q = draft.probability(token);
    if (q <= 0.0) throw std::invalid_argument("A proposed token must have positive draft probability");
    const double p = target.probability(token);
    return independent_draw < std::min(1.0, p / q);
}

template <size_t N>
Distribution<N> residual_distribution(const Distribution<N>& target, const Distribution<N>& draft) {
    std::array<double, N> residual{};
    for (size_t token = 0; token < N; ++token) {
        residual[token] = std::max(0.0, target.probability(token) - draft.probability(token));
    }
    // A zero residual means rejection was impossible; do not silently fall back to p.
    return Distribution<N>(residual);
}

template <size_t N>
double overlap(const Distribution<N>& target, const Distribution<N>& draft) {
    double mass = 0.0;
    for (size_t token = 0; token < N; ++token) {
        mass += std::min(target.probability(token), draft.probability(token));
    }
    return mass;
}

class Draws {
public:
    explicit Draws(uint64_t seed = 42) : engine_(seed) {}
    double next() { return static_cast<double>(engine_() >> 11) * 0x1.0p-53; }
private:
    std::mt19937_64 engine_;
};

}  // namespace lami::tts::speculative
