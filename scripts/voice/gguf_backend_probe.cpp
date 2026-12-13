// Test-only JNI probe against the pinned llama.cpp ABI shipped with GenieX.
// Two devices with tensor_split={1,0} keep weights on the primary device;
// the second device participates in scheduling, rather than receiving layers.
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <llama.h>
#include <algorithm>
#include <chrono>
#include <cstdlib>
#include <memory>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
using Clock = std::chrono::steady_clock;
double Millis(Clock::time_point t) { return std::chrono::duration<double, std::milli>(Clock::now()-t).count(); }
std::string Utf(JNIEnv* env,jstring s) {
  const char* p=env->GetStringUTFChars(s,nullptr);std::string result(p);env->ReleaseStringUTFChars(s,p);return result;
}
std::string Json(const std::string& s) {
  std::string out="\"";
  for (unsigned char c:s) {
    if(c=='"'||c=='\\') {out+='\\';out+=c;}
    else if(c=='\n')out+="\\n";else if(c=='\r')out+="\\r";else if(c=='\t')out+="\\t";
    else if(c<32)out+=' ';else out+=c;
  }
  return out+'"';
}
void Throw(JNIEnv* e,const std::exception& x) {e->ThrowNew(e->FindClass("java/lang/IllegalStateException"),x.what());}
thread_local std::vector<std::string>* placement=nullptr;
void Log(ggml_log_level level,const char* text,void*) {
  const char* debug=std::getenv("GGML_SCHED_DEBUG");
  if(level==GGML_LOG_LEVEL_DEBUG && (!debug || debug[0]=='0'))return;
  if(placement && std::string(text).find("SPLIT #")!=std::string::npos && placement->size()<256)
    placement->emplace_back(text);
  __android_log_print(level==GGML_LOG_LEVEL_ERROR?ANDROID_LOG_ERROR:ANDROID_LOG_INFO,"LamiBackendProbe","%s",text);
}
struct Api {
  void* handle;
  template<class T> T Get(const char* name) {
    auto p=dlsym(handle,name);if(!p)throw std::runtime_error(std::string("Missing pinned ABI: ")+name);return reinterpret_cast<T>(p);
  }
#define API(name) decltype(&name) name##_ = Get<decltype(&name)>(#name)
  explicit Api(const std::string& directory):handle(dlopen((directory+"/libllama.so").c_str(),RTLD_NOW|RTLD_GLOBAL)) {
    if(!handle)throw std::runtime_error(dlerror());
  }
  API(llama_backend_init);API(llama_log_set);API(llama_model_default_params);API(llama_context_default_params);
  API(llama_model_load_from_file);API(llama_model_free);API(llama_init_from_model);API(llama_free);
  API(llama_model_get_vocab);API(llama_model_chat_template);API(llama_chat_apply_template);
  API(llama_tokenize);API(llama_token_to_piece);API(llama_vocab_is_eog);API(llama_decode);API(llama_batch_get_one);
  API(llama_sampler_init_greedy);API(llama_sampler_sample);API(llama_sampler_accept);API(llama_sampler_reset);API(llama_sampler_free);
  API(llama_get_memory);API(llama_memory_clear);API(ggml_backend_load_all_from_path);API(ggml_backend_dev_by_name);
  API(ggml_backend_reg_by_name);API(ggml_backend_reg_get_proc_address);
#undef API
  // Keep DSOs resident for the lifetime of the instrumentation process.
};
struct Engine {
  Api api;
  llama_model* model=nullptr;llama_context* context=nullptr;llama_sampler* sampler=nullptr;
  std::vector<ggml_backend_dev_t> devices;std::vector<float> split;
  double open_ms=0;std::string mode;
  Engine(const std::string& native,const std::string& path,const std::string& selected,int layers,bool debug):api(native),mode(selected) {
    setenv("ADSP_LIBRARY_PATH",(native+";/vendor/lib/rfsa/adsp;/vendor/dsp").c_str(),1);
    setenv("GGML_SCHED_DEBUG",debug?"1":"0",1);
    api.llama_log_set_(Log,nullptr);api.llama_backend_init_();api.ggml_backend_load_all_from_path_(native.c_str());
    if(auto registry=api.ggml_backend_reg_by_name_("HTP")) {
      using Reacquire=void(*)(ggml_backend_reg_t);
      auto reacquire=reinterpret_cast<Reacquire>(api.ggml_backend_reg_get_proc_address_(registry,"ggml_backend_hexagon_reacquire_sessions"));
      if(reacquire)reacquire(registry);
    }
    auto dev=[&](const char* name){auto d=api.ggml_backend_dev_by_name_(name);if(!d)throw std::runtime_error(std::string("Device unavailable: ")+name);return d;};
    if(mode=="cpu")devices={nullptr};
    else if(mode=="npu")devices={dev("HTP0"),nullptr};
    else if(mode=="gpu")devices={dev("GPUOpenCL"),nullptr};
    else if(mode=="npu-gpu")devices={dev("HTP0"),dev("GPUOpenCL"),nullptr};
    else if(mode=="gpu-npu")devices={dev("GPUOpenCL"),dev("HTP0"),nullptr};
    else throw std::runtime_error("Unknown probe mode");
    if ((mode == "gpu-npu" && layers != 4) ||
        (mode == "gpu" && layers != 4 && layers != 8 && layers != 12 && layers != 16)) {
      throw std::runtime_error("GPU layer count outside the bounded probe range");
    }
    split.assign(128,0.f);split[0]=1.f;
    auto mp=api.llama_model_default_params_();mp.devices=devices.data();mp.n_gpu_layers=mode=="cpu"?0:layers;
    mp.load_mode=mode=="cpu"?LLAMA_LOAD_MODE_MMAP:LLAMA_LOAD_MODE_NONE;
    mp.split_mode=LLAMA_SPLIT_MODE_LAYER;mp.tensor_split=split.data();
    const auto start=Clock::now();model=api.llama_model_load_from_file_(path.c_str(),mp);
    if(!model)throw std::runtime_error("Model allocation/load failed");
    auto cp=api.llama_context_default_params_();cp.n_ctx=4096;cp.n_batch=512;cp.n_ubatch=64;cp.n_threads=4;cp.n_threads_batch=4;
    cp.swa_full=false;cp.no_perf=false;
    cp.flash_attn_type=mode.rfind("gpu",0)==0?LLAMA_FLASH_ATTN_TYPE_DISABLED:LLAMA_FLASH_ATTN_TYPE_ENABLED;
    context=api.llama_init_from_model_(model,cp);
    if(!context){api.llama_model_free_(model);model=nullptr;throw std::runtime_error("Context creation failed");}
    sampler=api.llama_sampler_init_greedy_();open_ms=Millis(start);
  }
  ~Engine(){if(sampler)api.llama_sampler_free_(sampler);if(context)api.llama_free_(context);if(model)api.llama_model_free_(model);}
  std::string Generate(JNIEnv* env,const std::string& prompt,int maximum,jobject latch) {
    api.llama_memory_clear_(api.llama_get_memory_(context),true);api.llama_sampler_reset_(sampler);
    llama_chat_message message{"user",prompt.c_str()};const char* tpl=api.llama_model_chat_template_(model,nullptr);
    std::vector<char> formatted(16384);int n=api.llama_chat_apply_template_(tpl,&message,1,true,formatted.data(),formatted.size());
    // The built-in formatter does not execute this model's Jinja macros. This
    // single text-user case is verified against its exact stored Jinja render;
    // BOS is supplied once by add_special=true below.
    if(n<0 && tpl && std::string(tpl).find("Nemotron updated Gemma4")!=std::string::npos) {
      const std::string rendered="<|turn>user\n"+prompt+"<turn|>\n<|turn>model\n";
      formatted.assign(rendered.begin(),rendered.end());n=formatted.size();
    }
    if(n<0||n>16384)throw std::runtime_error("Unsupported chat template or oversized prompt");
    auto vocab=api.llama_model_get_vocab_(model);std::vector<llama_token> tokens(4096);
    n=api.llama_tokenize_(vocab,formatted.data(),n,tokens.data(),tokens.size(),true,true);
    if(n<1||n>512)throw std::runtime_error("Prompt token count outside probe bounds");tokens.resize(n);
    std::vector<std::string> trace;placement=&trace;
    const auto start=Clock::now();double first=0,last=0;int generated=0;bool eos=false;std::string answer;
    auto batch=api.llama_batch_get_one_(tokens.data(),tokens.size());
    for(int i=0;i<maximum;++i) {
      if(api.llama_decode_(context,batch)!=0){placement=nullptr;throw std::runtime_error("llama_decode failed");}
      auto token=api.llama_sampler_sample_(sampler,context,-1);api.llama_sampler_accept_(sampler,token);
      if(api.llama_vocab_is_eog_(vocab,token)){eos=true;break;}
      last=Millis(start);++generated;
      if(generated==1){first=last;if(latch){auto cls=env->GetObjectClass(latch);env->CallVoidMethod(latch,env->GetMethodID(cls,"countDown","()V"));env->DeleteLocalRef(cls);}}
      std::vector<char> piece(256);int count=api.llama_token_to_piece_(vocab,token,piece.data(),piece.size(),0,true);
      if(count<0){piece.resize(-count);count=api.llama_token_to_piece_(vocab,token,piece.data(),piece.size(),0,true);}
      if(count>0)answer.append(piece.data(),count);
      tokens.assign(1,token);batch=api.llama_batch_get_one_(tokens.data(),1);
    }
    placement=nullptr;
    std::ostringstream out;out<<"{\"mode\":"<<Json(mode)<<",\"open_ms\":"<<open_ms
      <<",\"ttft_ms\":"<<first<<",\"total_ms\":"<<Millis(start)<<",\"output_tokens\":"<<generated
      <<",\"decode_tokens_per_second\":"<<(generated>1&&last>first?(generated-1)*1000/(last-first):0)
      <<",\"eos\":"<<(eos?"true":"false")<<",\"answer\":"<<Json(answer)<<",\"placement_splits\":[";
    for(size_t i=0;i<trace.size();++i){if(i)out<<',';out<<Json(trace[i]);}out<<"]}";return out.str();
  }
};
}
extern "C" JNIEXPORT jlong JNICALL Java_io_github_ninbyo02_lami_geniex_GgufBackendProbe_open(JNIEnv* e,jobject,jstring directory,jstring path,jstring mode,jint layers,jboolean debug) {
  try{return reinterpret_cast<jlong>(new Engine(Utf(e,directory),Utf(e,path),Utf(e,mode),layers,debug));}catch(const std::exception& x){Throw(e,x);return 0;}
}
extern "C" JNIEXPORT jbyteArray JNICALL Java_io_github_ninbyo02_lami_geniex_GgufBackendProbe_generate(JNIEnv* e,jobject,jlong handle,jstring prompt,jint maximum,jobject latch) {
  try{auto text=reinterpret_cast<Engine*>(handle)->Generate(e,Utf(e,prompt),maximum,latch);auto result=e->NewByteArray(text.size());e->SetByteArrayRegion(result,0,text.size(),reinterpret_cast<const jbyte*>(text.data()));return result;}
  catch(const std::exception& x){placement=nullptr;Throw(e,x);return nullptr;}
}
extern "C" JNIEXPORT void JNICALL Java_io_github_ninbyo02_lami_geniex_GgufBackendProbe_close(JNIEnv*,jobject,jlong handle){delete reinterpret_cast<Engine*>(handle);}
