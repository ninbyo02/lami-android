// Standalone tests: no model, GGML library, ExecuTorch runtime, or inference.
#include "ggml_quant_cache.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <exception>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <iterator>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>
#include <unistd.h>
#include <sys/stat.h>
#include <sys/wait.h>

namespace qc = lami::tts::quant_cache;
namespace fs = std::filesystem;

namespace {
void require(bool condition, const std::string& message) {
    if (!condition) throw std::runtime_error(message);
}

struct TemporaryDirectory {
    fs::path path;
    TemporaryDirectory() {
        auto pattern = (fs::temp_directory_path() / "lami-quant-cache-test-XXXXXX").string();
        std::vector<char> buffer(pattern.begin(), pattern.end());
        buffer.push_back('\0');
        const char* created = ::mkdtemp(buffer.data());
        if (!created) throw std::runtime_error("mkdtemp failed");
        path = created;
    }
    ~TemporaryDirectory() {
        std::error_code error;
        fs::remove_all(path, error);
    }
};

std::vector<uint8_t> read_file(const fs::path& path) {
    std::ifstream input(path, std::ios::binary);
    require(input.good(), "cannot read test fixture");
    return std::vector<uint8_t>(std::istreambuf_iterator<char>(input), {});
}

void write_file(const fs::path& path, const std::vector<uint8_t>& bytes) {
    fs::create_directories(path.parent_path());
    std::ofstream output(path, std::ios::binary | std::ios::trunc);
    require(output.good(), "cannot write test fixture");
    output.write(reinterpret_cast<const char*>(bytes.data()),
                 static_cast<std::streamsize>(bytes.size()));
    output.close();
    require(output.good(), "cannot complete test fixture");
}

struct Fixture {
    TemporaryDirectory directory;
    std::vector<uint16_t> source;
    std::vector<uint8_t> payload;
    qc::Cache writer;
    qc::Key key;

    Fixture()
        : source(256 * 16), payload(144 * 16),
          writer(qc::Options{qc::Access::ReadWrite, directory.path}),
          key(make_source_and_key()) {}

    qc::Key make_source_and_key() {
        for (size_t i = 0; i < source.size(); ++i)
            source[i] = static_cast<uint16_t>(0x3c00 + (i * 31) % 0x400);
        for (size_t i = 0; i < payload.size(); ++i)
            payload[i] = static_cast<uint8_t>((i * 17 + 23) % 251);
        return writer.make_key(12, 256, 16, source.data(),
                               source.size() * sizeof(uint16_t), payload.size());
    }

    fs::path file() const { return writer.path(key); }
    void publish() { require(writer.save(key, payload), "valid cache save failed"); }

    void rejected(const std::string& reason) const {
        qc::Cache reader(qc::Options{qc::Access::ReadOnly, directory.path});
        const std::vector<uint8_t> sentinel{0xa5, 0x5a, 0x11, 0xee};
        auto output = sentinel;
        require(!reader.load(key, output), reason + ": corrupt cache accepted");
        require(output == sentinel, reason + ": output modified on rejection");
        require(reader.stats().hits == 0, reason + ": invalid cache counted as a hit");
        require(reader.stats().invalid == 1, reason + ": invalid cache not accounted");
    }
};

class Suite {
public:
    template<class Test>
    void run(const char* name, Test&& test) {
        test();
        names_.emplace_back(name);
        std::cout << "{\"case\":\"" << name << "\",\"status\":\"passed\"}\n";
    }
    void finish() const {
        std::cout << "{\"status\":\"passed\",\"cases\":" << names_.size()
                  << ",\"inference\":false}\n";
    }
private:
    std::vector<std::string> names_;
};
}

