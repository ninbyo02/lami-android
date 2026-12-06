# Experimental LAMI Code Predictor students

This directory contains reproducible research tools and compact evidence. The selected experimental candidate preserves the original Talker, LAMI speaker conditioning, and first two codebooks, then generates the remaining fourteen books with a small conditional GRU. It is not approved to replace the existing LAMI voice.

The expanded-data candidate reached natural EOS on all eight development utterances and improved voice/content diagnostics over the independent-head prototypes. A subsequent low-LR adaptation was rejected after matched development comparisons. No reserved test utterances were used to select a candidate. See `EXPERIMENT_RESULTS.md` and `evidence/candidate-status.json` for results and limitations. These tools do not modify Android defaults or install anything.

## External inputs

Models, corpus text, teacher traces, waveform files, and exported PTEs are not included. `SOURCE_PROVENANCE.json` records the executed source files and hashes. `evidence/provenance.json` records the local teacher checkpoint hashes and Apache-2.0 model-card provenance.

`--data-root` must point to an external directory containing:

- `corpus.json`: fixed records with `id`, `split` (`train`, `dev`, or `test`), `text`, and integer `seed`.
- `teacher/ID.pt`: tensors `inputs[N,16,1024]`, `hidden[N,15,1024]`, `logits[N,15,2048]`, and `residual_codes[N,15]`, plus matching metadata.
- `teacher/ID.json`: a receipt containing `trace_sha256`.

The original experiment root is recorded in `SOURCE_PROVENANCE.json`. Original generated wave/code data stay there. Additional teacher-forced corpus traces are external and retain their original TRAIN split; reference codec labels are explicitly distinguished from samples of the current teacher.

The scripts load trusted local PyTorch checkpoints with `weights_only=False`; use checkpoints and traces from this controlled pipeline.

## Run

Set these variables to the locations on your machine:

```sh
STUDENT_TRAIN_PY=/home/sato/.local/share/qwen3-tts-rocm/bin/python
STUDENT_EXPORT_PY=/home/sato/.local/share/lami-executorch-1.4/bin/python
STUDENT_TOOLS=/home/sato/project/lami-android/scripts/voice/qwen3_tts_research/student
STUDENT_DATA=/mnt/cache/lami-qwen-next-20261116/student
STUDENT_EXTRA=/mnt/cache/lami-qwen-next-20261116/teacher-corpus/train-v1
STUDENT_TEACHER=/home/sato/project/lami-android-voice-dataset/releases/lami-cute-0.6b-partial-v1-rc1/model
```

Collect on-policy teacher traces from a predeclared external manifest. Existing traces must match metadata and their saved SHA256 before being reused:

```sh
"$STUDENT_TRAIN_PY" "$STUDENT_TOOLS/collect_teacher.py" --data-root "$STUDENT_DATA" --teacher-model "$STUDENT_TEACHER"
"$STUDENT_TRAIN_PY" "$STUDENT_TOOLS/prepare_codes.py" --data-root "$STUDENT_DATA" --teacher-weights "$STUDENT_TEACHER/model.safetensors"
```

Train the expanded conditional GRU. Output directories must be new. Test is excluded unless `--evaluate-test` is explicitly supplied; do not use that flag for model selection:

```sh
"$STUDENT_TRAIN_PY" "$STUDENT_TOOLS/train_student.py" --data-root "$STUDENT_DATA" --kind tailgru --keep 2 --width 256 --epochs 80 --extra-train-root "$STUDENT_EXTRA" --output reproduced-gru
```

Compare complete closed-loop audio against the same original teacher. Use `--start-index` and `--limit` to evaluate additional development cases without rerunning completed cases:

```sh
"$STUDENT_TRAIN_PY" "$STUDENT_TOOLS/evaluate_closed_loop.py" --data-root "$STUDENT_DATA" --teacher-model "$STUDENT_TEACHER" --checkpoint "$STUDENT_DATA/reproduced-gru/student.pt" --output "$STUDENT_DATA/reproduced-gru-dev" --split dev --limit 8
```

Export the GRU to static ExecuTorch/XNNPACK methods, using sixteen frames of `teacher/dev-000.pt` for numerical fixtures:

```sh
"$STUDENT_EXPORT_PY" "$STUDENT_TOOLS/export_tail_gru.py" --data-root "$STUDENT_DATA" --checkpoint "$STUDENT_DATA/reproduced-gru/student.pt" --output "$STUDENT_DATA/reproduced-gru-export"
```

`init.pte` takes three FP32 `[1,1024]` inputs (Talker hidden, original CP hidden predicting the last kept code, and that sampled code's embedding). It returns `[1,256]` state. Fourteen `step-N.pte` files take `(state[1,256], previousEmbedding[1,1024])` and return `(logits[1,2048], nextState[1,256])`. Use original temperature 0.9/top-k 50 sampling and feed the sampled code embedding into the next step. Model parity fixtures use teacher embeddings and prove numerical compatibility, not full speech quality.

For a two-utterance same-model seed-variation control, run `generate_variation_control.py` with explicit `--baseline-report`, `--teacher-model`, and a new `--output` directory. Independent quality evaluation is maintained by the adjacent voice-quality research tools.

## Validation and limits

Promoted model/functions match the executed sources by AST; only file-location CLI wiring changed. `VALIDATION.json` records syntax/CLI and source checks. Small evidence includes training selection summaries and export hashes, not model binaries. Historical phone kernel timings are tied to exact checkpoint hashes in the separate `student_device` evidence; they must not be reported as whole-TTS timing or automatically attributed to different weights.

The host teacher uses FP32 PyTorch; Android uses a quantized Talker and different native sampling. ECAPA/F0/ASR metrics do not certify the requested cute voice, and no human listening acceptance was performed. Variable ROCm decoder compilation makes recorded host wall times unsuitable for phone or stable whole-model speed claims. Keep the current production voice until independent device and listening validation supports a change.
