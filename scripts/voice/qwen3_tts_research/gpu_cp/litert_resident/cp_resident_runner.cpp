// Resident Code Predictor full-frame replay, derived from repository tensor runner.
// Inputs are little-endian FP32: frame-major, 16 positions, [embedding1024,cos128,sin128].
// Every frame starts from immutable zero KV. Only hidden1024 is read in timed loops.
// Optional final KV dump (outside timing): frame-major, k0..k4,v0..v4, each[1,8,32,128].
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <limits>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>
#include "litert/c/litert_compiled_model.h"
#include "litert/c/litert_environment.h"
#include "litert/c/litert_model.h"
#include "litert/c/litert_opaque_options.h"
#include "litert/c/litert_options.h"
#include "litert/c/litert_tensor_buffer.h"
#include "litert/c/litert_tensor_buffer_requirements.h"

using Clock=std::chrono::steady_clock;
double Ms(Clock::time_point t) { return std::chrono::duration<double,std::milli>(Clock::now()-t).count(); }
void Check(LiteRtStatus s,const char* what) {
 if(s!=kLiteRtStatusOk) throw std::runtime_error(std::string(what)+" failed status="+std::to_string(s));
}
struct Session {
 LiteRtEnvironment env=nullptr; LiteRtModel model=nullptr; LiteRtOptions options=nullptr;
 LiteRtCompiledModel compiled=nullptr;
 ~Session(){if(compiled) LiteRtDestroyCompiledModel(compiled);if(options) LiteRtDestroyOptions(options);
 if(model) LiteRtDestroyModel(model);if(env) LiteRtDestroyEnvironment(env);}
};
struct OwnedBuffer {
 LiteRtTensorBuffer h=nullptr;
 OwnedBuffer()=default;OwnedBuffer(const OwnedBuffer&)=delete;OwnedBuffer&operator=(const OwnedBuffer&)=delete;
 ~OwnedBuffer(){if(h) LiteRtDestroyTensorBuffer(h);}
};
struct Req {
 LiteRtTensorBufferRequirements h=nullptr;
 ~Req(){if(h) LiteRtDestroyTensorBufferRequirements(h);}
};
struct Binding {
 std::string name; LiteRtRankedTensorType type{};LiteRtTensorBufferRequirements req=nullptr;
 size_t bytes=0; OwnedBuffer owned;
 Binding()=default;Binding(const Binding&)=delete;Binding&operator=(const Binding&)=delete;
};
struct State {
 size_t input,output;std::array<OwnedBuffer,3> banks;
 State(size_t i,size_t o):input(i),output(o){}
};
void Configure(LiteRtOptions options,const char* key,const std::string& body) {
 char* p=strdup(body.c_str());if(!p)throw std::bad_alloc();
 LiteRtOpaqueOptions opaque=nullptr;auto ret=LiteRtCreateOpaqueOptions(key,p,free,&opaque);
 if(ret!=kLiteRtStatusOk)free(p);Check(ret,"create opaque");
 ret=LiteRtAddOpaqueOptions(options,opaque);if(ret!=kLiteRtStatusOk)LiteRtDestroyOpaqueOptions(opaque);Check(ret,"add opaque");
}
size_t Count(const LiteRtRankedTensorType& t) {
 if(t.element_type!=kLiteRtElementTypeFloat32)throw std::runtime_error("Expected FP32 binding");
 size_t n=1;for(int i=0;i<t.layout.rank;++i){if(t.layout.dimensions[i]<=0)throw std::runtime_error("Dynamic tensor");n*=t.layout.dimensions[i];}
 return n;
}
void Describe(Session& s,LiteRtSignature sig,bool input,std::vector<Binding>& bindings) {
 for(size_t i=0;i<bindings.size();++i){
  const char* name=nullptr;LiteRtTensor tensor=nullptr;auto& b=bindings[i];
  if(input){Check(LiteRtGetSignatureInputName(sig,i,&name),"input name");
   Check(LiteRtGetSignatureInputTensorByIndex(sig,i,&tensor),"input tensor");
   Check(LiteRtGetCompiledModelInputBufferRequirements(s.compiled,0,i,&b.req),"input req");}
  else{Check(LiteRtGetSignatureOutputName(sig,i,&name),"output name");
   Check(LiteRtGetSignatureOutputTensorByIndex(sig,i,&tensor),"output tensor");
   Check(LiteRtGetCompiledModelOutputBufferRequirements(s.compiled,0,i,&b.req),"output req");}
  b.name=name;Check(LiteRtGetRankedTensorType(tensor,&b.type),"tensor type");b.bytes=Count(b.type)*4;
 }
}
size_t Index(const std::vector<Binding>& b,const std::string& name) {
 for(size_t i=0;i<b.size();++i)if(b[i].name==name)return i;
 throw std::runtime_error("Missing binding "+name);
}
void Allocate(Session& s,OwnedBuffer& b,const Binding& desc,LiteRtTensorBufferRequirements req,bool gpu_state) {
 Check(LiteRtCreateManagedTensorBufferFromRequirements(s.env,&desc.type,req,&b.h),"allocate");
 size_t n=0;Check(LiteRtGetTensorBufferPackedSize(b.h,&n),"packed size");
 if(n!=desc.bytes)throw std::runtime_error("Packed size mismatch "+desc.name);
 if(gpu_state){LiteRtTensorBufferType t;Check(LiteRtGetTensorBufferType(b.h,&t),"buffer type");
 if(t!=kLiteRtTensorBufferTypeOpenClBufferPacked)throw std::runtime_error("State is not resident OpenCL packed");}
}
void Write(LiteRtTensorBuffer b,const float* values,size_t count) {
 void*p=nullptr;Check(LiteRtLockTensorBuffer(b,&p,kLiteRtTensorBufferLockModeWrite),"write lock");
 memcpy(p,values,count*4);Check(LiteRtUnlockTensorBuffer(b),"write unlock");
}
void Read(LiteRtTensorBuffer b,float* values,size_t count) {
 void*p=nullptr;Check(LiteRtLockTensorBuffer(b,&p,kLiteRtTensorBufferLockModeRead),"read lock");
 memcpy(values,p,count*4);Check(LiteRtUnlockTensorBuffer(b),"read unlock");
}
std::unique_ptr<State> MakeState(Session& s,size_t i,size_t o,const Binding& in,const Binding& out,bool gpu) {
 if(in.bytes!=131072||out.bytes!=in.bytes)throw std::runtime_error("Unexpected KV size");
 Req joined,restricted;Check(LiteRtJoinTensorBufferRequirements(in.req,out.req,&joined.h),"join state requirements");
 LiteRtTensorBufferRequirements use=joined.h;
 if(gpu){
  int types=0;bool supported=false;Check(LiteRtGetNumTensorBufferRequirementsSupportedBufferTypes(joined.h,&types),"req type count");
  for(int t=0;t<types;++t){LiteRtTensorBufferType kind;
   Check(LiteRtGetTensorBufferRequirementsSupportedTensorBufferType(joined.h,t,&kind),"req type");
   supported|=kind==kLiteRtTensorBufferTypeOpenClBufferPacked;}
  if(!supported)throw std::runtime_error("No common OpenCL packed type");
  size_t size=0,alignment=0;int num=0;const uint32_t*strides=nullptr;
  Check(LiteRtGetTensorBufferRequirementsBufferSize(joined.h,&size),"req size");
  Check(LiteRtGetTensorBufferRequirementsAlignment(joined.h,&alignment),"req alignment");
  Check(LiteRtGetTensorBufferRequirementsStrides(joined.h,&num,&strides),"req strides");
  const LiteRtTensorBufferType type=kLiteRtTensorBufferTypeOpenClBufferPacked;
  Check(LiteRtCreateTensorBufferRequirementsWithAlignment(1,&type,size,num,strides,alignment,&restricted.h),"restricted req");
  use=restricted.h;
 }
 auto state=std::make_unique<State>(i,o);
 Allocate(s,state->banks[0],in,use,gpu);Allocate(s,state->banks[1],out,use,gpu);Allocate(s,state->banks[2],out,use,gpu);
 std::vector<float> zero(in.bytes/4,0);Write(state->banks[0].h,zero.data(),zero.size());
 return state;
}
void Save(const char* path,const std::vector<float>& v) {
 std::ofstream out(path,std::ios::binary|std::ios::trunc);out.write(reinterpret_cast<const char*>(v.data()),v.size()*4);
 if(!out)throw std::runtime_error("Cannot save output");
}
int main(int argc,char**argv) {
 if(argc!=9&&argc!=10){std::cerr<<"Usage: cp-resident RUNTIME_DIR MODEL cpu|gpu-fp32 THREADS REPEATS INPUT_F32 HIDDEN_OUTPUT_F32 MODEL_SHA256 [KV_OUTPUT_F32]\n";return 2;}
 try{
  uint32_t endian=1;if(*reinterpret_cast<char*>(&endian)!=1)throw std::runtime_error("Little-endian host required");
  const std::string backend=argv[3],sha=argv[8];bool gpu=backend=="gpu-fp32";
  const char* mode=std::getenv("CP_CACHE_MODE");const std::string cache_mode=mode?mode:"resident";
  if(cache_mode!="resident"&&cache_mode!="roundtrip")throw std::runtime_error("Invalid CP_CACHE_MODE");
  const bool roundtrip=cache_mode=="roundtrip";
  int threads=std::stoi(argv[4]),repeats=std::stoi(argv[5]);
  if((backend!="cpu"&&!gpu)||threads<1||threads>16||repeats<1||repeats>30)throw std::runtime_error("Invalid options");
  if(sha.size()!=64||sha.find_first_not_of("0123456789abcdef")!=std::string::npos)throw std::runtime_error("Expected external verified model SHA256");
  std::ifstream file(argv[6],std::ios::binary|std::ios::ate);auto bytes=file.tellg();
  constexpr size_t step_size=1280,frame_size=16*step_size;
  if(bytes<=0||size_t(bytes)%(frame_size*4)!=0||size_t(bytes)>frame_size*4*1024)throw std::runtime_error("Invalid input size");
  size_t frames=size_t(bytes)/(frame_size*4);std::vector<float>fixture(size_t(bytes)/4);
  file.seekg(0);file.read(reinterpret_cast<char*>(fixture.data()),bytes);if(!file)throw std::runtime_error("Input read failed");
  for(float f:fixture)if(!std::isfinite(f))throw std::runtime_error("Nonfinite fixture");
  auto began=Clock::now();Session s;const auto hw=gpu?kLiteRtHwAcceleratorGpu:kLiteRtHwAcceleratorCpu;
  LiteRtEnvOption env[2]{};env[0].tag=kLiteRtEnvOptionTagRuntimeLibraryDir;env[0].value.type=kLiteRtAnyTypeString;env[0].value.str_value=argv[1];
  env[1].tag=kLiteRtEnvOptionTagAutoRegisterAccelerators;env[1].value.type=kLiteRtAnyTypeInt;env[1].value.int_value=hw;
  Check(LiteRtCreateEnvironment(2,env,&s.env),"environment");Check(LiteRtCreateModelFromFile(s.env,argv[2],&s.model),"model");
  Check(LiteRtCreateOptions(&s.options),"options");Check(LiteRtSetOptionsHardwareAccelerators(s.options,hw),"hardware");
  Configure(s.options,gpu?"gpu_options":"xnnpack",gpu?"precision = 2\n":"num_threads = "+std::to_string(threads)+"\n");
  Check(LiteRtCreateCompiledModel(s.env,s.model,s.options,&s.compiled),"compile");
  bool fully=false;
#ifdef LAMI_HOST_CPU_ONLY
  if(gpu)throw std::runtime_error("This host validation binary is CPU only");
#else
  Check(LiteRtCompiledModelIsNonCpuFullyAccelerated(s.compiled,&fully),"delegation");
#endif
  if(gpu&&!fully)throw std::runtime_error("Full GPU delegation required");
  LiteRtParamIndex sig_count=0;Check(LiteRtGetNumModelSignatures(s.model,&sig_count),"signature count");
  if(sig_count!=1)throw std::runtime_error("Exactly one signature required");
  LiteRtSignature sig=nullptr;Check(LiteRtGetModelSignature(s.model,0,&sig),"signature");
  LiteRtParamIndex ni=0,no=0;Check(LiteRtGetNumSignatureInputs(sig,&ni),"input count");Check(LiteRtGetNumSignatureOutputs(sig,&no),"output count");
  if(ni!=15||no!=11)throw std::runtime_error("Expected 15 inputs and 11 outputs");
  std::vector<Binding> inputs(ni),outputs(no);Describe(s,sig,true,inputs);Describe(s,sig,false,outputs);
  std::vector<LiteRtTensorBuffer> ih(ni,nullptr),oh(no,nullptr);std::vector<std::unique_ptr<State>>states;
  const std::array<std::pair<const char*,size_t>,5> params={{{"embeddings",1024},{"cosine",128},{"sine",128},{"mask",32},{"write_mask",32}}};
  for(auto pair:params){auto i=Index(inputs,pair.first);if(inputs[i].bytes!=pair.second*4)throw std::runtime_error("Parameter size mismatch");
   Allocate(s,inputs[i].owned,inputs[i],inputs[i].req,false);ih[i]=inputs[i].owned.h;}
  size_t hidden=Index(outputs,"hidden");if(outputs[hidden].bytes!=4096)throw std::runtime_error("Hidden size mismatch");
  Allocate(s,outputs[hidden].owned,outputs[hidden],outputs[hidden].req,false);oh[hidden]=outputs[hidden].owned.h;
  for(const char*kind:{"k","v"})for(int layer=0;layer<5;++layer){
   std::string name=std::string("kv_cache_")+kind+"_"+std::to_string(layer);auto i=Index(inputs,name),o=Index(outputs,name);
   states.push_back(MakeState(s,i,o,inputs[i],outputs[o],gpu));}
  const auto load_ms=Ms(began);
  const size_t ei=Index(inputs,"embeddings"),ci=Index(inputs,"cosine"),si=Index(inputs,"sine"),mi=Index(inputs,"mask"),wi=Index(inputs,"write_mask");
  std::vector<float>hidden_values(frames*16*1024),reference(hidden_values.size()),kv_values,host_kv(10*32768);
  if(argc==10)kv_values.resize(frames*10*32768);
  std::array<std::array<float,32>,16> masks{},writes{};
  for(int p=0;p<16;++p){for(int q=0;q<32;++q)masks[p][q]=q<=p?0.f:-1e9f;writes[p][p]=1.f;}
  double repeat_max=0;
  std::cout<<std::setprecision(12)<<"{\"event\":\"open\",\"backend\":\""<<backend<<"\",\"model_sha256_asserted\":\""<<sha
   <<"\",\"fully_non_cpu\":"<<(fully?"true":"false")<<",\"resident_opencl_packed\":"<<(gpu?"true":"false")
   <<",\"state_banks\":3,\"state_payload_bytes\":1310720,\"load_ms\":"<<load_ms<<",\"frames\":"<<frames<<"}"<<std::endl;
  for(int run=0;run<=repeats;++run){
   double frame_total=0,write_total=0,invoke_total=0,read_total=0;std::vector<double>frame_ms;
   for(size_t f=0;f<frames;++f){
    auto frame_begin=Clock::now();
    if(roundtrip)std::fill(host_kv.begin(),host_kv.end(),0.f);
    for(int p=0;p<16;++p){
     auto w=Clock::now();const float*in=fixture.data()+f*frame_size+p*step_size;
     Write(ih[ei],in,1024);Write(ih[ci],in+1024,128);Write(ih[si],in+1152,128);
     Write(ih[mi],masks[p].data(),32);Write(ih[wi],writes[p].data(),32);write_total+=Ms(w);
     for(auto&state:states){ih[state->input]=state->banks[p==0?0:1+((p-1)&1)].h;oh[state->output]=state->banks[1+(p&1)].h;}
     if(roundtrip){auto copy=Clock::now();for(size_t n=0;n<states.size();++n)Write(ih[states[n]->input],host_kv.data()+n*32768,32768);write_total+=Ms(copy);}
     auto inv=Clock::now();Check(LiteRtRunCompiledModel(s.compiled,0,ni,ih.data(),no,oh.data()),"inference");invoke_total+=Ms(inv);
     auto read=Clock::now();Read(oh[hidden],hidden_values.data()+(f*16+p)*1024,1024);if(roundtrip)for(size_t n=0;n<states.size();++n)Read(oh[states[n]->output],host_kv.data()+n*32768,32768);read_total+=Ms(read);
    }
    frame_ms.push_back(Ms(frame_begin));frame_total+=frame_ms.back();
    if(run==repeats&&argc==10)for(size_t state=0;state<states.size();++state)
      Read(oh[states[state]->output],kv_values.data()+(f*10+state)*32768,32768);
   }
   for(size_t i=0;i<hidden_values.size();++i){if(!std::isfinite(hidden_values[i]))throw std::runtime_error("Nonfinite hidden");
    if(run>0)repeat_max=std::max(repeat_max,double(std::abs(hidden_values[i]-reference[i])));}
   if(run==0)reference=hidden_values;
   std::sort(frame_ms.begin(),frame_ms.end());
   double median=frame_ms.size()%2?frame_ms[frame_ms.size()/2]:(frame_ms[frame_ms.size()/2-1]+frame_ms[frame_ms.size()/2])/2;
   std::cout<<"{\"event\":\"replay\",\"run\":"<<run<<",\"frames\":"<<frames<<",\"steps\":"<<frames*16
    <<",\"total_ms\":"<<frame_total<<",\"median_frame_ms\":"<<median<<",\"mean_step_ms\":"<<frame_total/(frames*16)
    <<",\"parameter_write_ms\":"<<write_total<<",\"invoke_ms\":"<<invoke_total<<",\"hidden_read_ms\":"<<read_total
    <<",\"repeat_max_abs_hidden\":"<<repeat_max<<",\"kv_host_copy_in_timed_loop\":"<<(roundtrip?"true":"false")<<",\"frame_inputs\":\"captured teacher inputs, not autoregressive sampled feedback\"}"<<std::endl;
  }
  Save(argv[7],hidden_values);if(argc==10)Save(argv[9],kv_values);
  std::cout<<"{\"event\":\"complete\",\"hidden_floats\":"<<hidden_values.size()<<",\"kv_floats\":"<<kv_values.size()
   <<",\"repeat_max_abs_hidden\":"<<repeat_max<<"}"<<std::endl;
  return 0;
 }catch(const std::exception&e){std::cerr<<"ERROR "<<e.what()<<std::endl;return 1;}
}
