// Talker API with validated full-cache or compact delta outputs.
// Static runtime symbols stay private to this library.
// Every output is consumed before the next Module call; no ET-owned buffer escapes.
#include <executorch/extension/module/module.h>
#include <executorch/extension/tensor/tensor_ptr.h>
#include <executorch/extension/threadpool/threadpool.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <vector>

namespace {
namespace et = executorch;
using et::extension::make_tensor_ptr;
using et::extension::module::Module;
using et::runtime::EValue;
using et::runtime::Error;
using et::aten::ScalarType;
constexpr int kWidth = 1024, kLayers = 28, kHeads = 8, kHeadWidth = 128;
thread_local std::string last_error;
std::mutex configuration_mutex;
int configured_threads = 0;

void configure(int threads) {
    if (threads < 1 || threads > 8) throw std::invalid_argument("Talker threads must be 1..8");
    std::lock_guard<std::mutex> lock(configuration_mutex);
    if (configured_threads) {
        if (configured_threads != threads) throw std::runtime_error("Talker pool already configured with different threads");
        return;
    }
    auto* pool = et::extension::threadpool::get_threadpool();
    if (!pool || !pool->_unsafe_reset_threadpool(threads) || pool->get_thread_count() != size_t(threads))
        throw std::runtime_error("Cannot configure private Talker pool");
    configured_threads = threads;
}

void finite(const float* data, size_t count) {
    if (!data || !std::all_of(data, data + count, [](float value) { return std::isfinite(value); }))
        throw std::invalid_argument("Talker requires finite FP32 data");
}

void check_meta(const et::runtime::TensorInfo& info, const std::vector<int32_t>& shape, ScalarType type) {
    auto sizes = info.sizes();
    auto order = info.dim_order();
    if (info.scalar_type() != type || sizes.size() != shape.size() || order.size() != shape.size())
        throw std::runtime_error("Unexpected Talker tensor metadata");
    for (size_t i = 0; i < shape.size(); ++i)
        if (sizes[i] != shape[i] || order[i] != i) throw std::runtime_error("Unexpected Talker tensor shape/layout");
}

class Session {
public:
    // 0: full safe copy, 1: validated model's selected slot, 2: selected slot + audit every untouched byte.
    Session(const char* path, int cache_mode) : mode_(cache_mode) {
        if (mode_ < 0 || mode_ > 2) throw std::invalid_argument("Invalid Talker cache copy mode");
        module_ = std::make_unique<Module>(path, Module::LoadMode::Mmap);
        if (module_->load_forward() != Error::Ok) throw std::runtime_error("Cannot load Talker");
        auto meta = module_->method_meta("forward");
        if (!meta.ok() || meta->num_inputs() != 7 || meta->num_outputs() != 3)
            throw std::runtime_error("Unexpected Talker method signature");
        auto key_info = meta->input_tensor_meta(1);
        if (!key_info.ok() || key_info->sizes().size() != 5)
            throw std::runtime_error("Unexpected Talker cache metadata");
        capacity_ = key_info->sizes()[3];
        if (capacity_ != 64 && capacity_ != 128 && capacity_ != 256)
            throw std::runtime_error("Talker cache capacity must be 64, 128 or 256");
        cache_size_ = size_t(kLayers) * kHeads * capacity_ * kHeadWidth;
        keys_.resize(cache_size_);
        values_.resize(cache_size_);
        mask_.resize(capacity_);
        hidden_tensor_ = make_tensor_ptr({1, 1, kWidth}, hidden_.data());
        key_tensor_ = make_tensor_ptr({kLayers, 1, kHeads, capacity_, kHeadWidth}, keys_.data());
        value_tensor_ = make_tensor_ptr({kLayers, 1, kHeads, capacity_, kHeadWidth}, values_.data());
        cos_tensor_ = make_tensor_ptr({3, 1, 1, kHeadWidth}, cosine_.data());
        sin_tensor_ = make_tensor_ptr({3, 1, 1, kHeadWidth}, sine_.data());
        mask_tensor_ = make_tensor_ptr({1, 1, 1, capacity_}, mask_.data());
        slot_tensor_ = make_tensor_ptr({1}, &slot_, ScalarType::Long);
        inputs_ = {*hidden_tensor_, *key_tensor_, *value_tensor_, *cos_tensor_,
                   *sin_tensor_, *mask_tensor_, *slot_tensor_};
        const std::vector<std::vector<int32_t>> shapes{
            {1, 1, kWidth}, {kLayers, 1, kHeads, capacity_, kHeadWidth}, {kLayers, 1, kHeads, capacity_, kHeadWidth},
            {3, 1, 1, kHeadWidth}, {3, 1, 1, kHeadWidth}, {1, 1, 1, capacity_}, {1}};
        for (size_t i = 0; i < 7; ++i) {
            auto info = meta->input_tensor_meta(i);
            if (!info.ok()) throw std::runtime_error("Talker input is not a tensor");
            check_meta(*info, shapes[i], i == 6 ? ScalarType::Long : ScalarType::Float);
        }
        auto first_cache_output = meta->output_tensor_meta(1);
        if (!first_cache_output.ok() || first_cache_output->sizes().size() != 5)
            throw std::runtime_error("Unexpected Talker output cache metadata");
        delta_outputs_ = first_cache_output->sizes()[3] == 1;
        if (delta_outputs_ && mode_ != 1)
            throw std::invalid_argument("Delta-output Talker requires selected-slot cache mode");
        auto output_shapes = shapes;
        if (delta_outputs_) output_shapes[1][3] = output_shapes[2][3] = 1;
        for (size_t i = 0; i < 3; ++i) {
            auto info = meta->output_tensor_meta(i);
            if (!info.ok()) throw std::runtime_error("Talker output is not a tensor");
            check_meta(*info, output_shapes[i], ScalarType::Float);
        }
        reset_unlocked();
    }

