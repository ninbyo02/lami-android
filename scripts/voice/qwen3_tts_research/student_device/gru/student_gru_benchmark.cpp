#include <executorch/extension/module/module.h>
#include <executorch/extension/tensor/tensor_ptr.h>
#include <executorch/extension/threadpool/threadpool.h>
#include <executorch/runtime/core/evalue.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <map>
#include <memory>
#include <numeric>
#include <stdexcept>
#include <string>
#include <vector>
#include <unistd.h>
namespace et = executorch;
using Clock = std::chrono::steady_clock;
using et::extension::module::Module;
using et::runtime::EValue;
static double ms(Clock::time_point a, Clock::time_point b) { return std::chrono::duration<double,std::milli>(b-a).count(); }
static void require(bool condition,const char* message) { if(!condition) throw std::runtime_error(message); }
static std::vector<float> read_floats(const std::string& path) {
 std::ifstream f(path,std::ios::binary|std::ios::ate); require(bool(f),"Cannot open float fixture"); auto n=f.tellg();
 require(n>0&&n%4==0&&n<=256*1024*1024,"Invalid float fixture length");
 std::vector<float> v(size_t(n)/4); f.seekg(0); f.read(reinterpret_cast<char*>(v.data()),n); require(bool(f),"Cannot read float fixture");
 for(float x:v) require(std::isfinite(x),"Nonfinite fixture"); return v;
}
static void stats(std::ostream& out,std::vector<double> data) {
 require(!data.empty(),"Empty timing series"); std::sort(data.begin(),data.end()); size_t n=data.size();
 double median=n%2?data[n/2]:(data[n/2-1]+data[n/2])/2;
 out<<"{\"count\":"<<n<<",\"median_ms\":"<<median<<",\"p95_ms\":"<<data[size_t(std::ceil(.95*n))-1]<<",\"min_ms\":"<<data.front()<<",\"max_ms\":"<<data.back()<<"}";
}
static const float* checked_tensor(const EValue& value,int width) {
 require(value.isTensor(),"Expected tensor output"); const auto t=value.toTensor();
 require(t.scalar_type()==et::aten::ScalarType::Float&&t.dim()==2&&t.size(0)==1&&t.size(1)==width&&t.numel()==width,"Unexpected FP32 output shape");
 require(t.strides()[1]==1,"Expected contiguous output"); const auto* p=t.const_data_ptr<float>();
 for(int i=0;i<width;++i) require(std::isfinite(p[i]),"Nonfinite model output"); return p;
}
struct Comparison {
 double maximum=0,delta_squared=0,reference_squared=0;
 size_t outside=0,top1_matches=0,top1_comparisons=0;
 void add(const std::vector<float>& got,const float* ref,double atol,double rtol,int vocab=0) {
  for(size_t i=0;i<got.size();++i) { double delta=std::abs(double(got[i])-ref[i]); maximum=std::max(maximum,delta); delta_squared+=delta*delta; reference_squared+=double(ref[i])*ref[i]; outside+=delta>atol+rtol*std::abs(double(ref[i])); }
  if(vocab) for(size_t off=0;off<got.size();off+=vocab) { const float *g=got.data()+off,*e=ref+off; top1_matches+=(std::max_element(g,g+vocab)-g)==(std::max_element(e,e+vocab)-e); ++top1_comparisons; }
 }
 void json(std::ostream& out,double atol,double rtol) const {
  out<<"{\"max_abs\":"<<maximum<<",\"relative_l2\":"<<std::sqrt(delta_squared/std::max(reference_squared,1e-300))<<",\"outside_tolerance\":"<<outside<<",\"atol\":"<<atol<<",\"rtol\":"<<rtol<<",\"top1_matches\":"<<top1_matches<<",\"top1_comparisons\":"<<top1_comparisons<<"}";
 }
};
int main(int argc,char** argv) {
 try {
  const std::vector<std::string> allowed{"--model-dir","--inputs","--embeddings","--output-logits","--output-states","--report","--expected-logits","--expected-states","--threads","--steps","--warmup","--repeats","--atol","--rtol"};
  std::map<std::string,std::string> args;
  for(int i=1;i<argc;i+=2) { require(i+1<argc,"Expected --key value pairs"); require(std::find(allowed.begin(),allowed.end(),argv[i])!=allowed.end(),"Unknown option"); require(!args.count(argv[i]),"Duplicate option"); args[argv[i]]=argv[i+1]; }
  for(auto key:{"--model-dir","--inputs","--embeddings","--output-logits","--output-states","--report"}) require(args.count(key),"Missing required path");
  const int threads=args.count("--threads")?std::stoi(args["--threads"]):4,steps=args.count("--steps")?std::stoi(args["--steps"]):14;
  const int warmups=args.count("--warmup")?std::stoi(args["--warmup"]):2,repeats=args.count("--repeats")?std::stoi(args["--repeats"]):5;
  const double atol=args.count("--atol")?std::stod(args["--atol"]):.001,rtol=args.count("--rtol")?std::stod(args["--rtol"]):.0001;
  require(threads==1||threads==2||threads==4,"Expected 1, 2, or 4 threads"); require(steps==12||steps==14,"Expected 12 or 14 tail steps");
  require(warmups>=0&&warmups<=20&&repeats>=1&&repeats<=100,"Invalid iteration count"); require(std::isfinite(atol)&&std::isfinite(rtol)&&atol>=0&&rtol>=0,"Invalid tolerance");
  const auto inputs=read_floats(args["--inputs"]),embeddings=read_floats(args["--embeddings"]);
  require(inputs.size()%3072==0,"Expected 3072 init floats per row"); const size_t rows=inputs.size()/3072,logit_count=size_t(steps)*2048,state_count=size_t(steps+1)*256;
  require(rows<=4096&&embeddings.size()==rows*steps*1024,"Embedding fixture size mismatch");
  std::vector<float> expected_logits,expected_states;
  if(args.count("--expected-logits")) { expected_logits=read_floats(args["--expected-logits"]); require(expected_logits.size()==rows*logit_count,"Reference logits size mismatch"); }
  if(args.count("--expected-states")) { expected_states=read_floats(args["--expected-states"]); require(expected_states.size()==rows*state_count,"Reference states size mismatch"); }
  auto* pool=et::extension::threadpool::get_threadpool(); require(pool&&pool->_unsafe_reset_threadpool(threads)&&pool->get_thread_count()==size_t(threads),"Threadpool setup failed");
  std::vector<std::unique_ptr<Module>> modules; std::vector<double> module_load_times;
  auto load_begin=Clock::now();
  for(int i=-1;i<steps;++i) {
   auto begin=Clock::now(); auto name=i<0?"/init.pte":"/step-"+std::to_string(i)+".pte";
   auto module=std::make_unique<Module>(args["--model-dir"]+name,Module::LoadMode::Mmap);
   require(module->load_method("forward")==et::runtime::Error::Ok,"Cannot load forward method");
   modules.push_back(std::move(module)); module_load_times.push_back(ms(begin,Clock::now()));
  }
  const double load_ms=ms(load_begin,Clock::now());
  std::array<std::array<float,1024>,3> init_inputs{}; std::array<float,1024> embedding{}; std::array<float,256> state{};
  auto i0=et::extension::make_tensor_ptr({1,1024},init_inputs[0].data()),i1=et::extension::make_tensor_ptr({1,1024},init_inputs[1].data()),i2=et::extension::make_tensor_ptr({1,1024},init_inputs[2].data());
  auto ts=et::extension::make_tensor_ptr({1,256},state.data()),te=et::extension::make_tensor_ptr({1,1024},embedding.data());
  const std::vector<EValue> init_values{*i0,*i1,*i2},step_values{*ts,*te};
  std::vector<float> logits(logit_count),states(state_count);
  std::vector<double> init_times,step_sum_times,forward_sum_times,chain_times; std::vector<std::vector<double>> per_step(steps);
  Comparison logit_comparison,state_comparison; double first_ms=0;
  std::ofstream out_logits(args["--output-logits"],std::ios::binary),out_states(args["--output-states"],std::ios::binary); require(bool(out_logits)&&bool(out_states),"Cannot write output files");
  auto chain=[&](size_t row,bool save,bool measure) {
   auto begin=Clock::now();
   for(size_t i=0;i<3;++i) std::copy_n(inputs.data()+row*3072+i*1024,1024,init_inputs[i].data());
   auto init_begin=Clock::now(); auto initial=modules[0]->forward(init_values); auto init_end=Clock::now();
   require(initial.ok()&&initial->size()==1,"Expected one init output"); std::copy_n(checked_tensor(initial->at(0),256),256,state.data()); std::copy_n(state.data(),256,states.data());
   double step_sum=0;
   for(int step=0;step<steps;++step) {
    std::copy_n(embeddings.data()+(row*steps+step)*1024,1024,embedding.data());
    auto step_begin=Clock::now(); auto result=modules[step+1]->forward(step_values); auto step_end=Clock::now();
    require(result.ok()&&result->size()==2,"Expected logits and state step outputs");
    std::copy_n(checked_tensor(result->at(0),2048),2048,logits.data()+step*2048);
    std::copy_n(checked_tensor(result->at(1),256),256,state.data()); std::copy_n(state.data(),256,states.data()+(step+1)*256);
    const double elapsed=ms(step_begin,step_end); step_sum+=elapsed; if(measure) per_step[step].push_back(elapsed);
   }
   auto end=Clock::now(); double init_elapsed=ms(init_begin,init_end);
   if(measure) { init_times.push_back(init_elapsed); step_sum_times.push_back(step_sum); forward_sum_times.push_back(init_elapsed+step_sum); chain_times.push_back(ms(begin,end)); }
   if(save) {
    if(row==0) first_ms=ms(begin,end);
    out_logits.write(reinterpret_cast<const char*>(logits.data()),logits.size()*sizeof(float)); out_states.write(reinterpret_cast<const char*>(states.data()),states.size()*sizeof(float)); require(bool(out_logits)&&bool(out_states),"Cannot save outputs");
    if(!expected_logits.empty()) logit_comparison.add(logits,expected_logits.data()+row*logit_count,atol,rtol,2048);
    if(!expected_states.empty()) state_comparison.add(states,expected_states.data()+row*state_count,atol,rtol);
   }
  };
  for(size_t row=0;row<rows;++row) chain(row,true,false); out_logits.close(); out_states.close();
  for(int repeat=0;repeat<warmups;++repeat) for(size_t row=0;row<rows;++row) chain(row,false,false);
  for(int repeat=0;repeat<repeats;++repeat) for(size_t row=0;row<rows;++row) chain(row,false,true);
  const bool passed=logit_comparison.outside==0&&state_comparison.outside==0;
  std::ofstream report(args["--report"]); require(bool(report),"Cannot write report"); report<<std::setprecision(10);
  report<<"{\"passed\":"<<(passed?"true":"false")<<",\"pid\":"<<getpid()<<",\"scope\":\"Full init plus sequential GRU state feedback; teacher previous-code embeddings; no sampler, embedding lookup, or TTS audio\",\"threads\":"<<threads<<",\"tail_steps\":"<<steps<<",\"fixture_rows\":"<<rows<<",\"warmup_rounds\":"<<warmups<<",\"timed_rounds\":"<<repeats<<",\"load_ms\":"<<load_ms<<",\"module_load_ms\":[";
  for(size_t i=0;i<module_load_times.size();++i) { if(i)report<<',';report<<module_load_times[i]; } report<<"],\"first_checked_chain_ms\":"<<first_ms<<",\"init_forward\":";stats(report,init_times);
  report<<",\"step_forward_sum\":";stats(report,step_sum_times);report<<",\"all_forward_sum\":";stats(report,forward_sum_times);report<<",\"checked_chain\":";stats(report,chain_times);
  report<<",\"per_step_forward\":[";for(int i=0;i<steps;++i){if(i)report<<',';stats(report,per_step[i]);}report<<"],\"timing_scope\":\"checked_chain measures actual init plus all steps with copies, state feedback, shape and finite checks; file IO and reference comparisons excluded\",\"expected_logits_present\":"<<(!expected_logits.empty()?"true":"false")<<",\"expected_states_present\":"<<(!expected_states.empty()?"true":"false");
  if(!expected_logits.empty()){report<<",\"logit_comparison\":";logit_comparison.json(report,atol,rtol);}if(!expected_states.empty()){report<<",\"state_comparison\":";state_comparison.json(report,atol,rtol);}
  report<<"}\n";report.close();std::cout<<"completed rows="<<rows<<" steps="<<steps<<" threads="<<threads<<" passed="<<passed<<'\n';return passed?0:3;
 }catch(const std::exception& e) { std::cerr<<"student_gru_benchmark: "<<e.what()<<'\n';return 2; }
}
