# Native Talker: full and compact KV outputs

The shared C++ core owns KV caches, retains the selected slot, supports lossless 64 → 128 → 256 growth, and saves/restores an identical nine-input prefix. The Android JNI bridge and Linux host API use the same core. Full-output models keep their existing behavior: mode 0 copies the full cache, mode 1 retains the selected slot, and mode 2 audits untouched output slots. Compact delta-output models require mode 1; metadata validation rejects mixed or malformed output shapes.

Delta output changes only the final graph result: `[28,1,8,capacity,128]` full caches become `[28,1,8,1,128]` new K/V values. INT4 weights, projections, RoPE, attention and sampling are unchanged. The native core scatters the compact output to its owned cache. It does not batch tokens, truncate context or change model precision.

## Export from the original checkpoint

The exporter is `../graph/export_main_cache_source.py`. `--kv-output full` is the default and preserves the existing output contract. The opt-in delta path requires the original INT4 attention path, a separately named output containing `delta`, and a nonexistent output file.

Validated export environment: Python 3.12.3, Torch 2.14.0, torchao 0.18.0, ExecuTorch 1.4.0, qwen-tts 0.1.1 and transformers 4.57.3. Supply the original LAMI cute checkpoint and QAT `main-final.pt` (SHA256 `0e2f168fa0f738417f4ae747a3bd63ead90047b517e15addec996c4f755614bf`). No checkpoint or generated PTE is stored in this source directory.

From `scripts/voice/qwen3_tts_streaming`:

```sh
python graph/export_main_cache_source.py \
  --model /path/to/lami-cute-checkpoint \
  --qat-state /path/to/main-final.pt --precision int4 --capacity 64 \
  --kv-output delta --output /path/to/models/stateless-28-int4-delta-cache64-et14.pte \
  --report /path/to/models/delta64-export.json
```

Repeat with capacities 128 and 256 and distinct output/report paths. Omit `--kv-output delta` to retain the full-cache contract. The older `run_export128.py` remains a PC-specific full-output helper; it records the current exporter hash and separately pins the historical exporter used for the original model.

## Build without cached native archives

Use an ExecuTorch source checkout at commit `3dd7ccd1d863fad22639dd2d918ae34a41ce45f0`, with its pinned submodules initialized and documented Python build dependencies installed. The CMake entrypoint verifies this Git revision and does not fetch dependencies. For the validated extracted archive without Git metadata, also pass `-DEXECUTORCH_ARCHIVE_REVISION=3dd7ccd1d863fad22639dd2d918ae34a41ce45f0`; it checks six pinned runtime/build entrypoint hashes as well. Keep the archive provenance, because these checks do not certify every source/submodule file. It preserves the private static runtime, version-script exports, separate multiply/add compilation and Android 16 KiB alignment.

Linux host:

```sh
cmake -S scripts/voice/qwen3_tts_streaming/native_talker -B build/lami-talker-host \
  -DEXECUTORCH_ROOT=/path/to/executorch -DCMAKE_BUILD_TYPE=Release
cmake --build build/lami-talker-host --target lami_talker_host -j2
```

Android ARM64, using the validated NDK version 28.2.13676358:

```sh
cmake -S scripts/voice/qwen3_tts_streaming/native_talker -B build/lami-talker-android \
  -DEXECUTORCH_ROOT=/path/to/executorch -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_TOOLCHAIN_FILE=/path/to/android-ndk/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 -DANDROID_STL=c++_static
cmake --build build/lami-talker-android --target lami_qwen_talker -j2
```

The standalone Android CMake configure and compilation of the JNI object with its generated compiler flags passed. A complete fresh build requires 1,488 dependency actions and was not run in this smoke check; it is not claimed as a validated fresh link. The delivered binary was separately compiled/linked with the pinned archive recipe, checked for JNI exports/16 KiB alignment, and passed the device parity test. Smoke evidence is `talker-delta/fresh-cmake-smoke.json` in the delivery directory. `build_talker.py` and `../android_talker/build_android_talker.py` retain those faster local archive-based build paths; their templates and archives are optional machine-local inputs, not hidden source dependencies of the CMake entrypoint.

## Validation and deployment

The candidate under `/mnt/cache/lami-qwen-realtime-native-20261116/talker-delta/` passed PC frozen-input comparison for every hidden value and the entire owned K/V cache at all 144 steps, both growth boundaries, prefix replay and reset. The same dual-format library passed the original full-output models and modes 0/1/2. Android subsequently passed 144 hidden outputs bit-for-bit, prefix/reset/growth and invalid-position checks. These statements do not establish end-to-end speed or audio quality for every text.

Equal slot-mode PC paired replay medians were 15.365 → 12.922 ms (64), 25.323 → 17.737 ms (128), and 46.412 → 30.179 ms (256). Cache snapshots were outside timed calls. Audit-mode parity logs are not speed comparisons. Freshly exported models or rebuilt libraries require new parity and deployment-hash verification; do not bypass application pins because a new file has a different hash.

`device-staging-manifest.json` in that delivery directory records the validated native library and all PTE hashes. Full and delta PTEs use separate filenames. Android diagnostic selection uses `lami.qwen.realtime.talker=delta`; test arguments are `qwenAdaptiveTalker=delta`, `voiceQualityTalker=delta`, and `qwenNpuTalker=delta`. The comparison reference remains the original full-cache256 file. Ordinary/default selection is owned by application policy and is not changed by this exporter or native build.
