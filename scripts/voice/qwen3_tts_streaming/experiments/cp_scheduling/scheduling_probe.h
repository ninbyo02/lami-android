#pragma once
// Isolated quality-neutral scheduling diagnostic. No model arithmetic changes.
#include <algorithm>
#include <array>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <memory>
#include <mutex>
#include <sched.h>
#include <sstream>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <vector>

#ifndef LAMI_CP_AFFINITY_TOP_N
#define LAMI_CP_AFFINITY_TOP_N 0
#endif
#ifndef LAMI_CP_HINT_TARGET_NS
#define LAMI_CP_HINT_TARGET_NS 0
#endif

namespace lami::tts::scheduling_probe {
using Clock = std::chrono::steady_clock;
inline int64_t nanos() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now().time_since_epoch()).count();
}
inline pid_t tid() { return static_cast<pid_t>(syscall(SYS_gettid)); }
inline int read_number(const std::string& path) {
    FILE* file = fopen(path.c_str(), "r");
    if (!file) return 0;
    int value = 0;
    const int count = fscanf(file, "%d", &value);
    fclose(file);
    return count == 1 ? value : 0;
}
inline std::string mask_json(const cpu_set_t& mask) {
    std::ostringstream out; out << '['; bool first = true;
    for (int cpu=0; cpu<CPU_SETSIZE; ++cpu) if (CPU_ISSET(cpu, &mask)) {
        if (!first) out << ','; first = false; out << cpu;
    }
    out << ']'; return out.str();
}

class Policy;
inline thread_local Policy* current = nullptr;
inline thread_local pid_t current_caller = 0;

class Policy {
public:
    struct Core { int cpu, capacity, max_khz; };
    struct Worker { pid_t tid; int first_cpu, nice_value, policy; cpu_set_t allowed; };
    class Affinity {
    public:
        explicit Affinity(Policy& owner) : owner_(owner) {
            if (!owner_.selected_) return;
            ++owner_.affinity_scopes_;
            if (sched_getaffinity(0, sizeof(previous_), &previous_) != 0) {
                owner_.affinity_error_ = errno; ++owner_.affinity_failures_; return;
            }
            cpu_set_t effective; CPU_ZERO(&effective);
            for (int c=0; c<CPU_SETSIZE; ++c)
                if (CPU_ISSET(c, &previous_) && CPU_ISSET(c, &owner_.selected_mask_)) CPU_SET(c, &effective);
            if (CPU_COUNT(&effective) == 0) {
                owner_.affinity_error_ = EINVAL; ++owner_.affinity_failures_; return;
            }
            if (memcmp(&effective, &previous_, sizeof(effective)) == 0) return;
            if (sched_setaffinity(0, sizeof(effective), &effective) == 0) changed_ = true;
            else { owner_.affinity_error_ = errno; ++owner_.affinity_failures_; }
        }
        ~Affinity() {
            if (changed_ && sched_setaffinity(0, sizeof(previous_), &previous_) != 0) {
                owner_.affinity_restore_error_ = errno; ++owner_.affinity_restore_failures_;
            }
        }
        Affinity(const Affinity&) = delete;
        Affinity& operator=(const Affinity&) = delete;
    private:
        Policy& owner_;
        cpu_set_t previous_{};
        bool changed_ = false;
    };

    explicit Policy(size_t threads) : threads_(threads), id_(++next_id_) {
        CPU_ZERO(&original_mask_); CPU_ZERO(&selected_mask_);
        if (sched_getaffinity(0, sizeof(original_mask_), &original_mask_) != 0) {
            affinity_error_ = errno;
        } else {
            for (int cpu=0; cpu<CPU_SETSIZE; ++cpu) if (CPU_ISSET(cpu, &original_mask_)) {
                const auto base = "/sys/devices/system/cpu/cpu" + std::to_string(cpu);
                cores_.push_back({cpu, read_number(base + "/cpu_capacity"),
                                  read_number(base + "/cpufreq/cpuinfo_max_freq")});
            }
            if (LAMI_CP_AFFINITY_TOP_N > 0) {
                auto ranked = cores_;
                std::sort(ranked.begin(), ranked.end(), [](const Core& a, const Core& b) {
                    if (a.capacity != b.capacity) return a.capacity > b.capacity;
                    if (a.max_khz != b.max_khz) return a.max_khz > b.max_khz;
                    return a.cpu > b.cpu;
                });
                // Without topology evidence, retain OS scheduling and report fallback.
                if (!ranked.empty() && (ranked.front().capacity > 0 || ranked.front().max_khz > 0)) {
                    for (size_t i=0; i<ranked.size() && i<LAMI_CP_AFFINITY_TOP_N; ++i)
                        CPU_SET(ranked[i].cpu, &selected_mask_);
                    selected_ = CPU_COUNT(&selected_mask_) >= static_cast<int>(threads_);
                }
            }
        }
        if (LAMI_CP_HINT_TARGET_NS > 0) load_hint_api();
    }
    ~Policy() { close_hint(); if (android_) dlclose(android_); }

