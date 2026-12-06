# Experimental Qwen residual-code student

This is an opt-in research adapter for the LAMI Qwen3-TTS realtime voice. Normal app selection and the existing voice remain unchanged when the experimental properties are absent. No student is loaded merely because its files exist. Student inference is restricted to a debug app; a release app rejects an explicit student request.

Status on 2026-11-16: the adapter, runtime and instrumentation compile; the candidate app build and 251 JVM tests passed. Source controls passed 24 checks. The promoted Android student has **not yet completed a whole-TTS or concurrent-LLM phone test**: the phone became unreachable before APK/model installation. Component benchmarks and export parity do not establish voice quality, startup latency or uninterrupted playback. The candidate is not a production voice replacement.

## Model contract and location

The app-private manifest location is exactly:

```text
/data/user/0/io.github.ninbyo02.lami/files/local_models/tts_audition/qwen3/lami-cute-realtime/experimental-tail/<selector>/manifest.json
```

The path is resolved relative to the installed realtime Talker directory. Use a selector matching `[a-z0-9][a-z0-9_-]{0,63}`. The complete standard realtime voice assets must already be installed. Stage model artifacts and their unchanged manifest together; pin the SHA-256 of the manifest bytes, not a reserialized JSON object. These process-local Java properties are the only selector:

| Property | Value |
| --- | --- |
| `lami.qwen.realtime.experimentalTail` | Directory selector |
| `lami.qwen.realtime.experimentalTailManifestSha256` | Lowercase 64-character manifest SHA-256 |
| `lami.qwen.realtime.experimentalTailThreads` | `1`, `2` or `4`; default `2` |

Both selector and manifest hash are required together. A malformed explicit request fails; it does not silently select another voice. The test wrapper sets these properties only for its invocation and restores earlier values in `finally`. Android `setprop` does not set Java `System` properties.

The current host candidate is `/mnt/cache/lami-qwen-next-20261116/student/student-tailgru2-corpus/export`, with manifest SHA-256 `1ef87578f9f06c85d937b8ef28d771e70d326365db9745f4de2982729d3a4e9c`. This is an export identity, not evidence of installation. For example, it can be staged as selector `gru2-corpus`. The export has 15 PTE artifacts totaling 58,083,840 bytes: `init.pte` and `step-0.pte` through `step-13.pte`. Do not copy fixture arrays, training data or checkpoints into the app.

Supported schema-1 GRU manifests declare `kind: "experimental hybrid conditional TailGRU"`, `keep_original_codebooks: 2` (or 4), `width: 256`, `tail_steps: 16-K`, and all artifact names, byte counts and SHA-256 values. Shapes are:

- Init: three FP32 `[1,1024]` inputs to one `[1,256]` state.
- Each static step: state `[1,256]` and previous code embedding `[1,1024]` to logits `[1,2048]` then next state `[1,256]`, in that order.
- Every artifact hash and shape is checked. All file hashes are verified before native modules load.

The parallel MLP path remains supported: explicit `kind: "experimental hybrid tail student"`, `student-tail.pte`, three `[1,1024]` inputs, output `[1,16-K,2048]`, and pinned file size/SHA-256.

K includes main codebook 0. The original predictor samples books 1 through K-1. Init receives the main Talker hidden, the normalized predictor hidden that **predicted** book K-1, and its sampled embedding before it enters another original predictor step. GRU step 0 also consumes that last kept embedding, as trained; later steps consume the immediately previous newly sampled embedding. All 15 residual sampling calls retain the original sampler/random sequence, and all 16 embeddings feed the next Talker position. Student init and step time is counted under predictor forward time.

## Device tests

Use matching standard-debug app and AndroidTest APKs, existing realtime assets, and (for concurrent testing) the installed production NPU LLM payload. Confirm the current ADB serial; wireless ports may change. Before installation or tests, run the repository foreground guard:

```bash
bash scripts/voice/check_lami_test_device.sh adb -s "$ANDROID_SERIAL"
```

The guard requires leaving LAMI for the home screen. Set `LAMI_ALLOW_FOREGROUND_DEVICE_TEST=1` only when intentionally allowing the running app to close. The test's `*Foreground=true` option launches the synthetic benchmark activity; it is separate from that host guard and is not a ChatScreen test.

Use `LamiQwenStudentInstrumentedTest`, not just the underlying harness, to require actual student execution. Example after the candidate has been staged and its manifest verified:

```bash
adb -s "$ANDROID_SERIAL" shell am instrument -w -r \
  -e class io.github.ninbyo02.lami.tts.LamiQwenStudentInstrumentedTest \
  -e qwenStudent true -e qwenStudentMode quality \
  -e qwenStudentModel gru2-corpus \
  -e qwenStudentManifestSha256 1ef87578f9f06c85d937b8ef28d771e70d326365db9745f4de2982729d3a4e9c \
  -e qwenStudentThreads 4 \
  -e voiceQuality true -e voiceQualityVoice realtime \
  -e voiceQualityForeground true -e voiceQualityRounds 2 \
  -e voiceQualityPredictor native -e voiceQualitySegmentation reference \
  -e voiceQualitySchedule overlap \
  io.github.ninbyo02.lami.test/androidx.test.runner.AndroidJUnitRunner
```

