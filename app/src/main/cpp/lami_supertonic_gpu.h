#pragma once
#include <cstdint>
#include <vector>

namespace lami_supertonic_gpu {
// Prepare starts one resident worker; State never waits for GPU compilation.
int Prepare(const void* owner,const char* directory);
int State(const void* owner);
bool Denoise(const void* owner,int tokens,int frames,int steps,float* latent,
             const float* embedding,const float* style,const float* latent_mask,const float* text_mask);
bool Vocode(const void* owner,int frames,const float* latent,std::vector<float>* pcm);
void Release(const void* owner);
}  // namespace lami_supertonic_gpu
