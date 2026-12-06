# Incremental Qwen full16 / experimental K8 waveform decoder

`IncrementalDecoder` accepts only newly generated codec frames and returns only
those frames' PCM. It reuses the original CPU FP32 Qwen 12-Hz decoder modules;
there is no re-training, token-zero padding, crossfade, filler audio, gain change,
or repeated decoding of the growing utterance prefix.

```python
# Configure Torch thread counts once, before starting any worker threads.
# Load all original decoder weights, then select the RVQ prefix.
eager_decoder.config.num_quantizers = 16
stream = IncrementalDecoder(eager_decoder.eval(), codebooks=16)
stream.reset()
chunk = stream.append(new_codes)  # integer [1..8 frames, 16 codebooks]
last = stream.finish()            # empty: original causal decoder crops its tail
```

Each frame produces exactly 1,920 mono float32 samples at 24 kHz. The initial
batch can be one or two frames; throughput can use up to eight new frames per
call. This is an interface property, not a first-speech latency guarantee. The
first samples may be the model's normal leading silence.

Causal convolution histories and transposed-convolution overlap sums are kept
between calls. The original upstream Transformer, rotary embedding, mask and
`DynamicCache` handle its configured 72-frame attention window. Each layer keeps
at most 71 previous K/V frames. There is no 128-frame capacity limit, and a
129-frame numerical fixture crosses both the attention-window and old capacity
boundaries. The measured maximum state payload is 5,218,944 bytes; model weights,
lookup tables and temporary operation storage are additional.

`append` and `decode_full` enter `torch.inference_mode()` on the calling thread.
The class does not change global Torch thread counts. Public methods serialize
state access. Returned NumPy PCM owns its memory. An internal forward exception
poisons the decoder until reset, so partial state cannot silently resume.
`reset` discards a cancelled/previous utterance; `finish` is idempotent and
prevents further append calls until reset. `decode_full` is a reference-only
method and is never invoked by the streaming append path.

## Current full16 integration evidence

The streaming core now selects 16 codebooks by default. K8 remains an explicit
experimental option: it failed to reach EOS within 128 frames on the unchanged
phrase `必要なものを忘れずに持参してください。`, while Q4 full16 reached EOS
in 38 frames. This is a generation/feedback limitation, not a waveform-cache
failure. Changing codebook count requires the caller to select the same count
in both `decoder.config.num_quantizers` and `IncrementalDecoder(..., codebooks=...)`.

`../core/full16-preflight/report.json` checks five full16 Q4 cases: the four
actual LLM-produced sentences plus the unchanged short-phrase regression. The
reference is the original offline Q4 full16 path. The core source and decoder
SHA256 values in that report match the reviewed files.

- Every generated code array exactly matches the original full16 reference.
- All five cases reach EOS and emit PCM before EOS.
- Every streamed/full-reference PCM16 sample differs by at most one unit.
- Maximum float error: `3.0547380e-6`; maximum RMS error: `1.1005037e-7`.
- Maximum absolute sample error within 16 samples of a chunk boundary:
  `3.2782555e-7`. This metric differs from the jump-difference metric below.
- Cases contain 38, 58, 59, 70 and 83 frames; the 83-frame case crosses the
  72-frame attention window, and all layers retain at most 71 K/V frames.
- Startup batches contain two frames, subsequent batches at most eight, with
  exact final sample counts and finite, in-range output.

The final full16 factory is explicit in `validate_full16_preflight.py`. Core
configuration, codec shape checks, call-count checks and decoder selection all
use 16 consistently. Shared queue limits, cooperative cancellation, worker
joining and poison-on-unjoined-worker handling remain in the same mechanism.
The five-case full16 report does not repeat cancellation tests; earlier actual
K8 cancellation/reset evidence and parameterized queue unit tests are separate.
These are functional integration results, not an acoustic playback or concurrent
LLM/TTS latency benchmark.

## Earlier K8 waveform validation

Run `validate_decoder.py` with the existing ExecuTorch Python environment. The
recorded test used four saved real Q4-K8 utterances and a 129-frame repetition of
real codes, each with batch patterns 1, 2, 8 and startup-2-then-8 (20 cases).
All samples were finite, within range, and the expected length. Reset after
partial cancellation, invalid-input state preservation, finish behavior and
injected-forward-failure recovery also passed.

The original provisional maximum float error gate was `1e-5`. Seven cases
exceeded it; the original failure is retained in
`validation-complete/report.json`. No bit-exact floating-point claim is made.

`assess_decoder_validation.py` separately evaluates the playback-relevant
PCM16 fidelity criterion without changing or hiding that report:

| Metric, maximum over 20 cases | Observed |
|---|---:|
| PCM16 difference | 1 quantization unit |
| Float absolute error | 3.9562583e-5 |
| Float RMS error | 9.2009168e-7 |
| Difference in sample jump at chunk joins | 6.5937638e-7 |

Every case passes PCM16 difference <= 1, RMS <= 1e-6 and join-jump difference
<= 2e-5. The assessment is `validation-complete/pcm16-fidelity.json`, which
records the source report's hash and original failed status. This supports
small floating-point batch-size variation, not identical float samples or a
human listening assessment. The decoder-only times are diagnostic and may
include concurrent setup work; they are not the concurrent LLM/TTS benchmark.

## Implementation references

The installed upstream source is
`/home/sato/project/Qwen3-TTS/qwen_tts/core/tokenizer_12hz/modeling_qwen3_tts_tokenizer_v2.py`.
The existing reviewed stateful convolution/overlap contract was also inspected
at `/home/sato/Documents/Codex/2026-10-28/task-2/delivery/qwen-native-chunk2-PC-20261101/functional.py`.
Unlike that archived 16-codebook, 128-position graph, this module supports both
full16 and the actual K8 RVQ prefix with the upstream bounded sliding cache. It does not import archived
files or depend on their paths at runtime.
