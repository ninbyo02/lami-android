# Exact original Code Predictor loop (PC research)

This experimental replacement preserves the original LAMI weights and the original sampled output. It is not enabled by default. Realtime was not achieved in these measurements.

`fixed_books.py` replaces the internal Hugging Face CP generation loop with one two-position prefill and fourteen single-position calls. It preserves the original FP32 forward kernels, DynamicCache, original Hugging Face logits processors, top50/temperature0.9, GPU multinomial and all fifteen sampled output books. All sixteen codebook embeddings still feed the original Talker, which retains natural speech EOS and repetition penalty1.05. CP itself has no EOS and uses repetition penalty1.0.

The removed work is the general-purpose GPU stop predicate and Python branch per CP token, repeated generation bookkeeping, and unused hidden-state tuple retention. No heads, books, model layers or weights are replaced. The installed stack is Torch2.8.0 ROCm7.1, Transformers4.57.3 and qwen-tts0.1.1. This uses private Transformers APIs; unsupported generation arguments fail closed. The generator is intended for one original CP instance with an unchanged configuration and GPU device.

## Validation and results

Three real sampled Japanese utterances (160 unique codec frames,2560 tokens per candidate) retained identical all16 codebooks, final CPU and GPU RNG states, natural EOS and byte-identical incremental FP32 PCM. The first utterance was also repeated. Ten captured real frame fixtures independently check sampled feedback and RNG state; they are not substituted for whole-utterance validation.

Matched original→fixed15 full-stream RTF pairs were2.281→1.176 and1.705→1.165 for text1,1.936→1.660 for text2, and1.862→1.436 for text3. All remain above1.0. These are exploratory timings on a shared PC, not guaranteed gains: fixture median101.1→76.9ms in the first batch, but117.0→125.7ms in the second batch. Browser/CPU contention and uncontrolled clocks limit conclusions. See `evidence.json` for every measurement, including the counterexample. GPU events measure stream elapsed time including CPU submission gaps, not pure kernel execution time. No new LLM concurrency test was performed.

## Reproduce

Use the existing ROCm environment and a compatible PcTtsConfig JSON from the sibling pc_stream research tool. That existing constructor still requires its student checkpoint resource, but this experiment selects teacher mode and performs no student inference. From this directory run:

```sh
python benchmark.py --source-root ../../pc_stream --config /absolute/path/to/teacher-config.json --output /absolute/path/to/new-results --text 'こんにちは。ラミです。今日も一緒にお話ししましょう。' --text 'わあ、ありがとう。とってもうれしいです。' --text '少し待ってね。準備ができたら、すぐにお知らせするよ。'
```

The benchmark saves new fixtures and real streaming WAVs, compares codes/RNG/PCM, and writes a JSON report. Fixture captures happen only during an untimed warmup. Subsequent timed original/fixed full generations have identical hooks and decoder paths. Fixture input copies and RNG resets occur before each timer. The first fixed fixture includes one-time processor/mask setup; its cold outlier is retained explicitly. Models, runtimes, large tensors and audio are not bundled here. Absolute source paths in the evidence identify the original artifacts only; the tools take explicit input paths.

This directory contains new research code under the repository license; it imports Transformers/qwen-tts rather than redistributing their implementations. Original source references: qwen_tts/core/models/modeling_qwen3_tts.py CP forward1276–1318 and Talker integration1671–1687; transformers/generation/utils.py `_sample`2728–2848 and `_has_unfinished_sequences`2583–2599. No static-cache, compiler or graph benchmark was run as part of this experiment.