    int capacity() const { return capacity_; }

    void grow_from(Session& source) {
        if (&source == this) throw std::invalid_argument("Cannot grow Talker from itself");
        std::unique_lock<std::mutex> destination_lock(mutex_, std::defer_lock);
        std::unique_lock<std::mutex> source_lock(source.mutex_, std::defer_lock);
        if (std::try_lock(destination_lock, source_lock) != -1)
            throw std::runtime_error("Concurrent Talker growth is forbidden");
        if (source.failed_ || capacity_ <= source.capacity_ || source.next_ > source.capacity_)
            throw std::invalid_argument("Talker growth requires a valid smaller source");
        reset_unlocked();
        for (int head = 0; head < kLayers * kHeads; ++head) {
            const size_t from = size_t(head) * source.capacity_ * kHeadWidth;
            const size_t to = size_t(head) * capacity_ * kHeadWidth;
            std::copy_n(source.keys_.data() + from, source.capacity_ * kHeadWidth, keys_.data() + to);
            std::copy_n(source.values_.data() + from, source.capacity_ * kHeadWidth, values_.data() + to);
        }
        next_ = source.next_;
        std::fill_n(mask_.begin(), next_, 0.0f);
    }

    void reset() {
        auto lock = acquire();
        reset_unlocked();
    }

    void step(const float* hidden, const float* cosine, const float* sine, int position, float* output) {
        auto lock = acquire();
        if (failed_) throw std::runtime_error("Talker failed; reset before reuse");
        if (!output || position < 0 || position >= capacity_ || position != next_)
            throw std::invalid_argument("Talker positions must be consecutive after reset");
        finite(hidden, kWidth);
        finite(cosine, kHeadWidth);
        finite(sine, kHeadWidth);
        std::copy_n(hidden, kWidth, hidden_.data());
        for (int i = 0; i < 3; ++i) {
            std::copy_n(cosine, kHeadWidth, cosine_.data() + i * kHeadWidth);
            std::copy_n(sine, kHeadWidth, sine_.data() + i * kHeadWidth);
        }
        slot_ = position;
        mask_[position] = 0.0f;
        failed_ = true; // Runtime/validation failures require explicit reset.
        auto outputs = module_->forward(inputs_);
        if (!outputs.ok() || outputs->size() != 3) throw std::runtime_error("Talker forward failed");
        const size_t cache_output_size = delta_outputs_ ? size_t(kLayers) * kHeads * kHeadWidth : cache_size_;
        const size_t expected[] = {kWidth, cache_output_size, cache_output_size};
        std::array<const float*, 3> data{};
        for (size_t i = 0; i < 3; ++i) {
            if (!outputs->at(i).isTensor()) throw std::runtime_error("Talker returned a non-tensor");
            const auto tensor = outputs->at(i).toTensor();
            if (tensor.scalar_type() != ScalarType::Float || tensor.numel() != expected[i])
                throw std::runtime_error("Talker returned unexpected output shape/type");
            data[i] = tensor.const_data_ptr<float>();
        }
        finite(data[0], kWidth);
        validate_cache(data[1], keys_, position);
        validate_cache(data[2], values_, position);
        retain_cache(data[1], keys_, position);
        retain_cache(data[2], values_, position);
        std::copy_n(data[0], kWidth, output);
        next_ = position + 1;
        failed_ = false;
    }

