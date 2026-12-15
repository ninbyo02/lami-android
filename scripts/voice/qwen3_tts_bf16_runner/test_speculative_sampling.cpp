#include "speculative_sampling.h"

#include <functional>
#include <iostream>
#include <limits>
#include <map>
#include <string>

namespace sd = lami::tts::speculative;
using D = sd::Distribution<4>;

void require(bool condition, const char* message) {
    if (!condition) throw std::runtime_error(message);
}
template <class F>
void throws(F action) {
    bool rejected = false;
    try { action(); } catch (const std::exception&) { rejected = true; }
    require(rejected, "Invalid sampler input was accepted");
}

// Integrate the actual sampler's branches over exact CDF intervals. This checks
// support changes, unnormalised inputs, rejection correction, and zero overlap.
void exact_law(const D& p, const D& q) {
    std::array<double, 4> reconstructed{};
    double rejected = 0.0;
    double q_cdf = 0.0;
    for (size_t token = 0; token < 4; ++token) {
        const double qi = q.probability(token);
        if (!qi) continue;
        const double draw = q_cdf + qi * 0.5;
        require(q.sample(draw) == token, "Draft CDF interval mismatch");
        q_cdf += qi;
        const double ratio = std::min(1.0, p.probability(token) / qi);
        if (ratio > 0.0) {
            require(sd::accept_proposal(p, q, token, ratio * 0.5), "Valid proposal rejected");
            reconstructed[token] += qi * ratio;
        }
        if (ratio < 1.0) {
            require(!sd::accept_proposal(p, q, token, ratio + (1.0 - ratio) * 0.5),
                    "Invalid proposal accepted");
            rejected += qi * (1.0 - ratio);
        }
    }
    if (rejected > 0.0) {
        const auto residual = sd::residual_distribution(p, q);
        double cdf = 0.0;
        for (size_t token = 0; token < 4; ++token) {
            const double probability = residual.probability(token);
            if (!probability) continue;
            const auto selected = residual.sample(cdf + probability * 0.5);
            require(selected == token, "Residual CDF interval mismatch");
            reconstructed[selected] += rejected * probability;
            cdf += probability;
        }
    } else {
        throws([&] { sd::residual_distribution(p, q); });
    }
    for (size_t token = 0; token < 4; ++token) {
        require(std::abs(reconstructed[token] - p.probability(token)) < 1e-12,
                "Accepted plus corrected distribution differs from target");
    }
}

void filtered_and_edge_cases() {
    const std::array<float, 4> logits{2.0f, 1.0f, 0.0f, -1.0f};
    const auto p = sd::top_k_distribution(logits, 2, 0.9);
    require(p.weights[2] == 0.0 && p.weights[3] == 0.0, "Top-k filtering failed");
    require(std::abs(p.probability(0) / p.probability(1) - std::exp(1.0 / 0.9)) < 1e-12,
            "Temperature was not applied before verification");
    const auto tied = sd::top_k_distribution(std::array<float, 4>{-0.0f, 0.0f, 0.0f, -0.0f}, 2, 0.9);
    require(tied.weights[0] == 0.0 && tied.weights[3] == 0.0 &&
            tied.sample(0.0) == 1 && tied.sample(std::nextafter(1.0, 0.0)) == 2,
            "Signed zero or token ID tie-breaking differs");
    const auto underflow = sd::top_k_distribution(std::array<float, 4>{1000, 0, -1000, -2000}, 4, 0.9);
    require(underflow.sample(std::nextafter(1.0, 0.0)) == 0, "Underflow selected a zero-mass token");
    throws([&] { p.sample(1.0); });
    throws([&] { p.sample(-0.1); });
    throws([&] { p.sample(std::numeric_limits<double>::quiet_NaN()); });
    throws([&] { sd::accept_proposal(p, p, 2, 0.5); });
    throws([&] { sd::top_k_distribution(logits, 0, 0.9); });
    throws([&] { sd::top_k_distribution(logits, 5, 0.9); });
    throws([&] { sd::top_k_distribution(logits, 2, 0.0); });
    throws([&] { sd::top_k_distribution(logits, 2, std::numeric_limits<double>::infinity()); });
    auto nonfinite = logits;
    nonfinite[0] = -std::numeric_limits<float>::infinity();
    throws([&] { sd::top_k_distribution(nonfinite, 2, 0.9); });
    throws([] { D(std::array<double, 4>{0, 0, 0, 0}); });
    throws([] { D(std::array<double, 4>{1, -1, 0, 0}); });
    throws([] { D(std::array<double, 4>{1, 1, 0, 0}, std::array<size_t, 4>{0, 0, 2, 3}); });
}

