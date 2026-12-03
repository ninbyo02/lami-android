# Code Predictor GPU research

These are isolated research tools. They are not connected to app builds or production defaults. The measured single-stream candidates did not improve convincingly over the existing CPU implementation, so they were not installed as an app backend.

The device was Nubia NX733J / SM8750 / Adreno 830. Each replay used 16 predictor positions with the candidate's recurrent KV state and captured real voice embeddings. Measurements exclude head projection, sampling, Talker and waveform generation.

| Candidate | Warm mean wall time per frame |
|---|---:|
| Current CPU BFDOT2/tile2, 4 projection threads | approximately 46–58 ms |
| LiteRT FP32 with resident OpenCL KV | approximately 117–140 ms |
| Custom OpenCL with exact fma | approximately 220 ms |
| Custom native mad, original BF16 weights, read-only buffers, 64 lanes | 55.3–57.0 ms |
| Same kernel, two independent streams | 63.3–67.4 ms per pair |
| Optional FP16 storage, FP32 arithmetic | 58.3–61.4 ms single; 35.8–36.1 ms per frame paired |

The paired BF16 result is equivalent to 31.6–33.7 ms per frame in throughput. It is not single-utterance latency: the streams must be independent. Clocks were uncontrolled and the CPU bracket varied; these results do not isolate allocation or lane changes from clock changes.

Adreno reported `CL_DEVICE_SINGLE_FP_CONFIG=22`, without the `CL_FP_FMA` bit. Exact OpenCL `fma` was expensive. Native `mad` reduced runtime considerably, but its FP32 rounding requirements differ. It is not an exact-arithmetic optimization. Profiling showed projection computation dominated. Time spent locking/reading hidden output includes waiting for the GPU and is not pure transfer time.

## Contents and validation scope

- `custom/`: full five-layer OpenCL implementation, fused QKV and gate/up, causal attention, resident KV, one/two independent streams, weight exporters and Android build helper.
- `litert_resident/`: the same FP32 LiteRT graph with three joined OpenCL type-14 KV banks; `CP_CACHE_MODE=roundtrip` provides the all-KV transfer control in the same binary.
- `bf16_body/`: exact snapshot of the CPU comparison source and a parameterized build recipe using existing dependency archives.
- `prepare_fixtures.py`: validates captured inputs and prepares first/middle/last frames from each supplied capture directory.
- `compare_replay.py`: compares hidden output and the same recorded sampling draws; all external paths are explicit.
- `evidence/`: original small measurements, hashes and provenance. Historical absolute paths in these JSON files identify original measurements; executable helpers do not depend on them.

Nine frames, 144 positions and 135 sampled codes were checked for each single-stream configuration. Pair variants use the first eight frames, 128 positions and 120 sampled codes. All 18 measured configurations passed the preliminary same-draw token and hidden-relative-L2 gates. Repeated hidden output within a configuration was identical.

These are teacher-forced embedding replays, not complete autoregressive speech generation or listening tests. Quality is therefore preliminary. Full speech integration was not attempted because the single-stream latency gate was not met.

The FP16 storage experiment changes 24,444 of 78,643,200 projection weights and zeros 162 tiny values. No overflow occurred; it is not lossless. See `evidence/custom__weights-fp16-audit.json`. The original BF16 artifact remains lossless relative to the pinned checkpoint weights.

## Reproduce

Use Python with NumPy; the original weight export also requires PyTorch and safetensors. Android builds were tested with NDK 28.2.13676358. The custom runner needs standard OpenCL C headers at build time and the device's OpenCL library at runtime. No device command runs automatically.

All variables below are paths explicitly selected by the caller. Use a separate output directory.

```sh
python3 prepare_fixtures.py --captures "$CAPTURE_INITIAL" "$CAPTURE_LATER" "$CAPTURE_TAIL" \
  --bundle "$VOICE_TEXT_BUNDLE" --output "$FIXTURES"

python3 custom/export_weights.py --checkpoint "$CHECKPOINT/model.safetensors" \
  --output "$OUT/weights.bin"
python3 custom/build.py --ndk "$ANDROID_NDK" --opencl-headers "$OPENCL_HEADERS" \
  --output "$OUT/custom-cp"

python3 litert_resident/build.py --sdk "$LITERT_SDK" \
  --android-runtime "$LITERT_ARM64_RUNTIME" --ndk "$ANDROID_NDK" \
  --output-dir "$OUT/litert"
```

The resident build requires the validated LiteRT 2.3.0 ARM64 runtime hashes and records its source and library hashes. Optional `--host-runtime` builds a Linux CPU smoke runner; no host GPU is used. The generated build-config shim describes C API header consumption only; it does not disable GPU hardware in the linked runtime.

The CPU baseline uses the existing Android dependency builds with their original directory layout. ExecuTorch source revision was `3dd7ccd1d863fad22639dd2d918ae34a41ce45f0`; `EXECUTORCH_BUILD` is the parent build directory containing `executorch/` and `kleidiai/`. `GGML_SOURCE` is the llama.cpp root; `GGML_BUILD` contains `ggml/src/` static archives.

```sh
python3 bf16_body/build.py --ndk "$ANDROID_NDK" \
  --executorch-source "$EXECUTORCH_SOURCE" --executorch-build "$EXECUTORCH_BUILD" \
  --ggml-source "$GGML_SOURCE" --ggml-build "$GGML_BUILD" --output "$OUT/bf16-body"
```

Native CLI contracts:

```text
custom-cp OPENCL_LIB KERNEL_CL WEIGHTS_BIN INPUT_F32 OUTPUT_F32 REPEATS BATCH LANES
cp-resident RUNTIME_DIR MODEL cpu|gpu-fp32 THREADS REPEATS INPUT_F32 HIDDEN_OUTPUT_F32 MODEL_SHA256 [KV_OUTPUT_F32]
bf16-body MODEL.pte INPUTS.f32 THREADS REPEATS HIDDEN_OUT.f32 MODEL_SHA256
```

Use `custom/predictor-mad.cl` with BF16 weights; use `predictor-mad-fp16.cl` only with the audited FP16 artifact. `predictor.cl` is the exact-fma comparison. The native CLI does not enforce weight/kernel pairing; verify the selected artifacts' hashes and storage first. Model SHA arguments to the other runners record an externally verified hash, not an internal hash calculation.

BATCH=2 requires an even frame count. The recorded pair runs use the first eight frames. Input is little-endian FP32, frame-major, 16 positions, each containing embedding[1024], cosine[128], sine[128]. Hidden output is frame-major [frames,16,1024]. Optional resident KV output is [frames,10,8,32,128], ordered k0..k4,v0..v4, and is copied outside measured frame intervals.

```sh
python3 compare_replay.py "$HIDDEN_OUTPUT" --fixture-dir "$FIXTURES" \
  --head-dir "$VOICE_TEXT_BUNDLE" --report "$OUT/parity.json"
# Add --frames 8 for the paired result.
```

Check `evidence/fixtures__manifest.json` for input hashes and recorded head hashes. The original LiteRT model SHA256 is `6d848ba6a1b6397e55e0717c5b99b8d4092df7435d129e39b2cc78e1e8a07680`. The trained checkpoint SHA256 is `c569a8502034a7aa1c4524f83bd9f0923378a3347e325bccc87ec43f2a4744b9`. Models, weights, runtimes, native binaries and large fixture tensors are intentionally excluded from this research directory.

See `PROVENANCE.json`, `INVENTORY.json` and `THIRD_PARTY_NOTICES.md` for copied-source identity, portable helper adaptations and licensing.
