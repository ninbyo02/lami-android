#define CL_TARGET_OPENCL_VERSION 120
#include <CL/cl.h>
#include <dlfcn.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>
using Clock=std::chrono::steady_clock;
double ms(Clock::time_point t){return std::chrono::duration<double,std::milli>(Clock::now()-t).count();}
void ck(cl_int e,const char*op){if(e!=CL_SUCCESS)throw std::runtime_error(std::string(op)+" status="+std::to_string(e));}
#define FUNCS(X) X(clGetPlatformIDs) X(clGetDeviceIDs) X(clGetDeviceInfo) X(clCreateContext) X(clCreateCommandQueue) X(clCreateProgramWithSource) X(clBuildProgram) X(clGetProgramBuildInfo) X(clCreateKernel) X(clCreateBuffer) X(clSetKernelArg) X(clEnqueueNDRangeKernel) X(clEnqueueWriteBuffer) X(clEnqueueReadBuffer) X(clFinish) X(clReleaseMemObject) X(clReleaseKernel) X(clReleaseProgram) X(clReleaseCommandQueue) X(clReleaseContext) X(clGetEventProfilingInfo) X(clReleaseEvent)
struct Api{
 void*lib=nullptr;
 #define DECL(n) decltype(&n) n=nullptr;
 FUNCS(DECL)
 #undef DECL
 void open(const char*path){lib=dlopen(path,RTLD_NOW|RTLD_LOCAL);if(!lib)throw std::runtime_error(dlerror());
 #define LOAD(n) n=reinterpret_cast<decltype(n)>(dlsym(lib,#n));if(!n)throw std::runtime_error("Missing " #n);
 FUNCS(LOAD)
 #undef LOAD
 }
 ~Api(){if(lib)dlclose(lib);}
};
struct Layer{cl_mem norm,qkv,qn,kn,out,fn,gate,down;};
struct Engine{
 Api a;cl_device_id dev=nullptr;cl_context ctx=nullptr;cl_command_queue queue=nullptr;cl_program program=nullptr;
 cl_kernel norm_kernel=nullptr,gemv_kernel=nullptr,gate_kernel=nullptr,attention_kernel=nullptr;
 std::vector<cl_mem>memory;std::array<Layer,5>layers;cl_mem final_norm=nullptr;
 cl_mem h=nullptr,norm=nullptr,qkv=nullptr,attn=nullptr,gate=nullptr,rotary=nullptr,kcache=nullptr,vcache=nullptr;
 int batch=1,lanes=32;std::string device_name,weight_storage="bf16_lossless";double compile_ms=0,weight_ms=0;
 bool profile=false;std::vector<std::pair<cl_kernel,cl_event>> events;std::array<double,4> gpu_ms{};double enqueue_ms=0,read_ms=0;
 ~Engine(){if(queue)a.clFinish(queue);for(auto m:memory)a.clReleaseMemObject(m);
 for(auto k:{norm_kernel,gemv_kernel,gate_kernel,attention_kernel})if(k)a.clReleaseKernel(k);
 if(program)a.clReleaseProgram(program);if(queue)a.clReleaseCommandQueue(queue);if(ctx)a.clReleaseContext(ctx);}
 cl_mem alloc(size_t bytes,void*data=nullptr,bool immutable=false){cl_int e;cl_mem m=a.clCreateBuffer(ctx,(immutable?CL_MEM_READ_ONLY:CL_MEM_READ_WRITE)|(data?CL_MEM_COPY_HOST_PTR:0),bytes,data,&e);ck(e,"buffer");memory.push_back(m);return m;}
 template<class T>void arg(cl_kernel k,int index,const T&v){ck(a.clSetKernelArg(k,index,sizeof(T),&v),"arg");}
 void dispatch(cl_kernel k,size_t global,size_t local){cl_event event=nullptr;ck(a.clEnqueueNDRangeKernel(queue,k,1,nullptr,&global,&local,0,nullptr,profile?&event:nullptr),"dispatch");if(event)events.push_back({k,event});}
 cl_mem block(std::ifstream&in,size_t expected){uint64_t bytes=0;in.read(reinterpret_cast<char*>(&bytes),8);
  if(bytes!=expected)throw std::runtime_error("Unexpected weight block size");std::vector<char>b(bytes);in.read(b.data(),b.size());
  if(!in)throw std::runtime_error("Truncated weights");return alloc(bytes,b.data(),true);}
 void open(const char*library,const char*source,const char*weights,int streams,int subgroup){
  batch=streams;lanes=subgroup;if((batch!=1&&batch!=2)||(lanes!=16&&lanes!=32&&lanes!=64))throw std::runtime_error("Invalid batch/lanes");
  a.open(library);cl_uint count=0;ck(a.clGetPlatformIDs(0,nullptr,&count),"platform count");std::vector<cl_platform_id>platforms(count);
  ck(a.clGetPlatformIDs(count,platforms.data(),nullptr),"platforms");
  for(auto p:platforms){cl_uint n=0;cl_int e=a.clGetDeviceIDs(p,CL_DEVICE_TYPE_GPU,1,&dev,&n);if(e==CL_SUCCESS&&n)break;dev=nullptr;}
  if(!dev)throw std::runtime_error("No OpenCL GPU");
  char name[512]{};ck(a.clGetDeviceInfo(dev,CL_DEVICE_NAME,sizeof(name),name,nullptr),"device name");device_name=name;cl_device_fp_config config=0;ck(a.clGetDeviceInfo(dev,CL_DEVICE_SINGLE_FP_CONFIG,sizeof(config),&config,nullptr),"fpconfig");std::cout<<"OPENCL_SINGLE_FP_CONFIG "<<config<<std::endl;
  cl_int e;ctx=a.clCreateContext(nullptr,1,&dev,nullptr,nullptr,&e);ck(e,"context");
  profile=std::getenv("CP_PROFILE")!=nullptr;queue=a.clCreateCommandQueue(ctx,dev,profile?CL_QUEUE_PROFILING_ENABLE:0,&e);ck(e,"queue");
  std::ifstream f(source);std::string text((std::istreambuf_iterator<char>(f)),{});if(text.empty())throw std::runtime_error("Missing kernel source");
  const char*s=text.data();size_t length=text.size();auto began=Clock::now();
  program=a.clCreateProgramWithSource(ctx,1,&s,&length,&e);ck(e,"program");
  std::string opts="-cl-std=CL1.2 -D BATCH="+std::to_string(batch)+" -D LANES="+std::to_string(lanes);
  e=a.clBuildProgram(program,1,&dev,opts.c_str(),nullptr,nullptr);
  if(e!=CL_SUCCESS){size_t bytes=0;a.clGetProgramBuildInfo(program,dev,CL_PROGRAM_BUILD_LOG,0,nullptr,&bytes);std::vector<char>log(bytes+1);
   a.clGetProgramBuildInfo(program,dev,CL_PROGRAM_BUILD_LOG,bytes,log.data(),nullptr);throw std::runtime_error(std::string("build: ")+log.data());}
  auto kernel=[&](const char*n){cl_kernel k=a.clCreateKernel(program,n,&e);ck(e,n);return k;};
  norm_kernel=kernel("rms");gemv_kernel=kernel("gemv");gate_kernel=kernel("gate_up");attention_kernel=kernel("attend");
  compile_ms=ms(began);began=Clock::now();std::ifstream in(weights,std::ios::binary);char magic[8];in.read(magic,8);
  if(!in||(memcmp(magic,"LCPCL001",8)&&memcmp(magic,"LCPCF016",8)))throw std::runtime_error("Invalid weight format");if(!memcmp(magic,"LCPCF016",8))weight_storage="fp16_from_bf16_audited";
  for(auto&l:layers){l.norm=block(in,1024*4);l.qkv=block(in,4096*1024*2);l.qn=block(in,128*4);l.kn=block(in,128*4);
   l.out=block(in,1024*2048*2);l.fn=block(in,1024*4);l.gate=block(in,3072*2*1024*2);l.down=block(in,1024*3072*2);}
  final_norm=block(in,1024*4);if(in.peek()!=std::ifstream::traits_type::eof())throw std::runtime_error("Trailing weights");
  h=alloc(batch*1024*4);norm=alloc(batch*1024*4);qkv=alloc(batch*4096*4);attn=alloc(batch*2048*4);gate=alloc(batch*3072*4);rotary=alloc(batch*256*4);
  std::vector<float>zero(batch*5*8*16*128,0);kcache=alloc(zero.size()*4,zero.data());vcache=alloc(zero.size()*4,zero.data());
  ck(a.clFinish(queue),"load finish");weight_ms=ms(began);
 }
 void rms(cl_mem x,cl_mem w,cl_mem y){arg(norm_kernel,0,x);arg(norm_kernel,1,w);arg(norm_kernel,2,y);dispatch(norm_kernel,batch*256,256);}
 void gemv(cl_mem x,cl_mem w,cl_mem y,int width,int rows,cl_mem residual,bool add){
  int flag=add?1:0;arg(gemv_kernel,0,x);arg(gemv_kernel,1,w);arg(gemv_kernel,2,y);arg(gemv_kernel,3,width);arg(gemv_kernel,4,rows);arg(gemv_kernel,5,residual);arg(gemv_kernel,6,flag);dispatch(gemv_kernel,rows*lanes,128);}
 void step(const float*input,const float*rope,int pos,float*output){auto began=Clock::now();
  ck(a.clEnqueueWriteBuffer(queue,h,CL_FALSE,0,batch*1024*4,input,0,nullptr,nullptr),"hidden upload");
  ck(a.clEnqueueWriteBuffer(queue,rotary,CL_FALSE,0,batch*256*4,rope,0,nullptr,nullptr),"rotary upload");
  for(int i=0;i<5;++i){auto&l=layers[i];rms(h,l.norm,norm);gemv(norm,l.qkv,qkv,1024,4096,h,false);
   arg(attention_kernel,0,qkv);arg(attention_kernel,1,l.qn);arg(attention_kernel,2,l.kn);arg(attention_kernel,3,rotary);
   arg(attention_kernel,4,kcache);arg(attention_kernel,5,vcache);arg(attention_kernel,6,attn);arg(attention_kernel,7,i);arg(attention_kernel,8,pos);
   dispatch(attention_kernel,batch*16*128,128);gemv(attn,l.out,h,2048,1024,h,true);rms(h,l.fn,norm);
   arg(gate_kernel,0,norm);arg(gate_kernel,1,l.gate);arg(gate_kernel,2,gate);dispatch(gate_kernel,3072*lanes,128);
   gemv(gate,l.down,h,3072,1024,h,true);}
  rms(h,final_norm,norm);enqueue_ms+=ms(began);began=Clock::now();ck(a.clEnqueueReadBuffer(queue,norm,CL_TRUE,0,batch*1024*4,output,0,nullptr,nullptr),"hidden read");read_ms+=ms(began);
  for(auto pair:events){cl_ulong start=0,end=0;ck(a.clGetEventProfilingInfo(pair.second,CL_PROFILING_COMMAND_START,sizeof(start),&start,nullptr),"profile start");ck(a.clGetEventProfilingInfo(pair.second,CL_PROFILING_COMMAND_END,sizeof(end),&end,nullptr),"profile end");int index=pair.first==norm_kernel?0:pair.first==gemv_kernel?1:pair.first==gate_kernel?2:3;gpu_ms[index]+=(end-start)*1e-6;a.clReleaseEvent(pair.second);}events.clear();
 }
};
void save(const char*path,const std::vector<float>&v){std::ofstream f(path,std::ios::binary|std::ios::trunc);f.write(reinterpret_cast<const char*>(v.data()),v.size()*4);if(!f)throw std::runtime_error("Output write failed");}
int main(int argc,char**argv){
 if(argc!=9){std::cerr<<"Usage: custom-cp OPENCL_LIB KERNEL_CL WEIGHTS_BIN INPUT_F32 OUTPUT_F32 REPEATS BATCH LANES\n";return 2;}
 try{int repeats=std::stoi(argv[6]),batch=std::stoi(argv[7]),lanes=std::stoi(argv[8]);if(repeats<1||repeats>20)throw std::runtime_error("Invalid repeats");
  std::ifstream in(argv[4],std::ios::binary|std::ios::ate);auto size=in.tellg();if(size<=0||size_t(size)%(16*1280*4))throw std::runtime_error("Invalid capture size");
  std::vector<float>fixture(size_t(size)/4);in.seekg(0);in.read(reinterpret_cast<char*>(fixture.data()),size);for(float v:fixture)if(!std::isfinite(v))throw std::runtime_error("Nonfinite input");
  size_t frames=fixture.size()/(16*1280);if(frames%batch)throw std::runtime_error("Frames must be divisible by batch");
  Engine e;auto began=Clock::now();e.open(argv[1],argv[2],argv[3],batch,lanes);
  std::cout<<std::setprecision(12)<<"{\"event\":\"open\",\"device\":\""<<e.device_name<<"\",\"batch\":"<<batch<<",\"lanes\":"<<lanes<<",\"weight_storage\":\""<<e.weight_storage<<"\",\"arithmetic\":\"fp32\",\"load_ms\":"<<ms(began)<<",\"compile_ms\":"<<e.compile_ms<<",\"weight_upload_ms\":"<<e.weight_ms<<"}"<<std::endl;
  std::vector<float>output(frames*16*1024),reference(output.size()),h(batch*1024),rope(batch*256),hidden(batch*1024);double repeat_error=0;
  for(int run=0;run<=repeats;++run){std::vector<double>times;double total=0;
   for(size_t frame=0;frame<frames;frame+=batch){auto start=Clock::now();
    for(int p=0;p<16;++p){for(int b=0;b<batch;++b){const float*x=fixture.data()+((frame+b)*16+p)*1280;memcpy(h.data()+b*1024,x,1024*4);memcpy(rope.data()+b*256,x+1024,256*4);}
     e.step(h.data(),rope.data(),p,hidden.data());for(int b=0;b<batch;++b)memcpy(output.data()+((frame+b)*16+p)*1024,hidden.data()+b*1024,1024*4);}
    times.push_back(ms(start));total+=times.back();}
   for(size_t i=0;i<output.size();++i){if(!std::isfinite(output[i]))throw std::runtime_error("Nonfinite output");if(run)repeat_error=std::max(repeat_error,double(std::abs(output[i]-reference[i])));}
   if(!run)reference=output;std::sort(times.begin(),times.end());double med=times.size()%2?times[times.size()/2]:(times[times.size()/2-1]+times[times.size()/2])/2;
   std::cout<<"{\"event\":\"replay\",\"run\":"<<run<<",\"frames\":"<<frames<<",\"batch\":"<<batch<<",\"total_ms\":"<<total<<",\"median_group_ms\":"<<med<<",\"mean_frame_ms\":"<<total/frames<<",\"repeat_max_abs_hidden\":"<<repeat_error<<"}"<<std::endl;
  }save(argv[5],output);std::cout<<"PROFILE_TOTAL enqueue_ms="<<e.enqueue_ms<<" read_ms="<<e.read_ms<<" rms="<<e.gpu_ms[0]<<" gemv="<<e.gpu_ms[1]<<" gate="<<e.gpu_ms[2]<<" attention="<<e.gpu_ms[3]<<std::endl;return 0;
 }catch(const std::exception&e){std::cerr<<"ERROR "<<e.what()<<std::endl;return 1;}
}
