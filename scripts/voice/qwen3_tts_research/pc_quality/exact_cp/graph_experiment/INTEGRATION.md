# Original LAMI voice with PC realtime streaming — 2026-11-17

The user identified robotic sound in the accelerated candidate, especially 「星がよく見えるね。空気が澄んでいるのかな。」 and 「写真を撮るなら、こっちの場所が明るいよ。」. This opt-in backend removes the GRU approximation and accelerates the original FP32 Code Predictor with a captured GPU graph. Both affected sentences now produce exactly the original model's codec arrays and complete PCM16 WAV bytes at the original seeds (1100/1101). This is output-equivalence evidence for the tested inputs, not a universal guarantee for other runtimes.

The original Talker, all 16 acoustic books, sampling, weights, voice, text and seeds remain intact. No pitch/gain/noise processing is applied. The residual 15-book predictor loop uses a graph; the original Talker supplies book 0. An optional priority -1 stream schedules the Talker and predictor together. The constructor still requires the pinned student resource because of the existing core API, but the teacher backend makes zero student predictions and records student_sha256=null.

## Results on X870E-PLUS

Ryzen 7 9700X; Radeon AI PRO R9700; Torch 2.8.0 / ROCm 7.1. Model loading and graph warmup are separate from the following timed requests.

| Check | Result |
|---|---|
| Two affected sentences, normal graph stream | Original codes and whole WAV identical; warm RTF 0.832 / 0.889 |
| Public high-priority CLI, photo sentence | Original codes/WAV identical; RTF 0.802; first PCM callback 139 ms |
| Actual Gemma3:4b + TTS on GPU, priority stream | 21.92 / 22.40 seconds of audio; buffered playback starts 716 / 705 ms after LLM request |
| Detected starvation in those two concurrent runs | 0 software gaps and 0 recovered Pulse underruns |
| Matched normal-priority concurrent runs | Playback starts 1337 / 1323 ms; identical LLM text, every phrase's codes and complete FP32 PCM |
| Public integration checks | 19 orchestration/PCM tests and 2 capture-failure/lifecycle tests passed |
| Voice Lab | Four clips load/play, advance time and expose nonzero decoded signal; HTTP range and file hashes pass |

RTF below 1 means generation took less time than the generated audio duration. Concurrent source RTF (0.934 / 0.935) also includes input waits and bounded playback backpressure, so it is not isolated model throughput. First PCM callback, software buffered playback, and acoustic speaker onset are different measures. The Pulse tests use an owned silent sink and do not establish speaker onset. Priority results are one two-round experiment, not a guaranteed improvement under every GPU load.

The previous GRU candidate was faster (historically about 0.5 s to playback), but that is a separate run and an approximate voice. This candidate preserves original audio while meeting realtime throughput in the measured PC runs. Android performance has not been established by these measurements.

Additional original/graph gates cover greeting, a complete long natural sentence, and the earlier 53-character no-EOS case: three texts, two repeats per backend, exact codes/RNG/FP32 PCM. The 53-character input reaches natural EOS with both original and graph predictors; the prior GRU failure is not evidence of a universal original-model text-length limit. The initial mask-capture failure is retained alongside successful evidence.

## Public entry points

The public scripts accept:

    --tts-backend original-graph --tts-stream-priority high

The configuration must use mode=teacher. Default standard backend behavior remains unchanged. For this installed PC:

```sh
LAMI_RESEARCH=/home/sato/project/lami-android/scripts/voice/qwen3_tts_research
LAMI_PYTHON=/home/sato/.local/share/qwen3-tts-rocm/bin/python
LAMI_RESULTS=/mnt/cache/lami-qwen-pc-natural-20261117

"$LAMI_PYTHON" "$LAMI_RESEARCH/pc_stream/synthesize.py" \
  --config "$LAMI_RESULTS/dev-001-config.json" \
  --tts-backend original-graph --tts-stream-priority high \
  --text '写真を撮るなら、こっちの場所が明るいよ。' \
  --warmup-text '準備ができたよ。' --full-reference --pcm-stdout \
  --output /mnt/cache/lami-original-voice-new-audition \
  > /mnt/cache/lami-original-voice-new-audition.f32

PULSE_SERVER=unix:/run/user/1000/pulse/native \
OPENBLAS_NUM_THREADS=1 OMP_WAIT_POLICY=PASSIVE GOMP_SPINCOUNT=0 \
"$LAMI_PYTHON" "$LAMI_RESEARCH/pc_bench/run_pc_concurrent.py" \
  --tts-config "$LAMI_RESULTS/original-graph-config.json" \
  --tts-backend original-graph --tts-stream-priority high \
  --output-dir /mnt/cache/lami-original-voice-new-concurrent \
  --llm-num-gpu -1 --llm-threads 2 --rounds 2 --startup-ms 160 \
  --phrase-policy natural --phrase-max-chars 48 --timeout 180
```

Choose new output paths. These commands use already installed models; raw stdout is float32 little-endian mono 24 kHz, and logs go to stderr. The high-priority concurrent measurement used the byte-identical isolated wrapper before its public CLI promotion; the final public routing has model-free tests and a real high-priority synthesis check. Do not mislabel this as a second full concurrent measurement of the final CLI flags.

The graph binds to one stream/configuration. Concurrent reuse, changed graph contract, or reuse after capture failure is rejected. Cancellation and owned output buffers were checked with the real model. Failed capture poisons the session and skips explicit CUDA cache cleanup; close restores original methods and is idempotent. The early lifecycle gate pinned an earlier 66-line adapter. Final failure cleanup and provenance were separately validated by the final CLI and model-free failure tests.

## Listening and evidence

[Voice Lab comparison](http://192.168.52.99:8088/#lami-qwen-original-graph-pc-20261117) has the previous lightweight candidate and 「元のLAMIを保つ高速版」 for each affected sentence. All prior samples and reviews are preserved, with lazy audio loading. This is a saved-audio listening comparison, not a live generation timing display.

Primary evidence root: /mnt/cache/lami-qwen-pc-natural-20261117

- audition-cli-receipt.json and auditions/: two affected texts, seeds, timing, WAVs and codes.
- public-priority-cli/report.json and public-priority-cli-validation.json: final public high-priority route, exact original output and clean raw PCM stdout.
- concurrent-original-160/summary.json and priority-trial/summary.json: matched actual LLM/Pulse runs.
- exact_accel/targets/report.json and exact_accel/priority_stream/: detailed gates, cancellation/recovery, failed capture history, priority trial and promotion.
- integration-priority-tests.log and failure-path-tests.log: 21 final model-free checks.
- voice_lab/import-four/, voice_lab/browser-four.json and voice_lab/http-verification.json: idempotent import, browser playback and HTTP validation.
- completion-receipt.json: final source and evidence hashes.

The research package's evidence.json, priority-evidence.json and INVENTORY.json retain child-owned implementation provenance. INTEGRATION.md (this file) and the completion receipt cover the final root-owned adapter, public entry points and Voice Lab import. Original voice weights SHA256: c569a8502034a7aa1c4524f83bd9f0923378a3347e325bccc87ec43f2a4744b9.

This change is an opt-in PC implementation and listening candidate. No phone deployment or default voice switch is part of this change.
