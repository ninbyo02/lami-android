# Laya appliance A/B evaluation

Recorded assessment: [Laya経由の家電操作と直接操作の比較](../../docs/laya-appliance-ab-evaluation.md).

This compares the current live-conversation appliance router and typed executor
with the same pipeline plus the `DEVICE_ACTION` gate. All catalogs, settings,
permissions, message rows and send ports used by the evaluation are in memory.
It never contacts a real appliance or starts a microphone, camera or TTS.

The 96-case diagnostic corpus is handwritten and frozen before classification:
60 operation requests, 24 negative requests and 12 ambiguous/unsupported
requests. It is a coverage set, not an estimate of real-world failure rates.
Mandatory confirmations and requests needing a generative planner are reported
separately from commands that the typed executor can immediately send.

The classifier run uses the exact QAIRT 2.50 context hash
`ae4b461b9d785a27884954a6eecaf218507450ba74141fbeb269284475046dc9`
and the prefix/marker layout from the current app. PC HTP simulation is much
slower than Android HTP; **its timings must not be used as phone response times**.
The Android run replays those classifier outputs to verify real Android parsing
and execution. Its reported durations exclude actual model inference and
physical signal transmission. No APK or behavior setting is changed on a phone.

Use a fresh output directory for the first probe. The workstation must already
have the app's Gradle unit-test classpath, QAIRT SDK and reference model resolved.

```sh
task_output=artifacts/laya-appliance-ab-host-20261210
runtime_jar=/tmp/lami-live-turn-taking-build-20261209/app-build/intermediates/runtime_app_classes_jar/standardDebug/bundleStandardDebugClassesToRuntimeJar/classes.jar
laya_python=../laya-lami-train/lami-v0/.venv/bin/python

python3 tools/evaluation/laya_appliance_ab_cases.py "$task_output/cases.jsonl"
python3 tools/evaluation/run_laya_appliance_ab_host.py --runtime-jar "$runtime_jar" --output "$task_output"
"$laya_python" tools/evaluation/evaluate_laya_qairt_host.py --output "$task_output" --jobs 12
"$laya_python" tools/evaluation/evaluate_laya_fp32_reference.py --output "$task_output"
```

Build the Standard Debug instrumentation APK containing
`LayaApplianceAbInstrumentedTest`. Install the unchanged production APK and this
test APK on a dedicated emulator. Stage `cases.jsonl` and the complete
`quantized-predictions.json` through `run-as` into the target app's private files
directory under `laya-appliance-ab/`, then run:

```sh
adb -s emulator-5554 shell am instrument -w -r \
  -e class io.github.ninbyo02.lami.ui.screens.home.LayaApplianceAbInstrumentedTest \
  -e layaApplianceAb true \
  io.github.ninbyo02.lami.test/androidx.test.runner.AndroidJUnitRunner
```

Copy its `paired-results.json` to `$task_output/android-paired-results.json`, then:

```sh
python3 tools/evaluation/summarize_laya_appliance_ab.py --output "$task_output"
```

`evaluation.json` includes every extra missed operation, exclusions, baseline
coverage gaps, classifier provenance, reference/quantized disagreements and the
timing limitations. The evaluator rejects missing classifier results and any
extra miss that cannot be attributed to a genuine non-`DEVICE_ACTION` result.

For the appliance-question correction, select its prefix explicitly:

```sh
task_output=artifacts/laya-appliance-command-fix-20261210
prefix=app/src/main/java/io/github/ninbyo02/lami/laya/LayaAppliancePrefix.kt
"$laya_python" tools/evaluation/evaluate_laya_qairt_host.py \
  --output "$task_output" --prefix-source "$prefix" \
  --requests-file "$task_output/classifier-requests.jsonl" --jobs 12
```

The requested texts include the speech-corrected fan command and 12 additional
operation phrasings fixed before their first model run. The recorded run also
keeps raw polite requests: `テレビの番組表を開いてください` returned `TOOL`, which led to
normalizing equivalent polite endings after the router accepts an operation.
All 55 classifier inputs subsequently observed in the final routing probes
have a measured result in the full 65-input table. Unused raw phrasings are
retained in that table and reported separately; their labels are never changed.
After staging the original 96 cases and complete
predictions, run the Android evaluator and copy out `android-paired-results.json`.
Repeat in a fresh private directory with `holdout/cases.jsonl` (24 cases), and
copy that output to `holdout/android-paired-results.json`. The target package's
private evaluation files may be replaced on the dedicated emulator; no actual
remote-control storage is used by the evaluator. Finally:

```sh
python3 tools/evaluation/verify_laya_appliance_fix.py --output "$task_output" \
  --baseline artifacts/laya-appliance-ab-host-20261210
```

This check requires 45/45 original immediate operations, 12/12 additional
operations, no unintended sends in all 48 no-send cases, and an actual measured
Laya result for every Android classifier input. It also verifies that the
original cases and model context are unchanged. Cached QAIRT outputs are bound
to the exact prefix, tokenizer and four input tensors; another question cannot
silently reuse old predictions.
