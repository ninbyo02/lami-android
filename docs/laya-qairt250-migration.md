# Laya NPU: QAIRT 2.50.40 migration

2026-11-16. Target: QAIRT **2.50.40.260831**, build ID
`v2.50.40.260831140417`, QNN core 2.39.0 / HTP 5.50.0 / System 1.14.0.
This migration covers Laya's direct QNN path on SM8750 / HTP V79.

## Implementation

- `build_laya_htp_jni.sh` pins the new SDK and rejects 2.47 overrides.
- Gradle builds the HTP bridge from source with that SDK. It reuses only the
  existing tokenizer bridge; an old prebuilt HTP bridge is no longer packaged.
  Laya uses a new generated JNI directory, and Standard Debug assembly verifies
  the actual APK's pinned JNI build ID to detect stale incremental merge outputs.
- JNI verifies the loaded HTP provider, actual backend build ID, compiled
  context build/API, SM8750/V79 and the existing tensor contract.
- `LayaDecisionService` loads
  `files/laya/qairt-2.50.40.260831/router.bin` and its `runtime/` directory
  in the existing `:laya_htp` process.
- The old `files/laya/router.bin` and `files/laya/qairt/` are retained.
  The tokenizer remains `files/laya/tokenizer.json`.
- `stage_laya_qairt250_bundle.py` verifies the compiled context and all six
  pinned Qualcomm runtime-library hashes. It creates a complete versioned bundle.
- `deploy_laya_qairt250_bundle.py` checks the central device gate, transfers and
  verifies a fresh private staging directory, then renames it to the versioned
  destination. It refuses to replace a different existing bundle.
- The app's GenieX, LiteRT-LM and other QNN runtime paths are outside this change.

### Lighting model availability

The shared `runtime/` directory can already exist after installing the weather
router while the lighting route model `router.bin` is still missing. The presence
of the two packaged JNI libraries alone does not establish that lighting
classification is ready. Classification also needs the versioned `router.bin`
above and the existing `files/laya/tokenizer.json`. The ordinary lighting trial's
generated acknowledgment additionally uses the separate reply model
`files/laya/gemma-4-E2B-it_qualcomm_sm8750.litertlm`.

For a partial installation, verify the existing six runtime hashes against the
bundle manifest before restoring the missing model. Transfer to a private temporary
file, verify its hash, and promote it without replacing an existing file. Keep
the weather router, original bundle, appliance signals, permissions and settings.
`LayaLightingRecoveryInstrumentedTest` with `layaLightingRecovery=true` checks the
live classifier and registered OFF action without calling a transmission API.
The Home loopback tests separately cover confirmation and one OFF request for
`照明を消して`, `照明を消灯にして` and `照明をオフにして`. English `OFF` is normalized
before matching the same single operation; quotations and negations remain outside
the button grammar.

`correctLightingCommandHomophones` corrects the observed ASR substitution
`全頭` to `全灯` only in a complete lighting imperative such as
`照明を全頭にしてください`. It accepts registered lighting names as well as
the category names, keeps the device name intact, and leaves prose, quotations,
negations, questions, timers and compound requests unchanged. The final chat
transcript, planner routing, Laya classification and request/action validation
share this correction. The original user command remains in the route for
validation and history; the classifier and planner receive the corrected text.
The selected-light remote resolver accepts the same homophone as a button alias
and still requires the verified FULL_ON preset. No fuzzy matching of other
devices or unknown learned signals is introduced.

Lighting ON commands also accept `照明オンにして` and `照明をオンにして` (including
English `ON`). They resolve to the registered preferred-on signal through the
lighting workflow, with the existing catalog and permission checks. Unsupported
lighting imperatives without `を` return an explicit no-send result instead of
falling through to ordinary LLM chat. A normal model response copying an older
Nature Remo receipt is not evidence that a new transmission occurred; inspect
the current row's remote-control metadata and actual send result.

