#include <dlfcn.h>
#include <stdint.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>
#include <cstddef>

struct Recording {
    const int16_t* pcm;
    void* owner;
    uint32_t samples;
    uint32_t reserved;
};

// The vendor's feature buffer owns a nested vector. Destruction is delegated
// to the matching device library's exported destructor.
struct FeatureBuffer {
    uint64_t frames;
    uint64_t capacity;
    void* data;
    ~FeatureBuffer() {}
};
static_assert(sizeof(Recording) == 24 && sizeof(FeatureBuffer) == 24);

template <class Function>
Function symbol(void* lib, const char* name) {
    auto value = reinterpret_cast<Function>(dlsym(lib, name));
    if (!value) {
        std::fprintf(stderr, "Missing symbol %s: %s\n", name, dlerror());
        std::exit(2);
    }
    return value;
}

int main(int argc, char** argv) {
    const int mode = argc > 1 ? std::atoi(argv[1]) : 0;
    void* lib = dlopen("/system_ext/lib64/liblistensoundmodel2.qti.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) {
        std::fprintf(stderr, "%s\n", dlerror());
        return 2;
    }
    auto construct = symbol<void(*)(void*)>(lib, "_ZN28VoiceWakeupFeatureExtractionC1Ev");
    auto init = symbol<void(*)(void*)>(lib, "_ZN28VoiceWakeupFeatureExtraction4InitEv");
    auto extract = symbol<FeatureBuffer(*)(void*,const Recording&,int)>(lib, "_ZN28VoiceWakeupFeatureExtraction18ExtractionFeaturesERK19ListenUserRecordingi");
    auto numFrames = symbol<uint32_t(*)(const FeatureBuffer*)>(lib, "_ZNK24ListenAudioFeatureBuffer12getNumFramesEv");
    auto getFeature = symbol<int(*)(const FeatureBuffer*,uint32_t,uint32_t,int16_t&)>(lib, "_ZNK24ListenAudioFeatureBuffer10getFeatureEjjRs");
    auto destroy = symbol<void(*)(void*)>(lib, "_ZN28VoiceWakeupFeatureExtractionD1Ev");
    auto destroyBuffer = symbol<void(*)(FeatureBuffer*)>(lib, "_ZN24ListenAudioFeatureBufferD1Ev");
    uint32_t samples;
    while (std::fread(&samples, sizeof(samples), 1, stdin) == 1) {
        if (samples < 160 || samples > 16000*60) return 3;
        std::vector<int16_t> pcm(static_cast<size_t>(samples)+480);
        if (std::fread(pcm.data(), sizeof(int16_t), samples, stdin) != samples) return 4;
        alignas(std::max_align_t) unsigned char object[0x2000] = {};
        construct(object);
        init(object);
        Recording rec{pcm.data(),nullptr,samples,0};
        FeatureBuffer features=extract(object,rec,mode);
        uint32_t frames=numFrames(&features);
        if (frames>samples/160+64 || frames==0) {
            std::fprintf(stderr, "Bad frames: %u, samples: %u\n", frames, samples);
            return 5;
        }
        std::vector<int16_t> output(static_cast<size_t>(frames)*39);
        for (uint32_t f=0; f<frames; ++f) {
            for (uint32_t d=0; d<39; ++d) {
                if (getFeature(&features,f,d,output[f*39+d])!=0) return 6;
            }
        }
        std::fwrite(&frames,4,1,stdout);
        std::fwrite(output.data(),2,output.size(),stdout);
        std::fflush(stdout);
        destroyBuffer(&features);
        destroy(object);
    }
    return std::ferror(stdin) ? 7 : 0;
}
