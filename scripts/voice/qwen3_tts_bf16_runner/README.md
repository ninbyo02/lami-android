# Qwen3-TTS BF16 Code Predictor native runtime

`prepareQwenBf16Runtime` stages `liblami_qwen_bf16.so` in the APK's arm64 JNI libraries. The target links its own ExecuTorch and XNNPACK with hidden symbols. The Android app's Maven ExecuTorch 1.4.0 library continues to serve the other TTS stages.

## Build from source

Install CMake 3.24 or newer, Ninja, Git, a host C/C++ toolchain, and the app's Android NDK 28.2.13676358. Point the build at a Python environment with PyTorch code generation (`torch` and `torchgen`) and PyYAML. The Android library does not depend on Python or PyTorch at runtime.

```sh
./gradlew :app:assembleStandardDebug \
  -Plami.qwenBf16FetchSource=true \
  -Plami.qwenBf16Python=/path/to/venv/bin/python
```

For an existing ExecuTorch checkout at `3dd7ccd1d863fad22639dd2d918ae34a41ce45f0` with its submodules populated, use `-Plami.qwenBf16ExecuTorchSource=/path/to/executorch` in place of `-Plami.qwenBf16FetchSource=true`. The builder takes a private source snapshot and uses XNNPACK at `1adaa7c709d4839d29e1f219cb962b01c9e6a905`. The first source build also fetches the KleidiAI archive pinned by XNNPACK.

The stripped library and its SHA-256 are written to `app/build/generated/qwenBf16JniLibs/arm64-v8a/` and the build log, respectively. The command also works with the release assembly task.

## Package a previously built library

```sh
./gradlew :app:assembleStandardDebug \
  -Plami.qwenBf16RuntimeSo=/path/to/liblami_qwen_bf16.so \
  -Plami.qwenBf16RuntimeSha256=<sha256-from-the-native-build>
```

The staging task checks the digest, arm64 ELF architecture, soname, JNI exports, system dependencies, and 16 KiB load alignment. Builds with neither a source nor a verified prebuilt use the existing FP32 Code Predictor. The app provisions the separately verified `.pte` model independently of the library.

The diagnostic CMake targets are `lami_qwen_bf16_runner` for standalone parity replay and `lami_qwen_bf16_diagnostic` for the legacy Android instrumentation entry points.

## Replay a sampled Code Predictor frame on the host

Build the standalone target with the same ExecuTorch source and Python environment. Set
`-DLAMI_QWEN_BF16_RUNNER_NATIVE_HOST=ON` to use the host's SIMD instructions. Keep the captured
Talker inputs and the `.pte` file the same for both modes. The bundle directory must contain
the original FP32 Code Predictor heads and embeddings.

```sh
lami_qwen_bf16_runner --frame-trial BF16.pte captured-inputs.f32 BUNDLE 4 token-trace.bin
kotlinc app/src/main/java/io/github/ninbyo02/lami/tts/LamiVoiceCodecSampler.kt \
  scripts/voice/qwen3_tts_bf16_runner/VerifyFrameTrial.kt -include-runtime -d verify-frame-trial.jar
java -jar verify-frame-trial.jar token-trace.bin
```

The trial starts each frame from captured Talker inputs, then samples the 15 residual codes
and feeds the selected embeddings back into the predictor. It checks the head logits, codes,
hidden states, cache updates, and summed embeddings between serial and parallel FP32 heads. The Kotlin verifier
checks the trace against the app's sampler, including its draw order and top-k rules.
The medians cover the isolated native predictor, with the model loaded, in alternating orders.
They exclude Android JNI calls, Talker execution, waveform decoding, and audio playback.

For the Android debug trial, set `log.tag.LamiQwenParallelHeads` to `DEBUG` before opening the
BF16 voice session. The first parallel head compares all logits with the existing serial kernel.
`LamiQwenTts` records `qwen_parallel_heads status=verified` after that check. A legacy prebuilt or
a mismatch keeps serial head scoring. This option uses the session's four worker threads and
keeps the Kotlin sampler and FP32 head weights.

## Profile a Code Predictor frame

```sh
lami_qwen_bf16_runner --body-frame-trial \
  BF16.pte captured-inputs.f32 BUNDLE 4 body-trace.bin
java -jar verify-frame-trial.jar body-trace.bin
```

