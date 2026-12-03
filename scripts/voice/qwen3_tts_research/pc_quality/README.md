# LAMI PC original-prefix voice comparison

The user described the current GRU voice as 「可愛さの片鱗は感じます」. This experiment offers matched listening candidates; improved cuteness and original-voice equivalence have not been established for the hybrids.

PrefixStreamingTts is an opt-in subclass of the unchanged pc_stream engine. It retains the original LAMI Talker, original waveform decoder, selected keep=2 GRU weights, FP32 arithmetic, conditioning, temperature0.9/top50 sampling, and all16-codebook Talker feedback. It varies how many of the16 books the original model predicts.

The GRU always initializes at its trained keep=2 boundary, using the first original CP hidden state and original book1 embedding. K4/K8 advance through the additional original sampled prefix without drawing replacement samples; only later books use GRU samples. Every frame retains exactly15 residual sampling draws. K16 bypasses the GRU.

## Measured warm PC result

Three development sentences (dev000–002, seeds1100–1102), two complete runs per variant, original AMD R9700 PC, CPU incremental waveform decoder:

| Variant | Original books | Generation RTF range | First PCM callback |
|---|---:|---:|---:|
| Original LAMI |16|1.338–1.440|190–198ms|
| Current GRU|2|0.462–0.559|110–113ms|
| Candidate A|4|0.668–0.874|125–191ms|
| Candidate B, voice reference only|8|1.161–1.220|190–196ms|

RTF below1 means generation outpaces the resulting audio duration. Model loading and per-variant warmup are separate. These are solo TTS measurements; concurrent LLM playback and phone performance were not measured for the new variants. K4 retains less throughput margin than K2. K8 did not meet realtime speed in this measurement.

All24 runs reached natural EOS, emitted PCM before EOS, retained all16 books, and produced complete finite unclipped PCM. Incremental output versus full decoding of the same codes differed by at most1 PCM16 unit. Both repetitions returned identical code arrays. K2 and K16 exactly reproduced their respective prior current-GRU/original-model code arrays on all3 sentences. Every variant's first-frame retained prefix matched the original. The held-out test set and original quality goldens were not used.

## Reproduce and listen

Report and12 WAVs: /mnt/cache/lami-qwen-pc-quality-20261117/prefix-comparison. evidence.json retains the report and source hashes.

    /home/sato/.local/share/qwen3-tts-rocm/bin/python \
      scripts/voice/qwen3_tts_research/pc_quality/run_prefix_comparison.py \
      --config /mnt/cache/lami-qwen-pc-realtime-20261116/student-config.json \
      --corpus /mnt/cache/lami-qwen-next-20261116/student/corpus.json \
      --reference-report /mnt/cache/lami-qwen-next-20261116/student/closedloop-tailgru2-corpus-dev/report.json \
      --output /absolute/new/comparison-directory

Use a new output directory. The runner saves partial failure reports and marks success only after all repeats/parity checks complete. Texts and seeds match across variants; durations can differ because actual sampled16-book feedback affects subsequent Talker generation.

Voice Lab: http://192.168.52.99:8088/#lami-qwen-prefix-pc-20261117

The prior comparison and user review notes remain available. These candidates do not change the normal voice selection.
