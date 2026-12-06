# PC Q4 streaming core: full16 default, K8 experimental

`streaming_tts.py` loads the Talker, tokenizer, packed CP cache, and waveform weights once. Each phrase resets its generation and waveform state. Code frames are handed to a bounded queue and decoded on a dedicated worker while the next code frames are generated. Full-utterance decoding is used only by the numerical validation helper.

```python
from core.streaming_tts import StreamingTts, TtsConfig
from decoder.incremental_decoder import IncrementalDecoder

config = TtsConfig(
    library="/mnt/cache/lami-tts-stream-20261116/native/host/liblami_cp_host.so",
    head_backend="native",
    codebooks=16,
    first_decoder_batch_frames=2,
    decoder_batch_frames=8,
)
with StreamingTts(config, lambda eager: IncrementalDecoder(eager, codebooks=config.codebooks)) as tts:
    report = tts.generate("準備はこれで大丈夫です。", on_pcm=enqueue_pcm)
```

`on_pcm` receives owned, flat NumPy float32 PCM arrays at 24 kHz. It runs on the waveform worker. `on_codec_frame`, if supplied, receives one copied int64 vector with the configured codebook count on the producer thread. `on_event` receives dictionaries with `event` and `monotonic_ns`; it may run on either thread and is serialized within one utterance.

Callbacks must return promptly or cooperatively observe the supplied cancellation event. A blocking playback device should run behind its own bounded queue. On cancellation, queued unplayed output must also be discarded by that external sink. An uncooperative callback cannot be forcibly stopped safely in Python: bounded join raises, the TTS session is marked unusable, and it cannot be closed until that callback exits. Native inference in flight is not forcibly interrupted.

`generate(text, on_pcm, on_codec_frame=None, cancel_event=None, on_event=None)` accepts keyword arguments after `on_pcm`. A session accepts only one generation/reference-decode operation at a time. Cancellation and decoder/callback failures propagate; no queued PCM is replayed on recovery. The next successful phrase resets all states. A phrase that exceeds its configured generation limit raises `TtsGenerationLimit`; already emitted audio is incomplete and must not be presented as a successful complete utterance.

The default is two codec frames per batch, four queued batches, and 128 generated frames per phrase. An optional smaller first batch followed by larger batches is supported without dropping the final partial batch. The caller should split long LLM text into phrases before exceeding the Talker's 256-position context. Do not modify process-global Torch/ExecuTorch thread pools while inference is active. The constructor configures them once before worker startup; create sessions before starting concurrent work. LLM inference in a separate service/process has its own pool.

The sampling sequence preserves the prior full16 and K8 implementations. Both reset seed 42 per phrase and consume 16 random draws per emitted frame. Full16 emits one semantic and 15 residual codes and makes 16 CP calls. Experimental K8 emits one semantic and seven residual codes, discards eight random draws, and makes eight CP calls. Only actually emitted embeddings are summed into the next Talker input. The optional native head backend preserves the original ordered FP32 accumulation and sampler; its library must provide `lami_cp_score_head`. Head matrices are packed and checked for finite values once. The owned packed head arrays occupy 132 MiB for full16 (12 MiB Talker plus 15 × 8 MiB CP), versus 68 MiB for K8. Per-stage timing histories are cleared under the session guard for each valid utterance, so they do not accumulate over a long-lived session.

Timing fields distinguish computation from delivery. `first_pcm_ready_ns` is when the decoder result is ready. `first_pcm_emitted_ns` and its alias `first_pcm_ns` are recorded after the PCM callback returns, so blocked callbacks do not count as completed delivery. `pcm_before_eos` uses completed delivery. These are software timestamps, not acoustic onset. Head, Talker, CP, waveform, callback, and queue-wait durations are separately reported; producer and decoder work overlap, so their totals must not be summed as wall time.

Validation:

- `test_streaming_pipeline.py`: 20 model-free tests for early output, frame/tail ordering, queue bounds, cancellation, exceptions, invalid audio, noncooperative callbacks, and ready-versus-delivered timestamps.
- `full16-preflight/report.json`: the four actual sentence-first LLM phrases plus the unchanged failing short-clause regression all reach EOS (58, 83, 59, 70, and 38 frames). All generated codes exactly match the original offline full16 Q4 implementation. Every phrase delivers PCM before EOS, with no sample loss and at most one PCM16 unit difference from full decoding. The recorded tested source is preserved in `full16-preflight/streaming_tts-tested.py`; the later metric-history reset changes bookkeeping only and has a lifecycle test. This full16 preflight did not repeat actual-model cancellation; the shared queue tests and earlier K8 cancellation check are separate evidence.
- `validation-native/report.json`: four earlier experimental K8 Japanese fixtures retain every code from the prior cached K8 run. Every fixture delivers PCM before codec EOS. Streaming versus full decoding differs by at most one PCM16 unit. Actual cancellation after the first PCM returns promptly and the next phrase recovers the exact original code sequence.
- `validation-native/streaming_tts-tested.py`: exact source matching the functional run's recorded SHA256. Subsequently added optional first/steady batch sizing and timing counters do not change sampling; the extra batching test and all protocol tests pass. Final performance runs use the current source and record their own hashes.

The functional run allowed other build work on the PC and is not a performance benchmark. LLM overlap, playback buffers, underruns, and sustained throughput are measured by the separate benchmark coordinator. No phone or speaker playback is performed by this module.

## Why full16 is the default

An actual LLM phrase, 「必要なものを忘れずに持参してください。」, did not reach EOS within 128 frames under K8/Q4. The unchanged previous offline K8 adapter reproduced the failure, isolating it from the new streaming and native-head code. Full16 Q4 reached EOS in 38 frames (3.04 seconds); exact full16 reached EOS in 39 frames (3.12 seconds). The input and 128-frame limit were unchanged. See `eos-probes/summary.json`.

K8 is therefore an explicit experimental option, not the general default. The earlier four successful K8 fixtures did not establish broader reliability. This implementation never silently extends the frame limit, drops the failed text, forces an EOS token, or replays the phrase through another model after partial audio has already been delivered. The actual full16 LLM-sentence preflight is recorded separately.
