# Lower startup latency with the accepted original LAMI voice

The user accepted the original-graph LAMI voice on 2026-11-17. This continuation keeps the original FP32 model, sampler, all 16 codec IDs and natural sentence handling. It reduces the steady decoder batch from four frames to two. The first batch remains one frame and buffered playback starts at a 160 ms threshold. No approximation model, pitch/gain processing, or text rewrite is added.

## Measured short-response result

On X870E-PLUS (Ryzen 7 9700X / Radeon AI PRO R9700), two actual Gemma3:4b + TTS runs produced the same LLM text and all phrase codec arrays as the accepted high-priority graph baseline:

| Round | Audio | Prior first PCM / playback | Batch2 first PCM / playback | Software / Pulse gaps |
|---|---:|---:|---:|---:|
| 1 | 21.92 s | 328 / 716 ms | 326 / 515 ms | 0 / 0 |
| 2 | 22.40 s | 312 / 705 ms | 309 / 498 ms | 0 / 0 |

Playback starts about 0.20 seconds earlier in these two measurements. The initial PCM contains 80 ms of audio. Previously the next callback delivered another 320 ms, so a nominal 160 ms startup threshold actually waited for 400 ms of audio. The two-frame batch lets it start with 240 ms, while retaining enough measured margin for the following callbacks.

These are warm requests with the model and graph already loaded, measured from the benchmark request origin to software buffered playback. Pulse null-sink checks verify audio-server consumption, not acoustic speaker onset. LLM computation overlaps only part of each response; the whole 22 seconds is not simultaneous LLM GPU execution. Concurrent source RTF (0.925 / 0.926) includes input waits and playback backpressure, not just model compute. Phone performance is outside this test.

## Voice equivalence and numerical precision

The accepted voice and this candidate have identical text, seed, sample count, natural EOS and every acoustic codec ID in both affected sentences and both matched concurrent runs. Changing FP32 decoder batching changes rounding, so PCM files are not byte-identical.

The photo sentence differs by at most 7.75e-7 in normalized FP32 PCM, with RMSE 7.43e-8 and SNR 118.87 dB. PCM16 differs by at most one unit, in 119 of 92,160 samples.

A deliberately stricter preliminary concurrent gate of maximum absolute error 3e-6 failed and is retained as such in batch2-concurrent-independent-comparison.json. The two concurrent maxima are 9.30e-6 and 3.48e-6, with SNR 115.34 / 114.53 dB and PCM16 maximum difference one unit. The largest value is 0.305 of one PCM16 unit before quantization. The few outliers are not phrase joins or the 72-frame KV boundary and do not grow across later phrases. They are within the already established decoder validation budget (maximum 1e-5, RMS 1e-6, join error 2e-5); that separate assessment does not rewrite the stricter failed result.

The two-geometry packed-convolution cache remains bounded. In the matched runs batch2 uses no fallback; the batch4 baseline records fallback calls. No cache expansion or adaptive batch switching was introduced.

## Use the profile on this PC

The profile is an explicit opt-in, with the existing public entry points:

```sh
LAMI_RESEARCH=/home/sato/project/lami-android/scripts/voice/qwen3_tts_research
LAMI_PYTHON=/home/sato/.local/share/qwen3-tts-rocm/bin/python

"$LAMI_PYTHON" "$LAMI_RESEARCH/pc_stream/synthesize.py" \
  --config "$LAMI_RESEARCH/pc_latency/profiles/original_voice_batch2.json" \
  --tts-backend original-graph --tts-stream-priority high \
  --text 'こんにちは。今日も一緒にお話ししよう。' \
  --warmup-text '準備ができたよ。' --pcm-stdout \
  --output /mnt/cache/lami-batch2-new-speech \
  > /mnt/cache/lami-batch2-new-speech.f32

PULSE_SERVER=unix:/run/user/1000/pulse/native \
OPENBLAS_NUM_THREADS=1 OMP_WAIT_POLICY=PASSIVE GOMP_SPINCOUNT=0 \
"$LAMI_PYTHON" "$LAMI_RESEARCH/pc_bench/run_pc_concurrent.py" \
  --tts-config "$LAMI_RESEARCH/pc_latency/profiles/original_voice_batch2.json" \
  --tts-backend original-graph --tts-stream-priority high \
  --output-dir /mnt/cache/lami-batch2-new-concurrent \
  --llm-num-gpu -1 --llm-threads 2 --rounds 2 --startup-ms 160 \
  --phrase-policy natural --phrase-max-chars 48 --timeout 180 \
  --startup-policy token-budget --llm-keep-alive-seconds 600
```

