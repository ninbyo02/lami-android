# Local LLM streaming adapter

`llm_stream.py` uses the already running Ollama service on loopback HTTP. It does
not launch, terminate, reconfigure, or download a model/server. `stream()` performs
real inference when iterated; `inspect()` is read-only metadata. Use a new client
after explicit cancellation/close. Normal completed requests can reuse a client.

The selected PC test model is `gemma3:4b`, Ollama 0.34.0, Q4_K_M, 4.3B,
manifest digest `a2af6cc3eb7fa8be8504abaf9b04e88f17a119ec3f04a3addf55f92841195f5a`.
It is locally installed (3,338,801,804 bytes). It has not been established as the
same GGUF selected on the phone; the app supports user-selected models.
`discovery.json` records read-only model and hardware evidence. The PC has an
AMD Radeon AI PRO R9700 (gfx1201, 32 GB) and a Raphael integrated GPU (2 GiB).
Actual offload and resident VRAM must be read with `inspect()` during the test.

`fixture.json` requests four short Japanese sentences, approximately 100–150
characters. Recommended measured configuration is seed 0, temperature 0,
num_predict 256, num_ctx 4096, num_thread 2, num_gpu -1, think false. A separate
CPU-contention scenario can explicitly use num_gpu 0. These are distinct PC
configurations, not phone-performance simulations. Do not insert sleeps between
real deltas to claim an LLM throughput result.

```python
from llm_stream import OllamaConfig, OllamaStream, PhraseChunker

client = OllamaStream(OllamaConfig(seed=0, num_predict=256))
chunker = PhraseChunker(min_chars=6, target_chars=24, max_chars=40)
for delta in client.stream(messages, cancel_event=cancel_event, on_event=record_event):
    for phrase in chunker.feed(delta):
        bounded_phrase_queue.put(phrase)  # caller owns cancellation-aware backpressure
for phrase in chunker.finish(client.summary['completed_ns']):
    bounded_phrase_queue.put(phrase)
```

`Delta(text, received_ns, index)` and `Phrase(text, start, end, received_ns, reason)`
use `time.monotonic_ns()` on the same PC. Receive timestamps describe when this
client read a record, not hidden server token-production times. An HTTP read can
contain multiple deltas with one receive timestamp. Record enqueue/blocked times
separately in the coordinator: downstream backpressure can postpone later reads.
A fast LLM may finish before first PCM; overlap must be measured, never assumed.
`summary` records first/last content timestamps, complete text, terminal timing
fields, unexpected thinking-character count, and completion/failure status.
The raw API `eval_count` is the token count; delta_count is not a token count.

The chunker preserves all raw Unicode text and offsets; it neither trims text nor
normalizes/rephrases it. Policy `sentence_first_v2` first prefers a complete
sentence of at least six characters. Comma/other clause and whitespace splits
require a boundary at or after the 24-character target; small comma fragments
stay buffered. Short sentences wait until six characters or terminal flush.
Uninterrupted text has an explicit hard 40-character split. This can split a Japanese word and
is recorded as `max_chars`. Final punctuation-free text is emitted exactly once.
The fixture asks for plain Japanese, so this is not a Markdown/cumulative-revision
parser. The Android app's existing `LiveConversationSpeechChunks` ordinarily
emits only the first one (optionally two) confirmed sentences before completion;
this separate PC adapter emits all phrases continuously.

A response must have an explicit Ollama terminal record. Invalid UTF-8, malformed
JSON, error records, content bounds, or missing terminal markers fail visibly.
Cancellation shuts down only this client's socket and interrupts a blocked HTTP
read, including close-delimited responses. No global unload is attempted, because
a shared service does not provide per-client ownership of resident models.
Use a short explicit `keep_alive` for automatic expiry when appropriate, and
record server load_duration separately when it causes a later reload.

Validation: `python3 test_llm_stream.py` passes 21 tests covering fragmented UTF-8,
all split positions of Japanese input, the actual pilot response as four complete
sentences, short-clause buffering, sentence priority, short terminal sentences,
append-only repeated text, multi-sentence early emission, bounded long
text, lossless tail flush, actual local HTTP framing, cancellation, client cleanup,
and protocol failures. These tests use a fake local HTTP server and do not prove
real LLM speed. Real inference is scheduled separately by the integration runner.

