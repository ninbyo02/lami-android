#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <filesystem>
#include <string>

namespace lami::tts::quant_cache {

enum class Access { Disabled, ReadOnly, ReadWrite };
struct Options {
    Access access = Access::Disabled;
    std::filesystem::path directory;
};
struct Stats {
    size_t hits = 0, misses = 0, invalid = 0, writes = 0, write_failures = 0;
    double hash_ms = 0, read_ms = 0, write_ms = 0;
};
inline const char* access_name(Access access) {
    switch (access) {
        case Access::Disabled: return "disabled";
        case Access::ReadOnly: return "read-only";
        case Access::ReadWrite: return "read-write";
    }
    return "invalid";
}

}  // namespace lami::tts::quant_cache

#if defined(LAMI_QWEN_ENABLE_GGML) && LAMI_QWEN_ENABLE_GGML
#define XXH_INLINE_ALL
#include <xxhash.h>
#include <algorithm>
#include <bit>
#include <cerrno>
#include <chrono>
#include <cstring>
#include <fcntl.h>
#include <limits>
#include <stdexcept>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

namespace lami::tts::quant_cache {

// Payload ABI: little-endian GGML QK_K=256 blocks from this pinned revision.
// Updating GGML's quantization/layout requires changing this tag or format.
// Hashes detect stale/accidentally corrupted local caches; they are not signatures.
inline constexpr char kGgmlRevision[] = "2da668617612d2df773f966e3b0ee22dc2beef7b";
inline constexpr size_t kHeaderBytes = 128;
inline constexpr uint32_t kVersion = 1;
using Digest = std::array<uint8_t, 16>;
struct Key {
    uint32_t type = 0;
    uint64_t inputs = 0, outputs = 0, source_bytes = 0, payload_bytes = 0;
    Digest source_digest{};
};

namespace detail {
using Clock = std::chrono::steady_clock;
inline double elapsed(Clock::time_point started) {
    return std::chrono::duration<double, std::milli>(Clock::now() - started).count();
}
inline Digest digest(const void* data, size_t bytes) {
    XXH128_canonical_t canonical;
    XXH128_canonicalFromHash(&canonical, XXH3_128bits(data, bytes));
    Digest result;
    std::memcpy(result.data(), canonical.digest, result.size());
    return result;
}
inline void put_u32(uint8_t* out, uint32_t value) {
    for (size_t i = 0; i < 4; ++i) out[i] = static_cast<uint8_t>(value >> (8 * i));
}
inline void put_u64(uint8_t* out, uint64_t value) {
    for (size_t i = 0; i < 8; ++i) out[i] = static_cast<uint8_t>(value >> (8 * i));
}
inline std::array<uint8_t, kHeaderBytes> header(const Key& key, const Digest& payload_digest) {
    std::array<uint8_t, kHeaderBytes> result{};
    std::memcpy(result.data(), "LQCPQC01", 8);
    put_u32(result.data() + 8, kVersion);
    put_u32(result.data() + 12, kHeaderBytes);
    put_u32(result.data() + 16, key.type);
    put_u32(result.data() + 20, 0x01020304);
    put_u64(result.data() + 24, key.inputs);
    put_u64(result.data() + 32, key.outputs);
    put_u64(result.data() + 40, key.source_bytes);
    put_u64(result.data() + 48, key.payload_bytes);
    std::copy(key.source_digest.begin(), key.source_digest.end(), result.begin() + 56);
    std::copy(payload_digest.begin(), payload_digest.end(), result.begin() + 72);
    static_assert(sizeof(kGgmlRevision) == 41);
    std::memcpy(result.data() + 88, kGgmlRevision, 40);
    return result;
}
inline std::string hex(const Digest& digest) {
    constexpr char digits[] = "0123456789abcdef";
    std::string result(32, '0');
    for (size_t i = 0; i < digest.size(); ++i) {
        result[2 * i] = digits[digest[i] >> 4];
        result[2 * i + 1] = digits[digest[i] & 15];
    }
    return result;
}
class File {
public:
    explicit File(int fd = -1) : fd_(fd) {}
    ~File() { if (fd_ >= 0) ::close(fd_); }
    int get() const { return fd_; }
    bool close() {
        const int fd = fd_;
        fd_ = -1;
        return fd < 0 || ::close(fd) == 0;
    }
    File(const File&) = delete;
    File& operator=(const File&) = delete;
private:
    int fd_;
};
inline bool read_all(int fd, uint8_t* data, size_t bytes) {
    while (bytes) {
        const auto count = ::read(fd, data, std::min(bytes, size_t{1} << 20));
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) return false;
        data += count;
        bytes -= static_cast<size_t>(count);
    }
    return true;
}
inline bool write_all(int fd, const uint8_t* data, size_t bytes) {
    while (bytes) {
        const auto count = ::write(fd, data, std::min(bytes, size_t{1} << 20));
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) return false;
        data += count;
        bytes -= static_cast<size_t>(count);
    }
    return true;
}
struct TemporaryPath {
    std::string path;
    ~TemporaryPath() { if (!path.empty()) ::unlink(path.c_str()); }
};
}  // namespace detail