Use fresh output paths. The profile contains this PC's installed model paths. Raw stdout is float32 little-endian mono at 24 kHz; logs go to stderr. Retain a loaded session between real application requests to obtain warm latency. Start a new session when switching from the old batch4 profile: its two cached convolution geometries are already occupied by batch sizes one and four, so changing an existing session to batch2 would use the fallback path.

## Evidence and continuing checks

Evidence root: /mnt/cache/lami-qwen-pc-latency-20261117. The accepted baseline remains under /mnt/cache/lami-qwen-pc-natural-20261117.

- batch2-concurrent/: two actual LLM/Pulse rounds and complete reports.
- batch2-audition/ and batch2-dev000/: public CLI outputs for the two user-identified sentences, including full-reference checks and raw PCM.
- batch2-concurrent-independent-comparison.json: unchanged strict preliminary waveform gate, including its failed status.
- profiles/original_voice_batch2.json: the exact low-latency configuration.
- voice_lab/import_latency_comparison.py (in the parent research package): validates the two listening pairs, retaining the stricter 3e-6 maximum / 2e-7 RMS / one PCM16-unit gate for these short clips.

The completed long-conversation suite and publication receipt are described below. Existing voice/default settings and Android installation are unchanged.

## Initial seven-turn stability result

The first fixed-160-ms run completed seven history-growing turns and 301.92 seconds of audio, but failed the performance gate: the 187.36-second long response had 32 software and 30 recovered Pulse gaps. All software gaps occurred between 1.654 and 7.141 seconds during the initial LLM generation, totaling 526.9 ms. The following approximately 180 seconds had no gaps. Other turns also had no gaps. Codec generation averaged 87.9 ms per 80 ms of audio during LLM activity, then 60.1 ms after it ended. This is insufficient throughput during the sustained initial overlap, not an accumulating decoder failure.

The follow-up after the long response also exposed a separate 120-second LLM keepalive expiry: 1238 ms of model reload dominated its 1933 ms startup. The graph and GPU allocations stabilized, decoder caches stayed bounded, cancellation returned in 17.82 ms, and the recovered anchor codes and FP32 PCM were identical. See stability-failure-analysis.json and stability-batch2/summary.json; the failed result is retained. Longer startup reserve for a long-answer token budget and a bounded 600-second conversation keepalive were subsequently tested separately as recorded below.

## Request-local buffering and conversation retention

The opt-in token-budget policy selects the existing fast reserve for response budgets below 512 tokens, and at least 960 ms of PCM for budgets of 512 tokens or more. This uses the requested maximum output length, not a prediction of the actual answer length. A globally large token budget therefore also selects the larger reserve for an unexpectedly short answer. It is a measured operating policy, not a guarantee under arbitrary GPU load.

The public runner accepts --startup-policy token-budget, --long-response-tokens 512, --long-startup-ms 960 and --llm-keep-alive-seconds 600. Requested and effective startup settings are retained separately. Keepalive is bounded to 60..1800 seconds and is sent in the individual Ollama request; no daemon configuration or global unload is used. Original defaults remain fixed buffering and 120-second keepalive. policy.py is shared with the stability harness; it copies request settings after Pulse setup and does not mutate the caller's arguments.

Reproduce the seven history-growing turns with a fresh output directory:

