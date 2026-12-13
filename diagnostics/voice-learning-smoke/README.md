# Offline voice-learning diagnostic

Standalone Android project; it is not included in LAMI's main Gradle settings.
Package: `io.github.ninbyo02.lami.voicelearningprobe`. It requests no INTERNET or
shared-storage permission and uses no microphone or audio playback. WorkManager
adds scheduling permissions such as wake locks and boot/connection-state access.
It changes only its own private files. This is a CPU training experiment, not a voice release.

It consumes an existing teacher waveform (saved normal Trial PCM), runs frozen Supertonic and WavLM with
ExecuTorch's training runtime, computes TTL gradients, applies a clipped Adam
update with row projection, and atomically saves TTL, Adam moments and step.
Only the 12,800 TTL values are mutable. The app checks its native parameter
write and checkpoint readback; the host independently checks the optimizer and
checkpoint. The raw and cached-speaker exports include speaker loss and an
initial-style anchor only. The experimental full-quality path below adds the
remaining loss terms with explicit precision and equivalence limitations.

The raw-waveform export is **fixed to one text, one latent shape and one teacher
duration**. The newer cached-target export accepts multiple teacher mean/std pairs
at runtime while retaining one generated text and latent shape. Neither export
supports arbitrary generated texts for end-to-end training.
`ResumeProbeActivity` restores a fixed-fixture checkpoint before computation,
handles persistent Adam updates and charging checks at compute/commit boundaries.
`ChargingTrainingWorker` also supports a finite charging-constrained background
queue, with killable native computation in `TrainingProcessService`.
Original eager gradient parity and parity to the captured joint graph are
reported separately; a functional pass does not waive original quality gates.

From the repository root, using the existing SDK and model-port environment:

```sh
PROBE_PYTHON=/home/sato/project/lami-supertonic-voice/clone/model-port/.venv/bin/python
PROBE_ROOT=scripts/voice/ozaki2_training_probe

# --executorch-python points to an isolated ExecuTorch 1.4 Python installation.
"$PROBE_PYTHON" "$PROBE_ROOT/export_single_update.py" \
  --executorch-python artifacts/ondevice-tts-20261207/executorch-python \
  --output artifacts/ondevice-tts-reproduce/export

ANDROID_SDK_ROOT=/home/sato/Android/Sdk ANDROID_HOME=/home/sato/Android/Sdk \
  ./gradlew -p diagnostics/voice-learning-smoke --no-daemon assembleDebug

"$PROBE_PYTHON" "$PROBE_ROOT/run_android_single_update.py" \
  --serial emulator-5580 --export-dir artifacts/ondevice-tts-reproduce/export \
  --learning-rate 5e-6 \
  --output artifacts/ondevice-tts-reproduce/android
```

Each output directory must be new. The runner defaults to emulators; an already
connected physical target requires `--allow-physical-device`. It installs only
this diagnostic APK and copies fixtures to that package's private directory.
Initial provisioning uses ADB; the gradient, optimizer and saving execute in the
Android process without a host computation service. Physical NX733J speed,
thermal behavior and memory remain separate measurements.

`--learning-rate` is a runtime setting passed by Intent; it does not regenerate
the PTE. The runner defaults to `5e-5` for reproduction of the first trial. It
exits nonzero when the gradient-accuracy gate fails, even if an update and valid
checkpoint were saved. See the separate flags in `android-result.json` and the
[measured report](../../docs/ondevice-voice-learning-prototype.md).

ExecuTorch 1.4 portable backward kernels do not support the original 1D
convolution backward operation. The export replaces frozen-weight dX by an
adjoint forward convolution and checks the rewrite against the original joint
graph. Installed packages and original ONNX files are not patched.

## Restart, interrupted commit and charging checks

The [refinement report](../../docs/ondevice-voice-learning-refinement.md) records
byte-exact equality between two continuous updates and one update followed by a
process restart and another update. It also identifies four sign changes in a
backward PReLU mask as the main cause of this example's large gradient difference.
The original precision gate still fails; the counterfactual is not a model fix.

```sh
"$PROBE_PYTHON" "$PROBE_ROOT/run_android_resume.py" \
  --serial emulator-5580 --export-dir artifacts/ondevice-tts-20261207/speaker-export-static-v11 \
  --output artifacts/ondevice-tts-reproduce/resume

"$PROBE_PYTHON" "$PROBE_ROOT/run_android_charging.py" \
  --serial emulator-5580 \
  --checkpoint artifacts/ondevice-tts-reproduce/resume/resumed-state.bin \
  --output artifacts/ondevice-tts-reproduce/charging
```

