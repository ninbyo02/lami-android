#!/usr/bin/env python3
"""Screen captured Light5 PCM with numerical metrics and local Japanese ASR.

ASR is a limited intelligibility screen, separate from listening and voice
identity checks. This command never plays audio and never downloads a model.
"""

import argparse
import json
from pathlib import Path
import subprocess
import sys
import unicodedata
import wave

from probe_supertonic_light5_gpu import CASES, parity, require, sha256, write_json


def normalize(text):
    text = unicodedata.normalize("NFKC", text)
    return "".join(char for char in text if unicodedata.category(char)[0] in "LMN")


def distance(left, right):
    previous = list(range(len(right) + 1))
    for i, first in enumerate(left, 1):
        current = [i]
        for j, second in enumerate(right, 1):
            current.append(min(current[-1] + 1, previous[j] + 1, previous[j - 1] + (first != second)))
        previous = current
    return previous[-1]


def write_audition_wav(path, pcm):
    import numpy as np
    with wave.open(str(path), "wb") as output:
        output.setnchannels(1)
        output.setsampwidth(2)
        output.setframerate(44100)
        output.writeframes(np.rint(np.clip(pcm, -1, 1) * 32767).astype("<i2").tobytes())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--device-run", type=Path, required=True)
    parser.add_argument("--bundle", type=Path, required=True)
    parser.add_argument("--asr-deps", type=Path, required=True)
    parser.add_argument("--asr-model", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    require(not args.output.exists(), "Use a new output directory")
    args.output.mkdir(parents=True)
    sys.path.insert(0, str(args.asr_deps))
    import numpy as np
    from faster_whisper import WhisperModel

    recognizer = WhisperModel(str(args.asr_model), device="cpu", compute_type="int8", cpu_threads=2,
                              num_workers=1, local_files_only=True)
    source = json.loads((args.device_run / "report.json").read_text())
    receipt = {"status": "running", "scope": "local ASR and numerical screen; listening and voice identity pending",
               "source_report_sha256": sha256(args.device_run / "report.json"), "asr_model": str(args.asr_model.resolve()),
               "asr_model_sha256": sha256(args.asr_model / "model.bin"), "audio_playback": False, "cases": []}
    for case, text in CASES:
        fp32 = np.fromfile(args.bundle / case / "pcm_fp32.f32le", dtype="<f4")
        int8 = np.fromfile(args.bundle / case / "pcm_int8.f32le", dtype="<f4")
        paths = [("fp32_reference", args.bundle / case / "pcm_fp32.f32le")]
        paths += [(row["backend"], args.device_run / f"{case}-{row['backend']}.f32le")
                  for row in source["results"] if row["case"] == case]
        for mode, path in paths:
            if not path.is_file():
                continue
            pcm = np.fromfile(path, dtype="<f4")
            require(pcm.shape == fp32.shape and np.isfinite(pcm).all(), "Unexpected or nonfinite PCM")
            wav = args.output / f"{case}-{mode}.wav"
            write_audition_wav(wav, pcm)
            resampled = subprocess.check_output(
                ["ffmpeg", "-nostdin", "-v", "error", "-f", "f32le", "-ar", "44100", "-ac", "1", "-i", "pipe:0",
                 "-ar", "16000", "-ac", "1", "-f", "f32le", "pipe:1"], input=pcm.tobytes())
            segments, _ = recognizer.transcribe(np.frombuffer(resampled, dtype="<f4"), language="ja", beam_size=5,
                                                temperature=0, condition_on_previous_text=False, vad_filter=False)
            hypothesis = "".join(segment.text for segment in segments).strip()
            row = {"case": case, "backend": mode, "prompt": text, "asr_text": hypothesis,
                   "character_errors": distance(normalize(text), normalize(hypothesis)),
                   "reference_characters": len(normalize(text)), "pcm_sha256": sha256(path),
                   "audition_wav": wav.name, "audition_wav_sha256": sha256(wav),
                   "samples": int(pcm.size), "peak": float(np.abs(pcm).max()),
                   "rms": float(np.sqrt(np.mean(pcm.astype(np.float64) ** 2))),
                   "clipped_fraction": float(np.mean(np.abs(pcm) >= 1)),
                   "vs_fp32": parity(pcm, fp32), "vs_host_int8": parity(pcm, int8)}
            receipt["cases"].append(row)
            write_json(args.output / "report.json", receipt)
            print(case, mode, hypothesis, flush=True)
    receipt["status"] = "complete"
    write_json(args.output / "report.json", receipt)


if __name__ == "__main__":
    main()
