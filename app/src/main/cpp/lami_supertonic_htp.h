#ifndef LAMI_SUPERTONIC_HTP_H
#define LAMI_SUPERTONIC_HTP_H

#include <cstdint>

namespace lami_supertonic {

// The latent buffer is only changed after all HTP steps succeed.
bool Denoise(const void* owner, const char* context_dir, const char* native_dir,
             int32_t text, int32_t latent, int32_t steps, float* noisy_latent,
             const float* text_embedding, const float* style,
             const float* latent_mask, const float* text_mask) noexcept;

void Release(const void* owner) noexcept;

void LogFallback(const char* reason, int64_t text, int32_t latent,
                 int32_t steps) noexcept;

#ifdef LAMI_SUPERTONIC_WARMUP
// Prepare the small HTP bucket for the same Sherpa owner used by Denoise.
bool Prepare(const void* owner, const char* context_dir, const char* native_dir,
             bool run_graph) noexcept;
#endif

}  // namespace lami_supertonic

#endif  // LAMI_SUPERTONIC_HTP_H
