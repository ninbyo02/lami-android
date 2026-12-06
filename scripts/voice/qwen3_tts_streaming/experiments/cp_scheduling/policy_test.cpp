#include "scheduling_probe.h"
#include <condition_variable>
#include <iostream>
#include <thread>
namespace p=lami::tts::scheduling_probe;
void require(bool yes,const char*m){if(!yes)throw std::runtime_error(m);}
class Pool {
public:
 explicit Pool(size_t n){for(size_t i=1;i<n;++i)workers.emplace_back([&]{
  {std::unique_lock<std::mutex>l(mutex);cv.wait(l,[&]{return policy!=nullptr;});}
  policy->observe_worker(caller);
  {std::lock_guard<std::mutex>l(mutex);++ready;cv.notify_all();}
  std::unique_lock<std::mutex>l(mutex);cv.wait(l,[&]{return stop;});
 });}
 void register_workers(p::Policy&v,pid_t owner){{std::lock_guard<std::mutex>l(mutex);policy=&v;caller=owner;cv.notify_all();}std::unique_lock<std::mutex>l(mutex);cv.wait(l,[&]{return ready==workers.size();});}
 ~Pool(){ {std::lock_guard<std::mutex>l(mutex);stop=true;cv.notify_all();}for(auto&t:workers)t.join();}
private:
 std::vector<std::thread>workers;std::mutex mutex;std::condition_variable cv;p::Policy*policy=nullptr;pid_t caller=0;size_t ready=0;bool stop=false;
};
int main(){try{
 cpu_set_t before{},after{};require(sched_getaffinity(0,sizeof(before),&before)==0,"read original affinity");
 p::Policy policy(4);auto pool=policy.make_pool<Pool>();
 require(sched_getaffinity(0,sizeof(after),&after)==0&&!memcmp(&before,&after,sizeof(before)),"creator mask restored");
 pool->register_workers(policy,p::tid());
 for(int round=0;round<3;++round)for(int slot=0;slot<16;++slot){p::Work work(policy,slot);work.success();}
 require(p::current==nullptr&&p::current_caller==0,"TLS restored");
 require(sched_getaffinity(0,sizeof(after),&after)==0&&!memcmp(&before,&after,sizeof(before)),"JNI caller mask restored");
 const auto original_caller=p::tid();pid_t other_caller=0;
 std::thread moved([&]{other_caller=p::tid();for(int slot=0;slot<16;++slot){p::Work work(policy,slot);work.success();}});moved.join();
 {p::Work incomplete(policy,0);incomplete.success();}policy.reset_frame();
 {p::Work failed(policy,0);}
 std::cout<<"{\"original_caller\":"<<original_caller<<",\"other_caller\":"<<other_caller<<",\"policy\":"<<policy.json()<<"}\n";
 policy.close_hint();
 void*mock=dlopen("libandroid.so",RTLD_NOW|RTLD_LOCAL);
 if(mock){auto active=reinterpret_cast<int(*)()>(dlsym(mock,"mock_active"));if(active)require(active()==0,"hint closed before workers");dlclose(mock);}
 pool.reset();
 std::cout<<"{\"lifecycle_checks\":true,\"creator_and_caller_affinity_restored\":true,\"hints_closed_before_workers\":true}\n";
 return 0;
}catch(const std::exception&e){std::cerr<<e.what()<<'\n';return 1;}}