void empirical_single_token_law() {
    const D p({1, 3, 5, 11}), q({11, 5, 3, 1});
    sd::Draws random(756392);
    constexpr size_t trials = 200000;
    std::array<size_t, 4> counts{};
    size_t accepted = 0;
    for (size_t i = 0; i < trials; ++i) {
        auto token = q.sample(random.next());
        if (sd::accept_proposal(p, q, token, random.next())) {
            ++accepted;
        } else {
            token = sd::residual_distribution(p, q).sample(random.next());
        }
        ++counts[token];
    }
    for (size_t token = 0; token < 4; ++token) {
        const double expected = p.probability(token);
        const double tolerance = 7.0 * std::sqrt(expected * (1.0 - expected) / trials) + 1e-5;
        require(std::abs(static_cast<double>(counts[token]) / trials - expected) < tolerance,
                "Empirical sampled distribution differs from target");
    }
    require(std::abs(static_cast<double>(accepted) / trials - sd::overlap(p, q)) < 0.01,
            "Acceptance rate differs from distribution overlap");
}

// A tiny conditional target with EOS verifies the probability protocol over
// complete trajectories, including first rejection, all-accepted bonus, and
// termination. The real CP is fixed length; it never owns Talker EOS.
using Toy = sd::Distribution<3>;
Toy target(const std::string& prefix) {
    if (prefix.empty()) return Toy({5, 3, 2});
    if (prefix.back() == '0') return Toy({2, 5, 3});
    return Toy({4, 2, 4});
}
void conditional_trajectories_with_eos() {
    std::map<std::string, double> expected;
    const auto enumerate = [&](auto&& self, const std::string& prefix, double weight) -> void {
        if (prefix.size() == 3 || (!prefix.empty() && prefix.back() == '2')) {
            expected[prefix] += weight;
            return;
        }
        const auto p = target(prefix);
        for (size_t token = 0; token < 3; ++token) {
            self(self, prefix + static_cast<char>('0' + token), weight * p.probability(token));
        }
    };
    enumerate(enumerate, "", 1.0);
    const Toy q({6, 3, 1});
    sd::Draws random(936240);
    std::map<std::string, size_t> counts;
    size_t bonuses = 0, rejections = 0, eos = 0;
    constexpr size_t trials = 200000;
    for (size_t i = 0; i < trials; ++i) {
        std::string output;
        while (output.size() < 3 && (output.empty() || output.back() != '2')) {
            const std::array<size_t, 2> guesses{q.sample(random.next()), q.sample(random.next())};
            bool rejected = false;
            for (size_t guess : guesses) {
                const auto p = target(output);
                size_t token = guess;
                if (!sd::accept_proposal(p, q, token, random.next())) {
                    token = sd::residual_distribution(p, q).sample(random.next());
                    rejected = true;
                    ++rejections;
                }
                output.push_back(static_cast<char>('0' + token));
                if (rejected || token == 2 || output.size() == 3) break;
            }
            if (!rejected && output.size() < 3 && output.back() != '2') {
                output.push_back(static_cast<char>('0' + target(output).sample(random.next())));
                ++bonuses;
            }
        }
        require(output.find('2') == std::string::npos || output.back() == '2', "Committed tokens after EOS");
        eos += output.back() == '2';
        ++counts[output];
    }
    require(bonuses > 0 && rejections > 0 && eos > 0, "Missing trajectory branch coverage");
    require(counts.size() == expected.size(), "Unexpected output trajectories");
    for (const auto& [sequence, probability] : expected) {
        const double tolerance = 7.0 * std::sqrt(probability * (1.0 - probability) / trials) + 1e-5;
        require(std::abs(static_cast<double>(counts[sequence]) / trials - probability) < tolerance,
                "Conditional trajectory distribution differs from target");
    }
}

int main() {
    try {
        exact_law(D({6, 3, 1, 0}), D({1, 3, 6, 0}));
        exact_law(D({3, 0, 0, 7}), D({0, 5, 5, 0}));
        exact_law(D({1, 2, 3, 4}), D({1, 2, 3, 4}));
        exact_law(D({0, 7, 0, 3}), D({0, 2, 0, 8}));
        filtered_and_edge_cases();
        empirical_single_token_law();
        conditional_trajectories_with_eos();
        std::cout << "probabilistic sampling: exact law, filtering, rejection, bonus/EOS, 400000 empirical trials passed\n";
        return 0;
    } catch (const std::exception& failure) {
        std::cerr << failure.what() << '\n';
        return 1;
    }
}
