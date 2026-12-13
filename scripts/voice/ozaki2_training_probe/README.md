# ozaki2 / Supertonic TTL training probe

Existing frozen Supertonic + WavLM training objective, real input captures,
host numerical replay of the current Adreno candidate, and optional physical
device replay. [Measured results](../../../docs/ozaki2-voice-training-validation.md).

The host probe uses existing local models and the model-port virtual environment.
It does not download models, change source training datasets, install a voice,
or update LAMI. Diagnostic Adam updates stay in ignored artifacts. The separate
Android runner below installs only an isolated diagnostic package.
Only the existing train split supplies objectives; the original validator also
checks validation metadata and file hashes. Test data is not used.

## Host commands

Run from the lami-android root. Each output directory must be new.

```sh
PROBE_PYTHON=/home/sato/project/lami-supertonic-voice/clone/model-port/.venv/bin/python
PROBE_ROOT=scripts/voice/ozaki2_training_probe

"$PROBE_PYTHON" "$PROBE_ROOT/profile_training.py" \
  --output artifacts/ozaki2-training-reproduce/profile-v2

"$PROBE_PYTHON" "$PROBE_ROOT/check_host_backend.py" \
  --output artifacts/ozaki2-training-reproduce/backend-checks-final

"$PROBE_PYTHON" "$PROBE_ROOT/compare_training.py" \
  --output artifacts/ozaki2-training-reproduce/comparison-gradient-path

"$PROBE_PYTHON" "$PROBE_ROOT/diagnose_gradients.py" \
  --output artifacts/ozaki2-training-reproduce/diagnosis-gradient-path

"$PROBE_PYTHON" "$PROBE_ROOT/compare_training.py" \
  --forward-mode torch_conv --backward-mode replay \
  --output artifacts/ozaki2-training-reproduce/comparison-backward-only
```

`compare_training.py` writes the thresholds before running and records every
gate in `comparison.json`. A completed collection does not mean the gates pass.
The default changes one layer's second denoising invocation, where the input
depends on TTL. A missing input-backward check fails its gate. Check
`all_host_numeric_gates_passed` in the completed JSON. Source roots can be
overridden with `--clone-root` and `--ozaki-root`.

The C++ host replay extracts the source's split/reconstruction functions and
computes the same integer diagonal sums on CPU. It is not a GPU timing model
or a device accuracy certificate. The host's long-double precision differs
from the Android runner. `diagnose_gradients.py` includes a matching-convolution
control, forward-only and backward-only replay, and a normal FP32 matmul control.

## Prepared physical replay

On 2026-12-07 the original Adreno runner was built with the existing NDK and
OpenCL headers into `artifacts/ozaki2-training-20261207/android-gpu-build`.
To reproduce that build into a new directory:

```sh
python3 /home/sato/project/ozaki-accuracy-worktrees/sm8750-verified-20261114/scripts/build_sm8750_gemm_candidates.py \
  --backend gpu --ndk /home/sato/Android/Sdk/ndk/28.2.13676358 \
  --opencl-headers /usr/include/CL \
  --output-dir /home/sato/project/lami-android/artifacts/ozaki2-training-reproduce/android-gpu-build
```

When NX733J is already connected through ADB, run the captured forward and dX
tiles with the existing exact readback verifier:

```sh
python3 scripts/voice/ozaki2_training_probe/replay_device.py \
  --fixtures artifacts/ozaki2-training-20261207/comparison-gradient-path \
  --build-dir artifacts/ozaki2-training-20261207/android-gpu-build \
  --device SERIAL \
  --output artifacts/ozaki2-training-20261207/device-gpu
```

The helper uses standalone numeric programs under `/data/local/tmp`. It does
not use instrumentation, change app settings/models, or play audio. The result
includes actual GPU timestamps, a cold runner time over ADB, and separate host
verification time. A resident training backend still needs separate timing.
The current HTP contract cannot accept these floating-point inputs directly.

`summarize_results.py` combines the five host result files and the Android build
manifest into the compact reviewed JSON, and checks the expected outcome:
combined forward/backward replay fails the original gates; backward-only passes.

## Persistent training and independent native output

The [50-update follow-up](../../../docs/ozaki2-voice-training-longitudinal.md)
extends one layer to all four TTL-dependent denoising input-backward calls.
Three conditions keep independent persistent Adam states and share the exact
train29 order. Validation6 is evaluated but never used for updates or centroid.
Test data is not used. Same-state gradient audits run at updates 0, 10, 25 and 50.

```sh
PROBE_PYTHON=/home/sato/project/lami-supertonic-voice/clone/model-port/.venv/bin/python
PROBE_ROOT=scripts/voice/ozaki2_training_probe

"$PROBE_PYTHON" "$PROBE_ROOT/longitudinal_training.py" --steps 50 \
  --output artifacts/ozaki2-training-reproduce/longitudinal-50

/home/sato/project/lami-supertonic-voice/runtime/.venv/bin/python \
  "$PROBE_ROOT/render_longitudinal_native.py" \
  --training-run artifacts/ozaki2-training-reproduce/longitudinal-50 \
  --output artifacts/ozaki2-training-reproduce/longitudinal-native

"$PROBE_PYTHON" "$PROBE_ROOT/analyze_longitudinal_native.py" \
  --native artifacts/ozaki2-training-reproduce/longitudinal-native/native.json \
  --output artifacts/ozaki2-training-reproduce/longitudinal-native-analysis

python3 "$PROBE_ROOT/summarize_longitudinal.py" \
  --training-run artifacts/ozaki2-training-reproduce/longitudinal-50 \
  --native artifacts/ozaki2-training-reproduce/longitudinal-native/native.json \
  --native-analysis artifacts/ozaki2-training-reproduce/longitudinal-native-analysis/native-analysis.json \
  --output artifacts/ozaki2-training-reproduce/longitudinal-summary.json
```