The body trial compares the original single-position projection kernel with a kernel that
shares one activation load across two packed output tiles. Pass another single-position
`.pte` as the last argument to compare the two models using the original kernel for both.
The report requires bitwise parity for head logits, selected codes, hidden states, K/V deltas,
and summed embeddings. Timed runs alternate which mode goes first for each captured frame and
include the parallel FP32 heads in both modes.
Projection time includes the packed weight reads, FP32 arithmetic and worker dispatch. Other
graph time is the remainder of `Module::forward`. The K/V commit timing covers copies from
its returned deltas into the next forward's cache. The weight count is the sum of logical
packed weight bytes across projection calls.

To try the paired kernel in the Android BF16 voice path, set `log.tag.LamiQwenPairedBody`
to `DEBUG` before opening the session. `LamiQwenTts` records `qwen_paired_body status=enabled`
when the session selects it. A legacy prebuilt keeps the single-tile kernel.

## Replay two independent Code Predictor streams

```sh
python scripts/voice/export_qwen3_tts_bf16_predictor.py \
  --checkpoint /path/to/checkpoint --output BF16-two-stream.pte --independent-batch 2
lami_qwen_bf16_runner --dual-frame-trial \
  BF16.pte capture-a.f32 capture-b.f32 BUNDLE 4 trace-a.bin trace-b.bin BF16-two-stream.pte
java -jar verify-frame-trial.jar trace-a.bin
java -jar verify-frame-trial.jar trace-b.bin
```

The trial uses the common frame prefix from two distinct captures. Each lane has its own
cache, Talker inputs, rotary inputs, embeddings, and seeded draws. It processes the two
lanes at the same predictor position, shares the packed projection weights, and checks both
lanes against separate single-position replays. The report includes total time for two frames
and time to first completion. The batched call returns both frames together. Timings cover
the predictor and omit time waiting for another stream, Talker execution, and audio playback.

The Android debug path uses the same model input and cache layout. It registers the two-lane
JNI methods when the normal BF16 stage opens. The APK library continues to expose its four
original JNI symbols, and a legacy library can still run the single-lane path.

## Replay fixed-width verification

Export a verifier with the Code Predictor checkpoint used for the single-position `.pte`.
Run the exporter in the same PyTorch and ExecuTorch environment used for the single-position model.
The example uses width 2. The speculative trial also accepts widths 3 and 4 with the corresponding export.

```sh
python scripts/voice/export_qwen3_tts_bf16_predictor.py \
  --checkpoint /path/to/checkpoint --output BF16-width2.pte --width 2
lami_qwen_bf16_runner --speculative-frame-trial \
  BF16.pte captured-inputs.f32 BUNDLE 4 speculative-trace.bin 2 BF16-width2.pte
lami_qwen_bf16_runner --batch-initial-frame-trial \
  BF16.pte captured-inputs.f32 BUNDLE 4 initial-trace.bin 2 BF16-width2.pte
java -jar verify-frame-trial.jar speculative-trace.bin
java -jar verify-frame-trial.jar initial-trace.bin
```

The speculative trial reuses the last verified hidden state to propose the next codes. Each
proposal and its target use the same seeded sampler draw. The verifier scores the target
rows in causal order and commits the cache through the row preceding the first guessed
input that differs from the target. The initial-batch trial evaluates the two known inputs
in one forward pass, then runs the remaining positions one at a time.

The JSON reports code and summed-embedding parity, bitwise parity and maximum absolute
error for hidden states and cache deltas, forward call counts, accepted drafts, and isolated
frame median and p95. Each command writes a token trace that the same Kotlin verifier can
read. Both modes run in the standalone executable. The Android JNI runtime uses the
single-position projection kernel.


## Compare delegate and projection thread counts

The standalone runner accepts an optional `--delegate-threads N` prefix (`N` is
1–8). It configures XNNPACK once, before loading any model, and uses a separate
pool with the existing positional `THREADS` count for BF16 projections and
parallel heads. Without the prefix, existing commands keep their shared pool
and existing output format. The prefix applies only to this process; it does
not change a model, Android settings, or the production default.

For a controlled comparison use the single-tile body and serial production
heads, save complete output traces, then time four untraced passes:

