// Two neighboring packed tiles share each activation load. Each output still
// accumulates one FP32 FMA per input column, in ascending column order.
void paired_q1_linear(const float* input, const uint16_t* weights, float* output,
                      size_t inputs, size_t outputs) {
#if defined(__aarch64__) || (defined(__AVX2__) && defined(__FMA__))
    constexpr size_t tile = kernel::kOutputTile;
    const size_t weight_stride = inputs * tile;
    size_t row = 0;
    for (; row + 2 * tile <= outputs; row += 2 * tile) {
        const auto* first = weights + row * inputs;
        const auto* second = first + weight_stride;
#if defined(__aarch64__)
        float32x4_t sums[8];
        for (auto& sum : sums) sum = vdupq_n_f32(0.0f);
        auto step = [&]<int Lane>(float32x4_t activations) {
            const auto low_tile = vld1q_u16_x2(first);
            const auto high_tile = vld1q_u16_x2(second);
            const uint16x8_t packed[] = {low_tile.val[0], low_tile.val[1], high_tile.val[0], high_tile.val[1]};
            for (int part = 0; part < 4; ++part) {
                const auto low = vreinterpretq_f32_u32(vshll_n_u16(vget_low_u16(packed[part]), 16));
                const auto high = vreinterpretq_f32_u32(vshll_high_n_u16(packed[part], 16));
                sums[2 * part] = vfmaq_laneq_f32(sums[2 * part], low, activations, Lane);
                sums[2 * part + 1] = vfmaq_laneq_f32(sums[2 * part + 1], high, activations, Lane);
            }
            first += tile;
            second += tile;
        };
        size_t column = 0;
        for (; column + 4 <= inputs; column += 4) {
            const auto activations = vld1q_f32(input + column);
            step.template operator()<0>(activations);
            step.template operator()<1>(activations);
            step.template operator()<2>(activations);
            step.template operator()<3>(activations);
        }
        for (; column < inputs; ++column) step.template operator()<0>(vdupq_n_f32(input[column]));
        for (int part = 0; part < 8; ++part) vst1q_f32(output + row + 4 * part, sums[part]);
#else
        __m256 sums[4] = {_mm256_setzero_ps(), _mm256_setzero_ps(), _mm256_setzero_ps(), _mm256_setzero_ps()};
        for (size_t column = 0; column < inputs; ++column) {
            const auto activation = _mm256_broadcast_ss(input + column);
            const uint16_t* packed[] = {first, first + 8, second, second + 8};
            for (int part = 0; part < 4; ++part) {
                const auto halves = _mm_loadu_si128(reinterpret_cast<const __m128i*>(packed[part]));
                const auto lanes = _mm256_castsi256_ps(_mm256_slli_epi32(_mm256_cvtepu16_epi32(halves), 16));
                sums[part] = _mm256_fmadd_ps(lanes, activation, sums[part]);
            }
            first += tile;
            second += tile;
        }
        for (int part = 0; part < 4; ++part) _mm256_storeu_ps(output + row + 8 * part, sums[part]);
#endif
    }
    kernel::matvec(input, weights + row * inputs, output + row, inputs, outputs - row);
#else
    kernel::matvec(input, weights, output, inputs, outputs);
#endif
}