The quality harness captures unthrottled PCM and WAV files without AudioTrack or an LLM. Its default short text is a smoke test, not a held-out quality evaluation. Supply `voiceQualityText` using a shell-safe argument mechanism for additional texts. Baseline comparisons must run `LamiQwenVoiceQualityInstrumentedTest` directly with the same `voiceQuality*` options and no student properties.

For a real NPU LLM stream plus production speech owner and AudioTrack, replace the quality flags with:

```text
-e qwenStudentMode npu
-e qwenNpuConcurrent true
-e qwenNpuForeground true
-e qwenNpuRounds 2
-e qwenNpuMaxTokens 256
-e qwenNpuAudible false
-e qwenNpuRequireContinuous true
-e qwenNpuRequirePlaybackOverlap true
```

Keep the class, student selector/hash/threads and test runner unchanged. This test requires an SM8750 arm64 device and a valid production NPU model; `qwenNpuModel` can specify its absolute app-accessible path. Muted playback still uses real AudioTrack. The strict continuity/overlap flags are deliberate evaluation requirements; a failure is useful evidence, not a reason to drop the criteria. Baseline concurrent runs use `LamiQwenNpuConcurrentInstrumentedTest` directly with the same NPU options and no student properties. Preserve the LLM payload, normal voice preferences and chat database.

Reports are under app-private `files/diagnostics/qwen-quality/` (quality) or `files/diagnostics/qwen-realtime/` (NPU). The wrapper requires exactly one new passed report, the requested manifest and thread count, positive student frame deltas in every round, one completed frame per init call, `16-K` student steps per frame, main EOS, 16 codebooks and no full-decoder fallback. Check instrumentation success too: an underlying report may be written before a wrapper assertion fails.

## Acceptance before adoption

Compare the existing LAMI cute voice against the same inputs with the candidate, both cold preparation and repeated resident runs. Include short/long Japanese, punctuation, varied sentence endings and held-out texts excluded from student fitting. Keep protected evaluation texts out of training.

Record first PCM and playback delay, generation RTF, actual played duration, chunk arrival gaps, AudioTrack underruns, EOS/completion and thermals. RTF below 1 for an isolated short sample does not prove continuous LLM-following speech; the concurrent NPU run must pass continuity and overlap checks across repeated longer runs. Account for input waiting and playback backpressure in concurrent source RTF.

Listen to matched WAVs for noise, abrupt pitch/timbre changes, pronunciation, missing/repeated words and the requested cute voice. Add ASR and acoustic comparisons as supporting evidence; they do not replace listening. Student training loss, argmax parity on exported fixtures and fast component timing alone do not meet the adoption gate. Keep the current production voice selected until quality and complete on-phone measurements support a change.

## Portable source control checks

`run_control_test.py` compiles the actual repo student adapter and sampler, extracts the actual runtime's nested frame body, and substitutes only the ExecuTorch boundary and debug BuildConfig. It needs Python 3, Java 17+ and already-cached Kotlin/JVM dependencies; it does not run Gradle or use Android, a phone, GPU, model weights, audio or corpus texts.

```bash
python3 scripts/voice/qwen3_tts_research/android_tail/run_control_test.py \
  --output /tmp/lami-tail-control
```

Defaults discover Kotlin compiler/stdlib/script 2.3.0, reflect 2.2.21, coroutines 1.9.0, annotations 23.0.0 and JVM org.json 20180813 from the Gradle module cache. Use `--gradle-cache`, `--java`, or explicit `--compiler-classpath` and `--classpath` to use another prepared environment. Dependencies are never downloaded. Generated sources, commands, logs and `receipt.json` stay in the output directory.

The 24 controls cover disabled defaults, K2/K4 MLP/GRU routing, repeated frames, teacher positions and final cache handling, all original random draws, all 16 embedding contributions, sequential GRU state/embedding feedback, invalid ordering, forward failure recovery, cancellation, partial-load cleanup, invalid thread settings, model-hash tampering and idempotent close. These prove control and ownership behavior with deterministic fake kernels; they do not prove numerical inference or voice quality.

`review-receipt.json` records the reviewed source identities and verified scope. Do not commit generated JARs, dependency caches, model weights, captured speech or evaluation texts here.

## Portable device helpers

Root-owned stage_model.py verifies and copies the exact GRU export with an explicit --serial, --export, --selector and --receipt. It does not install APKs or select a normal voice. Existing differing models are rejected; choose a new selector.

run_case.py takes --serial, a new --output directory, --guard scripts/voice/check_lami_test_device.sh, --mode quality or npu, and either --student-export EXPORT or --baseline. Student selector defaults to gru256-corpus and threads to4. It requires LAMI_ALLOW_FOREGROUND_DEVICE_TEST=1, launches the documented synthetic foreground Activity, and collects logs/WAV/report. NPU playback is muted. Model staging and signed APK installation are separate prior steps.

These helpers passed syntax, CLI and optimized-Python rejection checks only. Full device execution awaits reconnection. A passing NPU case records continuity/overlap; inspect underruns and actual playback overlap explicitly before claiming real time.

For strict NPU acceptance, add both --require-continuous and --require-playback-overlap to run_case.py. Without these options, success means completed measurement and validated report only; it does not mean gap-free real-time playback. The model helper verifies an app-private temporary directory before renaming it into the final selector. The measurement receipt remains failed until report retrieval and validation finish.