```sh
lami_qwen_bf16_runner --thread-frame-trial \
  BF16.pte captured-inputs.f32 BUNDLE 4 shared.tokens shared.states
lami_qwen_bf16_runner --delegate-threads 4 --thread-frame-trial \
  BF16.pte captured-inputs.f32 BUNDLE 4 split4.tokens split4.states
lami_qwen_bf16_runner --delegate-threads 1 --thread-frame-trial \
  BF16.pte captured-inputs.f32 BUNDLE 4 split1.tokens split1.states
cmp shared.tokens split4.tokens && cmp shared.states split4.states
cmp shared.tokens split1.tokens && cmp shared.states split1.states
java -jar verify-frame-trial.jar split1.tokens
```

Use the same model, capture, bundle and host for every run. Run configurations
in alternating process order. The JSON names both pool sizes, serial heads,
repeat count, and median/p95 times for the frame, forward, projections,
remaining graph, cache commit, and heads. Provide fresh nonexistent output
paths for every trial; existing files, directories and symlinks are rejected
before either trace is opened. The two paths must also resolve to different
canonical destinations (for example, `trace` and `./trace` are the same path).
Token records contain 2,048 FP32
logits followed by an int32 code for each of 15 codebooks per frame. State
records contain each of the 16 steps' 1,024 hidden values and two 5,120-value
K/V deltas, followed by the 1,024 summed embedding values. Binary traces use
native byte order. Their comparison establishes cross-topology parity; a
successful single trial alone does not. Timed passes exclude trace writes and
checks, model loading, JNI, Talker, waveform decoding, and audio playback.

Android comparison builds can set `-DLAMI_QWEN_BF16_DELEGATE_THREADS=1` in CMake;
allowed values are 1–8 and the default remains 4. This only changes each
library's private XNNPACK delegate pool. Session projection pools retain the
existing caller-supplied count. Rebuild and restart the process between
configurations; never resize the delegate pool while a model is loaded. Host
measurements do not establish a speedup on the Nubia device.


## Experimental hardware BF16 dot products

Use `--linear-kernel bf16-dot2` with `--thread-frame-trial` to try two-term
BF16 activations, or `bf16-dot` for a single BF16 activation. The default
`exact` keeps the previous FP32 FMA arithmetic. These candidates retain the
model's BF16 weight values but change activation precision and accumulation
order; code agreement and speech quality must be measured, not assumed.

```sh
lami_qwen_bf16_runner --delegate-threads 1 --linear-kernel exact --thread-frame-trial \
  BF16.pte captures.f32 BUNDLE 4 exact.tokens exact.states
lami_qwen_bf16_runner --delegate-threads 1 --linear-kernel bf16-dot2 --thread-frame-trial \
  BF16.pte captures.f32 BUNDLE 4 dot2.tokens dot2.states
```

Both prefixes can appear in either order. Approximate modes are deliberately
rejected by the older trials that claim exact parity. Output traces have the
same format; compare numerical errors, sampled codes, and complete feedback
utterances. The report adds kernel/backend names and packed weight cache bytes,
pack count, and packing time. Packing happens once per matrix during the warm
pass and is excluded from the later untraced timings. The packed representation
adds approximately another model body's weight allocation; account for that
memory and cold-start cost separately.

The hardware path requires x86 AVX512-BF16 or ARM BF16 dot instructions and
checks CPU capability before use. An explicitly requested unsupported mode
fails instead of silently measuring another kernel. Original PTE files stay
unchanged. Android comparison builds can set
`-DLAMI_QWEN_BF16_LINEAR_KERNEL=bf16-dot2`; default `exact` remains unchanged.
No Android speed or quality claim follows from a PC benchmark.

### Experimental GGML integer projections

Optional modes `q8_0`, `q6_k`, `q5_k`, and `q4_k` quantize the model's
BF16 projection weights once into a session-owned GGML cache. Each activation
row is quantized once, then the existing projection pool partitions output
rows for direct GGML vector dot products. The original PTE and exact default
remain unchanged. These modes change weights and activations, so full Talker
feedback and decoded speech need quality validation.

Enable the dependency from a compatible, pinned source checkout:

```sh
cmake -S scripts/voice/qwen3_tts_bf16_runner -B build/quant-runner \
  -DEXECUTORCH_ROOT=/path/to/executorch \
  -DLAMI_QWEN_ENABLE_GGML=ON -DLAMI_QWEN_GGML_ROOT=/path/to/pinned/llama.cpp
```

The source root may alternatively point directly to the `ggml` directory.
CMake builds static CPU/base libraries with their transitive dependencies and
without a second OpenMP worker pool, KleidiAI, or non-CPU backends. Android cross-compilation uses
`armv8.2-a+dotprod`; runtime checks require ASIMDDP before calling GGML.
A host-native dependency is only suitable for that host. Builds with GGML
disabled reject quantized modes explicitly.