    template<class Pool> std::unique_ptr<Pool> make_pool() {
        // pthread workers inherit only this temporary creator mask. The caller
        // is restored before returning; this session exclusively owns workers.
        Affinity creator(*this);
        return std::make_unique<Pool>(threads_);
    }

    void observe_worker(pid_t caller) noexcept {
      if (probe_disabled_.load(std::memory_order_relaxed)) return;
      try {
        static thread_local const pid_t worker_tid = tid();
        if (worker_tid == caller) return;
        static thread_local uint64_t registered = 0;
        if (registered == id_) return;
        Worker worker{}; worker.tid = worker_tid; worker.first_cpu = sched_getcpu();
        CPU_ZERO(&worker.allowed);
        if (sched_getaffinity(0, sizeof(worker.allowed), &worker.allowed) != 0) ++worker_probe_errors_;
        worker.nice_value = getpriority(PRIO_PROCESS, 0);
        worker.policy = sched_getscheduler(0);
        std::lock_guard<std::mutex> lock(worker_mutex_);
        if (std::none_of(workers_.begin(), workers_.end(), [&](const Worker& w) {return w.tid == worker_tid;})) {
            workers_.push_back(worker);
            worker_count_.store(workers_.size(), std::memory_order_release);
        }
        registered = id_;
      } catch (...) { ++worker_probe_errors_; }
    }

    void begin(int slot, pid_t caller) {
        if (probe_disabled_.load(std::memory_order_relaxed)) return;
        const int cpu = sched_getcpu();
        if (cpu>=0 && cpu<CPU_SETSIZE) ++caller_cpu_histogram_[cpu];
        if (std::find(callers_.begin(), callers_.end(), caller) == callers_.end()) callers_.push_back(caller);
        refresh_hint(caller);
        if (slot == 0) {
            if (frame_start_) ++abandoned_frames_;
            frame_start_ = nanos();
        }
    }
    void finish(int slot, pid_t caller, bool success) {
        if (probe_disabled_.load(std::memory_order_relaxed)) return;
        if (!success) { reset_frame(); return; }
        refresh_hint(caller);
        if (slot != 15 || !frame_start_) return;
        const auto end = nanos();
        const int64_t duration = std::max<int64_t>(1, end-frame_start_);
        frame_start_ = 0; ++frames_; frame_total_ns_ += duration; last_frame_ns_ = duration;
        if (!session_) return;
        if (last_report_ && end-last_report_ < preferred_rate_ns_) { ++reports_throttled_; return; }
        last_hint_error_ = report_(session_, duration);
        if (!last_hint_error_) { ++reports_ok_; last_report_ = end; }
        else { ++reports_failed_; close_hint(); create_declined_=true; unavailable_reason_="report_failed"; }
    }
    void reset_frame() { if (frame_start_) { frame_start_=0; ++abandoned_frames_; } }
    void probe_failed() noexcept { probe_disabled_.store(true,std::memory_order_relaxed); ++probe_failures_; reset_frame(); close_hint(); create_declined_=true; }
    void close_hint() {
        if (session_) { close_(session_); session_ = nullptr; ++sessions_closed_; }
        hint_tids_.clear();
    }

