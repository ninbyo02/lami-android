#include <atomic>
#include <cstdint>
#include <cstdlib>
#include <vector>
#include <unistd.h>
struct Session { std::vector<int32_t> ids; };
std::atomic<int> active{0},created{0},closed{0},updates{0},reports{0};
extern "C" {
void* APerformanceHint_getManager(){return &active;}
int64_t APerformanceHint_getPreferredUpdateRateNanos(void*){return std::getenv("MOCK_HINT_UNSUPPORTED") ? -1 : 1000000;}
void* APerformanceHint_createSession(void*,const int32_t*ids,size_t n,int64_t target){
 if(!n||target!=40000000)return nullptr;auto*s=new Session; s->ids.assign(ids,ids+n);++created;++active;return s;
}
int APerformanceHint_reportActualWorkDuration(void*,int64_t duration){if(duration<=0)return 22;++reports;return std::getenv("MOCK_HINT_REPORT_FAILURE")?32:0;}
void APerformanceHint_closeSession(void*p){delete static_cast<Session*>(p);++closed;--active;}
#ifndef MOCK_NO_SET_THREADS
int APerformanceHint_setThreads(void*p,const int32_t*ids,size_t n){if(!n)return 22;static_cast<Session*>(p)->ids.assign(ids,ids+n);++updates;return 0;}
#endif
int mock_active(){return active;} int mock_created(){return created;}int mock_closed(){return closed;}int mock_updates(){return updates;}int mock_reports(){return reports;}
}
