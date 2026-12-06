#!/usr/bin/env python3
"""Compare sample-aligned 24 kHz mono PCM/WAV and create listening pairs."""

import argparse
from array import array
import json
import math
from pathlib import Path
import sys
import wave


def little_endian_samples(type_code, payload):
    values = array(type_code, payload)
    if sys.byteorder != "little":
        values.byteswap()
    return values


def read_pcm(path):
    if path.suffix.lower() == ".wav":
        with wave.open(str(path), "rb") as stream:
            if (stream.getnchannels(), stream.getsampwidth(), stream.getframerate()) != (1, 2, 24000):
                raise ValueError(f"Expected 24 kHz mono PCM16: {path}")
            data = [sample / 32768 for sample in little_endian_samples("h", stream.readframes(stream.getnframes()))]
    else:
        if path.stat().st_size % 4:
            raise ValueError(f"Invalid float PCM file length: {path}")
        data = little_endian_samples("f", path.read_bytes())
    if (not data or not all(math.isfinite(value) and abs(value) <= 1 for value in data)
            or not any(abs(value) > 1e-5 for value in data)):
        raise ValueError(f"Invalid or silent audio: {path}")
    return data


def compare(reference, candidate):
    result = {"reference_samples": len(reference), "candidate_samples": len(candidate),
              "sample_rate": 24000, "sample_aligned_length": len(reference) == len(candidate)}
    if len(reference) != len(candidate):
        return result
    count = len(reference)
    difference = [actual - expected for expected, actual in zip(reference, candidate, strict=True)]
    squared_error = math.fsum(value * value for value in difference)
    reference_mean = math.fsum(reference) / count
    candidate_mean = math.fsum(candidate) / count
    reference_variance = math.fsum((value - reference_mean)**2 for value in reference)
    candidate_variance = math.fsum((value - candidate_mean)**2 for value in candidate)
    pearson = None
    if reference_variance and candidate_variance:
        covariance = math.fsum((expected - reference_mean) * (actual - candidate_mean)
                               for expected, actual in zip(reference, candidate, strict=True))
        pearson = max(-1.0, min(1.0, covariance / math.sqrt(reference_variance * candidate_variance)))
    reference_power = math.fsum(value * value for value in reference)
    return {**result, "peak_delta": max(map(abs, difference)), "rms_delta": math.sqrt(squared_error / count),
            "pearson": pearson, "bit_exact": squared_error == 0,
            "snr_db": 10 * math.log10(reference_power / squared_error) if squared_error else None}


def write_wav(path, values):
    with wave.open(str(path), "wb") as stream:
        stream.setparams((1, 2, 24000, 0, "NONE", "not compressed"))
        pcm = array("h", (max(-32768, min(32767, round(value * 32768))) for value in values))
        if sys.byteorder != "little":
            pcm.byteswap()
        stream.writeframes(pcm.tobytes())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reference", type=Path)
    parser.add_argument("candidate", type=Path)
    parser.add_argument("--listening-dir", type=Path)
    args = parser.parse_args()
    reference = read_pcm(args.reference)
    candidate = read_pcm(args.candidate)
    if args.listening_dir:
        args.listening_dir.mkdir(parents=True)
        write_wav(args.listening_dir / "reference.wav", reference)
        write_wav(args.listening_dir / "candidate.wav", candidate)
    print(json.dumps(compare(reference, candidate), indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