class Cache {
public:
    explicit Cache(Options options = {}) : options_(std::move(options)) {
        if (options_.access != Access::Disabled &&
            options_.access != Access::ReadOnly && options_.access != Access::ReadWrite) {
            throw std::invalid_argument("Invalid quantized cache access mode");
        }
        if (enabled() && options_.directory.empty()) {
            throw std::invalid_argument("Quantized cache requires a directory");
        }
        if (enabled() && std::endian::native != std::endian::little) {
            throw std::runtime_error("Quantized cache format requires a little-endian host");
        }
    }
    bool enabled() const { return options_.access != Access::Disabled; }
    const Options& options() const { return options_; }
    const Stats& stats() const { return stats_; }

    Key make_key(uint32_t type, size_t inputs, size_t outputs, const void* source,
                 size_t source_bytes, size_t payload_bytes) {
        if (!source || !source_bytes || !inputs || !outputs || !payload_bytes ||
            payload_bytes > std::numeric_limits<size_t>::max() - kHeaderBytes) {
            throw std::invalid_argument("Invalid quantized cache key");
        }
        const auto started = detail::Clock::now();
        Key key{type, inputs, outputs, source_bytes, payload_bytes, detail::digest(source, source_bytes)};
        stats_.hash_ms += detail::elapsed(started);
        return key;
    }

    std::filesystem::path path(const Key& key) const {
        return options_.directory / (detail::hex(key.source_digest) + "-t" + std::to_string(key.type) +
            "-k" + std::to_string(key.inputs) + "-n" + std::to_string(key.outputs) + ".qcache");
    }

    // Never expose partially read or invalid bytes. On failure, output is unchanged.
    bool load(const Key& key, std::vector<uint8_t>& output) {
        if (!enabled()) return false;
        const auto started = detail::Clock::now();
        detail::File file(::open(path(key).c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK));
        const int open_error = errno;
        const auto rejected = [&](bool invalid) {
            stats_.read_ms += detail::elapsed(started);
            ++stats_.misses;
            if (invalid) ++stats_.invalid;
            return false;
        };
        if (file.get() < 0) return rejected(open_error != ENOENT && open_error != ENOTDIR);
        struct stat info{};
        if (::fstat(file.get(), &info) != 0 || !S_ISREG(info.st_mode) || info.st_size < 0 ||
            key.payload_bytes > std::numeric_limits<size_t>::max() - kHeaderBytes ||
            static_cast<uint64_t>(info.st_size) != kHeaderBytes + key.payload_bytes) {
            return rejected(true);
        }
        std::array<uint8_t, kHeaderBytes> actual{};
        if (!detail::read_all(file.get(), actual.data(), actual.size())) return rejected(true);
        Digest payload_digest{};
        std::copy_n(actual.data() + 72, payload_digest.size(), payload_digest.data());
        if (actual != detail::header(key, payload_digest)) return rejected(true);
        std::vector<uint8_t> temporary(static_cast<size_t>(key.payload_bytes));
        if (!detail::read_all(file.get(), temporary.data(), temporary.size())) return rejected(true);
        stats_.read_ms += detail::elapsed(started);
        const auto hash_started = detail::Clock::now();
        const bool valid = detail::digest(temporary.data(), temporary.size()) == payload_digest;
        stats_.hash_ms += detail::elapsed(hash_started);
        if (!valid) {
            ++stats_.misses;
            ++stats_.invalid;
            return false;
        }
        output = std::move(temporary);
        ++stats_.hits;
        return true;
    }

    // Offline/read-write sessions publish only complete files. Android uses read-only.
    // File failures do not prevent inference with freshly quantized in-memory weights.
    bool save(const Key& key, const std::vector<uint8_t>& payload) {
        if (options_.access != Access::ReadWrite) return false;
        if (payload.size() != key.payload_bytes) {
            ++stats_.write_failures;
            return false;
        }
        const auto hash_started = detail::Clock::now();
        const auto header = detail::header(key, detail::digest(payload.data(), payload.size()));
        stats_.hash_ms += detail::elapsed(hash_started);
        const auto started = detail::Clock::now();
        const auto failed = [&] {
            stats_.write_ms += detail::elapsed(started);
            ++stats_.write_failures;
            return false;
        };
        std::error_code error;
        std::filesystem::create_directories(options_.directory, error);
        if (error) return failed();
        detail::TemporaryPath temporary{path(key).string() + ".tmp.XXXXXX"};
        detail::File file(::mkstemp(temporary.path.data()));
        if (file.get() < 0) return failed();
        if (::fcntl(file.get(), F_SETFD, FD_CLOEXEC) < 0 ||
            !detail::write_all(file.get(), header.data(), header.size()) ||
            !detail::write_all(file.get(), payload.data(), payload.size()) ||
            ::fsync(file.get()) != 0 || !file.close()) return failed();
        if (::rename(temporary.path.c_str(), path(key).c_str()) != 0) return failed();
        temporary.path.clear();
        detail::File directory(::open(options_.directory.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC));
        if (directory.get() < 0 || ::fsync(directory.get()) != 0) return failed();
        stats_.write_ms += detail::elapsed(started);
        ++stats_.writes;
        return true;
    }

private:
    Options options_;
    Stats stats_;
};

}  // namespace lami::tts::quant_cache
#endif
