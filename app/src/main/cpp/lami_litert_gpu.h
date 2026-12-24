#pragma once

#include <dlfcn.h>
#include <cstdint>
#include <cstring>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

// Stable C ABI, resolved from the voice bundle's pinned runtime. Keep it local
// so the voice experiment can coexist with the chat runtime in one process.
namespace lami_litert {
using Handle = void*;
struct Layout {
  unsigned int rank : 7;
  unsigned int has_strides : 1;
  int32_t dimensions[8];
  uint32_t strides[8];
};
struct TensorType { int element_type; Layout layout; };
struct Value { int type; union { int64_t integer; const char* string; }; };
struct EnvironmentOption { int tag; Value value; };
static_assert(sizeof(TensorType) == 72);
static_assert(sizeof(EnvironmentOption) == 24);
inline void Check(int status, const char* what) {
  if (status) throw std::runtime_error(std::string("LiteRT ") + what + " status=" + std::to_string(status));
}
struct Api {
  struct CloseLibrary { void operator()(void* handle) const { dlclose(handle); } };
  using Library = std::unique_ptr<void, CloseLibrary>;
  static Library OpenLibrary(const std::string& path) {
    // LiteRT and its GPU accelerator install pthread cleanup callbacks. A
    // worker can run them after destroying its environment and closing these
    // handles. Keep the callback code mapped, while releasing model resources.
    auto handle = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL | RTLD_NODELETE);
    if (!handle) throw std::runtime_error(std::string("LiteRT dlopen: ") + dlerror());
    return Library(handle);
  }
  Library library;
  Library accelerator;
  explicit Api(const std::string& runtime_directory, bool load_accelerator = true)
      : library(OpenLibrary(runtime_directory + "/libLiteRt.so")),
        accelerator(load_accelerator ? OpenLibrary(runtime_directory + "/libLiteRtClGlAccelerator.so") : Library()) {}
  template<class Function> Function Symbol(const char* name) {
    auto result = reinterpret_cast<Function>(dlsym(library.get(),name));
    if (!result) throw std::runtime_error(std::string("Missing LiteRT symbol: ") + name);
    return result;
  }
#define LAMI_API(name, result, ...) result (*name)(__VA_ARGS__) = Symbol<result (*)(__VA_ARGS__)>("LiteRt" #name)
  LAMI_API(CreateEnvironment,int,int,const EnvironmentOption*,Handle*);
  LAMI_API(DestroyEnvironment,void,Handle);
  LAMI_API(CreateModelFromFile,int,Handle,const char*,Handle*);
  LAMI_API(DestroyModel,void,Handle);
  LAMI_API(CreateOptions,int,Handle*);
  LAMI_API(DestroyOptions,void,Handle);
  LAMI_API(SetOptionsHardwareAccelerators,int,Handle,int);
  LAMI_API(CreateOpaqueOptions,int,const char*,void*,void(*)(void*),Handle*);
  LAMI_API(AddOpaqueOptions,int,Handle,Handle);
  LAMI_API(DestroyOpaqueOptions,void,Handle);
  LAMI_API(CreateCompiledModel,int,Handle,Handle,Handle,Handle*);
  LAMI_API(DestroyCompiledModel,void,Handle);
  LAMI_API(CompiledModelIsNonCpuFullyAccelerated,int,Handle,bool*);
  LAMI_API(GetNumModelSignatures,int,Handle,size_t*);
  LAMI_API(GetModelSignature,int,Handle,size_t,Handle*);
  LAMI_API(GetNumSignatureInputs,int,Handle,size_t*);
  LAMI_API(GetNumSignatureOutputs,int,Handle,size_t*);
  LAMI_API(GetSignatureInputName,int,Handle,size_t,const char**);
  LAMI_API(GetSignatureInputTensorByIndex,int,Handle,size_t,Handle*);
  LAMI_API(GetSignatureOutputTensorByIndex,int,Handle,size_t,Handle*);
  LAMI_API(GetRankedTensorType,int,Handle,TensorType*);
  LAMI_API(GetCompiledModelInputBufferRequirements,int,Handle,size_t,size_t,Handle*);
  LAMI_API(GetCompiledModelOutputBufferRequirements,int,Handle,size_t,size_t,Handle*);
  LAMI_API(CreateManagedTensorBufferFromRequirements,int,Handle,const TensorType*,Handle,Handle*);
  LAMI_API(DestroyTensorBuffer,void,Handle);
  LAMI_API(GetTensorBufferPackedSize,int,Handle,size_t*);
  LAMI_API(LockTensorBuffer,int,Handle,void**,int);
  LAMI_API(UnlockTensorBuffer,int,Handle);
  LAMI_API(RunCompiledModel,int,Handle,size_t,size_t,Handle*,size_t,Handle*);
#undef LAMI_API
};
struct Buffer {
  Api& api;
  Handle handle = nullptr;
  size_t count = 0;
  explicit Buffer(Api& api) : api(api) {}
  ~Buffer() { if (handle) api.DestroyTensorBuffer(handle); }
  void Write(const float* values,size_t size) {
    if (size != count) throw std::runtime_error("LiteRT input size mismatch");
    void* pointer = nullptr;
    Check(api.LockTensorBuffer(handle,&pointer,1),"input lock");
    std::memcpy(pointer,values,size*sizeof(float));
    Check(api.UnlockTensorBuffer(handle),"input unlock");
  }
  void Read(std::vector<float>& values) {
    values.resize(count);
    void* pointer = nullptr;
    Check(api.LockTensorBuffer(handle,&pointer,0),"output lock");
    std::memcpy(values.data(),pointer,count*sizeof(float));
    Check(api.UnlockTensorBuffer(handle),"output unlock");
  }
};
class Model {
 public:
  explicit Model(Api& api) : api_(api) {}
  ~Model() {
    inputs.clear(); output.reset();
    if (compiled_) api_.DestroyCompiledModel(compiled_);
    if (options_) api_.DestroyOptions(options_);
    if (model_) api_.DestroyModel(model_);
    if (environment_) api_.DestroyEnvironment(environment_);
  }
  void Open(const std::string& runtime,const std::string& path,const std::vector<size_t>& counts,size_t output_count) {
    const EnvironmentOption environment_options[] = {{22,{8,{.string=runtime.c_str()}}},{24,{2,{.integer=2}}}};
    Check(api_.CreateEnvironment(2,environment_options,&environment_),"environment");
    Check(api_.CreateModelFromFile(environment_,path.c_str(),&model_),"model");
    Check(api_.CreateOptions(&options_),"options");
    Check(api_.SetOptionsHardwareAccelerators(options_,2),"GPU selection");
    char* precision = strdup("precision = 2\n");
    if (!precision) throw std::bad_alloc();
    Handle opaque = nullptr;
    auto status = api_.CreateOpaqueOptions("gpu_options",precision,free,&opaque);
    if (status) free(precision);
    Check(status,"FP32 options");
    status = api_.AddOpaqueOptions(options_,opaque);
    if (status) api_.DestroyOpaqueOptions(opaque);
    Check(status,"attach FP32 options");
    Check(api_.CreateCompiledModel(environment_,model_,options_,&compiled_),"compile");
    bool fully_non_cpu = false;
    Check(api_.CompiledModelIsNonCpuFullyAccelerated(compiled_,&fully_non_cpu),"full GPU delegation");
    if (!fully_non_cpu) throw std::runtime_error("Full GPU delegation is required");
    size_t signatures=0,ni=0,no=0;
    Handle signature=nullptr;
    Check(api_.GetNumModelSignatures(model_,&signatures),"signatures");
    if (signatures != 1) throw std::runtime_error("One LiteRT signature required");
    Check(api_.GetModelSignature(model_,0,&signature),"signature");
    Check(api_.GetNumSignatureInputs(signature,&ni),"inputs");
    Check(api_.GetNumSignatureOutputs(signature,&no),"outputs");
    if (ni != counts.size() || no != 1) throw std::runtime_error("Unexpected LiteRT bindings");
    for (size_t i=0;i<ni;++i) {
      const char* name=nullptr;
      Check(api_.GetSignatureInputName(signature,i,&name),"input name");
      if (std::string(name) != "args_"+std::to_string(i)) throw std::runtime_error("Unexpected LiteRT input name");
      inputs.push_back(Allocate(signature,true,i,counts[i]));
      input_handles_.push_back(inputs.back()->handle);
    }
    output=Allocate(signature,false,0,output_count);
  }
  void Run() {
    Handle outputs[] = {output->handle};
    Check(api_.RunCompiledModel(compiled_,0,input_handles_.size(),input_handles_.data(),1,outputs),"inference");
  }
  std::vector<std::unique_ptr<Buffer>> inputs;
  std::unique_ptr<Buffer> output;
 private:
  std::unique_ptr<Buffer> Allocate(Handle signature,bool input,size_t index,size_t expected) {
    Handle tensor=nullptr,requirements=nullptr;
    if (input) {
      Check(api_.GetSignatureInputTensorByIndex(signature,index,&tensor),"input tensor");
      Check(api_.GetCompiledModelInputBufferRequirements(compiled_,0,index,&requirements),"input requirements");
    } else {
      Check(api_.GetSignatureOutputTensorByIndex(signature,index,&tensor),"output tensor");
      Check(api_.GetCompiledModelOutputBufferRequirements(compiled_,0,index,&requirements),"output requirements");
    }
    TensorType type{};
    Check(api_.GetRankedTensorType(tensor,&type),"tensor type");
    if (type.element_type != 1) throw std::runtime_error("FP32 tensor required");
    size_t count=1;
    for (unsigned int i=0;i<type.layout.rank;++i) {
      if (type.layout.dimensions[i] <= 0 || count > expected / size_t(type.layout.dimensions[i]))
        throw std::runtime_error("Unexpected static LiteRT shape");
      count*=type.layout.dimensions[i];
    }
    if (count != expected) throw std::runtime_error("Unexpected LiteRT tensor size");
    auto buffer=std::make_unique<Buffer>(api_);buffer->count=count;
    Check(api_.CreateManagedTensorBufferFromRequirements(environment_,&type,requirements,&buffer->handle),"buffer");
    size_t bytes=0;
    Check(api_.GetTensorBufferPackedSize(buffer->handle,&bytes),"buffer size");
    if (bytes != count*sizeof(float)) throw std::runtime_error("Unexpected packed buffer");
    return buffer;
  }
  Api& api_;
  Handle environment_=nullptr,model_=nullptr,options_=nullptr,compiled_=nullptr;
  std::vector<Handle> input_handles_;
};
}  // namespace lami_litert