Use the same replay command and C API, for example
`--linear-kernel q5_k --thread-frame-trial ...`. Android comparison builds may
also set `-DLAMI_QWEN_BF16_LINEAR_KERNEL=q5_k` when GGML is enabled.
`packed_weight_bytes` reports actual quantized weight payload bytes,
`weight_pack_calls` counts cached matrices, and `weight_packing_ms` reports
their initial conversion time. The cache is additional to mapped PTE weights;
packing uses a temporary FP32 row. Warm timing excludes packing. No weight
quantization occurs on subsequent calls for the same matrix.
The legacy `weight_bytes_per_frame` retains original BF16 payload accounting,
identified by `weight_bytes_basis`. `effective_weight_bytes_per_frame` sums
the active kernel's weight payload per projection/input row. This is a logical
read volume; cache reuse means it is not a measurement of DRAM traffic.

### Persistent quantized weight sidecars

Persistence is disabled by default. To prepare a cache offline, run one replay
with both cache options (the token/state trace paths must be new):

```sh
lami_qwen_bf16_runner --delegate-threads 1 --linear-kernel q4_k \
  --quant-cache-dir BF16.pte.quant-cache --quant-cache-mode read-write \
  --thread-frame-trial BF16.pte captures.f32 BUNDLE 4 prepare.tokens prepare.states

lami_qwen_bf16_runner --delegate-threads 1 --linear-kernel q4_k \
  --quant-cache-dir BF16.pte.quant-cache --quant-cache-mode read-only \
  --thread-frame-trial BF16.pte captures.f32 BUNDLE 4 cached.tokens cached.states
```

The first complete Code Predictor forward prepares all 35 matrices. Q4_K
payloads total 44,236,800 bytes, plus 128 header bytes per matrix. The second
process checks every original BF16 weight byte and cached payload before using
the cache. Loading copies into the same owned packed buffers used by ordinary
quantization; arithmetic and payload bytes are unchanged. Original PTE files
are never modified. A missing, stale, truncated or corrupt entry is discarded
and recomputed in memory. Read-only access does not repair or create files.
Read-write access publishes complete files using an exclusive temporary file,
file sync, atomic rename, and directory sync; abandoned temporary files are
ignored.

The 128-byte little-endian header contains magic/version, size, GGML type,
endianness marker, input/output dimensions, original/payload byte lengths,
canonical XXH3-128 digests of the entire source and payload, and the 40-byte
GGML revision `2da668617612d2df773f966e3b0ee22dc2beef7b`. CMake requires that
revision. The cache ABI uses GGML QK_K=256 blocks; changing the GGML layout or
quantizer requires a new revision/format tag. Checksums protect local cache
consistency; they are not authentication signatures. xxHash 0.8.0 comes from
the pinned ExecuTorch flatcc dependency and is inlined privately; its license
is retained in `XXHASH_LICENSE.txt`.

Reports distinguish resident `cache_entries` (also the historical
`weight_pack_calls`) from actual `quantization_calls`. A fully cached load has
35 hits, zero misses and zero quantization calls. `weight_packing_ms` counts
actual conversion only; `weight_prepare_ms` includes all initial preparation.
`cache_hash_ms`, `cache_read_ms`, and `cache_write_ms` separate checksum and
I/O costs; hits, misses, invalid entries, writes and write failures are also
reported. Invalid entries are a subset of misses. File-system cache warmth
affects cold measurements even when weight quantization is skipped.

Android comparison builds can opt in with:

```sh
-DLAMI_QWEN_ENABLE_GGML=ON -DLAMI_QWEN_GGML_ROOT=/path/to/pinned/llama.cpp \
-DLAMI_QWEN_BF16_LINEAR_KERNEL=q4_k -DLAMI_QWEN_BF16_DELEGATE_THREADS=1 \
-DLAMI_QWEN_QUANT_CACHE=ON
```

This reads `${model_path}.quant-cache` only. The directory must be provisioned
with matching sidecars separately; no device deployment is performed by these
PC tools. Missing entries still use the selected quantized kernel and its
normal in-memory preparation. Exact/delegate-four builds remain the default.

### Host feedback C API

