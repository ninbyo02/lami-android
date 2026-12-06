# Android Student Code Predictor probes

These research CLIs measure exported Qwen3-TTS tail students on Android ARM64. They do not modify the application or select a production voice. Only sources, build/driver tools, documentation, and small measurement metadata are included; models, fixtures, SDK/runtime archives, executables, and raw output arrays are external.

Two probes are preserved:

| Variant | Measured work | Best observed checked median |
|---|---|---:|
| mlp | Three input copies, one student pass, output copy and finite scan | Keep4: 0.482 ms at 4 threads |
| gru | Init plus all 14 sequential steps with returned-state feedback, copies and finite checks | 1.136 ms at 4 threads |

These are short standalone Nubia Z70S Ultra measurements. They do not establish voice quality, sustained TTS real time, app foreground latency, or performance with an LLM running. MLP/GRU previous-code inputs used teacher fixtures. In particular, runtime parity must not be interpreted as acceptance of the experimental voice.

Detailed results and original model/fixture/executable identities are in [MLP evidence](mlp/evidence/DEVICE_RESULT.md) and [GRU evidence](gru/evidence/DEVICE_RESULT.md). Metadata retains original absolute paths as provenance, not runtime defaults.

## Build

The build uses existing compatible ExecuTorch 1.4 ARM64 archives. Supply every machine-specific root explicitly:

```sh
python3 build.py --variant gru \
  --ndk /path/to/android-ndk \
  --executorch-source /path/to/executorch \
  --native-build /path/to/native-build \
  --output-dir /new/path/gru-build
```

Use --variant mlp for the MLP runner. Output directories must be new. The native build root must contain the executorch/ and kleidiai/ archive layout listed in native-recipe.json, including XNNPACK and optimized kernels. The expected ExecuTorch source revision is 3dd7ccd1d863fad22639dd2d918ae34a41ce45f0. Matching headers/archive ABI is required; this tool does not rebuild ExecuTorch.

The recipe retains the validated compile/link flags but replaces machine roots with explicit arguments. It removes JNI-only source includes, shared-library flags, and the application symbol export script. The original recipe SHA is retained. Android API 28, NDK 28.2.13676358, and Linux x86_64 were validated. --android-api and --host-tag are explicit overrides. The generated receipt records source, output, recipe and each static archive hash.

The binaries are outside this repository. Promoted source and new build wrappers were compiled on the host; the historical device results correspond to the exact historical executable hashes in evidence. Relocated/rebuilt executables have not been rerun on the phone during promotion.

## Run MLP

The fixture contains rows of 3×1024 FP32 values. The output/reference has (16-K)×2048 values per row.

```sh
python3 mlp/run_device.py --serial "$ANDROID_SERIAL" \
  --runner /path/to/mlp-build/student-benchmark-arm64 \
  --model /path/to/student-tail.pte \
  --inputs /path/to/fixture-inputs.f32 \
  --expected /path/to/fixture-reference.f32 \
  --tail-codebooks 12 --output /new/path/mlp-result
```

Use --tail-codebooks 14 for K=2 or 12 for K=4. --expected is optional; without it, passed checks runtime shape/finite behavior only.

## Run GRU

```sh
python3 gru/run_device.py --serial "$ANDROID_SERIAL" \
  --runner /path/to/gru-build/student-gru-benchmark-arm64 \
  --model-dir /path/to/tailgru-export \
  --output /new/path/gru-result
```

The export directory contains init.pte; step-0.pte through step-13.pte; manifest.json; fixture-inputs.f32 [rows,3,1024]; fixture-embeddings.f32 [rows,14,1024]; fixture-reference-logits.f32 [rows,14,2048]; and fixture-reference-states.f32 [rows,15,256]. State references include init followed by each returned step state. The driver verifies every model hash and fixture byte length against the manifest before device use.

Init accepts three [1,1024] FP32 tensors and returns [1,256]. Each fixed-head step accepts state [1,256] and previous-code embedding [1,1024], returning logits [1,2048] then state [1,256]. There is no dynamic head index.

## Scope and operation

Drivers use a unique owned device temporary directory and remove it after collecting results. They require explicit device serials and executable/model paths. Do not run concurrently with another device benchmark. No application, preference, affinity, scheduling or UI changes are performed.

Default thread counts are 1,2,4, with 2 full-fixture warmup rounds and 5 timed rounds. Shape checks, finite checks and output copies are included in checked timings; file writes and reference comparisons are excluded. GRU timing executes all 15 model calls per frame rather than multiplying an isolated step timing.

The standalone process resets its threadpool before loading any model. This must not be copied into an application while concurrent inference uses a shared threadpool.

A source-reference tolerance pass verifies export/runtime numerical fidelity only. It says nothing by itself about sampled-code feedback, pronunciation, speaker similarity, EOS behavior, or audio continuity.

Host rebuild validation also found byte-identical .text, .rodata, .data and .data.rel.ro sections against the original device-tested executables. This is documented in evidence/section-parity.json; it is not a new device timing run.