Both helpers require an emulator. The resume helper provisions the diagnostic
package and fixtures, performs actual updates, kills the process after computing
an update but before saving it, verifies exact restart equality, and checks Adam
independently. The charging helper uses those existing fixtures and changes only
the emulator's battery overrides, resetting them in a `finally` block.

V2 state binds the PTE, teacher PCM or exact dataset manifest, initial TTL and optimizer configuration.
It stores TTL, Adam moments, step and a digest, with atomic replace and file /
directory fsync. Bad sizes/hashes, incompatible identities, nonfinite values,
negative second moments and invalid TTL row norms are rejected. A request can set
`target_step`; already committed targets do not execute another gradient pass.

The charging flag checks before native computation and before committing.
An ongoing native call is not preempted: in the measured unplug test it ran for
another ~105 seconds, then discarded the candidate and preserved the last saved
state. Foreground Activity tests do not establish WorkManager/background behavior.

## Background queue and frozen teacher features

The [background report](../../docs/ondevice-voice-learning-background.md) verifies
ordinary WorkManager jobs with the screen asleep. The child compute process exits
promptly on cancellation/unplug, keeping the last complete checkpoint. A deliberate
exit after saving but before replying is retried without another update. Recovery
after killing the worker's main process was triggered by application initialization;
system-only recovery within 90 seconds was not observed.

```sh
"$PROBE_PYTHON" "$PROBE_ROOT/run_android_background.py" \
  --serial emulator-5580 --export-dir artifacts/ondevice-tts-20261207/speaker-export-static-v11 \
  --output artifacts/ondevice-tts-reproduce/background

"$PROBE_PYTHON" "$PROBE_ROOT/export_teacher_features.py" \
  --output artifacts/ondevice-tts-reproduce/teacher-features

# Run after background jobs have finished: APK installation restarts the package.
"$PROBE_PYTHON" "$PROBE_ROOT/run_android_teacher_features.py" \
  --serial emulator-5580 --export-dir artifacts/ondevice-tts-reproduce/teacher-features \
  --output artifacts/ondevice-tts-reproduce/android-teacher-features
```

The background helper defaults to a new timestamp-based session name. An explicit
`--session` must be new. The queue's target is the session's total update count,
and repeated committed targets are no-ops. It uses normal charging constraints
and restores its emulator battery overrides. Requests are immutable for a session.

`TeacherFeaturesActivity` uses one padded graph and a runtime valid-length input
for the three train recordings. Host checks in `assess_multi_audio.py` verify that
cached targets preserve speaker loss/gradient. The cached-target path below feeds
these Android-extracted features to the TTS optimizer.

`export_teacher_features.py --xnnpack` enables a separately measured frozen-inference
backend. It needs torchao 0.18.0 in the isolated ExecuTorch Python target; it does
not change the model-port environment. Both exports work with the same APK.
XNNPACK training with mutable TTL is not established by these inference checks.

## Three cached teachers and six updates

`PrepareDatasetActivity` creates an immutable ordered manifest from the feature
extractor's Android output, binding PCM and feature hashes to the encoder and
training PTE. `TrainingInputs` checks the files and selects `step % sample_count`.
The manifest's exact byte digest is part of the V2 checkpoint fingerprint, so
reordering or replacing the input set cannot silently resume an old checkpoint.

```sh
"$PROBE_PYTHON" "$PROBE_ROOT/export_cached_training.py" \
  --output artifacts/ondevice-tts-reproduce/cached-export

# Complete frozen teacher extraction with the current APK first; do not reinstall
# the APK or replace its models while a training job is running.
"$PROBE_PYTHON" "$PROBE_ROOT/run_android_teacher_features.py" \
  --serial emulator-5580 \
  --export-dir artifacts/ondevice-tts-20261207-background/teacher-features-xnnpack-v2 \
  --output artifacts/ondevice-tts-reproduce/teacher-cache

"$PROBE_PYTHON" "$PROBE_ROOT/run_android_multi_training.py" \
  --serial emulator-5580 --export-dir artifacts/ondevice-tts-reproduce/cached-export \
  --output artifacts/ondevice-tts-reproduce/multi-training --session multi6fresh

"$PROBE_PYTHON" "$PROBE_ROOT/host_cached_training.py" \
  --dataset artifacts/ondevice-tts-reproduce/multi-training/dataset \
  --output artifacts/ondevice-tts-reproduce/eager6

"$PROBE_PYTHON" "$PROBE_ROOT/compare_cached_training.py" \
  --android artifacts/ondevice-tts-reproduce/multi-training \
  --host artifacts/ondevice-tts-reproduce/eager6 \
  --output artifacts/ondevice-tts-reproduce/comparison
```

