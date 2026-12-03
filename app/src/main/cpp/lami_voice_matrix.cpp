#if defined(__aarch64__)
#include <arm_neon.h>
#endif
#include <jni.h>
#include <cstring>
#include <cstdint>

namespace {
constexpr int kWidth = 1024;
constexpr int kBf16Rows = 8;

#if !defined(__aarch64__)
float ExpandWeight(uint16_t value) {
    const uint32_t bits = static_cast<uint32_t>(value) << 16;
    float weight;
    std::memcpy(&weight, &bits, sizeof(weight));
    return weight;
}
#endif
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_io_github_ninbyo02_lami_tts_LamiVoiceMatrixKernels_logits(
    JNIEnv* env, jobject, jobject buffer, jfloatArray hidden, jint rows) {
    auto* weights = static_cast<const float*>(env->GetDirectBufferAddress(buffer));
    if (!weights || rows <= 0 || env->GetArrayLength(hidden) != 1024 ||
        env->GetDirectBufferCapacity(buffer) != static_cast<jlong>(rows) * 1024) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Invalid voice matrix buffer");
        return nullptr;
    }
    jfloatArray result = env->NewFloatArray(rows);
    if (!result) return nullptr;
    float* input = env->GetFloatArrayElements(hidden, nullptr);
    if (!input) return nullptr;
    float* scores = env->GetFloatArrayElements(result, nullptr);
    if (!scores) { env->ReleaseFloatArrayElements(hidden, input, JNI_ABORT); return nullptr; }
    // Interleave independent rows; preserve the addition order within each row.
    int r = 0;
    for (; r + 3 < rows; r += 4) {
        const float* a = weights + r * 1024;
        const float* b = a + 1024;
        const float* c = b + 1024;
        const float* d = c + 1024;
        float sa = 0, sb = 0, sc = 0, sd = 0;
        for (int j = 0; j < 1024; ++j) {
            const float x = input[j];
            sa += a[j] * x;
            sb += b[j] * x;
            sc += c[j] * x;
            sd += d[j] * x;
        }
        scores[r] = sa;
        scores[r + 1] = sb;
        scores[r + 2] = sc;
        scores[r + 3] = sd;
    }
    for (; r < rows; ++r) {
        float score = 0.0f;
        for (int j = 0; j < 1024; ++j) score += weights[r * 1024 + j] * input[j];
        scores[r] = score;
    }
    env->ReleaseFloatArrayElements(hidden, input, JNI_ABORT);
    env->ReleaseFloatArrayElements(result, scores, 0);
    return result;
}

// Pack four independent rows per column; no change to any row's reduction order.
extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiVoiceMatrixKernels_pack4(
    JNIEnv* env, jobject, jobject source, jobject destination, jint rows) {
    auto* src = static_cast<const float*>(env->GetDirectBufferAddress(source));
    auto* dst = static_cast<float*>(env->GetDirectBufferAddress(destination));
    const jlong count = static_cast<jlong>(rows) * 1024;
    if (!src || !dst || rows <= 0 || rows % 4 != 0 ||
        env->GetDirectBufferCapacity(source) != count || env->GetDirectBufferCapacity(destination) != count) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Invalid packed voice matrix"); return;
    }
    for (int r = 0; r < rows; r += 4)
        for (int j = 0; j < 1024; ++j)
            for (int lane = 0; lane < 4; ++lane)
                dst[r * 1024 + j * 4 + lane] = src[(r + lane) * 1024 + j];
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiVoiceMatrixKernels_packBf16(
    JNIEnv* env, jobject, jobject source, jobject destination, jint rows) {
    auto* src = static_cast<const float*>(env->GetDirectBufferAddress(source));
    auto* dst = static_cast<uint16_t*>(env->GetDirectBufferAddress(destination));
    const jlong count = static_cast<jlong>(rows) * kWidth;
    if (!src || !dst || rows <= 0 || rows % kBf16Rows != 0 ||
        env->GetDirectBufferCapacity(source) != count || env->GetDirectBufferCapacity(destination) != count) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Invalid BF16 voice matrix");
        return;
    }
    for (jlong row = 0; row < rows; row += kBf16Rows) {
        uint16_t* block = dst + row * kWidth;
        for (int column = 0; column < kWidth; ++column) {
            for (int lane = 0; lane < kBf16Rows; ++lane) {
                uint32_t bits;
                std::memcpy(&bits, src + (row + lane) * kWidth + column, sizeof(bits));
                if ((bits & 0xffffu) != 0) {
                    env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"),
                                  "Voice matrix contains weights that cannot be stored exactly as BF16");
                    return;
                }
                block[column * kBf16Rows + lane] = static_cast<uint16_t>(bits >> 16);
            }
        }
    }
}

