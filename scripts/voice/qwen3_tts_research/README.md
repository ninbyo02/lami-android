# Qwen3-TTS Code Predictor research

This directory contains reproducible experimental implementations and measured evidence for Nubia Z70S Ultra. It is not a production voice replacement. See [development results](RESULTS_ja.md).

- `gpu_cp/`: matched CPU/GPU predictor replay, custom OpenCL and resident LiteRT experiments.
- `npu_cp/`: resident QNN experiment, numerical drift and runtime-version findings.
- `teacher_corpus/`: efficient teacher-forced trace extraction with numerical validation.
- `student/`: hybrid MLP/GRU training, export and closed-loop development evaluation.
- `student_device/`: Android component measurements with source/export parity.
- `voice_eval/`: portable CPU waveform assessment; development cohorts and natural-seed control stay separate.
- `android_tail/`: debug-only application integration controls and explicit foreground test/staging helpers.

Selected research candidate: expanded GRU256 preserving two original codebooks; Android application speed, gap-free phone playback and perceived LAMI voice quality are not yet validated. The phone disconnected before installing the new app or staging this final model. Existing default voice remains unchanged.

Weights, audio, private corpus and traces stay outside the repository. Input locations, model hashes and toolchain requirements are documented in each package. Artifact provenance is included without claiming that compile-only checks are device execution.

## PC streaming continuation

The selected GRU is now integrated into a genuine PC incremental PCM session. Warm immediate-consumer RTF is approximately0.43–0.55. Five actual Ollama/Pulse student runs completed with zero recovered starvation, including one91.92s run. These are PC measurements, not phone performance or subjective voice approval.

See [PC results](pc_bench/RESULTS_ja.md), [streaming API/CLI](pc_stream/README.md), [concurrency measurement](pc_bench/README.md), and [Voice Lab imports](voice_lab/README.md). Original/student voice comparisons and an actual LLM response are available in the existing local Voice Lab.


## PC original-prefix voice comparison (2026-11-17)

[pc_quality/README.md](pc_quality/README.md) adds an opt-in matched listening comparison after the current GRU voice feedback. Original / current K2 / K4 / K8 use the same three development sentences and seeds. All 24 complete runs passed EOS, code-repeat, and incremental/full-decode checks. K4 measured warm solo-PC RTF 0.668–0.874; K8 was slower than playback (1.161–1.220). Subjective voice quality is pending user listening; concurrent LLM and phone performance of these variants remain unmeasured. The existing PC engine/default is unchanged.

[Voice Lab comparison](http://192.168.52.99:8088/#lami-qwen-prefix-pc-20261117) contains all 12 WAVs with lazy playback. Browser playback and nonzero decoded signals passed for all 12. Source and evidence are under pc_quality; importer lives at voice_lab/import_prefix_comparison.py.


## Natural phrasing on PC (2026-11-17)

[pc_prosody/README.md](pc_prosody/README.md) documents opt-in sentence-boundary handling, an explicitly separate greeting-punctuation audition, and unchanged-model controls. The tested natural/max48 configuration passed a23.76-second actual LLM/TTS run with zero detected software/Pulse gaps. The rejected max64 no-EOS case is retained. Subjective naturalness remains pending listening. [Voice Lab](http://192.168.52.99:8088/#lami-qwen-prosody-pc-20261117) has two matched comparison pairs; existing playback/reviews/defaults are preserved.


## Original LAMI voice with PC realtime streaming (2026-11-17)

[Original-voice integration and results](pc_quality/exact_cp/graph_experiment/INTEGRATION.md) documents the opt-in original-graph backend. Both user-identified sentences match original codec arrays and complete WAV bytes. Two actual GPU LLM/TTS runs with a priority stream began buffered playback in 0.705–0.716 s with zero detected software/Pulse gaps. This is measured PC behavior; phone performance remains unmeasured. [Listen in Voice Lab](http://192.168.52.99:8088/#lami-qwen-original-graph-pc-20261117).


## Accepted original voice: faster startup and long conversations

[PC latency profile and measured limits](pc_latency/README.md) reduces ordinary warm playback startup to about0.5s while keeping the original model and codec decisions. A seven-turn301.92s conversation passed with zero software/Pulse gaps using extra startup reserve for long-answer budgets and600s request-local LLM retention. Longer-budget replies start more slowly (about1.2–1.5s in this trial), including a short actual reply with a large budget. [Listen to the saved comparison](http://192.168.52.99:8088/#lami-qwen-latency-pc-20261117).
