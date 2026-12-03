# PC streaming LAMI TTS

`PcStreamingTts` produces real, incremental 24 kHz mono PCM using the original LAMI 0.6B Talker on the PC GPU and the original causal waveform decoder on CPU. The selected experimental GRU256 retains the first two original codebooks and predicts the other fourteen sequentially. Every sampled embedding is fed back through the unchanged Talker. The original full Code Predictor is available through `mode="teacher"` for comparison.

The GRU voice remains an experimental candidate for the user to judge. This work changes no Android code, saved voice selection, model weights, or production default.

## Measured result

On the X870E PC with AMD R9700, separating model loading and warmup:

| Path | Complete audio | Generation time | RTF | First PCM callback |
|---|---:|---:|---:|---:|
| Original teacher, final GPU waveform decode | 3.84 s | 4.447–4.449 s | 1.158–1.159 | Entire utterance returned at end |
| Original teacher, CPU incremental waveform | 3.84 s | 5.083 s | 1.324 | 193 ms |
| Selected GRU, CPU incremental waveform, repeat 1 | 4.40 s | 2.057 s | 0.468 | 113 ms |
| Selected GRU, CPU incremental waveform, repeat 2 | 4.40 s | 2.051 s | 0.466 | 111 ms |

Three additional texts, including an 8.24-second utterance, measured RTF 0.553, 0.497, 0.426 and first PCM callbacks 114, 115, 116 ms. All reached natural EOS and emitted PCM before EOS. RTF below 1 means generation outpaces the produced audio duration. These are PC-only, single-TTS measurements; actual concurrent LLM/playback measurements are maintained by `../pc_bench`.

Loading and warmup are recorded separately. A fresh-process GRU warmup request took 881 ms to its first PCM callback, excluding model loading; the warm figures do not describe cold startup. PCM callback timestamps are software delivery measurements, not speaker/acoustic onset. The model can retain normal leading silence.

The original offline baseline used the same text and seed, and its saved waveform bytes match the preceding original-teacher reference. Streaming teacher/student code arrays exactly match their respective previous full-utterance runs. Complete streamed waveforms differ from full decoding of the same codes by at most one PCM16 unit. They are not claimed to have identical floating-point samples or identical teacher/student voices.

## API

```python
from pc_streaming_tts import PcTtsConfig, PcStreamingTts

config = PcTtsConfig(
    teacher_model="/absolute/path/to/lami-cute-0.6b-partial-v1-rc1/model",
    student_checkpoint="/absolute/path/to/student-tailgru2-corpus/student.pt",
    mode="student",
    first_decoder_batch_frames=1,
    decoder_batch_frames=4,
    torch_threads=2,
)
with PcStreamingTts(config) as tts:
    result = tts.generate("準備ができたよ。", on_pcm=enqueue_pcm)
```

`on_pcm` receives owned, flat NumPy float32 chunks at 24 kHz on a bounded decoder worker. `on_codec_frame` optionally receives one copied int64 vector with all 16 codebooks. `on_event` receives dictionaries containing `event` and `monotonic_ns`; events from the two threads are serialized by the existing pipeline. Callbacks must return promptly or observe cancellation cooperatively. A playback sink should use its own bounded queue, as the existing `pc_bench` runner does.

The `generate(text, on_pcm, *, on_codec_frame=None, cancel_event=None, on_event=None)` result is a mutable JSON-safe dictionary. It contains complete codes, exact PCM counts, observed EOS, effective configuration, start/EOS/completion timestamps, ready-versus-delivered PCM timestamps, and separate producer/decoder timing. Callback work finishes before successful return. `decode_full(codes)` is a serial reference helper, never part of streaming generation.

Configuration is frozen and snapshotted per utterance. A new configuration assigned between calls may change mode, seed, batch sizes, limits, and queue settings; changing loaded-resource fields is rejected. One generation per process owns the shared Torch RNG. Keep other PyTorch model generation in another process. LLM inference through the existing Ollama service meets that condition.

The upstream `non_streaming_mode=True` setting controls complete-phrase text conditioning. Audio is emitted incrementally through forward hooks and the causal decoder during Talker generation. LLM text can arrive through the existing phrase chunker; the input sentence is not required to finish the entire LLM response.

## CLI and playback integration

