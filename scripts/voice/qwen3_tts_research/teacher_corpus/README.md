# Batched LAMI teacher traces

This research tool collects frozen-teacher tensors for a smaller Code Predictor. It does not train a model, synthesize audio, change the Android app, or establish voice quality. Checkpoints, audio, transcripts and tensor datasets are intentionally absent from this package.

## Method

The collector intercepts the trained LAMI teacher's actual Japanese, non-streaming inference frontend before generation. It feeds the text prefix followed by sums of all 16 reference-code embeddings to the causal Talker. Each Talker hidden immediately before an audio frame conditions the Code Predictor. All 16 CP positions are evaluated causally, with independent audio frames batched together. It uses FP32 weights and the original 15 output heads. The Auto-language fine-tuning collator is not used.

The source corpus has 500 utterances with an audited 445 train / 26 validation / 29 test split. The collector verifies audio and split hashes, unique identities and codec shapes. Protected original utterances are represented in source only by SHA256 hashes of normalized text; all fresh pilot texts supplied by the caller are also excluded. The CLI offers train or validation collection only. Test29, including the earlier reserved final23, remain inventory only.

The frozen teacher was previously adapted on this corpus. These splits therefore describe student fitting, not teacher pretraining. Reference codec prefixes came from the earlier LAMI corpus and were not newly sampled from the current 0.6B teacher. This is off-policy teacher forcing. The output `residual_codes` are reference audio targets; do not describe them as newly sampled teacher targets.

## Inputs and environment

Supply all four artifact locations explicitly:

- `--checkpoint`: the trained LAMI 0.6B model directory, including its configuration and weights. The measured checkpoint hash is recorded in `PROVENANCE.json`.
- `--source`: the existing JSONL corpus with `audio`, `audio_codes`, `ref_audio` and `text` fields. Codes are frame-major with 16 books.
- `--splits`: a directory containing `audit.json`, `train.jsonl`, `validation.jsonl` and `test.jsonl`. The audit records the SHA256 of each split; split rows contain IDs, text, audio paths and audio SHA256 values.
- `--fresh-dir`: the fresh pilot's `corpus.json` and its locally created `teacher/train-000.pt`, its SHA256 receipt `teacher/train-000.json`, and `teacher/train-000.codes.npy`. They provide protected text identities and the mandatory autoregressive numerical reference.

The prepared environment uses PyTorch 2.8.0 with ROCm 7.1, NumPy and the Qwen3-TTS Python package matching the upstream API hash in `PROVENANCE.json`. Actual versions are recorded in `ENVIRONMENT.json`. GPU collection uses PyTorch's `cuda:0` interface on ROCm; `--manifest-only` performs a CPU-only data preflight. The source enables offline Hugging Face/Transformers mode and does not download missing artifacts.

```bash
python collect_forced.py \
  --checkpoint /path/to/trained-model \
  --source /path/to/corpus-with-codes.jsonl \
  --splits /path/to/audited-splits \
  --fresh-dir /path/to/fresh-pilot \
  --split train \
  --output /path/to/new-output
```

Every output directory must be new. `--manifest-only` validates inputs without loading the teacher; `--probe-only` loads the teacher and runs the numerical reference without collecting corpus traces. `--limit` bounds utterance count, and `--cp-batch` accepts 1 through 128 independent frames per CP batch. The default batch is 64.

## Output contract

Each trace contains:

| Field | Type and shape | Meaning |
|---|---|---|
| `inputs` | FP32 `[N,16,1024]` | Main hidden followed by embeddings for books 0 through 14 |
| `hidden` | FP32 `[N,15,1024]` | Normalized CP hidden predicting books 1 through 15 |
| `logits` | FP32 `[N,15,2048]` | Original raw head logits |
| `residual_codes` | INT64 `[N,15]` | Reference books 1 through 15 |
| `metadata` | Dictionary | Identity, split, source hashes and conditioning/label provenance |

For a tail model retaining K books including book 0, the three inputs are `inputs[:,0]`, `hidden[:,K-2]` and `inputs[:,K]`; targets are `logits[:,K-1:]`. The final embedding has not yet been consumed by the full CP. This matches the isolated Android tail adapter.

The output includes a corpus manifest, per-trace SHA256 receipts, progress and a final report. Those generated files contain local training data and should remain separate from this source package.

## Verification and limits

Before collection, the same generated training utterance is compared with its saved autoregressive trace. The retained 42-frame proof matched all 630 head argmax values. Relative L2 differences were 2.29e-6 for full inputs, 6.32e-6 for CP hidden and 2.56e-6 for logits. Different GEMM widths change FP32 accumulation; bitwise equality is not claimed.

All 445 training utterances, 24,205 frames representing 1,936.4 seconds of reference audio, were collected in 51.70 seconds in the measured environment. The resulting tensors occupy about 6.05 GB outside this package. No validation or test traces were generated. These are data-collection timings, not Android synthesis timings.

`evidence/` contains compact numerical, independent-review and delivery records without audio, tensors or utterance text. The promoted numerical core functions are AST-identical to the executed collector. CLI portability and CPU data preflight were checked after promotion; no additional GPU run was performed. See `PROVENANCE.json` and `VALIDATION.json` for that distinction. No claim is made about Android INT4 conditioning, closed-loop student audio, speaker similarity or real-time playback.
