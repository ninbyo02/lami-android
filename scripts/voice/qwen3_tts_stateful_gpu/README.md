# Qwen3-TTS FP32 stateful GPU waveform export

This directory is self-contained source and test data for the full 16 waveform decoder. It requires the original speech-tokenizer checkpoint and installed Python conversion/runtime packages. It never imports code or shape metadata from historical cache or Documents directories. The 456 MB TFLite model, checkpoint and Android runtime libraries are deliberately not included.

`functional.py` and `reader.py` preserve the original functional decoder equations. Only the checkpoint argument, local shape metadata and closing the checkpoint reader were adapted. `gpu_stateful.py` changes state movement to static slices/concatenation. `selfcheck.py` compares method AST hashes with the original source fingerprints. Apache-2.0 licensing and source provenance are retained.

## Contract

- All 16 RVQ codebooks, original FP32 parameters and arithmetic; no FP16/weight quantization.
- Eight new codec frames per call, 1,920 PCM samples per real frame at 24 kHz.
- Original 72-frame causal attention; 71 past frames per layer, plus convolution histories and overlap tails.
- At most 128 real frames per utterance. Only the final call may right-pad to 8 with valid zero-valued code IDs. Crop its output to the real prefix and reset before another utterance. Padding is never emitted as filler audio.
- Inputs: INT32 codes `[1,16,8]`; FP32 keys/values `[8,16,71,64]`; histories `[132352]`; tails `[9120]`; cosine/sine `[1,1,8,64]`; attention mask `[1,1,8,79]`.
- Signature `serving_default`: `args_0` through `args_7` in that order. Outputs `output_0` through `output_4`: PCM `[1,1,15360]`, keys, values, histories and tails.
- Android must request FP32 GPU precision (`precision = 2`), verify full non-CPU delegation, and retain the four state tensors in compatible GPU buffers. A dedicated thread owns the LiteRT context. The repository's `LamiQwenLiteRtStatefulDecoder` provides that adapter.

## Inputs and environment

Supply `speech_tokenizer/model.safetensors` with SHA256:

`836b7b357f5ea43e889936a3709af68dfe3751881acefe4ecf0dbd30ba571258`

`ENVIRONMENT.json` records the producing Python 3.12 environment: Torch 2.14.1 (`2.14.1+cu130` runtime), LiteRT Torch nightly 0.10.0.dev20260930, converter 0.5.0.dev20260929, and package versions. The captured export environment contains overlapping stable/nightly LiteRT distribution metadata; it is an observed environment record, not a clean pip lock. Use an equivalent prepared environment. Fresh host validation ran in that same prepared environment, where `ai_edge_litert.__version__` reports `2.2.0`; overlapping distribution metadata is recorded rather than treated as a clean dependency lock. Android uses the separately pinned 2.3.0 runtime libraries in `ARTIFACTS.json` and passed its actual-device gates. Export and host validation run on CPU and do not require CUDA, a phone or network access.

## Reproduce

Run from this directory, or replace script names with absolute paths. Every output directory below must be new. Commands do not change existing artifacts or device settings.

```bash
export PYTHONDONTWRITEBYTECODE=1
export OMP_NUM_THREADS=4
export OPENBLAS_NUM_THREADS=1
EXPORT_PYTHON=/path/to/prepared-export-env/bin/python
HOST_PYTHON=/path/to/recorded-host-litert-env/bin/python
STATEFUL_CHECKPOINT=/path/to/speech_tokenizer/model.safetensors
STATEFUL_REPRO=/path/to/new/reproduction

"$HOST_PYTHON" selfcheck.py
"$EXPORT_PYTHON" check_ring.py --checkpoint "$STATEFUL_CHECKPOINT" \
  --output-dir "$STATEFUL_REPRO/eager" --threads 4
"$EXPORT_PYTHON" export_stateful.py --checkpoint "$STATEFUL_CHECKPOINT" \
  --output-dir "$STATEFUL_REPRO/export" --threads 4
"$HOST_PYTHON" validate_litert_cpu.py \
  --model "$STATEFUL_REPRO/export/codec-stateful-fp32-t8.tflite" \
  --controls-dir "$STATEFUL_REPRO/export" --reference-dir "$STATEFUL_REPRO/eager" \
  --output-dir "$STATEFUL_REPRO/host-validation" --threads 4
```

For a quick single-fixture preflight, both validators accept `--case preview`; a subset pass only covers the selected fixture. Export emits raw/corrected TFLite, exact FP32 rotary tables, an export record and a strict flatbuffer audit. The audit changes exactly two FC layer-scale broadcasts to preserve their batch axis and confirms that every serialized buffer and the external ABI are unchanged. Original export graphs have 1,120 builtin operators, only FLOAT32/INT32 tensors, no Flex/custom operations, dynamic shapes or rank above 4.

A fresh export from this portable source reproduced both the raw and corrected deployed artifacts byte-for-byte in 42.4 seconds with four CPU threads. The exact source hashes and output hashes are retained in `evidence/portable-reproduction-export.json`; its graph audit is alongside it. Fresh eager-ring and host LiteRT validations passed all five fixtures (664,320 samples), maximum 1 PCM16 against their scoped goldens, and exact fresh-state replay. Their reports are `evidence/portable-reproduction-eager.json` and `evidence/portable-reproduction-litert-validation.json`.

The byte-for-byte result applies to the recorded producing environment. Differences in converter/environment may change FlatBuffer bytes even when numerical output agrees. Every new export records its actual hashes. Do not silently replace the application's pinned identities. Verify a different artifact's graph, host outputs and actual-phone maximum 1 PCM16 gate before integrating it.

## Evidence and gates

`fixtures/manifest.json` carries local filenames, hashes and reference scope for every fixture:

| Fixture | Frames | Reference scope |
|---|---:|---|
| preview |35|Original Android CPU voice PCM16|
| ack |39|Original Android CPU voice PCM16|
| walk |61|Original Android CPU voice PCM16|
| window83 |83|Host FP32 reference, crosses the 72-frame attention window|
| boundary128 |128|Host FP32 reference from repeated real codes, capacity/state check|

The latter two are state-continuity checks, not additional voice-quality or listening samples. Both validators require exact counts, finite PCM/state, maximum 1 PCM16 difference against references, and an exact fresh-state replay. WAV conversion matches Android's `roundToInt(clamp(x,-1,1)*32767f)`. Float/RMS/SNR diagnostics are retained without treating ASR or SNR as a perceptual quality score.

`evidence/phone-full-report.json` and `evidence/phone-independent-summary.json` retain the successful SM8750 fixed-code test. All 5 fixtures passed maximum 1 PCM16 against both their fixture golden and freshly decoded CPU output. Each fixture's measured GPU repetitions were byte-identical in float PCM. The three actual voice fixtures took median 568/582/930 ms for 35/39/61 frames; their first 8 frames were ready in about115 ms. These are decoder-only timings after loading, not text-to-speech startup, listening validation, playback continuity or concurrent LLM measurements. A real-fixture caller-thread migration replay and rejection of invalid code 2048 also passed.

Known deployed corrected model: 456,295,128 bytes, SHA256
`5c6c1c84805902b6c33f97259f9c8479fc3a79fb38117e1131223cf594d252dc`.
Other artifact hashes, external signatures, rotary tables and runtime identities are in `ARTIFACTS.json`. New-process GPU program-cache measurements and Android staging/test instructions are in `CACHE.md`. Historical absolute paths inside evidence/provenance JSON are descriptive only; they are not runtime dependencies. `SHA256SUMS` inventories this package.
