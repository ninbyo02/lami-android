# Experimental Qwen3-TTS fast host synthesis

> 2026-11-16 の逐次生成検証で、K8 は「必要なものを忘れずに持参してください。」を128フレーム以内に終了できないことが確認されました。同じ文は Q4 full16 で38フレーム、exact full16で39フレームで終了します。K8は実験用として残し、逐次出力の標準経路はfull16に変更しました。追加の検証と実行方法は [逐次TTSパッケージ](../qwen3_tts_streaming/README.md) を参照してください。従来の4文での成功を、任意のLLM出力への対応保証とは扱いません。

These helpers run the original Talker with an optional native Q4_K Code Predictor
and an experimental eight-codebook feedback loop. They are PC tools for comparison;
they do not change the app's default exact arithmetic or install anything on a phone.

Four fixed Japanese phrases reached EOS with Q4_K full16 and Q4_K K8. Local Whisper
recognized all 60 normalized prompt characters on both routes. This is a small
intelligibility screen, not a listening, timbre, speaker-identity, or Android test.
The generated codes, speaking durations and waveform amplitudes change. K8 is
currently a PC prototype; no K8 Android decoder export/bundle integration is included.

## Requirements

Use the existing local Qwen3-TTS/ExecuTorch Python environment and a host library
built from the adjacent `qwen3_tts_bf16_runner` project with GGML support. The
library must expose `lami_cp_open_cached` when cache options are used. Its linked
C++/ExecuTorch symbols must remain hidden as described in the native runner README.

All model/data inputs remain external. The scripts accept `--bundle`,
`--checkpoint`, `--predictor` and `--library`; the PC defaults match the
existing local validation assets. They perform no downloads or package installs.
ASR helpers accept `--asr-model` and `--asr-deps` for other local environments.

Run the commands from the repository root containing `scripts/voice/qwen3_tts_fast`.
The isolated staging checkout is `/mnt/cache/lami-cp-dot-20261116/source`.

## Recommended experimental PC demo: Q4_K with K8 feedback

Use a fresh output directory:

```bash
OPENBLAS_NUM_THREADS=1 /home/sato/.local/share/lami-executorch-1.4/bin/python \
  scripts/voice/qwen3_tts_fast/prefix_feedback.py \
  --library /mnt/cache/lami-cp-dot-20261116/host/liblami_cp_host.so \
  --mode q4_k \
  --quant-cache-dir /mnt/cache/lami-cp-dot-20261116/q4-weight-cache \
  --quant-cache-mode read-only \
  --output-dir /mnt/cache/lami-cp-dot-20261116/quality/demo-q4-k8 \
  > /mnt/cache/lami-cp-dot-20261116/quality/demo-q4-k8.log 2>&1
```

The default fixtures generate `audio/case-0.wav` through `case-3.wav`, saved
codec arrays and `report.json`. Each waveform is mono 24 kHz PCM16. Missing EOS
within 128 frames causes a nonzero exit and withholds that waveform.

K8 samples the semantic code and seven residual codes, runs CP eight times per
frame, and feeds only those eight generated embeddings into the next Talker step.
It consumes eight unused RNG draws without computing the omitted heads, preserving
the original semantic RNG stream. Runtime assertions check the call/draw counts.
The full original decoder weights are loaded before accepting eight input codebooks;
omitted codebooks contribute nothing. They are never padded with token zero.

## Full16 Q4_K comparison

```bash
OPENBLAS_NUM_THREADS=1 /home/sato/.local/share/lami-executorch-1.4/bin/python \
  scripts/voice/qwen3_tts_fast/run_feedback.py \
  --library /mnt/cache/lami-cp-dot-20261116/host/liblami_cp_host.so \
  --mode q4_k \
  --quant-cache-dir /mnt/cache/lami-cp-dot-20261116/q4-weight-cache \
  --quant-cache-mode read-only \
  --output-dir /mnt/cache/lami-cp-dot-20261116/quality/demo-q4-full16 \
  > /mnt/cache/lami-cp-dot-20261116/quality/demo-q4-full16.log 2>&1
```