The collected run completed but failed its predeclared trajectory/validation
equivalence gates. The summary preserves those failures. Passing same-state
gradient audits alone is not a pass for persistent training. The native stage
packages diagnostic styles into isolated stock-model copies and renders 24
actual sherpa INT8 WAVs; local ASR and Praat run without downloading models.
There is no playback or app/model installation. Human voice-quality judgment
and physical-device performance remain unmeasured.

## Pitch diagnosis and Android CPU prototype

[Pitch decomposition](../../../docs/ozaki2-voice-training-pitch-diagnosis.md)
preserves all previous quality failures and identifies the worst case's mean
pitch term. A separate ONNX comparison uses byte-identical IDs, masks and noise
to isolate FP32/INT8 graph changes; a shared numeric seed alone does not establish
identical sherpa and training random inputs.

```sh
"$PROBE_PYTHON" "$PROBE_ROOT/diagnose_pitch_terms.py" \
  --training-run artifacts/ozaki2-training-20261207/longitudinal-50 \
  --native artifacts/ozaki2-training-20261207/longitudinal-native/native.json \
  --output artifacts/ozaki2-training-reproduce/pitch-terms

"$PROBE_PYTHON" "$PROBE_ROOT/crosscheck_synthesis_domain.py" \
  --training-run artifacts/ozaki2-training-20261207/longitudinal-50 \
  --pitch-report artifacts/ozaki2-training-reproduce/pitch-terms/pitch-terms.json \
  --output artifacts/ozaki2-training-reproduce/synthesis-domain
```

The [Android prototype report](../../../docs/ondevice-voice-learning-prototype.md)
and [standalone app instructions](../../../diagnostics/voice-learning-smoke/README.md)
describe a real one-utterance CPU update and atomic checkpoint. It is fixed to one
text and input shape, includes speaker loss/anchor only, and reports failed
gradient-accuracy gates separately from successful parameter writes and saving.
The original one-update probe did not implement automatic scheduling. The
subsequent background/feature extraction diagnostics below extend it. Arbitrary
recording/text training and ozaki2 acceleration are still not implemented here.

`export_single_update.py` exports the frozen speech and WavLM graphs to
ExecuTorch 1.4 joint forward/backward. `static_export_adapters.py`,
`portable_frozen_backward.py` and `portable_padding.py` perform checked graph
adaptations without patching installed dependencies. `check_portable_backward.py`
checks grouped/strided/dilated adjoints and negative-padding crops.
`run_android_single_update.py` provisions the separate app and independently
checks its checkpoint and Adam update. `audit_android_update.py` evaluates a saved
step on that same train example and checks the saved optimizer moments. Its
optional learning-rate probes use only that train utterance, not validation.

```sh
"$PROBE_PYTHON" "$PROBE_ROOT/audit_android_update.py" \
  --export-dir artifacts/ondevice-tts-20261207/speaker-export-static-v11 \
  --android-dir artifacts/ondevice-tts-20261207/android-smoke-v11 \
  --probe-learning-rates \
  --output artifacts/ondevice-tts-reproduce/update-audit
```

## Intermediate precision, restart and charging boundaries

The [detailed follow-up](../../../docs/ondevice-voice-learning-refinement.md)
tracks 166 intermediate values, localizes a major backward discrepancy to four
PReLU sign decisions, and tests the exact restart of TTL plus Adam state. Original
precision failures remain recorded. See the [app README](../../../diagnostics/voice-learning-smoke/README.md)
for resume/charging commands.

`export_training_trace.py` exposes diagnostic user outputs from the preserved
joint graph, collects a Torch reference, and optionally runs the C++ runtime.
`run_android_single_update.py --dump-trace` retrieves the corresponding Android
tensors; `analyze_training_trace.py` compares them. For the focused counterfactual,
the trace export adds these nodes with repeated `--extra-node` options:
`convolution_503`, `where_83`, `convolution_backward_10`, `rsqrt`, `mul_1577`,
`mul_1578`, `view_1038`. `analyze_gate_sensitivity.py` then changes only the
backward Boolean mask, leaving all forward calculations and other operations
on Torch. Its residual is not a corrected Android model or a quality pass.

`check_high_precision.py` provides a same-coefficient/noise float64 host control.
`run_android_resume.py` exercises actual updates, a killed uncommitted update,
cross-process restoration, and corrupt/incompatible states. `run_android_charging.py`
tests charging checks on those emulator fixtures. `summarize_refinement.py`
collects the evidence while keeping precision and persistence verdicts separate.

## Charging-constrained background jobs and variable-length teacher input

The [background follow-up](../../../docs/ondevice-voice-learning-background.md)
adds a WorkManager chain, a bound compute service in a separate process, fast
process termination on cancellation, and fixed-target retries after saving.
`run_android_background.py` tests actual pending/running/completed jobs, screen-off
computation, unplug, a lost post-commit reply and worker-process recovery. Its
session name defaults to a fresh timestamp and all output directories must be new.

`assess_multi_audio.py` checks raw vs cached teacher losses/gradients on three
train recordings and valid-length masking of zero padding. `export_teacher_features.py`
exports a frozen feature extractor with audio and valid-sample-count inputs;
`run_android_teacher_features.py` runs those lengths with one PTE. The optional
`--xnnpack` export accelerates frozen inference, not the mutable training graph.
`summarize_background.py` collects those results without waiving TTS precision or
full-quality requirements. See the app README for commands and measured limits.
