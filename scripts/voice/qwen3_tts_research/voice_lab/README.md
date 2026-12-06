# Voice Lab paired listening import

This utility adds a complete, previously generated development comparison to the
existing LAMI Chronicle Voice Review application. It does not generate speech,
change the normal voice, restart the server, or write listening decisions.

The existing application serves `voice-review/index.html`, discovers audio under
`samples/`, serves it through `/audio/` with HTTP Range support, and stores user
feedback in `voice_reviews.json`. The importer creates a new sample category and
prepends one clearly labeled comparison section. Existing page content and
reviews remain intact.

## Import

```sh
python import_cp_comparison.py \
  --lab-root /path/to/lami-chronicle-voice-lab \
  --report /path/to/closedloop-tailgru2-corpus-dev/report.json \
  --expected-checkpoint-sha256 0f7b8c194886b0b3c659cbd2863459b2b7e3f00ef10f06869f12348a24063812 \
  --expected-cases 8 \
  --bundle-id lami-qwen-gru-pc-20261116 \
  --output /path/to/new-import-receipt
```

The selected experiment is the expanded GRU256 Code Predictor. The input schema
is `cases[]`, with `id`, `text`, `split=dev`, and `teacher`/`student` metadata
containing `wav`, `samples`, and `eos_reached=true`. The top-level checkpoint hash
must match the explicit expected value. All waveforms must be complete, nonempty
mono PCM16 at 24 kHz.

The script validates the complete set before publication. It copies full files
without trimming, volume changes, resampling or concatenation. Every source and
imported WAV is pinned by SHA256. Partial collections, incomplete outputs,
unexpected checkpoints, and reserved test inputs are rejected.

The output directory retains the original HTML, inserted section, manifest and
receipt. An identical rerun verifies the existing manifest, HTML section and
audio hashes, then exits without changing files. A conflicting existing category
is rejected. Use a new bundle identifier for a new comparison; do not overwrite
recorded listening evidence.

The imported category is available at:

- `/#lami-qwen-gru-pc-20261116`: paired original/candidate listening.
- `/?character=lami-qwen-gru-pc-20261116#summary`: existing evaluation and notes.

The running Voice Lab automatically sees added files and changed HTML. Reload
the page; no server restart is needed.

## Scope

These are saved PC synthesis outputs for the user to judge voice quality.
Playback of saved files does not measure first-audio latency, streaming gaps, or
live LLM/TTS performance. Streaming experiment outputs must retain their own
timing and synthesis provenance and be presented as a distinct comparison.

## Completed streaming comparison

`import_stream_comparison.py` imports original/candidate warm runs 2 and 3 from
`stream-profile-report.json` as the separate `lami-qwen-stream-pc-20261116`
category. It requires NumPy, the selected checkpoint SHA, and the original
closed-loop development report. Arguments are `--lab-root`, `--profile`,
`--closedloop-report`, `--expected-checkpoint-sha256`, and `--output`.

Before publishing, it checks observed EOS, finished decoder state, complete
PCM chunk accounting, all 16 acoustic codebooks, and exact code equality to
previous development outputs. Each waveform is compared against its own
full-decode reference, with at most one PCM16 unit difference. The original
and candidate recordings remain separate voices; a full-decode reference is
not mislabeled as the original voice. Recorded callback timing stays in the
manifest; it is not inferred from playback of saved WAVs. The source profile
is preserved in the import output directory. Replaying the same import is
idempotent and preserves prior comparisons and reviews.

## Actual LLM continuous speech

`import_llm_recording.py` adds one complete candidate recording from an actual
LLM/TTS run as `lami-qwen-llm-pc-20261116`. It takes `--run-dir`, `--lab-root`,
`--expected-checkpoint-sha256`, and `--output`; NumPy is required. It verifies
all four LLM phrases and received deltas, normal EOS and decoder completion,
float PCM finiteness, no clipping, complete sample counts, and exact float-to-
PCM16 rounding. The report PCM16 hash covers the WAV payload; the importer
separately records the entire WAV file hash for HTTP/file verification.

This category is candidate-only and uses different text from the paired
comparisons. It contains the synthesized PCM, not a microphone or server
loopback recording. Saved playback does not reproduce request latency or
generation scheduling. The source report and event-verification snapshot stay
with the external import receipt. The shared publication helper accepts an
explicit `audio_variants` list; existing paired imports keep their prior default.