For the original arithmetic, use `run_feedback.py --mode exact` and omit both
cache options. Omitting `--quant-cache-dir` always uses the original uncached
C API. Experimental arithmetic is selected explicitly by `--mode`.

## Verify cache use

The populated cache is external at
`/mnt/cache/lami-cp-dot-20261116/q4-weight-cache`. See the native runner README
for creation and format validation. `--quant-cache-mode read-write` explicitly
allows population; read-only is the adapter default when a cache directory is given.

Read-only cache misses or invalid entries repack in memory without writing files.
Therefore, providing a directory alone does not prove startup conversion was avoided.
On handle close, the cached API emits one stderr JSON event:

```bash
rg '"event":"quant_cache_summary"' /mnt/cache/lami-cp-dot-20261116/quality/demo-q4-k8.log
```

The final cached K8 validation recorded `cache_hits: 35`,
`cache_misses: 0`, `cache_invalid: 0`, `quantization_calls: 0` and
`weight_packing_ms: 0`. Every saved code and WAV file was byte-identical to the
uncached K8 run, so ASR was not repeated. K8 preparation was 7.38152 ms with a warm
OS file cache; this is not cold-disk latency. Hashing, reads and preparation still
cost time. Record your actual event; do not infer hits from a faster wall time.

## Compare outputs

`assess_feedback.py` compares two runs with the same emitted codebook count.
For a cached-versus-uncached K8 check, no new ASR is needed if every code and PCM
sample is identical:

```bash
OPENBLAS_NUM_THREADS=1 /home/sato/.local/share/lami-executorch-1.4/bin/python \
  scripts/voice/qwen3_tts_fast/assess_feedback.py \
  --baseline /mnt/cache/lami-cp-dot-20261116/quality/q4-k-prefix8 \
  --candidate /mnt/cache/lami-cp-dot-20261116/quality/q4-k-prefix8-cached \
  --output /mnt/cache/lami-cp-dot-20261116/quality/cache-identity-check.json \
  --skip-asr
```

Check `all_eos`, `all_wav_present`, `all_codes_identical` and
`all_pcm_identical`. Use `assess_prefix_feedback.py` for full16-versus-K8
comparisons. Without `--skip-asr`, these helpers use local Whisper-small CPU INT8,
two threads, Japanese, beam 5, temperature 0, no VAD or previous-text conditioning.
CER preserves kanji/kana spelling differences; the baseline can itself contain errors.

`prefix_codec.py` and `assess_prefix_codec.py` are separate codec-only ablation
tools. They decode saved full16 codes with K16/K8/K4 and do not skip CP work or
exercise truncated feedback. Their results cannot substitute for closed-loop tests.

## Measurement limits

Full-case wall times include Python frontend/head sampling, Talker, CP and waveform
decoding. They exclude initial program loads but have no inference warmup, so first
use may include quantization, cache reads and page/cache initialization. Different
generated frame counts prevent a matched speed comparison. K8 uses eager FP32
decoding; its full16 reference differed from the original PTE by at most one PCM16
unit. Repeated fixed-work native benchmarks are separate.

The current runtime keeps the original BF16 projection weights (about 157 MB) plus
the Q4 packed weights (about 44 MB). Packed weight size is not total process RAM
reduction. No phone latency, first-audio latency, system-TTS parity, or human
listening acceptance is established by this helper package.

`full_feedback_reference.py` is the reviewed original validator copied unchanged.
Its SHA256 is `277d6306a00e3ac2f9982e8743a6d7db7465c488025a27fcc8441a1fe929717f`.
`prefix_validator.py` is a separate, auditable derivative. Existing model,
prepared bundle, production validator and app defaults remain unchanged.

Measured fixed-input CP full16 ABBA timing was 51.97005 to 22.31020 ms/frame
(2.32943x, 57.071% lower). The cached K8 four-phrase run took 27.906 s versus
38.898 s for exact full16, but those were separate single runs with different
frame counts and decoder backends. See [FAST_RESULTS_ja.md](../../../FAST_RESULTS_ja.md) for the full results,
waveform changes, reproducibility and measurement limits.
