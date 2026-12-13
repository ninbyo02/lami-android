#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <vector>

namespace lami_smart_turn {

constexpr int kSampleRate = 16000;
constexpr int kSamples = 8 * kSampleRate;
constexpr int kFftSize = 400;
constexpr int kHop = 160;
constexpr int kMelBands = 80;
constexpr int kFrames = kSamples / kHop;
constexpr int kBins = kFftSize / 2 + 1;

// Whisper's 400-point spectrum can be computed as two 20-point transforms.
// Keeping the transform size exact preserves the frequency bins used at training.
class WhisperFeatures {
 public:
  WhisperFeatures() {
    constexpr double tau = 6.28318530717958647693;
    for (int n = 0; n < kFftSize; ++n) {
      hann_[n] = 0.5 - 0.5 * std::cos(tau * n / kFftSize);
    }
    for (int f = 0; f < kFactor; ++f) {
      for (int n = 0; n < kFactor; ++n) {
        cos20_[f][n] = std::cos(tau * f * n / kFactor);
        sin20_[f][n] = -std::sin(tau * f * n / kFactor);
      }
    }
    for (int f = 0; f < kBins; ++f) {
      for (int n = 0; n < kFactor; ++n) {
        cos400_[f][n] = std::cos(tau * f * n / kFftSize);
        sin400_[f][n] = -std::sin(tau * f * n / kFftSize);
      }
    }

    // Slaney mel scale and area-normalized triangular filters.
    const double step = std::log(6.4) / 27.0;
    const double maxMel = 15.0 + std::log(8.0) / step;
    std::array<double, kMelBands + 2> edges{};
    for (int i = 0; i < static_cast<int>(edges.size()); ++i) {
      const double mel = maxMel * i / (kMelBands + 1);
      edges[i] = mel < 15.0 ? 200.0 / 3.0 * mel : 1000.0 * std::exp(step * (mel - 15.0));
    }
    for (int band = 0; band < kMelBands; ++band) {
      const double left = edges[band], center = edges[band + 1], right = edges[band + 2];
      for (int f = 0; f < kBins; ++f) {
        const double hz = f * (kSampleRate / kFftSize);
        const double triangle = std::min((hz - left) / (center - left), (right - hz) / (right - center));
        if (triangle > 0) filters_[band].push_back({f, 2.0 * triangle / (right - left)});
      }
    }
  }

  std::vector<float> Compute(const int16_t* samples, int count) const {
    // Left-pad first, then normalize the full waveform like the reference analyzer.
    std::vector<float> waveform(kSamples);
    const int pad = kSamples - count;
    double sum = 0, sumSquares = 0;
    for (int i = 0; i < count; ++i) {
      const float value = samples[i] / 32768.f;
      waveform[pad + i] = value;
      sum += value;
      sumSquares += static_cast<double>(value) * value;
    }
    const float mean = static_cast<float>(sum / kSamples);
    const double average = sum / kSamples;
    const float deviation = std::sqrt(static_cast<float>(sumSquares / kSamples - average * average) + 1e-7f);
    for (float& value : waveform) value = (value - mean) / deviation;

    std::vector<float> features(kMelBands * kFrames);
    float peak = -10.0f;
    std::array<double, kBins> power{};
    for (int frame = 0; frame < kFrames; ++frame) {
      const int start = frame * kHop - kFftSize / 2;
      // Frames entirely within leading padding have the same normalized samples.
      if (frame == 0 || start + kFftSize > pad) {
        Spectrum(waveform, start, power);
      }
      for (int band = 0; band < kMelBands; ++band) {
        double energy = 0;
        for (const auto& filter : filters_[band]) energy += power[filter.bin] * filter.weight;
        const float value = std::log10(std::max(1e-10, energy));
        features[band * kFrames + frame] = value;
        peak = std::max(peak, value);
      }
    }
    for (float& value : features) value = (std::max(value, peak - 8.0f) + 4.0f) / 4.0f;
    return features;
  }

 private:
  static constexpr int kFactor = 20;
  struct FilterBin {
    int bin;
    double weight;
  };

  std::array<double, kFftSize> hann_{};
  double cos20_[kFactor][kFactor]{}, sin20_[kFactor][kFactor]{};
  double cos400_[kBins][kFactor]{}, sin400_[kBins][kFactor]{};
  std::array<std::vector<FilterBin>, kMelBands> filters_;

  void Spectrum(const std::vector<float>& waveform, int start, std::array<double, kBins>& power) const {
    double real[kFactor][kFactor]{}, imag[kFactor][kFactor]{};
    for (int column = 0; column < kFactor; ++column) {
      double windowed[kFactor];
      for (int row = 0; row < kFactor; ++row) {
        const int sample = row * kFactor + column;
        int position = start + sample;
        if (position < 0) position = -position;
        if (position >= kSamples) position = 2 * (kSamples - 1) - position;
        windowed[row] = waveform[position] * hann_[sample];
      }
      for (int f = 0; f <= kFactor / 2; ++f) {
        double re = 0, im = 0;
        for (int n = 0; n < kFactor; ++n) {
          re += windowed[n] * cos20_[f][n];
          im += windowed[n] * sin20_[f][n];
        }
        real[f][column] = re;
        imag[f][column] = im;
        if (f > 0 && f < kFactor / 2) {
          real[kFactor - f][column] = re;
          imag[kFactor - f][column] = -im;
        }
      }
    }
    for (int f = 0; f < kBins; ++f) {
      double re = 0, im = 0;
      for (int column = 0; column < kFactor; ++column) {
        const double a = real[f % kFactor][column], b = imag[f % kFactor][column];
        re += a * cos400_[f][column] - b * sin400_[f][column];
        im += a * sin400_[f][column] + b * cos400_[f][column];
      }
      power[f] = re * re + im * im;
    }
  }
};

}  // namespace lami_smart_turn