Use the ROCm training environment already installed on the PC:

```sh
/home/sato/.local/share/qwen3-tts-rocm/bin/python \
  scripts/voice/qwen3_tts_research/pc_stream/synthesize.py \
  --config /mnt/cache/lami-qwen-pc-realtime-20261116/student-config.json \
  --text '準備ができたよ。' \
  --warmup-text 'こんにちは。' \
  --full-reference \
  --output /absolute/new/output-directory
```

The CLI saves complete `stream.wav`, `codes.npy`, timing/events and a success/failure `report.json`. `--full-reference` additionally saves a full-decode comparison after the timed request. `--pcm-stdout` writes real chunks immediately as little-endian float32 mono at 24 kHz; model diagnostics and the final summary go to stderr. The consumer must continuously drain stdout. Warmup is optional and reported separately; omitting it records a cold request.

The existing Voice lab exposes both original-teacher/GRU whole-utterance comparisons and the measured streaming comparison:

- http://192.168.52.99:8088/#lami-qwen-gru-pc-20261116
- http://192.168.52.99:8088/#lami-qwen-stream-pc-20261116

Those pages play saved outputs for listening. Their playback timing is separate from the generation timing in the reports.

## Correctness, lifecycle, and provenance

Every successful generation verifies that emitted code frames exactly equal the original Talker's complete returned codes and that the final token is natural EOS. It retains all 16 books and the original temperature 0.9/top-k 50 Torch sampler. Generation limits, cancellation, decoder failures, callback failures, and incomplete sample counts raise exceptions. The inherited waveform range guard is unchanged.

Real-model checks cover cancellation after the first PCM callback (7.50 ms additional response time), callback-error propagation, non-EOS limit rejection, and exact code-sequence recovery afterward. The 103-frame utterance crosses the 72-frame attention window while retaining at most 71 previous K/V frames. An uncooperative callback poisons its session until it exits; resources cannot be reused or closed underneath it.

`evidence/measurements.json` preserves complete-versus-streaming, original-versus-student, and warmup-versus-timed results separately. `evidence/provenance.json` pins source files and model/runtime provenance. Original reports, code arrays and WAVs remain under `/mnt/cache/lami-qwen-pc-realtime-20261116/pc_core`. No trained weights or speech corpus are bundled here.

`cp_host_ms` measures host call intervals. `cp_gpu_ms` is elapsed time between GPU stream events, including dispatch gaps and resource competition; it is not a sum of busy-kernel time. Producer work and CPU waveform work overlap, so these counters must not be added to obtain wall time.

## Final public CLI check (2026-11-16–17)

The actual public `synthesize.py --pcm-stdout` run completed with natural EOS and emitted 407,040 raw bytes for 101,760 mono float32 samples. Regenerating PCM16 WAV from those raw bytes exactly reproduced the saved WAV, demonstrating that no model logs or extra text contaminated stdout. Python stdout and native fd1 diagnostics are routed to stderr while a separate duplicated descriptor carries PCM. Complete chunk accounting and the full-decode comparison also passed.

This CLI run had no warmup. Its first PCM callback was 963.6 ms after generation began; model loading is separate. The request RTF was 0.680. These cold-generation figures are separate from the warm API results above and are not total process-start latency or acoustic onset. The receipt records the actual AMD Radeon AI PRO R9700, 34,208,743,424 bytes device memory, Torch 2.8.0+ROCm 7.1, and HIP 7.1.25424. See `evidence/cli-stdout-validation.json`.


## Original voice graph backend (2026-11-17)

The public CLI accepts `--tts-backend original-graph --tts-stream-priority high` with a teacher-mode config. This retains original voice predictions and optionally prioritizes GPU generation. Model load and graph capture are separate from warm request timing. See [integration, output parity and reproduction](../pc_quality/exact_cp/graph_experiment/INTEGRATION.md). Standard backend defaults are unchanged.


## Accepted original voice with smaller decoder batches

[The PC latency profile](../pc_latency/README.md) keeps first_decoder_batch_frames=1 and uses decoder_batch_frames=2 with original-graph/high priority. Start a fresh session when switching from batch4, then retain it between utterances. All tested acoustic codes match the accepted original voice; FP32 decoder batching has tiny documented rounding differences, so this change is not described as bit-identical PCM to batch4.
