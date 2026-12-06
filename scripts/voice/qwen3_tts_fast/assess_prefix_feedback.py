#!/usr/bin/env python3
"""Compare full16 baseline to experimental closed-loop K8 feedback and local ASR."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import unicodedata
import wave

ASR_DEPS = Path("/mnt/cache/lami-qwen-runtime-pilot-20261113/litert/asr-python")
ASR_MODEL = Path("/home/sato/.cache/huggingface/hub/models--Systran--faster-whisper-small/snapshots/536b0662742c02347bc0e980a01041f333bce120")


def normalize(text):
    text = unicodedata.normalize("NFKC", text)
    return "".join(char for char in text if unicodedata.category(char)[0] in "LMN")


def distance(reference, hypothesis):
    previous = list(range(len(hypothesis) + 1))
    for i, left in enumerate(reference, 1):
        current = [i]
        for j, right in enumerate(hypothesis, 1):
            current.append(min(current[-1] + 1, previous[j] + 1, previous[j - 1] + (left != right)))
        previous = current
    return previous[-1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", type=Path, required=True)
    parser.add_argument("--candidate", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--asr-model", type=Path, default=ASR_MODEL, help="Local faster-whisper model directory")
    parser.add_argument("--asr-deps", type=Path, default=ASR_DEPS, help="Optional local Python dependency directory")
    parser.add_argument("--skip-asr", action="store_true")
    args = parser.parse_args()
    if args.output.exists():
        parser.error("Use a new output path")
    if not args.skip_asr:
        sys.path.insert(0, str(args.asr_deps))
    import numpy as np

    reports = [json.loads((directory / "report.json").read_text())
               for directory in (args.baseline, args.candidate)]
    if reports[0]["fixture_texts"] != reports[1]["fixture_texts"]:
        raise ValueError("Fixture text mismatch")
    if reports[1]["original_reference_validator_sha256"] != reports[0]["reference_validator_sha256"]:
        raise ValueError("Prefix validator does not derive from this baseline validator")
    if reports[1]["emitted_codebooks"] != 8 or reports[1]["discarded_cp_rng_draws_per_frame"] != 8:
        raise ValueError("Expected K8 closed-loop with preserved semantic RNG draws")
    for field in ("predictor_sha256", "bundle_manifest_sha256",
                  "delegate_threads", "projection_threads", "sampling"):
        if reports[0][field] != reports[1][field]:
            raise ValueError("Comparison configuration mismatch: " + field)
    recognizer = None
    if not args.skip_asr:
        from faster_whisper import WhisperModel
        recognizer = WhisperModel(str(args.asr_model), device="cpu", compute_type="int8",
                                  cpu_threads=2, num_workers=1, local_files_only=True)

    def pcm(path):
        with wave.open(str(path)) as stream:
            if stream.getnchannels() != 1 or stream.getsampwidth() != 2:
                raise ValueError("Expected mono PCM16 WAV")
            rate = stream.getframerate()
            samples = np.frombuffer(stream.readframes(stream.getnframes()), dtype="<i2")
        return rate, samples

    def transcribe(path):
        raw = subprocess.check_output(["ffmpeg", "-nostdin", "-v", "error", "-i", str(path),
                                       "-ar", "16000", "-ac", "1", "-f", "f32le", "pipe:1"])
        segments, _ = recognizer.transcribe(np.frombuffer(raw, dtype="<f4"), language="ja",
                                            beam_size=5, temperature=0, condition_on_previous_text=False,
                                            vad_filter=False)
        return "".join(segment.text for segment in segments).strip()

    rows = []
    for index, text in enumerate(reports[0]["fixture_texts"]):
        codes = [np.load(directory / "audio" / f"case-{index}-codes.npy", allow_pickle=False)
                 for directory in (args.baseline, args.candidate)]
        if any(code.ndim != 2 or code.shape[1] != groups for code,groups in zip(codes,(16,8),strict=True)):
            raise ValueError("Expected full16 baseline and K8 candidate codec groups")
        common = min(len(code) for code in codes)
        mismatch = codes[0][:common,:8] != codes[1][:common]
        row = {"index": index, "text": text, "reference_normalized": normalize(text),
               "reference_characters": len(normalize(text)), "baseline_frames": len(codes[0]),
               "candidate_frames": len(codes[1]), "shared_frames": common,
               "codes_identical": False, "baseline_codebooks":16, "candidate_codebooks":8,
               "emitted_prefix_codes_identical": bool(np.array_equal(codes[0][:,:8],codes[1])),
               "semantic_mismatches": int(mismatch[:, 0].sum()),
               "residual_mismatches": int(mismatch[:, 1:].sum()),
               "first_code_difference": np.argwhere(mismatch)[0].tolist() if mismatch.any() else None,
               "routes": {}}
        waves = []
        for name, directory, report in zip(("baseline", "candidate"),
                                          (args.baseline, args.candidate), reports, strict=True):
            path = directory / "audio" / f"case-{index}.wav"
            generation = report["cases"][index]
            route = {"eos_reached": generation["eos_reached"],
                     "synthesis_seconds_including_frontend_and_decoder": generation["host_elapsed_seconds"],
                     "wav_exists": path.exists()}
            if path.exists():
                rate, samples = pcm(path)
                float_pcm = samples.astype(np.float64) / 32768
                route.update(path=str(path), sample_rate=rate, samples=len(samples),
                             audio_seconds=len(samples) / rate,
                             pcm_sha256=hashlib.sha256(samples.tobytes()).hexdigest(),
                             peak=float(np.max(np.abs(float_pcm))), rms=float(np.sqrt(np.mean(float_pcm ** 2))),
                             pcm_limit_samples=int(((samples <= -32767) | (samples >= 32767)).sum()))
                if recognizer is not None:
                    hypothesis = transcribe(path)
                    route.update(asr_text=hypothesis, asr_normalized=normalize(hypothesis),
                                 asr_errors_vs_prompt=distance(normalize(text), normalize(hypothesis)),
                                 asr_cer_vs_prompt=distance(normalize(text), normalize(hypothesis)) / len(normalize(text)))
                waves.append((rate, samples))
            else:
                waves.append(None)
            row["routes"][name] = route
        if all(item is not None for item in waves):
            (rate_a, base), (rate_b, candidate) = waves
            row["pcm_identical"] = rate_a == rate_b and bool(np.array_equal(base, candidate))
            if rate_a == rate_b and base.shape == candidate.shape:
                delta = base.astype(np.float64) - candidate.astype(np.float64)
                row["pcm16_max_abs_difference"] = float(np.max(np.abs(delta)))
                row["pcm16_rms_difference"] = float(np.sqrt(np.mean(delta ** 2)))
            else:
                row["pcm_error_metrics"] = "Not computed across different lengths or sample rates"
            if recognizer is not None:
                left, right = row["routes"]["baseline"], row["routes"]["candidate"]
                row["asr_text_identical"] = left["asr_normalized"] == right["asr_normalized"]
                row["asr_errors_delta"] = right["asr_errors_vs_prompt"] - left["asr_errors_vs_prompt"]
        rows.append(row)
        print(json.dumps(row, ensure_ascii=False), flush=True)

    asr_summary = None
    if recognizer is not None:
        asr_summary = {}
        for name in ("baseline", "candidate"):
            valid = [row for row in rows if "asr_errors_vs_prompt" in row["routes"][name]]
            reference_chars = sum(row["reference_characters"] for row in valid)
            errors = sum(row["routes"][name]["asr_errors_vs_prompt"] for row in valid)
            asr_summary[name] = {"transcribed_fixtures": len(valid),
                                 "reference_characters": reference_chars, "character_errors": errors,
                                 "character_error_rate": errors / reference_chars if reference_chars else None}
        if all(asr_summary[name]["character_error_rate"] is not None for name in asr_summary):
            asr_summary["candidate_minus_baseline_cer"] = (
                asr_summary["candidate"]["character_error_rate"] - asr_summary["baseline"]["character_error_rate"])

    result = {
        "scope": "Host full16 versus closed-loop K8 feedback and local-ASR screening, not perceptual or device acceptance",
        "baseline_mode": reports[0]["kernel"], "candidate_mode": reports[1]["kernel"],
        "native_cp_total_ms": {name: report["native_cp_total_ms"]
                               for name, report in zip(("baseline", "candidate"), reports, strict=True)},
        "all_eos": all(route["eos_reached"] for row in rows for route in row["routes"].values()),
        "all_wav_present": all(route["wav_exists"] for row in rows for route in row["routes"].values()),
        "all_codes_identical": all(row["codes_identical"] for row in rows),
        "all_pcm_identical": all(row.get("pcm_identical", False) for row in rows),
        "asr_used": recognizer is not None,
        "asr_summary": asr_summary,
        "asr_configuration": {"model": str(args.asr_model), "device": "cpu", "compute_type": "int8",
                              "beam_size": 5, "language": "ja", "temperature": 0,
                              "condition_on_previous_text": False, "vad_filter": False} if recognizer else None,
        "rows": rows,
        "limitations": ["Few fixed Japanese fixtures; no broad pronunciation or speaker-similarity acceptance.",
                       "ASR can miss audible artifacts and does not replace listening.",
                       "Full synthesis timing includes Python frontend/sampling; native CP microbench is separate.",
                       "Independent host runs do not establish a device speedup or cold-start parity.",
                       "ASR CER compares normalized written characters, so kanji/kana variants can count as errors.",
                       "Baseline speech and baseline ASR can themselves contain errors; baseline is not ground truth.",
                       "K8 changes Talker feedback embeddings; EOS and output duration must be evaluated independently.",
                       "K8 uses eager FP32 waveform decoding; full16 uses the numerically checked PTE decoder."]
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")


if __name__ == "__main__":
    main()