namespace {
void ScoreBlock(const float* block, const float* input, float* scores) {
#if defined(__aarch64__)
    float32x4_t sums = vdupq_n_f32(0);
    for (int j = 0; j < kWidth; ++j) {
        // Separate multiply/add, with -ffp-contract=off in the existing build.
        const float32x4_t product = vmulq_n_f32(vld1q_f32(block + j * 4), input[j]);
        sums = vaddq_f32(sums, product);
    }
    vst1q_f32(scores, sums);
#else
    // Four independent scalar rows retain the NEON lane reduction order.
    float sa = 0, sb = 0, sc = 0, sd = 0;
    for (int j = 0; j < kWidth; ++j) {
        const float x = input[j];
        sa += block[j * 4] * x;
        sb += block[j * 4 + 1] * x;
        sc += block[j * 4 + 2] * x;
        sd += block[j * 4 + 3] * x;
    }
    scores[0] = sa;
    scores[1] = sb;
    scores[2] = sc;
    scores[3] = sd;
#endif
}

void ScoreBlock(const uint16_t* block, const float* input, float* scores) {
#if defined(__aarch64__)
    float32x4_t low = vdupq_n_f32(0);
    float32x4_t high = vdupq_n_f32(0);
    for (int j = 0; j < kWidth; ++j) {
        const uint16x8_t stored = vld1q_u16(block + j * kBf16Rows);
        const float32x4_t lowWeights = vreinterpretq_f32_u32(vshll_n_u16(vget_low_u16(stored), 16));
        const float32x4_t highWeights = vreinterpretq_f32_u32(vshll_high_n_u16(stored, 16));
        low = vaddq_f32(low, vmulq_n_f32(lowWeights, input[j]));
        high = vaddq_f32(high, vmulq_n_f32(highWeights, input[j]));
    }
    vst1q_f32(scores, low);
    vst1q_f32(scores + 4, high);
#else
    float sums[kBf16Rows] = {};
    for (int j = 0; j < kWidth; ++j) {
        const float x = input[j];
        for (int lane = 0; lane < kBf16Rows; ++lane) {
            sums[lane] += ExpandWeight(block[j * kBf16Rows + lane]) * x;
        }
    }
    std::memcpy(scores, sums, sizeof(sums));
#endif
}

template <typename Weight, int BlockRows>
jfloatArray LogitsPacked(JNIEnv* env, jobject buffer, jfloatArray hidden, jint rows) {
    auto* weights = static_cast<const Weight*>(env->GetDirectBufferAddress(buffer));
    if (!weights || rows <= 0 || rows % BlockRows != 0 || !hidden || env->GetArrayLength(hidden) != kWidth ||
        env->GetDirectBufferCapacity(buffer) != static_cast<jlong>(rows) * kWidth) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Invalid packed voice matrix buffer");
        return nullptr;
    }
    jfloatArray result = env->NewFloatArray(rows);
    if (!result) return nullptr;
    float* input = env->GetFloatArrayElements(hidden, nullptr);
    if (!input) return nullptr;
    float* scores = env->GetFloatArrayElements(result, nullptr);
    if (!scores) { env->ReleaseFloatArrayElements(hidden, input, JNI_ABORT); return nullptr; }
    for (int r = 0; r < rows; r += BlockRows) {
        const Weight* block = weights + static_cast<jlong>(r) * kWidth;
        ScoreBlock(block, input, scores + r);
    }
    env->ReleaseFloatArrayElements(hidden, input, JNI_ABORT);
    env->ReleaseFloatArrayElements(result, scores, 0);
    return result;
}
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_io_github_ninbyo02_lami_tts_LamiVoiceMatrixKernels_logitsPacked4(
    JNIEnv* env, jobject, jobject buffer, jfloatArray hidden, jint rows) {
    return LogitsPacked<float, 4>(env, buffer, hidden, rows);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_io_github_ninbyo02_lami_tts_LamiVoiceMatrixKernels_logitsPackedBf16(
    JNIEnv* env, jobject, jobject buffer, jfloatArray hidden, jint rows) {
    return LogitsPacked<uint16_t, kBf16Rows>(env, buffer, hidden, rows);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_ninbyo02_lami_tts_LamiVoiceMatrixKernels_scatterKvDelta(
    JNIEnv* env, jobject, jobject source, jobject destination, jint capacity, jint position, jint positions) {
    auto* src = static_cast<const float*>(env->GetDirectBufferAddress(source));
    auto* dst = static_cast<float*>(env->GetDirectBufferAddress(destination));
    const jlong count = env->GetDirectBufferCapacity(source);
    const jlong full = env->GetDirectBufferCapacity(destination);
    const jlong block = static_cast<jlong>(positions) * 128;
    const jlong fullBlock = static_cast<jlong>(capacity) * 128;
    if (!src || !dst || capacity <= 0 || capacity > 256 || positions < 1 || positions > 2 ||
        position < 0 || position > capacity - positions || count <= 0 || count % block != 0 ||
        full != (count / block) * fullBlock) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Invalid KV delta buffers"); return;
    }
    // Separate owned buffers are required: copying a block must not overwrite later input.
    const auto srcStart = reinterpret_cast<uintptr_t>(src);
    const auto dstStart = reinterpret_cast<uintptr_t>(dst);
    if (srcStart < dstStart + full * sizeof(float) && dstStart < srcStart + count * sizeof(float)) {
        env->ThrowNew(env->FindClass("java/lang/IllegalArgumentException"), "Overlapping KV delta buffers"); return;
    }
    for (jlong index = 0; index < count / block; ++index) {
        std::memcpy(dst + index * fullBlock + position * 128, src + index * block, block * sizeof(float));
    }
}