Actual functional smoke: `real-smoke-gemma3/report.json` records a real Gemma3 response "こんにちは。", two content deltas, done_reason stop, and zero thinking characters. Ollama reported 2,796,290,047 resident bytes, all in VRAM, context4096. This short cold-load smoke is not a speed benchmark. The tested adapter copy and hash are retained with the receipt; only its default model name changed afterward.

The first Qwen3-VL smoke honored the JSON request encoding but the installed backend still emitted thinking content despite think=false, then hit the20-token cap without spoken content. This failed nonthinking configuration is preserved in `real-smoke/failure.json`; it was not used as a successful streaming measurement. No global model configuration was changed.

Policy v2 replaces the pilot's short-clause rule. The saved failed pilot retains its original timing/results and is not rewritten. No text content or LLM prompt changed; benchmark manifests should record `PhraseChunker.POLICY_VERSION`.


## Opt-in natural phrase policy (2026-11-17)

NaturalPhraseChunker implements natural_sentence_v1. The existing current policy
and its min6/target24/max40 defaults remain unchanged. Both benchmark CLIs expose
--phrase-policy current|natural. For the tested PC prototype, opt in explicitly
with --phrase-policy natural --phrase-max-chars 48, and use a PC TTS JSON
configuration with max_frames set to 256:

    python scripts/voice/qwen3_tts_research/pc_bench/run_pc_concurrent.py \
      --tts-config /absolute/path/pc-tts-max256.json \
      --output-dir /absolute/path/new-results \
      --llm-num-gpu -1 --phrase-policy natural --phrase-max-chars 48

Natural mode waits for complete sentence endings, subject to min_chars, without
emitting merely because a comma crosses target_chars. At the hard character
bound it selects the latest available clause/whitespace boundary, including one
before target_chars, and uses a forced hard split only when none exists. It
attaches already buffered terminal punctuation and closing marks within the
bound. It does not rewrite punctuation or combine adjacent sentences.
target_chars remains an accepted compatibility setting; it is not an early
emission trigger in natural mode.

The 48-character example follows an actual failed 64-character experiment. A
53-character development sentence at seed1301 reached the configured256-frame
generation cap without natural EOS when sent as one phrase under max64. That
failed report remains at
/mnt/cache/lami-qwen-pc-prosody-20261117/comparison/report.json.
It is not a successful complete-audio sample. Increasing the text bound or
frame cap does not establish model stability.

The completed max48 comparison is preserved at
/mnt/cache/lami-qwen-pc-prosody-20261117/comparison-48/report.json.
A42-character sentence that previously split into a40-character phrase and
the tail 'す。' now stayed together and reached natural EOS. The53-character
case fell back to the same two phrases as current mode and produced identical
PCM; the short unchanged control also produced identical PCM. These are a
small PC development comparison, not a general quality/stability guarantee.
Subjective naturalness still requires listening.

Character bounds do not impose a wall-clock deadline while an LLM stalls.
Immediate sentence emission cannot anticipate a closing quote in a later
network delta; forced bounds cannot rule out a future tiny terminal tail.
Text and Unicode offsets remain exact. Longer phrase conditioning can add
input waiting time, which must be measured with actual or recorded delta
arrival times.

Reports record both the selected policy name and its version. Timestamp replay
preserves the source phrases, policy, and settings; changing CLI flags during
that replay does not resegment the source. Re-segment saved deltas explicitly
for an offline input-timing comparison, and keep that separate from actual
concurrent LLM/playback measurements.

Validation: 53 model-free tests passed across the LLM/chunker, benchmark/replay,
and public PC runner suites. The max64 unit cases prove text conservation and
bounds only; they do not imply that TTS completes reliably at that input size.
Sources, test logs, original-file backups, and the receipt are under
/mnt/cache/lami-qwen-pc-prosody-20261117/chunker.