The multi-training runner requires an emulator, a fresh session and the same APK
that extracted the teacher features. It checks six updates in a finite WorkManager
queue, restores checkpoint 4 in another process, interrupts an attempted update,
then compares the resumed endpoint byte for byte. It also checks all six Adam
states against Torch and rejects reordered inputs and a damaged feature file.
The separate comparison recomputes original eager gradients at each actual Android
state; successful restart does not imply successful gradient accuracy.

`render_cached_training.py` (runtime venv) creates INT8 comparison WAVs using
isolated voice packs. `analyze_cached_native.py` adds local ASR and Praat observations.
`score_cached_native_speaker.py` measures the existing WavLM metric on those native
outputs; it is not an independent speaker-identity evaluation.
`verify_cached_native_repeatability.py` checks repeated fixed-seed synthesis for
the two validation clips with the largest observed waveform differences.
The [multi-audio report](../../docs/ondevice-voice-learning-multi-audio.md) records
the tested artifacts and remaining quality and physical-device work.

## Full quality loss prototype

The [quality report](../../docs/ondevice-voice-learning-quality.md) describes the
fixed matched-text export with the train29 speaker centroid, pitch, spectrum,
text-encoder retention and anchor. TTS/WavLM/TTL remain float32; quality arithmetic
uses float64. The original calibration is preserved, not recomputed. This is a
separate numerical protocol from the original all-float32 training objective.

`QualityProbeActivity` checks the audio gradient from an actual native quality
backward graph. `TeacherFeaturesActivity` can also cache a 13-value quality vector
per recording. `PrepareDatasetActivity --ez full_quality true` creates the
`cached_full_quality_v1` contract: teacher mean/std, quality vector, and train29
centroid mean/std. Only the matched `usual-thanks` target supplies quality for the
fixed generated sentence. Other train records contribute to the centroid.

`TrainingSession` reads nine native metrics and refuses a commit on nonfinite
values, fewer than three voiced frames or voiced retention below 0.75. The
full-quality runner tests these guards with actual native graphs whose TTL
gradients remain finite and nonzero. Invalid results must leave an initial
checkpoint at step zero. A nonfinite target with a valid file hash is rejected
before computation as a separate input check.

`portable_quality.py` expresses FFT using real/imaginary butterflies and uses
masked reductions. Existing YIN can still mark a constant comparison span as
voiced; a train-only diagnostic documents this issue in the original float32 and
float64 controls. Neither successful native execution nor the selected matched
target establishes general quality-target equivalence or perceptual quality.

Use the report's commands for `assess_quality_port.py`, `export_quality_graphs.py`,
`export_full_quality.py`, `export_quality_guards.py`, `run_android_quality_features.py`,
`run_android_full_quality.py`, and `audit_full_quality.py`. All outputs and sessions
must be new. Do not install another APK while feature extraction or training is
running. `check_full_quality_joint.py` isolates saved joint-graph algebra from
native runtime arithmetic.

The shared INT8 renderer accepts `--report-name full-quality-audit.json --variants
initial,host3,android3`. The ASR/Praat and WavLM metric helpers accept
`--host-variant host3`. These create isolated comparison artifacts and do not
activate a model or update LAMI.

## Corrected anchor voicing and train-only calibration

The [anchor repair report](../../docs/ondevice-voice-learning-anchor.md) documents
`anchor_ac_v1`. The 512-sample comparison anchor must have sufficient AC RMS for
both hard and soft voicing. The independent complex-FFT reference and portable
real/imaginary FFT agree for all 29 train targets and their voiced masks, including
actual Android checks. Legacy behavior remains explicitly selectable.

`recalibrate_anchor_quality.py` fixes a protocol before validation: median of
train29 gradient-norm ratios, plus independent discarded TE dry probes. It then
runs three matched-text, 29-update host controls with identical order and optimizer.
All conditions are evaluated with one corrected objective and one set of weights.
The host's multi-text results are separate from the Android fixed-text proof.

`export_full_quality.py --quality-revision anchor_ac_v1 --calibration PATH` embeds
the recalibrated coefficients. `export_quality_graphs.py` reads the revision from
the assessment fixture. The corrected teacher graph also returns voiced/usable
masks. Use `run_android_anchor_features.py` and `TeacherQualityActivity` for this
four-output graph. They verify and reuse the previous Android speaker-feature
cache, while recomputing every corrected quality vector on Android.

`run_android_full_quality.py` verifies matching objective revisions. On repeated
experiments use a fresh session and `--dataset-name quality-SESSION.json`; dataset
contents are immutable and changing a model or objective cannot resume an old
checkpoint silently. `audit_full_quality.py` infers the objective revision and
calibration from the export report and compares float32/float64 references of that
same revision. It does not claim equality to the intentionally changed legacy YIN.

