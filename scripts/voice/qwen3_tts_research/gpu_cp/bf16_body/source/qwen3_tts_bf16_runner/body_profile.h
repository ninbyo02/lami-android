// Standalone replay instrumentation. Only the active caller thread records
// timings, and projection intervals include all of the workers' elapsed time.
struct FrameBodyProfile {
    std::chrono::nanoseconds forward{}, projection{}, cache{};
    size_t projection_calls = 0;
    size_t weight_bytes = 0;
    bool paired_tiles = false;
};

thread_local FrameBodyProfile* active_body_profile = nullptr;

class BodyTimer {
public:
    explicit BodyTimer(std::chrono::nanoseconds* elapsed)
        : elapsed_(elapsed), begin_(elapsed ? Clock::now() : Clock::time_point{}) {}
    ~BodyTimer() {
        if (elapsed_) *elapsed_ += Clock::now() - begin_;
    }
    BodyTimer(const BodyTimer&) = delete;
    BodyTimer& operator=(const BodyTimer&) = delete;

private:
    std::chrono::nanoseconds* elapsed_;
    Clock::time_point begin_;
};

class BodyProfileScope {
public:
    explicit BodyProfileScope(FrameBodyProfile& profile) : previous_(std::exchange(active_body_profile, &profile)) {}
    ~BodyProfileScope() { active_body_profile = previous_; }
    BodyProfileScope(const BodyProfileScope&) = delete;
    BodyProfileScope& operator=(const BodyProfileScope&) = delete;

private:
    FrameBodyProfile* previous_;
};