Build the `lami_qwen_bf16_host` shared target for a Python/other host feedback
loop. All embedded ExecuTorch/XNNPACK symbols are hidden; only these C functions
are exported. Do not load a build that exports the private runtime symbols into
an interpreter already using another ExecuTorch runtime.

```c
void* lami_cp_open(const char* pte_path, int delegate_threads,
                   int projection_threads, const char* kernel_name);
void* lami_cp_open_cached(const char* pte_path, int delegate_threads,
                          int projection_threads, const char* kernel_name,
                          const char* cache_directory, int cache_mode);
int lami_cp_step(void* handle, const float* hidden_1024,
                 const float* cosine_128, const float* sine_128, int position,
                 float* out_hidden_1024, float* out_k_5120, float* out_v_5120);
void lami_cp_close(void* handle);
const char* lami_cp_last_error(void);
```

The returned session owns its independent projection pool, packed weights,
and K/V buffers. Position zero resets a frame; positions 1–15 must follow in
order. All output deltas are returned, including the final unused delta. A
successful step returns zero; failure returns -1 and a thread-local error.
Open returns null on failure. This is a private serialized-owner API: do not
close a handle while another call uses it, reuse a closed handle, or share one
handle concurrently. After a failed step, close the session or restart at
position zero; do not continue the failed frame. The Python adapter owns each
handle until all calls have completed.
The library configures its delegate pool once per process; another open with a
different delegate count is rejected. Use separate processes for those tests.
Caller buffers must have the documented sizes, and must not alias each other.

Open loads the forward method, but does not execute a warm-up forward.
The first inference includes weight conversion for approximate kernels and
other first-use effects; report it separately from warmed inference.

The optional cached-open entry point uses cache mode 0 (disabled), 1
(read-only), or 2 (read-write). Nonzero modes require a directory and a GGML
kernel. Options belong to that handle; no environment/global cache settings
are used. The original open entry point always disables persistence. Closing
a cached handle prints one `quant_cache_summary` JSON event to stderr with its
actual hit/miss/conversion and timing counters; this distinguishes genuine
cache hits from fallback preparation in host feedback validation.


## Probability-ratio speculative verification (host prototype)

The standalone runner also has an opt-in probability-preserving sampling trial.
It uses the existing width-2/3/4 verifier exports; no extra model training is required:

```sh
python3 -m unittest discover -s scripts/voice -p test_qwen_speculative_sampling.py -v
lami_qwen_bf16_runner --probabilistic-frame-trial \
  BF16.pte captured-inputs.f32 BUNDLE 4 report.jsonl 2 BF16-width2.pte 42
```

The final seed is optional (default 42). The report path must not already exist.
This command requires the exact BF16-storage/FP32-arithmetic kernel; approximate
projection modes are rejected. It is excluded from production JNI and the host C API.

The prior `--speculative-frame-trial` keeps its same-draw token-match contract.
The new trial applies temperature 0.9 and top-k 50 to both target and draft logits,
accepts a proposal using an independent draw with probability `min(1, p/q)),
and samples from normalized `max(p-q, 0)` after the first rejection. It commits
only verifier rows with accepted input prefixes. If all drafts are accepted it
samples the bonus code from the target's last verified row. A short remainder
runs sequentially; no bonus extends beyond the 15 residual codebooks.
EOS and the repeated-code penalty belong to Talker, which this trial does not run.

A traced warm pass replays the candidate's selected codes through the original
single-position graph and requires bit-exact logits, hidden states, K/V deltas,
and summed embeddings. It also compares the new filtered CDF against the actual
existing `sample_head` with nine draws per code. Same-seed output tokens or PCM
are not expected to match because the new protocol consumes different random
draws. The JSONL report is not the old Kotlin token-trace format.

Four subsequent untraced passes per mode compare sequential, same-draw-match,
and probability-ratio generation in round-robin order. Frame median/p95 pool all
frames from all four passes; first-frame median and corpus-sum median each use
four values. The initial correctness pass warms the models and is excluded from
timing. These are captured Code Predictor conditions, not a Talker-feedback
utterance, first PCM, or end-to-end playback measurement.

The standalone sampler tests cover exact branch-mass reconstruction, filtered
support, temperature and signed-zero ties, invalid inputs, and 400,000 fixed-seed
empirical single-token/conditional-trajectory samples including first rejection,
bonus, and EOS. See [the dated host results](../../../docs/qwen-code-predictor-probabilistic-speculation-20261214.md)
for the measured scope and the decision to keep this outside production defaults.