Normal chat and live conversation follow the same Laya decision gate in the
existing `lighting` mode for lighting, AC, TV and typed brightness requests.
The persisted mode name is retained for compatibility; it now covers the common
appliance-operation route, including AC power, mode, temperature and fan settings
and typed TV buttons. It awaits `DEVICE_ACTION` before
submitting a verified registered button to the common executor. The executor then
rechecks the current catalog, operation and chat permission; its app-authored
receipt does not require a generative planner or reply model. A different or
unavailable decision (including a timeout or runtime failure) produces a persisted
no-send reply. Backgrounding the app, ending the live session or changing its owning chat during
classification invalidates the request before submission. The existing `off` and
`observe` trial modes retain their behavior. `LiveConversationRemoteControlInstrumentedTest`
with `liveRemoteControl=true` exercises the real installed Laya classifier and
catalog through fake transmission ports, reporting Laya-inclusive timing without
physical IR or HTTP, permission changes or chat database writes.
`LiveConversationLayaDevicesInstrumentedTest` with `layaDevices=true` adds opt-in
AC and TV classification checks with an in-memory catalog and fake transmission.
Classifier rejection/cancellation and both chat entry points also have JVM
regressions. These checks do not establish appliance reception.

Brightness adjustment has a typed executor. It awaits Laya classification in
`lighting` mode and does not call a generative chat planner.
`照明を明るくして` / `照明を暗くして` sends one registered button press;
`照明を5つ明るくして` / `照明の明るさを五段階下げて` requests that many
presses. Arabic/full-width digits and 一〜十 are accepted, with an application
limit of 1–10. Percentages and absolute levels are not inferred from an
unobserved lamp state. Only the verified HK9488 BRIGHTER/DIMMER command may be
repeated; TV power, other buttons, unknown learned signals and compound requests
retain their previous limits.

The normal device permission applies to the whole explicit request. Each press
gets a distinct app-issued request token and rechecks the catalog revision,
destination and permission through the existing API. Presses are serialized,
with a cancellable 100 ms gap after a completed call. The working card exposes
the existing stop button and progress. Cancellation, app/chat departure, changed
permission or a failed/uncertain call prevents remaining presses; no retry or
resume is scheduled. The final message reports confirmed sends, uncertainty and
unsent remainder, rather than claiming the lamp reached a particular brightness.

## Model

The training project now generates the context at:

`../laya-lami-train/evaluation-20261006/qnn-htp-context-finite-train50-v79-qairt2.50.40/laya-enc87-finite-train50-sm8750-v79.bin`

SHA-256:
`ae4b461b9d785a27884954a6eecaf218507450ba74141fbeb269284475046dc9`.

The original ONNX, finite attention-mask correction and train50 calibration data
are unchanged. No retraining was performed. QNN quantization and compilation
were repeated with 2.50, so classification regression testing is still required.
The original 2.47 context and its 1,000-case results are preserved.

The training project's `build_htp_context.sh` reproduces the model into a new
directory. Its active evaluation, text routing and power-measurement entrypoints
now use the same 2.50 SDK/context and verify their actual version.

## Verified on the PC

Evidence directory: `artifacts/laya-qairt250-migration-54kae3jr/`.

- ARM64 JNI compilation with NDK 28.2 and `-Wall -Wextra -Werror`: passed.
- Old 2.47 SDK build attempt: rejected without creating an output.
- Model metadata, target, shape/type and bundle checksum checks: passed.
- Old SDK/context and corrupted bundle rejection: passed
  (`bundle-validation.json`).
- Host simulation of atomic deployment, identical redeployment, differing
  destination refusal, existing-file preservation, missing initial `files/`
  and denied device gate: passed (`bundle-deploy-host-validation.json`).
- x86 host HTP smoke: the first sealed input predicted `local_llm`, matching
  the label and CPU reference. This is not an Android NPU measurement.
- Android app and instrumentation APK builds: passed with JDK 21.
  `lami-layaqa250.apk` and `lami-layaqa250-test.apk` are preserved in the evidence
  directory. APK inspection confirms the exact 2.50 JNI build marker, absence
  of the old 2.47 requirement, and equality with Gradle's stripped bridge
  (`apk-verification.json`). Neither APK was installed.
