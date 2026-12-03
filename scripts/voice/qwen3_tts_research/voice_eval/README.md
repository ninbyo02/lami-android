# Paired voice diagnostics

These CPU-only tools measure complete generated utterances against pinned teacher
WAVs. They do not synthesize speech, change app settings, approve a voice, or
silently download model weights. The repository contains scripts and small
metric summaries only; no audio, datasets or model checkpoints are included.

## Inputs

`evaluate_wave_pairs.py` accepts a JSON object with a `records` array. Each record
contains `id`, `variant`, `text`, `split` (`dev` or `test`), `audio`,
`sha256`, and `reference: {path, sha256}`. Audio and reference paths point to full
mono WAVs. Both files are checked against their hashes before evaluation. IDs and variants must be nonempty strings without `/`; the variant name
`reference` is reserved for teacher data. Every variant must contain the same IDs, and each ID must use the same teacher WAV.

Optional `source_scope.teacher` and `source_scope.student` objects retain synthesis
metadata. A recorded `student.eos_reached=false` becomes a review flag, even if ASR
produces plausible words. Missing EOS evidence does not prove natural completion.

The evaluator preserves whole outputs. It does not crop, align, stretch or
normalize playback audio. Analysis resamples to 16 kHz for the frozen ECAPA,
pYIN and Whisper models.

## Dependencies and pinned assets

Use a compatible CPU environment with PyTorch, torchaudio, NumPy, SciPy,
SoundFile, librosa, SpeechBrain, faster-whisper and their dependencies.
`tested-environment.json` records the versions used for the retained evidence.
These versions describe an observed environment rather than a universal lockfile.

Pass an asset directory with:

- `models/ecapa/`: local SpeechBrain ECAPA files and a `manifest.json` whose
  `files` list pins each relative filename and SHA256.
- `asr-model-manifest.json`: Whisper checkpoint file hashes and its directory.
  Use `--asr-model-dir` to override the original directory on another machine
  while retaining all hash checks.

Optional `deps/` and `asr_deps/` directories beneath the asset root may supply
read-only installed dependencies. `LAMI_EVAL_READONLY_OVERLAY` can append one
existing dependency directory without editing it. A normally installed
environment needs no overlay. Asset and dependency licenses remain their own;
none of their weights or source packages are bundled here.

```sh
python evaluate_wave_pairs.py \
  --pairs /path/to/paired-manifest.json \
  --output /path/to/new-evaluation \
  --assets /path/to/pinned-evaluation-assets \
  --asr-model-dir /path/to/local-whisper-checkpoint \
  --cache /path/to/quality-cache
```

Outputs and comparisons use new directories/files to preserve previous evidence.
The shared cache includes model hashes, package versions, analysis configuration
and audio hashes. Do not run multiple writers against the same cache concurrently.

Python optimization (`-O`) is refused so validation cannot be disabled.
Test data is refused unless `--allow-test` is explicitly supplied. Select the
architecture on development data before using that option. Two natural-variation
control utterances are not an acceptance threshold.

## CP report adapter and matched comparison

`convert_cp_report.py` reads completed CP experiment cases with
`cases[].teacher.wav` and `cases[].student.wav`, preserving their termination
metadata. `--expected-cases` prevents evaluating a partially written collection.
Reports marked `same_model_seed_variation_control` are labeled seed+1 controls,
not same-seed student comparisons. Other input kinds retain their original
source scope and case seed without inventing a seed relationship.

```sh
python convert_cp_report.py \
  --source /path/to/closed-loop/report.json \
  --variant cp-candidate --expected-cases 8 \
  --output /path/to/new-pairs.json

python compare_matched.py \
  --entry teacher-control /path/to/control/report.json /path/to/control-pairs.json \
  --entry candidate /path/to/candidate/report.json /path/to/candidate-pairs.json \
  --ids dev-000 dev-001 --output /path/to/new-matched-comparison.json
```

Matched comparison verifies the selected IDs, report/manifest hashes, and
byte-identical teacher references and identical model/analysis configurations. Compare the two-utterance control only against
those same two candidate utterances. Report the full eight-utterance development
set separately.

## Interpretation and retained evidence

`evidence/metrics.json` separates matched-two and full-eight cohorts. The larger
GRU256 candidate completed eight natural EOS outputs and improved over the small
MLP pilots, but these diagnostics do not certify LAMI voice identity or cuteness.
The on-policy two-case update changed an ASR spelling from 「すんで」 to 「済んで」
while worsening pitch and speaker metrics; it was not treated as a general
quality improvement.

ECAPA cosine is not a percentage of speaker identity. Pitch estimates can make
octave or voicing errors. ASR outputs are hypotheses and are sensitive to Japanese
orthography. Record human listening separately. The retained measurements are
host quality diagnostics, not Android latency or real-time playback evidence.

The original same-teacher control report had an inaccurate generic same-seed
scope label. The corrected v2 input and cached re-evaluation retain seed+1 scope;
numerical outputs are unchanged. Original artifacts were preserved outside the
repository.
