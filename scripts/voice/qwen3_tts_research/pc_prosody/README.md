# LAMI: natural phrasing on PC (2026-11-17)

The user prioritized more natural intonation and speaking style. This opt-in experiment keeps the current K2 GRU voice, original LAMI Talker/decoder, speaker conditioning, and sampling settings. It changes phrase boundaries; a separate greeting pair changes punctuation explicitly for audition. Subjective improvement remains pending user listening.

## Implemented behavior

`NaturalPhraseChunker` waits for a complete sentence. At its character bound it chooses the latest available clause punctuation or whitespace, including a useful comma earlier than the old target threshold. An explicit hard split remains the bounded fallback. Both PC benchmark CLIs accept `--phrase-policy natural`; existing defaults remain unchanged.

The measured prototype uses **max48 characters and max_frames256**. A 53-character test at seed1301 with max64 failed to reach EOS before256 frames. That failure is retained under `/mnt/cache/lami-qwen-pc-prosody-20261117/comparison`; increasing the cap or presenting incomplete audio was not used as a workaround. At max48 the same sentence falls back to two phrases and exactly reproduces the existing PCM. A short unchanged control also reproduces PCM and WAV bytes exactly.

Character bounds do not bound wall-clock delay during an LLM stall. A longer sentence can increase waiting before the first phrase. Text, Unicode offsets and complete output are preserved; there is no automatic punctuation rewrite, pitch shift, gain normalization or crossfade. Closing punctuation that arrives after a sentence has already been emitted cannot be attached retroactively.

The installed Qwen0.6B CustomVoice API ignores instruction prompts. Fixing phrase boundaries therefore does not establish a general improvement to the model's intonation on already-complete short utterances.

## Actual results

The42-character regression previously produced a40-character phrase ending in「便利で」and a separate「す。」. Natural/max48 produced one complete phrase:

| Path | Phrases | Audio | Sum of TTS generation times | Generation/audio ratio |
|---|---:|---:|---:|---:|
| Current splitting |2|8.72s|4.95s|0.568|
| Natural/max48 |1|7.04s|3.39s|0.481|

The sum excludes full-reference decoding and artifact writes. These saved clips concatenate complete phrase PCM; they are not microphone recordings or measurements of scheduling gaps. All published samples reached natural EOS, emitted PCM before EOS, retained16 codebooks, and were finite/unclipped. Full versus incremental decoding of identical codes differed by at most1 PCM16 unit.

The separate「こんにちは。」/「こんにちは！」pair tests a punctuation preference found in earlier user reviews under another runtime. It does not assume the preference generalizes to this GRU voice or to other sentences.

Seven previously captured actual LLM delta streams were re-segmented with exact text conservation; first-phrase readiness was unchanged in those recordings. This read-only analysis does not demonstrate that waiting is unchanged for all inputs.

A new actual Gemma3:4b + TTS GPU run with natural/max48 produced **23.76s**, with **zero software underruns and zero recovered Pulse underruns**. First PCM arrived299ms after the request; software playback began501ms after the request. Playback overlapped the LLM request by219ms. All phrases reached EOS and emitted PCM early. The report's0.929 source-generation RTF includes waiting/backpressure and is not standalone TTS throughput. This is one PC run using a process-owned silent Pulse sink, not phone performance or acoustic speaker onset.

53 model-free chunker/benchmark integration tests passed. The new sampler/model settings were not changed. Natural mode is opt-in and no Android voice/default was modified.

## Listen and reproduce

[Voice Lab: two comparison pairs](http://192.168.52.99:8088/#lami-qwen-prosody-pc-20261117)

Reproduction and evidence on the PC:

- Source: `/home/sato/project/lami-android/scripts/voice/qwen3_tts_research/pc_prosody/run_prosody_comparison.py`
- Importer: `../voice_lab/import_prosody_comparison.py`
- Complete sample report: `/mnt/cache/lami-qwen-pc-prosody-20261117/comparison-48/report.json`
- Actual concurrent run: `/mnt/cache/lami-qwen-pc-prosody-20261117/concurrent-natural48`
- Exact command: `/mnt/cache/lami-qwen-pc-prosody-20261117/concurrent-command.json`
- Splitter tests and source inventory: `/mnt/cache/lami-qwen-pc-prosody-20261117/chunker/receipt.json`
- Preserved Voice Lab backup/manifest/import receipts: `/mnt/cache/lami-qwen-pc-prosody-20261117/voice_lab`

The synthesis runner requires a new output directory. The importer verifies completed generation, text, WAV/code hashes, code/sample shapes, and the unchanged control before publishing. Importing the same report again is a no-op. Voice Lab retains lazy playback and existing review notes.