    void save_prefix(int length) {
        auto lock = acquire();
        if (failed_ || length < 1 || length >= capacity_ || next_ != length)
            throw std::invalid_argument("Save prefix immediately after its last successful step");
        std::vector<float> keys(size_t(kLayers) * kHeads * length * kHeadWidth);
        std::vector<float> values(keys.size());
        for (int head = 0; head < kLayers * kHeads; ++head) {
            const size_t full = size_t(head) * capacity_ * kHeadWidth;
            const size_t compact = size_t(head) * length * kHeadWidth;
            std::copy_n(keys_.data() + full, length * kHeadWidth, keys.data() + compact);
            std::copy_n(values_.data() + full, length * kHeadWidth, values.data() + compact);
        }
        prefix_keys_ = std::move(keys);
        prefix_values_ = std::move(values);
        prefix_length_ = length;
    }
    void restore_prefix() {
        auto lock = acquire();
        if (!prefix_length_) throw std::runtime_error("Talker prefix has not been saved");
        reset_unlocked();
        for (int head = 0; head < kLayers * kHeads; ++head) {
            const size_t full = size_t(head) * capacity_ * kHeadWidth;
            const size_t compact = size_t(head) * prefix_length_ * kHeadWidth;
            std::copy_n(prefix_keys_.data() + compact, prefix_length_ * kHeadWidth, keys_.data() + full);
            std::copy_n(prefix_values_.data() + compact, prefix_length_ * kHeadWidth, values_.data() + full);
        }
        std::fill_n(mask_.begin(), prefix_length_, 0.0f);
        next_ = prefix_length_;
    }

    void snapshot(float* keys, float* values) {
        auto lock = acquire();
        if (!keys || !values) throw std::invalid_argument("Null Talker snapshot buffer");
        std::copy(keys_.begin(), keys_.end(), keys);
        std::copy(values_.begin(), values_.end(), values);
    }

private:
    std::unique_lock<std::mutex> acquire() {
        std::unique_lock<std::mutex> lock(mutex_, std::try_to_lock);
        if (!lock.owns_lock()) throw std::runtime_error("Concurrent Talker session calls are forbidden");
        return lock;
    }
    void reset_unlocked() {
        std::fill(keys_.begin(), keys_.end(), 0.0f);
        std::fill(values_.begin(), values_.end(), 0.0f);
        std::fill(mask_.begin(), mask_.end(), -1.0e9f);
        slot_ = 0;
        next_ = 0;
        failed_ = false;
    }
    void validate_cache(const float* data, const std::vector<float>& cache, int position) {
        if (delta_outputs_) {
            finite(data, size_t(kLayers) * kHeads * kHeadWidth);
            return;
        }
        if (!data) throw std::runtime_error("Null Talker cache");
        for (int head = 0; head < kLayers * kHeads; ++head) {
            const size_t base = size_t(head) * capacity_ * kHeadWidth;
            const size_t before = size_t(position) * kHeadWidth;
            const size_t after = before + kHeadWidth;
            finite(data + base + before, kHeadWidth);
            if (mode_ == 2 &&
                (std::memcmp(data + base, cache.data() + base, before * sizeof(float)) ||
                 std::memcmp(data + base + after, cache.data() + base + after,
                             (capacity_ * kHeadWidth - after) * sizeof(float))))
                throw std::runtime_error("Talker changed an untouched cache slot; selected-slot retention is unsafe");
        }
    }
    void retain_cache(const float* data, std::vector<float>& cache, int position) {
        if (delta_outputs_) {
            for (int head = 0; head < kLayers * kHeads; ++head) {
                const size_t source = size_t(head) * kHeadWidth;
                const size_t target = (size_t(head) * capacity_ + position) * kHeadWidth;
                std::copy_n(data + source, kHeadWidth, cache.data() + target);
            }
            return;
        }
        if (data == cache.data()) return; // Some graphs may expose their input as output.
        if (mode_ == 0) {
            std::copy_n(data, cache_size_, cache.data());
        } else {
            for (int head = 0; head < kLayers * kHeads; ++head) {
                const size_t offset = (size_t(head) * capacity_ + position) * kHeadWidth;
                std::copy_n(data + offset, kHeadWidth, cache.data() + offset);
            }
        }
    }