- Initial APK inspection detected a stale 2.47 bridge in the reused native
  merge intermediates. Those generated native merge outputs were cleared;
  the final build used `--no-watch-fs --no-build-cache` and passed the new APK
  verification task. Final log: `gradle-build-final.log`.

The new instrumentation test runs frozen inputs through the actual JNI,
compares against the same 2.50 context's qnn-net-run outputs, repeats execution,
reopens the session and verifies mapped QNN library paths. It starts no Activity
and executes no classified actions.

## Pending physical-device validation

ADB had no connected device. The central
`../lami-device-test-guard/require_non_tts_device_test_permission.sh`
also returned `DENIED_NON_TTS_DEVICE_TEST`: its release flag is set, but
`/home/sato/lami-tts-daemon/implementation-goal.json` still records
`phone_audio.verified=false`. No guard or TTS acceptance record was changed.

After device access is available and the user's test constraint is resolved:

1. Run the training project's `run_sm8750.sh full` with an explicit
   `ANDROID_SERIAL`. Compare all 1,000 classifications and per-class results
   with the stored 2.47 baseline (955/1,000 correct; 973/1,000 agreement with
   CPU), and inspect the actual 2.50 backend profile.
2. Install the isolated candidate `io.github.ninbyo02.lami.layaqa250` and its
   test APK, stage the verified bundle into that package, and run the opt-in
   `LayaQairt250InstrumentedTest` with frozen 2.50 reference fixtures.
3. Verify the real `:laya_htp` service with the unchanged tokenizer in observe
   mode. Check load paths and inference; this check must not send appliance actions.
4. Promote the bundle and normal application build only after these checks pass.
   A new service process is required after changing the loaded QAIRT version.

No APK installation, Android NPU execution or appliance operation was performed
during the PC migration.

## Commands

Build an isolated candidate using JDK 21:

```bash
JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ./gradlew \
  :app:assembleStandardDebug :app:assembleStandardDebugAndroidTest \
  -Plami.debugApplicationIdSuffix=.layaqa250
```

The optional `lami.layaQairtSdkDir` / `QAIRT_SDK_ROOT` override must refer to
the pinned SDK. `lami.layaJniDir` selects the tokenizer bridge directory.

The prepared bundle is
`artifacts/laya-qairt250-migration-54kae3jr/bundle`. Verify it without a device:

```bash
python3 scripts/stage_laya_qairt250_bundle.py \
  --verify-bundle artifacts/laya-qairt250-migration-54kae3jr/bundle
```

After the above device prerequisites, deploy into the isolated app:

```bash
python3 scripts/deploy_laya_qairt250_bundle.py \
  --bundle artifacts/laya-qairt250-migration-54kae3jr/bundle \
  --serial "$ANDROID_SERIAL" --package io.github.ninbyo02.lami.layaqa250
```

Prepare JNI parity fixtures from a completed **new 2.50** device run (old 2.47
outputs are rejected):

```bash
python3 scripts/prepare_laya_qairt250_fixtures.py \
  --bundle artifacts/laya-qairt250-migration-54kae3jr/bundle \
  --run-dir "$LAYA_QAIRT250_DEVICE_RUN" \
  --inputs-tar ../laya-lami-train/evaluation-20261006/device-eval1000/inputs.tar \
  --output artifacts/laya-qairt250-migration-54kae3jr/fixtures
```

The helper verifies the model/runtime/input provenance and emits ten cases by
default. Stage fixtures separately from the immutable bundle, verify their
`SHA256SUMS`, and pass their absolute device directory as `fixturesPath`:

```bash
adb -s "$ANDROID_SERIAL" shell am instrument -w -r \
  -e class io.github.ninbyo02.lami.laya.LayaQairt250InstrumentedTest \
  -e layaQairt250Parity true -e fixturesPath "$LAYA_DEVICE_FIXTURES" \
  io.github.ninbyo02.lami.layaqa250.test/androidx.test.runner.AndroidJUnitRunner
```

Fixture-helper format and negative checks passed on the PC
(`fixture-helper-validation.json`). Synthetic cases used by these host checks
are not device reference results.
