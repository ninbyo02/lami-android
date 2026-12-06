#!/usr/bin/env python3
"""Local ASR and waveform screening for fixed-code codec-prefix ablations."""
import argparse
import json
from pathlib import Path
import subprocess
import sys
import wave
from assess_feedback import ASR_DEPS, ASR_MODEL, normalize, distance


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--asr-model", type=Path, default=ASR_MODEL, help="Local faster-whisper model directory")
    parser.add_argument("--asr-deps", type=Path, default=ASR_DEPS, help="Optional local Python dependency directory")
    args = parser.parse_args()
    if args.output.exists():
        parser.error("Use a new output path")
    report = json.loads((args.input / "report.json").read_text())
    sys.path.insert(0, str(args.asr_deps))
    import numpy as np
    from faster_whisper import WhisperModel
    recognizer = WhisperModel(str(args.asr_model), device="cpu", compute_type="int8",
                              cpu_threads=2, num_workers=1, local_files_only=True)
    rows = []
    for source in report["cases"]:
        path = Path(source["wav_path"])
        raw = subprocess.check_output(["ffmpeg", "-nostdin", "-v", "error", "-i", str(path),
                                       "-ar", "16000", "-ac", "1", "-f", "f32le", "pipe:1"])
        segments, _ = recognizer.transcribe(np.frombuffer(raw, dtype="<f4"), language="ja",
                                            beam_size=5, temperature=0, condition_on_previous_text=False,
                                            vad_filter=False)
        hypothesis = "".join(segment.text for segment in segments).strip()
        reference = normalize(source["text"])
        error_count = distance(reference, normalize(hypothesis))
        row = dict(source, reference_normalized=reference, reference_characters=len(reference),
                   asr_text=hypothesis, asr_normalized=normalize(hypothesis),
                   asr_character_errors=error_count,
                   asr_character_error_rate=error_count / len(reference) if reference else None)
        rows.append(row)
        print(json.dumps(row, ensure_ascii=False), flush=True)
    exact = {row["index"]: row for row in rows if row["codebooks"] == 16}
    for row in rows:
        reference = exact[row["index"]]
        row["asr_error_delta_vs_eager_k16"] = row["asr_character_errors"] - reference["asr_character_errors"]
        row["asr_text_matches_eager_k16"] = row["asr_normalized"] == reference["asr_normalized"]
        waves = []
        for item in (reference, row):
            with wave.open(item["wav_path"]) as stream:
                waves.append(np.frombuffer(stream.readframes(stream.getnframes()), dtype="<i2"))
        if waves[0].shape != waves[1].shape:
            raise ValueError("Codec-only prefix ablation must retain exactly the same duration")
        delta = waves[1].astype(np.float64) - waves[0].astype(np.float64)
        row["pcm16_rms_difference_vs_eager_k16"] = float(np.sqrt(np.mean(delta ** 2)))
        row["pcm16_max_abs_difference_vs_eager_k16"] = float(np.abs(delta).max())
    summaries = {}
    for count in report["codebooks"]:
        group = [row for row in rows if row["codebooks"] == count]
        characters = sum(row["reference_characters"] for row in group)
        errors = sum(row["asr_character_errors"] for row in group)
        summaries[str(count)] = dict(fixtures=len(group), reference_characters=characters,
                                     character_errors=errors, character_error_rate=errors / characters,
                                     all_finite=all(row["all_finite"] for row in group),
                                     pcm_limit_samples=sum(row["pcm_limit_samples"] for row in group))
    result = dict(scope=report["scope"], source_report=str((args.input / "report.json").resolve()),
                  asr_model=str(args.asr_model), asr_compute_type="int8", asr_cpu_threads=2,
                  asr_language="ja", asr_beam_size=5, asr_temperature=0,
                  asr_condition_on_previous_text=False, asr_vad_filter=False,
                  summary_by_codebooks=summaries, cases=rows,
                  limitations=["This omits codec contributions from fixed original codes only.",
                               "No CP work was skipped during original generation; no end-to-end speedup follows.",
                               "EOS and text generation remain inherited from the original full-codebook run.",
                               "ASR is an intelligibility screen, not human listening or speaker-similarity acceptance.",
                               "Normalized character errors can include kanji/kana orthographic differences."])
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")


if __name__ == "__main__":
    main()
