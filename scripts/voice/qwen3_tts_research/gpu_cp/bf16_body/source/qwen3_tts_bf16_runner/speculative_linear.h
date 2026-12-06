// Included only by the standalone runner. Retain each output's existing FP32
// FMA sequence while reusing the expanded BF16 weights across query rows.
template <size_t Rows>
void score_verifier_tiles(const float* activation, const uint16_t* weights, float* output,
                          size_t input_channels, size_t output_channels, size_t begin, size_t end) {
    constexpr size_t tile_size = kernel::kOutputTile;
    for (size_t tile = begin; tile < end; ++tile) {
        const auto* packed = weights + tile * input_channels * tile_size;
#if defined(__aarch64__)
        float32x4_t sums[Rows][4];
        for (auto& row : sums) for (auto& lane : row) lane = vdupq_n_f32(0.0f);
        for (size_t column = 0; column < input_channels; ++column) {
            const uint16x8_t low = vld1q_u16(packed);
            const uint16x8_t high = vld1q_u16(packed + 8);
            const float32x4_t lanes[] = {
                vreinterpretq_f32_u32(vshll_n_u16(vget_low_u16(low), 16)),
                vreinterpretq_f32_u32(vshll_high_n_u16(low, 16)),
                vreinterpretq_f32_u32(vshll_n_u16(vget_low_u16(high), 16)),
                vreinterpretq_f32_u32(vshll_high_n_u16(high, 16)),
            };
            for (size_t row = 0; row < Rows; ++row) {
                const float value = activation[row * input_channels + column];
                for (size_t lane = 0; lane < 4; ++lane) {
                    sums[row][lane] = vfmaq_n_f32(sums[row][lane], lanes[lane], value);
                }
            }
            packed += tile_size;
        }
        for (size_t row = 0; row < Rows; ++row) {
            for (size_t lane = 0; lane < 4; ++lane) {
                vst1q_f32(output + row * output_channels + tile * tile_size + lane * 4, sums[row][lane]);
            }
        }
#elif defined(__AVX2__) && defined(__FMA__)
        __m256 sums[Rows][2];
        for (auto& row : sums) for (auto& lane : row) lane = _mm256_setzero_ps();
        for (size_t column = 0; column < input_channels; ++column) {
            const __m128i low = _mm_loadu_si128(reinterpret_cast<const __m128i*>(packed));
            const __m128i high = _mm_loadu_si128(reinterpret_cast<const __m128i*>(packed + 8));
            const __m256 weights_low = _mm256_castsi256_ps(_mm256_slli_epi32(_mm256_cvtepu16_epi32(low), 16));
            const __m256 weights_high = _mm256_castsi256_ps(_mm256_slli_epi32(_mm256_cvtepu16_epi32(high), 16));
            for (size_t row = 0; row < Rows; ++row) {
                const __m256 value = _mm256_broadcast_ss(activation + row * input_channels + column);
                sums[row][0] = _mm256_fmadd_ps(weights_low, value, sums[row][0]);
                sums[row][1] = _mm256_fmadd_ps(weights_high, value, sums[row][1]);
            }
            packed += tile_size;
        }
        for (size_t row = 0; row < Rows; ++row) {
            _mm256_storeu_ps(output + row * output_channels + tile * tile_size, sums[row][0]);
            _mm256_storeu_ps(output + row * output_channels + tile * tile_size + 8, sums[row][1]);
        }
#else
        std::array<std::array<float, tile_size>, Rows> sums{};
        for (size_t column = 0; column < input_channels; ++column) {
            for (size_t lane = 0; lane < tile_size; ++lane) {
                const float weight = kernel::expand(packed[lane]);
                for (size_t row = 0; row < Rows; ++row) {
                    sums[row][lane] = std::fma(weight, activation[row * input_channels + column], sums[row][lane]);
                }
            }
            packed += tile_size;
        }
        for (size_t row = 0; row < Rows; ++row) {
            std::copy(sums[row].begin(), sums[row].end(), output + row * output_channels + tile * tile_size);
        }
#endif
    }
}

void verifier_linear(const float* activation, const uint16_t* weights, float* output,
                     size_t input_channels, size_t tiles, size_t rows, ThreadPool& pool) {
    const auto partitions = std::min(tiles, pool.get_thread_count());
    pool.run([&](size_t part) {
        const auto begin = tiles * part / partitions;
        const auto end = tiles * (part + 1) / partitions;
        const auto channels = tiles * kernel::kOutputTile;
        switch (rows) {
        case 2: score_verifier_tiles<2>(activation, weights, output, input_channels, channels, begin, end); break;
        case 3: score_verifier_tiles<3>(activation, weights, output, input_channels, channels, begin, end); break;
        case 4: score_verifier_tiles<4>(activation, weights, output, input_channels, channels, begin, end); break;
        }
    }, partitions);
}