int main() {
    try {
        Suite suite;
        suite.run("roundtrip_and_stats", [] {
            Fixture fixture;
            fixture.publish();
            require(fixture.writer.stats().writes == 1, "save not counted");
            require(fs::file_size(fixture.file()) == qc::kHeaderBytes + fixture.payload.size(),
                    "unexpected serialized cache size");
            qc::Cache reader(qc::Options{qc::Access::ReadOnly, fixture.directory.path});
            std::vector<uint8_t> output{1, 2, 3};
            require(reader.load(fixture.key, output), "valid cache not loaded");
            require(output == fixture.payload, "roundtrip payload differs");
            require(reader.stats().hits == 1 && reader.stats().misses == 0 &&
                    reader.stats().invalid == 0, "invalid hit accounting");
            require(reader.stats().read_ms >= 0 && reader.stats().hash_ms >= 0 &&
                    fixture.writer.stats().write_ms >= 0, "negative timing");
        });

        suite.run("missing_readonly_does_not_create", [] {
            Fixture fixture;
            const auto absent = fixture.directory.path / "not-created";
            qc::Cache reader(qc::Options{qc::Access::ReadOnly, absent});
            const std::vector<uint8_t> sentinel{71, 18};
            auto output = sentinel;
            require(!reader.load(fixture.key, output), "missing cache loaded");
            require(output == sentinel, "missing load changed output");
            require(!fs::exists(absent), "read-only load created a directory");
            require(reader.stats().hits == 0 && reader.stats().misses == 1 &&
                    reader.stats().invalid == 0, "missing file accounting");
            require(!reader.save(fixture.key, fixture.payload), "read-only save succeeded");
            require(!fs::exists(absent) && reader.stats().write_failures == 0,
                    "read-only save attempted a write");
        });

        suite.run("disabled_does_not_read_or_write", [] {
            Fixture fixture;
            const auto absent = fixture.directory.path / "disabled";
            qc::Cache disabled(qc::Options{qc::Access::Disabled, absent});
            std::vector<uint8_t> output{7, 8};
            require(!disabled.load(fixture.key, output), "disabled load succeeded");
            require(output == std::vector<uint8_t>({7, 8}), "disabled load changed output");
            require(!disabled.save(fixture.key, fixture.payload), "disabled save succeeded");
            const auto& stats = disabled.stats();
            require(stats.hits == 0 && stats.misses == 0 && stats.invalid == 0 &&
                    stats.writes == 0 && stats.write_failures == 0,
                    "disabled cache recorded I/O");
            require(!fs::exists(absent), "disabled cache created a directory");
        });

        const std::array<std::pair<const char*, size_t>, 13> fields{{
            {"header_magic", 0}, {"header_version", 8}, {"header_size", 12},
            {"header_mode", 16}, {"header_endian", 20}, {"header_inputs", 24},
            {"header_outputs", 32}, {"header_source_size", 40},
            {"header_payload_size", 48}, {"header_source_digest", 56},
            {"header_payload_digest", 72}, {"header_ggml_commit_start", 88},
            {"header_ggml_commit_end", 127},
        }};
        for (const auto& [name, offset] : fields) {
            suite.run(name, [offset, name] {
                Fixture fixture;
                fixture.publish();
                auto bytes = read_file(fixture.file());
                bytes.at(offset) ^= 0x40;
                write_file(fixture.file(), bytes);
                fixture.rejected(name);
            });
        }

        suite.run("oversized_payload_header_rejected", [] {
            Fixture fixture;
            fixture.publish();
            auto bytes = read_file(fixture.file());
            std::fill(bytes.begin() + 48, bytes.begin() + 56, uint8_t{0xff});
            write_file(fixture.file(), bytes);
            fixture.rejected("oversized advertised allocation");
        });

        suite.run("truncated_header", [] {
            Fixture fixture;
            fixture.publish();
            auto bytes = read_file(fixture.file());
            bytes.resize(qc::kHeaderBytes - 1);
            write_file(fixture.file(), bytes);
            fixture.rejected("truncated header");
        });

        suite.run("truncated_payload", [] {
            Fixture fixture;
            fixture.publish();
            auto bytes = read_file(fixture.file());
            bytes.pop_back();
            write_file(fixture.file(), bytes);
            fixture.rejected("truncated payload");
        });

        suite.run("trailing_bytes", [] {
            Fixture fixture;
            fixture.publish();
            auto bytes = read_file(fixture.file());
            bytes.push_back(0x1a);
            write_file(fixture.file(), bytes);
            fixture.rejected("trailing bytes");
        });

        suite.run("payload_corruption", [] {
            Fixture fixture;
            fixture.publish();
            auto bytes = read_file(fixture.file());
            bytes.at(qc::kHeaderBytes + fixture.payload.size() / 2) ^= 0x01;
            write_file(fixture.file(), bytes);
            fixture.rejected("corrupted payload");
        });

        suite.run("complete_source_fingerprint", [] {
            Fixture fixture;
            auto changed = fixture.source;
            changed.back() ^= 1;
            const auto other = fixture.writer.make_key(
                12, 256, 16, changed.data(), changed.size() * sizeof(uint16_t), fixture.payload.size());
            require(other.source_digest != fixture.key.source_digest, "tail mutation not fingerprinted");
            require(fixture.writer.path(other) != fixture.file(), "changed source shares cache filename");
            fixture.publish();
            // Place a stale valid file under the newly expected content address.
            fs::copy_file(fixture.file(), fixture.writer.path(other));
            qc::Cache reader(qc::Options{qc::Access::ReadOnly, fixture.directory.path});
            std::vector<uint8_t> output{99};
            require(!reader.load(other, output), "stale source cache accepted under renamed path");
            require(output == std::vector<uint8_t>({99}), "stale source load changed output");
            require(reader.stats().invalid == 1, "stale source not counted invalid");
        });

        suite.run("wrong_mode_and_dimensions", [] {
            Fixture fixture;
            fixture.publish();
            auto other = fixture.key;
            other.type += 1;
            require(fixture.writer.path(other) != fixture.file(), "mode absent from filename");
            fs::copy_file(fixture.file(), fixture.writer.path(other));
            qc::Cache reader(qc::Options{qc::Access::ReadOnly, fixture.directory.path});
            std::vector<uint8_t> output{13};
            require(!reader.load(other, output), "renamed cache with wrong mode accepted");
            require(output == std::vector<uint8_t>({13}), "wrong mode load modified output");
            other = fixture.key;
            other.inputs *= 2;
            require(fixture.writer.path(other) != fixture.file(), "dimensions absent from filename");
            fs::copy_file(fixture.file(), fixture.writer.path(other));
            require(!reader.load(other, output), "renamed cache with wrong dimensions accepted");
            require(reader.stats().invalid == 2, "mode/dimension invalid accounting");
        });

        suite.run("abandoned_temporary_file_ignored", [] {
            Fixture fixture;
            fixture.publish();
            const auto temporary = fs::path(fixture.file().string() + ".tmp.abandoned");
            fs::rename(fixture.file(), temporary);
            qc::Cache reader(qc::Options{qc::Access::ReadOnly, fixture.directory.path});
            std::vector<uint8_t> output{42};
            require(!reader.load(fixture.key, output), "temporary file treated as complete cache");
            require(output == std::vector<uint8_t>({42}), "temporary load modified output");
            require(reader.stats().misses == 1 && reader.stats().invalid == 0,
                    "temporary file should be an ordinary cache miss");
            require(fs::exists(temporary), "reader unexpectedly removed a temporary file");
        });

        suite.run("symlink_rejected_and_target_preserved", [] {
            Fixture fixture;
            fixture.publish();
            const auto target = fixture.directory.path / "unrelated-target";
            fs::rename(fixture.file(), target);
            fs::create_symlink(target, fixture.file());
            fixture.rejected("symlink cache");
            const auto before = read_file(target);
            fixture.publish();
            require(!fs::is_symlink(fs::symlink_status(fixture.file())),
                    "atomic publication did not replace final symlink entry");
            require(read_file(target) == before, "publication modified symlink target");
        });

        suite.run("filesystem_write_failure_is_nonfatal", [] {
            Fixture fixture;
            const auto blocking_file = fixture.directory.path / "not-a-directory";
            write_file(blocking_file, {1, 2, 3});
            qc::Cache writer(qc::Options{qc::Access::ReadWrite, blocking_file / "child"});
            require(!writer.save(fixture.key, fixture.payload), "write through regular file succeeded");
            require(writer.stats().write_failures == 1, "write failure not counted");
            require(read_file(blocking_file) == std::vector<uint8_t>({1, 2, 3}),
                    "failed write modified blocking file");
        });

        suite.run("invalid_save_preserves_complete_file", [] {
            Fixture fixture;
            fixture.publish();
            const auto before = read_file(fixture.file());
            auto short_payload = fixture.payload;
            short_payload.pop_back();
            require(!fixture.writer.save(fixture.key, short_payload), "short payload save accepted");
            require(fixture.writer.stats().write_failures == 1, "invalid save failure not counted");
            require(read_file(fixture.file()) == before, "invalid save damaged valid cache");
        });

        suite.run("fifo_is_rejected_without_blocking", [] {
            Fixture fixture;
            require(::mkfifo(fixture.file().c_str(), 0600) == 0, "cannot create FIFO test fixture");
            const auto child = ::fork();
            require(child >= 0, "fork failed");
            if (child == 0) {
                // A missing O_NONBLOCK must fail this test within two seconds.
                ::alarm(2);
                try {
                    qc::Cache reader(qc::Options{qc::Access::ReadOnly, fixture.directory.path});
                    std::vector<uint8_t> output{33, 44};
                    const bool accepted = reader.load(fixture.key, output);
                    const bool valid = !accepted && output == std::vector<uint8_t>({33, 44}) &&
                                       reader.stats().invalid == 1;
                    ::_exit(valid ? 0 : 2);
                } catch (...) { ::_exit(3); }
            }
            int status = 0;
            require(::waitpid(child, &status, 0) == child, "waitpid failed");
            require(WIFEXITED(status) && WEXITSTATUS(status) == 0,
                    "FIFO load blocked or was not rejected");
        });

        suite.run("concurrent_atomic_publication", [] {
            Fixture fixture;
            fixture.publish();
            std::atomic<bool> running{true};
            std::atomic<size_t> reads{0};
            std::mutex failure_mutex;
            std::exception_ptr failure;
            const auto retain_failure = [&] {
                std::lock_guard<std::mutex> guard(failure_mutex);
                if (!failure) failure = std::current_exception();
            };
            std::thread reader([&] {
                try {
                    qc::Cache cache(qc::Options{qc::Access::ReadOnly, fixture.directory.path});
                    do {
                        std::vector<uint8_t> output;
                        require(cache.load(fixture.key, output),
                                "reader observed missing or incomplete published cache");
                        require(output == fixture.payload, "reader observed partial or corrupt payload");
                        ++reads;
                    } while (running.load() || reads.load() < 32);
                } catch (...) { retain_failure(); }
            });
            std::vector<std::thread> writers;
            for (int worker = 0; worker < 4; ++worker) {
                writers.emplace_back([&] {
                    try {
                        qc::Cache cache(qc::Options{qc::Access::ReadWrite, fixture.directory.path});
                        for (int repeat = 0; repeat < 6; ++repeat)
                            require(cache.save(fixture.key, fixture.payload), "concurrent save failed");
                    } catch (...) { retain_failure(); }
                });
            }
            for (auto& writer : writers) writer.join();
            running = false;
            reader.join();
            if (failure) std::rethrow_exception(failure);
            require(reads >= 32, "concurrent reader did not exercise publication");
            for (const auto& entry : fs::directory_iterator(fixture.directory.path))
                require(entry.path() == fixture.file(), "writer left a temporary artifact");
            qc::Cache final_reader(qc::Options{qc::Access::ReadOnly, fixture.directory.path});
            std::vector<uint8_t> final;
            require(final_reader.load(fixture.key, final) && final == fixture.payload,
                    "final concurrent publication invalid");
        });
        suite.finish();
        return 0;
    } catch (const std::exception& error) {
        std::cerr << "cache test failed: " << error.what() << '\n';
        return 1;
    }
}