    bool delta_outputs_ = false;
    int mode_;
    int capacity_ = 0;
    size_t cache_size_ = 0;
    std::mutex mutex_;
    std::vector<float> keys_, values_, prefix_keys_, prefix_values_;
    int prefix_length_ = 0;
    std::array<float, kWidth> hidden_{};
    std::array<float, 3 * kHeadWidth> cosine_{}, sine_{};
    std::vector<float> mask_;
    int64_t slot_ = 0;
    int next_ = 0;
    bool failed_ = false;
    et::extension::TensorPtr hidden_tensor_, key_tensor_, value_tensor_, cos_tensor_, sin_tensor_, mask_tensor_, slot_tensor_;
    std::vector<EValue> inputs_;
    std::unique_ptr<Module> module_; // Destroy runtime before its borrowed input buffers.
};

// Integer tokens + shared ownership prevent use-after-free when close races a call.
// Calls already admitted finish safely; future calls reject the retired token.
std::mutex registry_mutex;
std::unordered_map<uintptr_t, std::shared_ptr<Session>> sessions;
uintptr_t next_handle = 1;
std::shared_ptr<Session> get(void* handle) {
    std::lock_guard<std::mutex> lock(registry_mutex);
    auto found = sessions.find(reinterpret_cast<uintptr_t>(handle));
    if (found == sessions.end()) throw std::invalid_argument("Unknown or closed Talker handle");
    return found->second;
}
template<class Function> int status(Function&& fn) {
    try { last_error.clear(); fn(); return 0; }
    catch (const std::exception& error) { last_error = error.what(); }
    catch (...) { last_error = "Unknown native Talker failure"; }
    return -1;
}
} // namespace

#define API extern "C" __attribute__((visibility("default")))
API void* lami_talker_open(const char* path, int threads, int cache_mode) {
    void* handle = nullptr;
    status([&] {
        if (!path || !*path) throw std::invalid_argument("Missing Talker model path");
        configure(threads);
        auto session = std::make_shared<Session>(path, cache_mode);
        std::lock_guard<std::mutex> lock(registry_mutex);
        if (next_handle == std::numeric_limits<uintptr_t>::max()) throw std::runtime_error("Talker handles exhausted");
        const auto id = next_handle++;
        sessions.emplace(id, std::move(session));
        handle = reinterpret_cast<void*>(id);
    });
    return handle;
}
API int lami_talker_step(void* handle, const float* hidden, const float* cosine,
                        const float* sine, int position, float* output) {
    return status([&] { get(handle)->step(hidden, cosine, sine, position, output); });
}
API int lami_talker_capacity(void* handle) {
    int capacity = -1;
    status([&] { capacity = get(handle)->capacity(); });
    return capacity;
}
API int lami_talker_grow_from(void* destination, void* source) {
    return status([&] {
        auto destination_session = get(destination);
        auto source_session = get(source);
        destination_session->grow_from(*source_session);
    });
}
API int lami_talker_reset(void* handle) {
    return status([&] { get(handle)->reset(); });
}
API int lami_talker_save_prefix(void* handle, int length) {
    return status([&] { get(handle)->save_prefix(length); });
}
API int lami_talker_restore_prefix(void* handle) {
    return status([&] { get(handle)->restore_prefix(); });
}
API int lami_talker_snapshot(void* handle, float* keys, float* values) {
    return status([&] { get(handle)->snapshot(keys, values); });
}
API int lami_talker_close(void* handle) {
    return status([&] {
        std::shared_ptr<Session> retired;
        {
            std::lock_guard<std::mutex> lock(registry_mutex);
            auto found = sessions.find(reinterpret_cast<uintptr_t>(handle));
            if (found == sessions.end()) throw std::invalid_argument("Unknown or closed Talker handle");
            retired = std::move(found->second);
            sessions.erase(found);
        }
    });
}
API const char* lami_talker_last_error() { return last_error.c_str(); }
