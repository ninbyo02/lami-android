#include "lami_supertonic_gpu.h"
#include "lami_litert_gpu.h"

#include <android/log.h>
#include <sys/resource.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <deque>
#include <functional>
#include <future>
#include <map>
#include <mutex>
#include <thread>

namespace lami_supertonic_gpu {
namespace {
using Clock=std::chrono::steady_clock;
double Ms(Clock::time_point t) { return std::chrono::duration<double,std::milli>(Clock::now()-t).count(); }
constexpr int kChannels=144,kText=64,kLatent=128,kWindow=64,kContext=24,kSamples=3072;
void Finite(const std::vector<float>& values) {
  for (float value:values) if (!std::isfinite(value)) throw std::runtime_error("Nonfinite GPU output");
}
class Engine {
 public:
  explicit Engine(const std::string& directory) : api_(directory+"/runtime"),vector_(api_),vocoder_(api_) {
    const auto begin=Clock::now();
    vector_.Open(directory+"/runtime",directory+"/vector_estimator.tflite",
                 {kChannels*kLatent,256*kText,50*256,kLatent,kText,1,1},kChannels*kLatent);
    vocoder_.Open(directory+"/runtime",directory+"/vocoder.tflite",{kChannels*kWindow},kWindow*kSamples);
    __android_log_print(ANDROID_LOG_INFO,"LamiSupertonicGpu","gpu_ready fully_non_cpu=1 precision=fp32 prepare_ms=%.3f",Ms(begin));
  }
  bool Denoise(int tokens,int frames,int steps,float* latent,const float* embedding,const float* style,
               const float* latent_mask,const float* text_mask) {
    const auto begin=Clock::now();
    std::vector<float> padded(kChannels*kLatent,0),emb(256*kText,0),lm(kLatent,0),tm(kText,0),output;
    for (int channel=0;channel<kChannels;++channel)
      std::copy_n(latent+channel*frames,frames,padded.data()+channel*kLatent);
    for (int channel=0;channel<256;++channel)
      std::copy_n(embedding+channel*tokens,tokens,emb.data()+channel*kText);
    std::copy_n(latent_mask,frames,lm.data());std::copy_n(text_mask,tokens,tm.data());
    vector_.inputs[0]->Write(padded.data(),padded.size());
    vector_.inputs[1]->Write(emb.data(),emb.size());
    vector_.inputs[2]->Write(style,50*256);
    vector_.inputs[3]->Write(lm.data(),lm.size());vector_.inputs[4]->Write(tm.data(),tm.size());
    const float total=float(steps);vector_.inputs[6]->Write(&total,1);
    for (int step=0;step<steps;++step) {
      const float now=float(step);vector_.inputs[5]->Write(&now,1);
      if (step) vector_.inputs[0]->Write(output.data(),output.size());
      vector_.Run();vector_.output->Read(output);Finite(output);
    }
    // Commit only after all steps succeed; CPU fallback retains original noise.
    for (int channel=0;channel<kChannels;++channel)
      std::copy_n(output.data()+channel*kLatent,frames,latent+channel*frames);
    __android_log_print(ANDROID_LOG_INFO,"LamiSupertonicGpu",
        "gpu_denoise fully_non_cpu=1 tokens=%d frames=%d steps=%d ms=%.3f",tokens,frames,steps,Ms(begin));
    return true;
  }
  bool Vocode(int frames,const float* latent,std::vector<float>* pcm) {
    const auto begin=Clock::now();
    std::vector<float> result,padded(kChannels*kWindow,0),output;
    result.reserve(size_t(frames)*kSamples);
    for (int first=0;first<frames;first+=kWindow-kContext) {
      const int start=std::max(0,first-kContext),last=std::min(frames,first+kWindow-kContext),length=last-start;
      std::fill(padded.begin(),padded.end(),0);
      for (int channel=0;channel<kChannels;++channel)
        std::copy_n(latent+channel*frames+start,length,padded.data()+channel*kWindow);
      vocoder_.inputs[0]->Write(padded.data(),padded.size());vocoder_.Run();vocoder_.output->Read(output);Finite(output);
      result.insert(result.end(),output.begin()+size_t(first-start)*kSamples,output.begin()+size_t(last-start)*kSamples);
    }
    *pcm=std::move(result);
    __android_log_print(ANDROID_LOG_INFO,"LamiSupertonicGpu","gpu_vocoder fully_non_cpu=1 frames=%d ms=%.3f",frames,Ms(begin));
    return true;
  }
 private:
  lami_litert::Api api_;
  lami_litert::Model vector_,vocoder_;
};
class Worker {
 public:
  explicit Worker(std::string directory) : directory_(std::move(directory)),thread_([this]{Run();}) {}
  ~Worker() {
    { std::lock_guard<std::mutex> lock(mutex_);stopping_=true; }
    condition_.notify_all();thread_.join();
  }
  int State() const { return state_.load(); }
  bool Invoke(std::function<bool(Engine&)> call) {
    if (State()!=1) return false;
    auto done=std::make_shared<std::promise<bool>>();auto future=done->get_future();
    {
      std::lock_guard<std::mutex> lock(mutex_);
      if (stopping_ || State()!=1) return false;
      jobs_.push_back([this,call=std::move(call),done](Engine& engine) {
        try { done->set_value(call(engine)); }
        catch (const std::exception& error) {
          state_=-1;
          __android_log_print(ANDROID_LOG_ERROR,"LamiSupertonicGpu","gpu_fallback reason=execution error=%s",error.what());
          done->set_value(false);
        }
      });
    }
    condition_.notify_one();return future.get();
  }
 private:
  void Run() {
    setpriority(PRIO_PROCESS,0,5);
    try {
      Engine engine(directory_);state_=1;
      for (;;) {
        std::function<void(Engine&)> job;
        { std::unique_lock<std::mutex> lock(mutex_);condition_.wait(lock,[this]{return stopping_ || !jobs_.empty();});
          if (stopping_ && jobs_.empty()) break;
          job=std::move(jobs_.front());jobs_.pop_front(); }
        job(engine);
      }
    } catch (const std::exception& error) {
      state_=-1;
      __android_log_print(ANDROID_LOG_ERROR,"LamiSupertonicGpu","gpu_fallback reason=prepare error=%s",error.what());
    }
  }
  const std::string directory_;
  std::atomic<int> state_{0};
  std::mutex mutex_;
  std::condition_variable condition_;
  bool stopping_=false;
  std::deque<std::function<void(Engine&)>> jobs_;
  std::thread thread_;
};
std::mutex owners_mutex;
std::map<const void*,std::shared_ptr<Worker>> owners;
std::shared_ptr<Worker> Find(const void* owner) {
  std::lock_guard<std::mutex> lock(owners_mutex);
  auto found=owners.find(owner);return found==owners.end()?nullptr:found->second;
}
}  // namespace
int Prepare(const void* owner,const char* directory) {
  if (!owner || !directory || directory[0]!='/') return -1;
  try {
    std::lock_guard<std::mutex> lock(owners_mutex);
    auto& worker=owners[owner];if (!worker) worker=std::make_shared<Worker>(directory);
    return worker->State();
  } catch (const std::exception& error) {
    __android_log_print(ANDROID_LOG_ERROR,"LamiSupertonicGpu","gpu_fallback reason=worker error=%s",error.what());
    return -1;
  }
}
int State(const void* owner) { auto worker=Find(owner);return worker?worker->State():0; }
bool Denoise(const void* owner,int tokens,int frames,int steps,float* latent,const float* embedding,
             const float* style,const float* latent_mask,const float* text_mask) {
  if (tokens<1 || tokens>kText || frames<1 || frames>kLatent || steps<5 || steps>7) {
    __android_log_print(ANDROID_LOG_INFO,"LamiSupertonicGpu","gpu_fallback reason=shape_or_steps tokens=%d frames=%d steps=%d",tokens,frames,steps);
    return false;
  }
  auto worker=Find(owner);
  return worker && worker->Invoke([=](Engine& engine){return engine.Denoise(tokens,frames,steps,latent,embedding,style,latent_mask,text_mask);});
}
bool Vocode(const void* owner,int frames,const float* latent,std::vector<float>* pcm) {
  if (frames<1 || frames>kLatent) return false;
  auto worker=Find(owner);return worker && worker->Invoke([=](Engine& engine){return engine.Vocode(frames,latent,pcm);});
}
void Release(const void* owner) {
  std::shared_ptr<Worker> removed;
  { std::lock_guard<std::mutex> lock(owners_mutex);auto found=owners.find(owner);
    if (found!=owners.end()) {removed=std::move(found->second);owners.erase(found);} }
}
}  // namespace lami_supertonic_gpu
