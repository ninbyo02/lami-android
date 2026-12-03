# Exact original LAMI Code Predictor graph (PC)

This opt-in ROCm/CUDA graph executes the original FP32 Code Predictor. It retains all15 original residual codebooks, the original GPU Torch sampler and all16-codebook feedback into the original LAMI Talker. It uses no distilled GRU prediction, quantized approximation, pitch shift or audio filtering.

The graph records the validated fixed15 loop once, then replays its original kernels for each acoustic frame. The two-position input is copied into owned storage; returned code IDs are cloned into independent storage. This removes repeated Python/kernel submission work without compiling or changing arithmetic.

## Capture details and contract

Transformers' eager mask constructs a GPU scalar from the host during each forward, which ROCm rejects inside capture. fixed_books_graphsafe.py precomputes numerically equivalent4D FP32 masks: one2x2 causal prefill mask and14 all-zero decode masks. The initial failing experiment and log are retained in evidence.json. DynamicCache construction/KV concatenation are captured as part of the fixed-shape15-step chain; replay does not reuse the previous frame's logical cache.

The supported contract is batch1, two FP32 GPU input embeddings, exactly15 samples, temperature0.9/top50/top-p1, CP repetition penalty1.0, and no CP EOS. Speech EOS remains in the unchanged Talker. Input shape/stride, device, caller GPU stream and generation arguments are pinned after capture. Capture setup saves and restores CPU/GPU RNG states; graph replay consumes exactly the original RNG progression in the tested cases.

Use one immutable model and one serial session. Concurrent calls and a different CUDA stream are rejected. The normal TTS worker's default stream was validated across threads. close() synchronizes and releases owned graph/buffers, is idempotent and clears model references. A capture failure poisons the generator; discard that process rather than retrying or silently changing voices. The parent adapter adds session-level failure handling.

## Actual validation

Three specified texts, two repetitions of original and graph paths per text, retained identical complete16-book code arrays, CPU/GPU RNG state and byte-identical incremental FP32 PCM. Every run reached natural EOS and emitted PCM before EOS. Saved PCM16 WAVs were complete, finite and unclipped.

| Text / seed | Audio / frames | Original warm RTF | Graph warm RTF | Graph first PCM |
|---|---:|---:|---:|---:|
| こんにちは。 /42 |1.84s /23|1.226–1.249|0.904–0.905|159–160ms|
| 42-character clothing/towel sentence /1300 |6.32s /79|1.172–1.298|0.783–0.808|154–170ms|
| 53-character tea/conversation sentence /1301 |7.76s /97|1.191–1.268|0.779–0.787|167–168ms|

RTF below1 means warm generation outpaces the generated audio. These are solo PC measurements; model loading, graph setup and LLM/playback backpressure are separate. Graph preparation was773ms in this target run (372ms in the earlier exploratory gate), and is not included in these warm generation times. The previous K2 student failed to reach EOS on the53-character sentence at the same256-frame cap; original and graph both completed. This single contrast identifies a useful model-behavior difference, not a universal diagnosis of robotic sound.

Additional validation covered A/B/A changing-input fixtures, retained output ownership after later replays, explicit different-stream rejection, cancellation after first PCM (11.21ms additional response), exact recovery, TTS worker-thread compatibility and repeated close. Parameterized earlier fixture tests separately verified original versus masked-eager versus graph outputs and RNG state.

The target run used the66-line adapter version whose exact SHA is recorded in targets.source_sha256. The root integration subsequently strengthened capture-failure cleanup/provenance and tests that final adapter separately. This directory's child-source inventory excludes the root-owned adapter to avoid claiming that a later version ran in the earlier lifecycle test.

## API and reproduction

The opt-in adapter is PcOriginalGraphTts in pc_original_graph.py. It requires a teacher-mode PcTtsConfig. The existing core constructor still requires its pinned student resource, but this backend performs zero student predictions. Model/voice defaults are unchanged.

The parameterized research benchmark accepts explicit source/config/output paths:

    python benchmark.py \
      --source-root ../../../pc_stream \
      --config /absolute/path/to/teacher-config.json \
      --output /absolute/path/to/new-results \
      --text 'こんにちは。ラミです。今日も一緒にお話ししましょう。'

Use the existing ROCm Python environment. Each text in this command uses the config's seed. The frozen validation_executed.py retains the actual paths and per-text seeds for the detailed target run; it is evidence of that run, not a portable CLI. evidence.json retains all successful measurements and the first failed capture rather than selecting only fast runs.

Primary artifacts: /mnt/cache/lami-qwen-pc-natural-20261117/exact_accel/targets. Subjective voice preference, new user-specific auditions, final public CLI checks and concurrent LLM measurements are reported by the root task separately.


## One high-priority stream trial

priority_stream.py is a byte-identical promotion of the tested isolated wrapper. Import PriorityOriginalGraphTts(config) to use it; normal module import changes no factory. The whole Talker+CP producer uses one requested/observed priority-1 stream after waiting for model initialization. A dedicated lock and closed/poison checks precede stream operations. Healthy close synchronizes before releasing resources; failed capture avoids new stream operations. The parent CLI exposes this as an explicit optional route, with its own final smoke test.

A dev000/seed1100 gate retained exactly the prior original-model codes and whole PCM16 WAV bytes. Two actual LLM/TTS rounds then retained the same LLM text, all phrase code arrays and complete FP32 PCM hashes as the normal-stream baseline. Both streams had zero detected software and recovered Pulse gaps:

| Round | Audio | Normal first PCM / playback | Priority first PCM / playback |
|---|---:|---:|---:|
|1|21.92s|473ms /1337ms|328ms /716ms|
|2|22.40s|465ms /1323ms|312ms /705ms|

These are software/Pulse test timings, not acoustic speaker onset. This was one isolated two-round experiment, not a guarantee of stable percentage improvement across devices or GPU loads. RNG hashes were recorded for the priority gate but not independently compared; the direct proof is exact codec/WAV output and matched concurrent FP32 PCM. Full results and source provenance are in priority-evidence.json. The actual experiment command, parity gate and logs remain under /mnt/cache/lami-qwen-pc-natural-20261117/exact_accel/priority_stream, and actual concurrent data under /mnt/cache/lami-qwen-pc-natural-20261117/priority-trial.
