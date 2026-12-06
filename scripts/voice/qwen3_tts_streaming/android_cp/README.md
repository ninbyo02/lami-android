# Android Q4 Code Predictor runtime

This is a separate ARM64 JNI library for the explicitly selected Qwen realtime voice. The existing liblami_qwen_bf16.so and its exact predictor are retained. The private runtime statically links its own ExecuTorch/GGML symbols and exports only the four LamiQwenRealtimePredictorStage entry points.

Build on the validation PC:

```sh
python3 scripts/voice/qwen3_tts_streaming/android_cp/build.py --output /mnt/cache/lami-qwen-android-realtime-20261116/cp/arm64-v8a
```

The helper reuses the recorded Q4 cached ARM64 compile/link recipe at /mnt/cache/lami-cp-dot-20261116/android-q4_cached-delegate1/arm64-v8a/build-commands.json. It requires the existing pinned ExecuTorch static archives and generated headers, GGML static archives, Android NDK28.2.13676358, and the local source tree. It does not download or rebuild those dependencies. The library uses a private one-thread delegate pool and the projection thread count passed by Kotlin (four in the selected profile).

The source runner.cpp is shared with the existing exact runtime. LAMI_QWEN_REALTIME_JNI changes the JNI class to LamiQwenRealtimePredictorStage, registers cache diagnostics, and skips all registration on the existing paired predictor class. The original compile path remains unchanged without that define. Build-time kernel selection for the new library is q4_k with read-only cached weights.

The BF16-storage/FP32 predictor PTE is unchanged: SHA256 150c7d9da98596acc4e6c8d90cb81e89c8a9a44c9093b4b3eb692aa8697c015c, 157441968 bytes. Quantized sidecars are read from a directory named model.path + ".quant-cache". The validated source cache contains35files,44241280bytes, from /mnt/cache/lami-cp-dot-20261116/q4-weight-cache. File hashes and the expected35hits/0quantizationcalls after a complete frame are recorded in /mnt/cache/lami-qwen-android-realtime-20261116/cp/cache-deployment-manifest.json.

Missing or invalid sidecars safely fall back to in-memory quantization; merely supplying the directory does not prove the cache was used. The wrapper's diagnosticsNative JSON reports hits, misses, invalid entries, quantization calls, packed bytes, and preparation timing. Inspect these after actual generation.

The packed head function retains the original FP32 multiplication/addition semantics, and the wrapper verifies the first result bitwise against the serial kernel before enabling it. It does not quantize output heads.

The build performs ELF architecture, dependency and exported-symbol checks. The artifact has16KiB load-segment alignment. Build metadata and source hashes are written alongside the library. These host checks do not establish device speed or output parity; those require instrumentation on the phone.
