// Exercises the exact app bridge with variable-length golden tensors, silently.
#include "lami_supertonic_gpu.h"
#include <algorithm>
#include <chrono>
#include <cmath>
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

std::vector<float> Read(const std::string& path) {
  std::ifstream in(path,std::ios::binary|std::ios::ate);
  if (!in.good() || in.tellg()<=0 || size_t(in.tellg())%4) throw std::runtime_error("Invalid fixture "+path);
  std::vector<float> data(size_t(in.tellg())/4);in.seekg(0);in.read(reinterpret_cast<char*>(data.data()),data.size()*4);
  if (!in.good()) throw std::runtime_error("Fixture read failed");return data;
}
int main(int argc,char** argv) {
  if (argc!=3) return 2;
  int owner=0;
  try {
    const auto began=std::chrono::steady_clock::now();
    lami_supertonic_gpu::Prepare(&owner,argv[1]);
    while (lami_supertonic_gpu::State(&owner)==0) {
      if (std::chrono::steady_clock::now()-began>std::chrono::seconds(90)) throw std::runtime_error("GPU prepare timeout");
      std::this_thread::sleep_for(std::chrono::milliseconds(50));
    }
    if (lami_supertonic_gpu::State(&owner)!=1) throw std::runtime_error("GPU prepare failed");
    for (const char* name:{"opening","greeting","appliance"}) {
      const std::string dir=std::string(argv[2])+"/"+name;
      auto latent=Read(dir+"/noisy_latent.f32le"),embedding=Read(dir+"/text_emb.f32le"),style=Read(dir+"/style_ttl.f32le");
      auto lm=Read(dir+"/latent_mask.f32le"),tm=Read(dir+"/text_mask.f32le"),reference=Read(dir+"/pcm_fp32.f32le");
      const int frames=int(latent.size()/144),tokens=int(embedding.size()/256);
      auto start=std::chrono::steady_clock::now();
      if (!lami_supertonic_gpu::Denoise(&owner,tokens,frames,5,latent.data(),embedding.data(),style.data(),lm.data(),tm.data()))
        throw std::runtime_error("GPU denoise fell back");
      std::vector<float> pcm;
      if (!lami_supertonic_gpu::Vocode(&owner,frames,latent.data(),&pcm)) throw std::runtime_error("GPU vocoder fell back");
      const auto ms=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-start).count();
      if (pcm.size()!=reference.size()) throw std::runtime_error("GPU PCM length differs");
      double max_abs=0,squared=0,norm=0;
      for (size_t i=0;i<pcm.size();++i) {
        if (!std::isfinite(pcm[i])) throw std::runtime_error("Nonfinite GPU PCM");
        const double delta=double(pcm[i])-reference[i];max_abs=std::max(max_abs,std::abs(delta));squared+=delta*delta;norm+=double(reference[i])*reference[i];
      }
      const double relative=std::sqrt(squared/std::max(norm,1e-24));
      std::cout<<"{\"case\":\""<<name<<"\",\"ms\":"<<ms<<",\"max_abs\":"<<max_abs<<",\"relative_l2\":"<<relative<<"}"<<std::endl;
      if (max_abs>0.002 || relative>0.01) throw std::runtime_error("GPU PCM parity failed");
    }
    lami_supertonic_gpu::Release(&owner);return 0;
  } catch(const std::exception& error) {
    std::cerr<<error.what()<<std::endl;lami_supertonic_gpu::Release(&owner);return 1;
  }
}