## Browser playback repair (2026-11-17)

Chrome reproduced a media-player resource limit: the default page created
1,431 audio elements and eagerly loaded 983 sample-card sources. The newly
added clips remained at time zero with a media-player creation error.

Install the playback controller before importing into an older Voice Lab:

```sh
python install_lazy_audio.py --lab-root /path/to/lami-chronicle-voice-lab --backup /path/to/new-index.backup.html
```

The installer backs up the original page, converts static and dynamic audio to
`data-src`, and adds accessible play buttons linked through `aria-controls`.
Only deliberate playback attaches a source; native controls then become visible.
Starting another clip releases the old player and saves its position. Continuous
play uses the same activation function. Loading errors show a retry action.
The migration and all three imports are idempotent; existing reviews and audio
files are preserved. A partially migrated page is rejected for inspection.

Independent Chrome/Playwright validation passed: initially zero attached sources
and zero audio requests; all 19 new previews advanced with nonzero decoded audio;
an old preview worked from the keyboard; filtering, search, seek/resume, mobile
touch, continuous next-track playback, and injected HTTP 404/retry worked. No
console/page errors or review POSTs occurred. These checks verify browser media
playback and decoded signal; physical speaker audibility was not independently
measured. Browser harnesses, before/after JSON, original HTML and migration proof
are retained in the external `voice_lab/playback-fix-20261117/` evidence folder.

## Same-checkpoint original-prefix comparison (2026-11-17)

`import_prefix_comparison.py` imports the completed `passed:true` prefix matrix
using `--report`, `--baseline-report`, `--expected-checkpoint-sha256`,
`--lab-root`, and `--output`. NumPy is required. It expects development IDs
000/001/002 and original/current-K2/K4/K8 variants, each with two completed
repeats. It checks WAV and code payload hashes, EOS, 16-codebook/sample counts,
full-decode parity receipts, original/current endpoint code equality against
the prior baseline, and first-frame original-prefix equality.

The new `lami-qwen-prefix-pc-20261117` category preserves all previous samples
and reviews and uses lazy playback. The comparison changes only how many
original acoustic books are retained before the same trained GRU tail. All
listening decisions remain pending. Displayed generation times are warm solo
PC measurements; they do not establish concurrent LLM or Android speed. K8
is explicitly labeled a voice-quality comparison because its measured
generation is slower than the audio duration. Reimporting identical artifacts
is a no-op.


## Prosody audition import (2026-11-17)

import_prosody_comparison.py imports the completed pc_prosody max48 report as four lazy-playback WAVs, preserving existing sections and reviews. It validates EOS, text, samples, code hashes, whole-WAV hashes and the unchanged short control. Greeting punctuation changes are explicitly labelled and are not an automatic text rewrite. A repeated import is a no-op. Evidence: /mnt/cache/lami-qwen-pc-prosody-20261117/voice_lab.


## Exact original voice comparison (2026-11-17)

`import_original_voice.py` validates the public CLI receipt against the original prefix-comparison outputs, including fixed text/seed, complete codec arrays, whole WAV bytes, clean finite raw PCM stdout and source hashes. It imports four lazy clips for the two user-identified sentences: previous lightweight candidate and original-voice graph candidate. Reimport is a no-op. Browser playback and nonzero decoded signal, HTTP ranges and all four file hashes passed. Existing samples/reviews are preserved. See [integration and evidence](../pc_quality/exact_cp/graph_experiment/INTEGRATION.md) and [listen](http://192.168.52.99:8088/#lami-qwen-original-graph-pc-20261117).


## Accepted voice and lower-latency batch2 comparison

`import_latency_comparison.py` validates the two same-text/seed pairs against accepted original-graph artifacts before importing four lazy-playback clips. Complete codec IDs must match; the short-clip gate is FP32 max3e-6, RMS2e-7 and at most one PCM16 unit. Raw stdout, full-reference WAV, sample counts and hashes are checked. Twelve importer validation checks and four actual browser/HTTP playback checks passed. See [results](../pc_latency/README.md) and [listen](http://192.168.52.99:8088/#lami-qwen-latency-pc-20261117).
