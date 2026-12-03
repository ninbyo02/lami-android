#include <executorch/extension/module/module.h>
#include <executorch/extension/tensor/tensor_ptr.h>
#include <executorch/extension/threadpool/threadpool.h>
#include <executorch/runtime/core/evalue.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstring>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <map>
#include <numeric>
#include <stdexcept>
#include <string>
#include <vector>
#include <unistd.h>
namespace et = executorch;
using Clock = std::chrono::steady_clock;
using et::extension::module::Module;
using et::runtime::EValue;
static double ms(Clock::time_point a, Clock::time_point b) {return std::chrono::duration<double,std::milli>(b-a).count();}
static void require(bool condition, const char* message) {if(!condition)throw std::runtime_error(message);}
static std::vector<float> read_floats(const std::string& path) {
 std::ifstream f(path,std::ios::binary|std::ios::ate);require(bool(f),"Cannot open float fixture");auto n=f.tellg();
 require(n>0 && n%4==0 && n<=256*1024*1024,"Invalid float fixture length");
 std::vector<float> v(size_t(n)/4);f.seekg(0);f.read(reinterpret_cast<char*>(v.data()),n);require(bool(f),"Cannot read float fixture");
 for(float x:v)require(std::isfinite(x),"Nonfinite fixture");return v;
}
static void stats(std::ostream& out, std::vector<double> data) {
 require(!data.empty(),"Empty timing series");std::sort(data.begin(),data.end());size_t n=data.size();
 double median=n%2?data[n/2]:(data[n/2-1]+data[n/2])/2;
 out<<"{\"count\":"<<n<<",\"median_ms\":"<<median<<",\"p95_ms\":"<<data[size_t(std::ceil(.95*n))-1]<<",\"min_ms\":"<<data.front()<<",\"max_ms\":"<<data.back()<<"}";
}
int main(int argc,char**argv) {
 try {
  std::map<std::string,std::string> args;
  const std::vector<std::string> allowed{"--model","--inputs","--outputs","--report","--expected","--threads","--tail-codebooks","--warmup","--repeats","--atol","--rtol"};
  for(int i=1;i<argc;i+=2){require(i+1<argc,"Expected --key value pairs");require(std::find(allowed.begin(),allowed.end(),argv[i])!=allowed.end(),"Unknown option");require(!args.count(argv[i]),"Duplicate option");args[argv[i]]=argv[i+1];}
  const std::array<const char*,4> required{"--model","--inputs","--outputs","--report"};for(auto k:required)require(args.count(k),"Missing required path");
  const int threads=args.count("--threads")?std::stoi(args["--threads"]):4;
  const int books=args.count("--tail-codebooks")?std::stoi(args["--tail-codebooks"]):12;
  const int warmups=args.count("--warmup")?std::stoi(args["--warmup"]):2;
  const int repeats=args.count("--repeats")?std::stoi(args["--repeats"]):5;
  const double atol=args.count("--atol")?std::stod(args["--atol"]):1e-3,rtol=args.count("--rtol")?std::stod(args["--rtol"]):1e-4;
  require(threads==1||threads==2||threads==4,"Expected 1, 2, or 4 threads");
  require(books==12||books==14,"Expected 12 or 14 tail codebooks");
  require(warmups>=0&&warmups<=20&&repeats>=1&&repeats<=100,"Invalid iteration count");
  require(std::isfinite(atol)&&std::isfinite(rtol)&&atol>=0&&rtol>=0,"Invalid tolerance");
  const auto fixture=read_floats(args["--inputs"]);require(fixture.size()%3072==0,"Expected 3x1024 floats per fixture row");
  const size_t rows=fixture.size()/3072,output_floats=size_t(books)*2048;require(rows<=4096,"Too many fixture rows");
  std::vector<float> expected;if(args.count("--expected")){expected=read_floats(args["--expected"]);require(expected.size()==rows*output_floats,"Expected-logit size mismatch");}
  auto* pool=et::extension::threadpool::get_threadpool();
  require(pool&&pool->_unsafe_reset_threadpool(threads)&&pool->get_thread_count()==size_t(threads),"Threadpool setup failed");
  const auto load_begin=Clock::now();Module module(args["--model"],Module::LoadMode::Mmap);
  auto status=module.load_method("forward");require(status==et::runtime::Error::Ok,"Cannot load forward method");const double load_ms=ms(load_begin,Clock::now());
  std::array<std::array<float,1024>,3> inputs{};
  auto t0=et::extension::make_tensor_ptr({1,1024},inputs[0].data());
  auto t1=et::extension::make_tensor_ptr({1,1024},inputs[1].data());
  auto t2=et::extension::make_tensor_ptr({1,1024},inputs[2].data());
  const std::vector<EValue> values{*t0,*t1,*t2};std::vector<float> copied(output_floats);
  std::vector<double> forward_times,roundtrip_times;double first_ms=0;
  std::ofstream output(args["--outputs"],std::ios::binary);require(bool(output),"Cannot write outputs");
  double maximum=0,delta_squared=0,reference_squared=0;size_t outside=0,top1_matches=0;
  auto step=[&](size_t row,bool save,bool measure) {
   auto begin=Clock::now();for(size_t i=0;i<3;++i)std::copy_n(fixture.data()+row*3072+i*1024,1024,inputs[i].data());
   auto forward_begin=Clock::now();auto result=module.forward(values);auto forward_end=Clock::now();
   require(result.ok()&&result->size()==1,"Expected one forward output");require(result->at(0).isTensor(),"Expected tensor output");
   const auto tensor=result->at(0).toTensor();
   require(tensor.scalar_type()==et::aten::ScalarType::Float&&tensor.dim()==3&&tensor.size(0)==1&&tensor.size(1)==books&&tensor.size(2)==2048&&size_t(tensor.numel())==output_floats,"Unexpected FP32 output shape");
   require(tensor.strides()[2]==1&&tensor.strides()[1]==2048,"Expected contiguous logits");
   std::copy_n(tensor.const_data_ptr<float>(),output_floats,copied.data());for(float x:copied)require(std::isfinite(x),"Nonfinite model output");
   auto end=Clock::now();if(measure){forward_times.push_back(ms(forward_begin,forward_end));roundtrip_times.push_back(ms(begin,end));}
   if(save){
    if(row==0)first_ms=ms(begin,end);
    output.write(reinterpret_cast<const char*>(copied.data()),copied.size()*sizeof(float));require(bool(output),"Cannot save output");
    if(!expected.empty()){
     const float* ref=expected.data()+row*output_floats;
     for(size_t i=0;i<output_floats;++i){double diff=std::abs(double(copied[i])-ref[i]);maximum=std::max(maximum,diff);delta_squared+=diff*diff;reference_squared+=double(ref[i])*ref[i];outside+=diff>atol+rtol*std::abs(double(ref[i]));}
     for(int b=0;b<books;++b){auto a=copied.data()+b*2048;auto e=ref+b*2048;top1_matches+=(std::max_element(a,a+2048)-a)==(std::max_element(e,e+2048)-e);}
    }
   }
  };
  for(size_t row=0;row<rows;++row)step(row,true,false);output.close();
  for(int repeat=0;repeat<warmups;++repeat)for(size_t row=0;row<rows;++row)step(row,false,false);
  for(int repeat=0;repeat<repeats;++repeat)for(size_t row=0;row<rows;++row)step(row,false,true);
  std::ofstream report(args["--report"]);require(bool(report),"Cannot write report");report<<std::setprecision(10);
  report<<"{\"passed\":"<<(outside==0?"true":"false")<<",\"pid\":"<<getpid()<<",\"scope\":\"Student PTE forward/copy/finite checks only; not model voice quality or full TTS\",\"threads\":"<<threads<<",\"tail_codebooks\":"<<books<<",\"fixture_rows\":"<<rows<<",\"warmup_rounds\":"<<warmups<<",\"timed_rounds\":"<<repeats<<",\"load_ms\":"<<load_ms<<",\"first_checked_roundtrip_ms\":"<<first_ms<<",\"output_shape\":[1,"<<books<<",2048],\"forward\":";
  stats(report,forward_times);report<<",\"checked_roundtrip\":";stats(report,roundtrip_times);
  report<<",\"timing_scope\":\"Forward excludes input copies and output checks; checked_roundtrip includes 3 input copies, forward, output copy and finite scan; file IO excluded\",\"expected_present\":"<<(!expected.empty()?"true":"false");
  if(!expected.empty())report<<",\"expected_comparison\":{\"max_abs\":"<<maximum<<",\"relative_l2\":"<<std::sqrt(delta_squared/std::max(reference_squared,1e-300))<<",\"outside_tolerance\":"<<outside<<",\"atol\":"<<atol<<",\"rtol\":"<<rtol<<",\"top1_matches\":"<<top1_matches<<",\"top1_comparisons\":"<<rows*books<<"}";
  report<<"}\n";report.close();std::cout<<"completed rows="<<rows<<" threads="<<threads<<" passed="<<(outside==0)<<'\n';return outside==0?0:3;
 }catch(const std::exception& e){std::cerr<<"student_benchmark: "<<e.what()<<'\n';return 2;}
}