```sh
PULSE_SERVER=unix:/run/user/1000/pulse/native \
OPENBLAS_NUM_THREADS=1 OMP_WAIT_POLICY=PASSIVE GOMP_SPINCOUNT=0 \
"$LAMI_PYTHON" "$LAMI_RESEARCH/pc_latency/stability.py" \
  --tts-config "$LAMI_RESEARCH/pc_latency/profiles/original_voice_batch2.json" \
  --output-dir /mnt/cache/lami-batch2-new-stability \
  --startup-ms 160 --startup-policy token-budget \
  --long-response-tokens 512 --long-startup-ms 960 \
  --llm-keep-alive-seconds 600 --min-audio-seconds 180 --timeout 300
```

One TTS session and graph remain resident throughout. The suite uses the actual previous LLM replies as history, one long response, a follow-up after that response, and a TTS-only cancellation/recovery check. The work is bounded by seven turns, response-token limits and per-phrase frame caps. The timeout is the existing communication/join/drain timeout, not a single absolute whole-turn deadline. It records current RSS, CUDA allocations/reservations, graph identity, decoder cache bounds, threads and FDs; allocator high-water growth alone is not a leak conclusion. Cancellation recovery here is not a full LLM/audio-server interruption test.

The final policy change passed 31 model-free tests (7 policy, 3 stability-harness, 21 public runner/PCM checks), plus independent read-only review. The original failed long run and the stricter preliminary waveform-gate failure remain intact.

## Completed policy trial and publication

The second seven-turn trial passed: 301.92 seconds of actual generated audio, including one187.36-second response, with zero software starvation and zero recovered Pulse underruns. All seven LLM replies, every codec array, complete FP32 PCM and saved WAVs are byte-identical to the first batch2 trial; only scheduling/retention changed.

| Measure | Fixed fast reserve / 120-second retention | Token-budget reserve / 600-second retention |
|---|---:|---:|
| Long response: playback start | 614 ms, followed by32 software gaps | 1476 ms, zero gaps |
| Response after the long audio | 1933 ms | 551 ms |
| Follow-up LLM model load | 1238 ms | 2.3 ms |
| Five fast-budget turns | Initial comparison retained in reports | 380–564 ms startup |
| Longer-budget but short actual reply (turn05) | 578 ms | 1213 ms |

Turn05 illustrates the conservative policy: a large requested token budget increases startup reserve even if the actual reply is short. This is an explicit tradeoff, not a claim that every response starts in0.5 seconds. Arbitrary GPU workloads and indefinitely long overlaps are not covered by this finite trial. LLM request-active/server generation time and the187-second playback duration remain separate in the evidence.

Cancellation returned in14.65 ms after the first PCM callback. The subsequent anchor codes and FP32 PCM matched the pre-conversation anchor exactly. Graph/buffer identities and bounded decoder caches remained stable; CUDA allocated and reserved memory stabilized after the early turns. Current RSS includes the benchmark and allocator caches, so these measurements do not establish an unbounded-session memory guarantee.

A final run through the actual public CLI with the new options also passed:21.92-second response,516 ms to buffered playback, zero software/Pulse gaps. The31 model-free tests were followed by these real-model runs; no production inference source changed afterward.

[Voice Lab listening comparison](http://192.168.52.99:8088/#lami-qwen-latency-pc-20261117) contains four clips labelled 承認済みの声 and 待ち時間を短縮した版. All four browser players advanced with nonzero decoded signals, and complete-file hashes and HTTP ranges passed. Existing reviews, server code and samples were preserved. This page plays saved audio and does not measure live startup latency.

Final evidence: stability-policy/summary.json, stability-policy-comparison.json, public-policy-concurrent/summary.json, policy-tests.log, voice_lab/importer-validation.json, voice_lab/browser-four.json, voice_lab/http-verification.json and completion-receipt.json under the evidence root. The first failed stability run and the stricter preliminary waveform-gate failure are retained.