    std::string json() const {
        std::ostringstream out;
        out << "{\"affinity_top_n\":" << LAMI_CP_AFFINITY_TOP_N
            << ",\"affinity_active\":" << (selected_ ? "true" : "false")
            << ",\"creator_original_cpus\":" << mask_json(original_mask_)
            << ",\"selected_cpus\":" << mask_json(selected_mask_)
            << ",\"affinity_scopes\":" << affinity_scopes_
            << ",\"affinity_failures\":" << affinity_failures_
            << ",\"affinity_last_errno\":" << affinity_error_
            << ",\"affinity_restore_failures\":" << affinity_restore_failures_
            << ",\"affinity_restore_errno\":" << affinity_restore_error_
            << ",\"hint_requested\":" << (LAMI_CP_HINT_TARGET_NS > 0 ? "true" : "false")
            << ",\"hint_api_available\":" << (manager_ ? "true" : "false")
            << ",\"hint_unavailable_reason\":\"" << unavailable_reason_ << "\""
            << ",\"scheduling_probe_failures\":" << probe_failures_
            << ",\"expected_persistent_workers\":" << (threads_-1)
            << ",\"observed_persistent_workers\":" << worker_count_.load()
            << ",\"hint_session_active\":" << (session_ ? "true" : "false")
            << ",\"hint_target_frame_ns\":" << LAMI_CP_HINT_TARGET_NS
            << ",\"hint_preferred_update_ns\":" << preferred_rate_ns_
            << ",\"hint_create_attempts\":" << create_attempts_
            << ",\"hint_sessions_created\":" << sessions_created_
            << ",\"hint_sessions_closed\":" << sessions_closed_
            << ",\"hint_thread_updates\":" << thread_updates_
            << ",\"hint_reports_ok\":" << reports_ok_
            << ",\"hint_reports_failed\":" << reports_failed_
            << ",\"hint_reports_throttled\":" << reports_throttled_
            << ",\"hint_last_error\":" << last_hint_error_
            << ",\"completed_cp_frames\":" << frames_
            << ",\"abandoned_cp_frames\":" << abandoned_frames_
            << ",\"last_cp_frame_ns\":" << last_frame_ns_
            << ",\"total_cp_frame_ns\":" << frame_total_ns_
            << ",\"frame_boundary\":\"native_pos0_entry_to_pos15_exit_including_intervening_head_sampling_work_excluding_final_head\""
            << ",\"hint_tids\":[";
        for (size_t i=0; i<hint_tids_.size(); ++i) { if(i) out<<','; out<<hint_tids_[i]; }
        out << "],\"callers\":[";
        for (size_t i=0; i<callers_.size(); ++i) { if(i) out<<','; out<<callers_[i]; }
        out << "],\"caller_cpu_histogram\":[";
        bool first=true;
        for (int cpu=0; cpu<CPU_SETSIZE; ++cpu) if(caller_cpu_histogram_[cpu]) {
            if(!first)out<<','; first=false;
            out<<"{\"cpu\":"<<cpu<<",\"calls\":"<<caller_cpu_histogram_[cpu]<<'}';
        }
        out << "],\"workers\":[";
        std::lock_guard<std::mutex> lock(worker_mutex_);
        for(size_t i=0;i<workers_.size();++i) {
            const auto&w=workers_[i]; if(i)out<<',';
            out<<"{\"tid\":"<<w.tid<<",\"first_cpu\":"<<w.first_cpu
               <<",\"nice\":"<<w.nice_value<<",\"policy\":"<<w.policy
               <<",\"allowed_cpus\":"<<mask_json(w.allowed)<<'}';
        }
        out << "],\"worker_probe_errors\":" << worker_probe_errors_.load() << ",\"topology\":[";
        for(size_t i=0;i<cores_.size();++i) {
            const auto&c=cores_[i];if(i)out<<',';
            out<<"{\"cpu\":"<<c.cpu<<",\"capacity\":"<<c.capacity<<",\"max_khz\":"<<c.max_khz<<'}';
        }
        out<<"]}"; return out.str();
    }
private:
    void load_hint_api() {
        android_=dlopen("libandroid.so",RTLD_NOW|RTLD_LOCAL);
        if(!android_) {unavailable_reason_="libandroid_unavailable";return;}
        using GetManager=void*(*)();
        auto get=reinterpret_cast<GetManager>(dlsym(android_,"APerformanceHint_getManager"));
        create_=reinterpret_cast<Create>(dlsym(android_,"APerformanceHint_createSession"));
        report_=reinterpret_cast<Report>(dlsym(android_,"APerformanceHint_reportActualWorkDuration"));
        close_=reinterpret_cast<Close>(dlsym(android_,"APerformanceHint_closeSession"));
        set_threads_=reinterpret_cast<SetThreads>(dlsym(android_,"APerformanceHint_setThreads"));
        using Preferred=int64_t(*)(void*);
        auto preferred=reinterpret_cast<Preferred>(dlsym(android_,"APerformanceHint_getPreferredUpdateRateNanos"));
        if(!get||!create_||!report_||!close_||!preferred) {unavailable_reason_="required_symbol_missing";return;}
        manager_=get();
        if(!manager_){unavailable_reason_="manager_unavailable";return;}
        preferred_rate_ns_=preferred(manager_);
        if(preferred_rate_ns_<=0){unavailable_reason_="preferred_update_rate_nonpositive";return;}
        unavailable_reason_="ready";
    }
    void refresh_hint(pid_t caller) {
        if(!manager_ || preferred_rate_ns_<=0)return;
        const auto count=worker_count_.load(std::memory_order_acquire);
        if(count+1<threads_) return; // Wait until all dedicated workers have been observed.
        if(session_ && hint_owner_==caller && hint_worker_count_==count) return;
        // No retries each step when the platform declines session creation.
        if(!session_ && create_declined_) return;
        std::vector<int32_t> ids{static_cast<int32_t>(caller)};
        {
            std::lock_guard<std::mutex> lock(worker_mutex_);
            for(const auto&w:workers_)ids.push_back(static_cast<int32_t>(w.tid));
        }
        std::sort(ids.begin(),ids.end());ids.erase(std::unique(ids.begin(),ids.end()),ids.end());
        if(session_ && set_threads_) {
            last_hint_error_=set_threads_(session_,ids.data(),ids.size());
            if(last_hint_error_==0) {hint_tids_=ids;hint_owner_=caller;hint_worker_count_=count;++thread_updates_;return;}
        }
        close_hint();++create_attempts_;
        session_=create_(manager_,ids.data(),ids.size(),LAMI_CP_HINT_TARGET_NS);
        if(!session_){create_declined_=true;last_hint_error_=-1;unavailable_reason_="session_create_declined";return;}
        ++sessions_created_;hint_tids_=ids;hint_owner_=caller;hint_worker_count_=count;
    }
    using Create=void*(*)(void*,const int32_t*,size_t,int64_t);
    using Report=int(*)(void*,int64_t);
    using Close=void(*)(void*);
    using SetThreads=int(*)(void*,const int32_t*,size_t);
    inline static std::atomic<uint64_t> next_id_{0};
    size_t threads_;uint64_t id_;
    cpu_set_t original_mask_{},selected_mask_{};bool selected_=false;
    std::vector<Core> cores_;
    mutable std::mutex worker_mutex_;
    std::vector<Worker> workers_;
    std::atomic<size_t> worker_count_{0};
    std::atomic<size_t> worker_probe_errors_{0};
    std::vector<pid_t> callers_;
    std::array<uint64_t,CPU_SETSIZE> caller_cpu_histogram_{};
    uint64_t affinity_scopes_=0,affinity_failures_=0,affinity_restore_failures_=0;
    int affinity_error_=0,affinity_restore_error_=0;
    void*android_=nullptr;void*manager_=nullptr;void*session_=nullptr;
    Create create_=nullptr;Report report_=nullptr;Close close_=nullptr;SetThreads set_threads_=nullptr;
    std::vector<int32_t> hint_tids_;pid_t hint_owner_=0;size_t hint_worker_count_=0;
    bool create_declined_=false;
    int64_t preferred_rate_ns_=0,last_report_=0,frame_start_=0,last_frame_ns_=0,frame_total_ns_=0;
    uint64_t create_attempts_=0,sessions_created_=0,sessions_closed_=0,thread_updates_=0;
    uint64_t reports_ok_=0,reports_failed_=0,reports_throttled_=0,frames_=0,abandoned_frames_=0;
    int last_hint_error_=0;
    const char* unavailable_reason_="not_requested";
    uint64_t probe_failures_=0;
    std::atomic<bool> probe_disabled_{false};
};

class Work {
public:
    Work(Policy& policy,int slot) : policy_(policy),affinity_(policy),slot_(slot),
        caller_(tid()),previous_(current),previous_caller_(current_caller) {
        try { policy_.begin(slot_,caller_); } catch(...) { policy_.probe_failed(); }
        current=&policy_;current_caller=caller_;
    }
    ~Work() {
        try { policy_.finish(slot_,caller_,success_); }
        catch(...) { policy_.probe_failed(); }
        current=previous_;current_caller=previous_caller_;
    }
    void success() {success_=true;}
private:
    Policy&policy_;Policy::Affinity affinity_;int slot_;pid_t caller_;
    Policy*previous_;pid_t previous_caller_;bool success_=false;
};
} // namespace lami::tts::scheduling_probe
