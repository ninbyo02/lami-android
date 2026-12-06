// Included inside the runner's private namespace, using its width and thread pool.
constexpr int kHeadRows = 2048;
constexpr int kHeadTile = 4;

void score_packed_head_tiles(const float* weights, const float* hidden, float* scores, int begin, int end) {
#if defined(__clang__)
#pragma clang fp contract(off)
#endif
    for (int tile = begin; tile < end; ++tile) {
        const auto* block = weights + tile * kHeadTile * kWidth;
#if defined(__aarch64__)
        float32x4_t sums = vdupq_n_f32(0.0f);
        for (int column = 0; column < kWidth; ++column) {
            const auto products = vmulq_n_f32(vld1q_f32(block + column * kHeadTile), hidden[column]);
            sums = vaddq_f32(sums, products);
        }
        vst1q_f32(scores + tile * kHeadTile, sums);
#else
        float sums[kHeadTile]{};
        for (int column = 0; column < kWidth; ++column) {
            for (int lane = 0; lane < kHeadTile; ++lane) {
                sums[lane] += block[column * kHeadTile + lane] * hidden[column];
            }
        }
        std::copy_n(sums, kHeadTile, scores + tile * kHeadTile);
#endif
    }
}

void score_packed_head(const float* weights, const float* hidden, float* scores, ThreadPool* pool) {
    constexpr int tiles = kHeadRows / kHeadTile;
    const auto partitions = pool ? pool->get_thread_count() : 1;
    if (partitions == 1) {
        score_packed_head_tiles(weights, hidden, scores, 0, tiles);
        return;
    }
    pool->run([&](size_t partition) {
        const int begin = static_cast<int>(tiles * partition / partitions);
        const int end = static_cast<int>(tiles * (partition + 1) / partitions);
        score_packed_head_tiles(weights, hidden, scores, begin, end);
    }, partitions);
}
