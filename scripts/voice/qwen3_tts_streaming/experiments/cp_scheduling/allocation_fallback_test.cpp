#include <atomic>
#include <cstdlib>
#include <new>
#include <iostream>
#include "scheduling_probe.h"
std::atomic<bool> fail_next{false};
void* operator new(std::size_t n){if(fail_next.exchange(false))throw std::bad_alloc();if(void*p=std::malloc(n?n:1))return p;throw std::bad_alloc();}
void operator delete(void*p)noexcept{std::free(p);}void operator delete(void*p,std::size_t)noexcept{std::free(p);}
int main(){namespace p=lami::tts::scheduling_probe;p::Policy policy(1);fail_next=true;
 {p::Work work(policy,0);work.success();}
 if(fail_next||p::current||p::current_caller)return 1;
 auto result=policy.json();if(result.find("\"scheduling_probe_failures\":1")==std::string::npos)return 2;
 std::cout<<result<<'\n';return 0;}