`validate_anchor_pitch.py` checks known frequencies independently with Praat,
silence/DC rejection and the onset regression. The native audio metric helper can
also score corrected pitch/spectrum with `--quality-revision anchor_ac_v1
--calibration PATH`; its audio objective excludes TE and anchor. Native INT8
rankings, strict TTL-gradient gates and perceptual quality remain separate checks.

## Physical NX733J and resumable teacher jobs

An initial ARM64 extraction attempt on NX733J / Android 16 was killed with
`EXCESSIVE_CPU_USAGE` after the Activity's process became cached. Its quality-only
backward check passed; it did not finish train29 extraction or run a TTL update.
The [physical-device report](../../docs/ondevice-voice-learning-nx733j.md) distinguishes
this observation, the replacement queue, and actual completed training.

`TeacherFeatureQueueActivity` schedules one recording per `TeacherFeatureWorker`.
Physical extraction requires real charging. Each saved shard binds the exact
request, speaker model, padded PCM, valid PCM prefix and both feature hashes.
Verified shards survive process restarts; incomplete or corrupt shards are
recomputed. The last job validates and assembles the ordered report. Replacing
the request while jobs are queued is rejected. The legacy Activity path remains
available for its earlier emulator controls.

```sh
# PHONE_SERIAL is the connected phone's current ADB address.
"$PROBE_PYTHON" "$PROBE_ROOT/run_android_anchor_features.py" \
  --serial "$PHONE_SERIAL" --allow-physical-device --fresh-speaker-cache \
  --speaker-job-session NEWSESSION \
  --quality-export artifacts/ondevice-tts-20261207-anchor/quality-export \
  --output artifacts/NEW_RUN/android-features

"$PROBE_PYTHON" "$PROBE_ROOT/run_android_full_quality.py" \
  --serial "$PHONE_SERIAL" --allow-physical-device \
  --export-dir artifacts/ondevice-tts-20261207-anchor/full-export \
  --features artifacts/NEW_RUN/android-features \
  --guards artifacts/ondevice-tts-20261207-anchor/guard-models \
  --session NEWTRAINSESSION --dataset-name quality-NEWSESSION.json \
  --output artifacts/NEW_RUN/android-full

# Separate emulator integration test; battery overrides are refused on phones.
"$PROBE_PYTHON" "$PROBE_ROOT/test_teacher_feature_jobs.py" \
  --serial emulator-5580 --output artifacts/NEW_RUN/teacher-worker-smoke
```

The full-quality runner checks the phone's actual charge state and records
battery, thermal-service and compute-process memory observations. It never sets
or resets physical battery state. Physical teacher features must come from that
same phone. These runners provision via ADB and perform independent host checks;
they are not a finished end-user setup flow. Do not reinstall the APK, change
the shared models/request, or start another extraction while a queue is pending.
WorkManager execution and Android job quotas still need measurement on the
phone; a queued job is not evidence that long-running training completed.

For an already provisioned physical session, add `--resume-speaker-jobs` to the
feature runner, keep `--fresh-speaker-cache`, and provide the existing
`--speaker-job-session` and output directory. It checks the installed APK and all
existing model/PCM/request hashes before monitoring. It does not reinstall the
APK or replace queued inputs. Completed outputs must cover all 29 distinct
`completed_index` values and the ordered train IDs.

The shared `ChargingState` uses the current battery broadcast and requires both
an external power source and CHARGING/FULL status. This matches WorkManager's
broadcast-based initial charging state, with an additional plugged check. NX733J
was observed to return false from `BatteryManager.isCharging()` while the
broadcast reported charging on AC and its charge counter increased. Both the
teacher worker and training compute/commit guards use the shared check. The
training child also exits on an explicit power-disconnected broadcast.

Job output uses `completed_index`, separate from the next job's `index` input:
WorkManager merges parent output into child input. The two-recording integration
test checks both distinct inputs, the final ordered report and reference vectors,
in addition to charging, restart, corrupt-cache and changed-request checks.

During physical computation, feature observation polls the private shard/result
files. A status Activity is queried after aggregation, rather than repeatedly
waking the display. The training runner likewise observes checkpoints/progress
without a status Activity during normal updates; it investigates WorkManager if
no checkpoint advances for eight minutes. Actual power-state observations remain
part of the evidence: sending a sleep key does not establish that an OEM phone
stayed noninteractive.

`audit_full_quality.py` independently recomputes the checkpoint fingerprint from
the training PTE, exact dataset manifest, initial TTL and optimizer/seed settings.
It checks all four saved states before gradient/validation comparisons. Correct
state identity and Adam updates do not imply that the strict gradient gate passed.
