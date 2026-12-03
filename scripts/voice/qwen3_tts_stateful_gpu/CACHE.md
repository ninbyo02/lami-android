# GPU program cache and Android replay

The Android adapter supports LiteRT's compiled OpenCL program cache. It preserves FP32, full GPU delegation, the pinned model and resident tensor states. Cache selection changes startup work; it does not serialize waveform history or alter codec IDs.

`LamiQwenGpuStreamingAssets` uses `.program-cache` below the approved `waveform-gpu` directory. The process-local property `lami.qwen.realtime.gpuProgramCache=false` disables it for diagnostics. Ordinary use leaves diagnostic logging disabled. The cache namespace includes model/rotary/runtime hashes, Android build and partition fingerprints, security patch and ABI. LiteRT independently validates the exact OpenCL driver version when reading a compiled cache. A lifetime file lock prevents simultaneous writers.

Optional cache preparation and known cache path/lock failures continue with uncached FP32 GPU execution. Model/runtime identity failures and unrelated GPU failures remain errors. Cache observation failures do not close a working decoder. The SDK handles missing/corrupt/stale compiled-program caches by compiling GPU programs; no CPU fallback is introduced. `evidence/program-cache/sdk-source-audit.json` records the inspected SDK sources. Newly compiled programs flush on the fifth invocation, or during destruction if fewer calls ran.

## Measured new-process experiment

Each row used a distinct Android process, one GPU constructor and the same 35-frame preview. OS page cache and driver cache were not cleared. The two disabled trials surround the cache trials.

| Condition | GPU constructor | Fixed-code first PCM | Native prepare/compile/upload |
|---|---:|---:|---:|
| Disabled before | 4.711 s | 4.853 s | 4.150 s |
| Enabled, initially empty | 4.906 s | 5.036 s | 4.644 s |
| Enabled, cache retained | 2.068 s | 2.201 s | 1.797 s |
| Disabled after | 4.941 s | 5.070 s | 4.690 s |

The retained-cache condition reduced constructor time by 2.758 s, or 57.1%, against the median disabled result. Its 668,360-byte compiled cache persisted across process restarts. All four raw FP32 waveforms were byte-identical and remained within 1 PCM16 of the original CPU golden.

These are waveform-component measurements after fixed codec IDs are available. They exclude Talker/Code Predictor loading, text generation, playback and the rest of application startup. Program caching does not eliminate graph preparation or weight upload. The original reports and independent summary are retained under `evidence/program-cache/`.

Direct SDK cache-hit counters remain unobserved. The saved delegate logs were empty: the GPU accelerator has a private logger, separate from the runtime logger controlled by the diagnostic wrapper. The timing toggle and identical output are the evidence; file presence alone is not described as a confirmed SDK hit. The SDK offers environment option 25 to propagate minimum logger severity, but that diagnostic extension was not applied to this experiment or ordinary sessions.

## Device staging and tests

`fixtures/android-manifest.json` is the exact Android fixture manifest, SHA256 `98a558c7814f3570812805eb5c60e0026ba55ba7231f39e172365a8f4b248cf6`. Copy it to the target application's private `files/diagnostics/qwen-waveform-stateful-gpu/fixtures/manifest.json`, together with the five `.codes.i64le` and `.golden.wav` files in this package. The separate `fixtures/manifest.json` is for the portable host validators.

Place the reproduced corrected TFLite and two rotary tables under private `files/diagnostics/qwen-waveform-stateful-gpu/models/`, keeping the export filenames. The Android manifest also names the existing pinned CPU stateful decoder and LiteRT GPU runtime files. It is a test contract; it does not replace production assets or models.

Run `LamiQwenStatefulGpuInstrumentedTest#comparesFixedCodesOnFp32CpuAndStatefulGpu` with `qwenStatefulGpuComparison=true` for the complete five-fixture CPU/GPU quality and state-history gate.

For startup trials, use `LamiQwenGpuColdLoadInstrumentedTest#measuresPinnedGpuWaveformColdLoad` with:

- `qwenGpuColdLoad=true`.
- One unused `qwenGpuCacheTrialKey` shared across the trial group.
- `qwenGpuProgramCache=false`, then `true`, then `true`, then `false`.
- A fresh target process between each trial; retain distinct process IDs and all reports.

The test saves reports and PCM under private `files/diagnostics/qwen-waveform-gpu-cold/run-*`. It closes the decoder before reporting completion. It does not clear unrelated caches, change power/audio preferences, generate text or play audio.

The optional `qwenGpuCacheBlockedRoot=true` check requires cache enabled and a separate unused trial key. It creates a file at that new diagnostic cache-root path, leaving production models/cache untouched. The test requires a nonempty cache-fallback reason, uncached GPU execution and the same original CPU PCM16 gate. This exercises optional cache unavailability; it does not relax model/runtime identity checks.

The blocked-root check passed on the final APK. It reported the cache preparation failure and `program_cache=disabled`, retained full FP32 GPU delegation with CPU excluded, and returned exactly 67,200 finite samples. PCM16 differed from the original CPU reference by at most 1; raw FP32 output was byte-identical to all four cache trials. The decoder closed successfully. `evidence/program-cache/blocked-root.json` and `final-apk-cache-audit.json` retain the proof. The final APK SHA256 is `1d82ee7a16bd35138e5b22ebf17b7ac9eb0f9668493ab62626834697a4980aaf`; its ARM64 waveform JNI SHA256 is `bfd78823bf01721ec11f04b523b078daa61f0294de60e55704180208fa531cec`. Its DEX and waveform JNI bytes match the Gradle-built APK; only the separately documented unrelated LLM libraries were preserved during packaging.
