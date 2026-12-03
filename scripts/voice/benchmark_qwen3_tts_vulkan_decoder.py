#!/usr/bin/env python3
"""Compare fixed-16 Qwen3-TTS PCM decoders using a desktop ExecuTorch runner."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import statistics
import subprocess

import numpy as np


FRAMES = 16
CODE_GROUPS = 16
SAMPLES = FRAMES * 1920
SAMPLE_RATE = 24_000
REPETITIONS = 4
MAX_ABS_ERROR = 0.002


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def run_decoder(runner: Path, model: Path, input_path: Path, prefix: Path, threads: int, timeout: float):
    log_path = prefix.with_suffix(".log")
    argv = [
        str(runner),
        f"--model_path={model}",
        f"--inputs={input_path}",
        f"--output_file={prefix}",
        f"--num_executions={REPETITIONS}",
        f"--cpu_threads={threads}",
        "--print_output=none",
    ]
    with log_path.open("w", encoding="utf-8") as log:
        try:
            result = subprocess.run(argv, cwd=prefix.parent, stdout=log, stderr=subprocess.STDOUT, timeout=timeout)
        except subprocess.TimeoutExpired:
            return {"status": "timeout", "log": log_path.name}, None
    if result.returncode:
        return {"status": "execution_failed", "exit_code": result.returncode, "log": log_path.name}, None

    output_path = prefix.with_name(prefix.name + "-0.bin")
    if not output_path.is_file() or output_path.stat().st_size != SAMPLES * np.dtype("<f4").itemsize:
        return {"status": "invalid_pcm_size", "log": log_path.name}, None
    pcm = np.fromfile(output_path, dtype="<f4")
    if not np.isfinite(pcm).all() or not np.any(np.abs(pcm) > 1e-5):
        return {"status": "invalid_pcm", "log": log_path.name}, None

    log = log_path.read_text(encoding="utf-8", errors="replace")
    times = [float(value) for value in re.findall(r"Iteration \d+ of \d+: ([\d.]+) ms", log)]
    load = re.search(r"Model loaded in ([\d.]+) ms", log)
    if len(times) != REPETITIONS or load is None or min(times) <= 0:
        return {"status": "timing_unavailable", "log": log_path.name}, None
    return {
        "status": "complete",
        "log": log_path.name,
        "load_ms": float(load.group(1)),
        "first_forward_ms": times[0],
        "warm_forward_ms": times[1:],
        "warm_forward_median_ms": statistics.median(times[1:]),
        "pcm_sha256": sha256(output_path),
    }, pcm


def compare_pcm(reference: np.ndarray, candidate: np.ndarray) -> dict:
    delta = candidate.astype(np.float64) - reference
    maximum = float(np.max(np.abs(delta)))
    return {
        "max_abs_error": maximum,
        "rmse": float(np.sqrt(np.mean(delta * delta))),
        "bit_equal": bool(np.array_equal(reference.view("<u4"), candidate.view("<u4"))),
        "within_max_abs_error": maximum <= MAX_ABS_ERROR,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runner", type=Path, required=True, help="ExecuTorch executor_runner with Vulkan, XNNPACK and Info logging")
    parser.add_argument("--codes-report", type=Path, required=True, help="Existing generated-speech JSON with code_rows [frame][16]")
    parser.add_argument("--cpu", type=Path, required=True, help="Fixed-16 XNNPACK PTE")
    parser.add_argument("--vulkan", type=Path, nargs="+", required=True, help="Fixed-16 Vulkan PTEs")
    parser.add_argument("--output-dir", type=Path, required=True, help="New directory for PCM, logs and report.json")
    parser.add_argument("--cpu-threads", type=int, default=4)
    parser.add_argument("--timeout-seconds", type=float, default=90)
    args = parser.parse_args()
    if args.cpu_threads < 1 or args.timeout_seconds <= 0:
        parser.error("thread count and timeout must be positive")

    codes = np.asarray(json.loads(args.codes_report.read_text(encoding="utf-8"))["code_rows"])
    if codes.ndim != 2 or codes.shape[0] < FRAMES or codes.shape[1] != CODE_GROUPS or codes.dtype.kind not in "iu":
        parser.error("code_rows must contain at least 16 rows of 16 integer codes")
    if codes.min() < 0 or codes.max() >= 2048:
        parser.error("codec IDs must be in [0, 2047]")
    output_dir = args.output_dir.resolve()
    output_dir.mkdir(parents=True)
    input_path = output_dir / "first16-codes-i64.bin"
    np.ascontiguousarray(codes[:FRAMES].T, dtype="<i8").tofile(input_path)

    runner = args.runner.resolve(strict=True)
    threads, timeout = args.cpu_threads, args.timeout_seconds
    reference, reference_pcm = run_decoder(runner, args.cpu.resolve(strict=True), input_path, output_dir / "cpu", threads, timeout)
    report = {
        "scope": "desktop fixed-code PCM decoder; CPU still used by hybrid Vulkan graphs",
        "frames": FRAMES,
        "pcm_samples": SAMPLES,
        "sample_rate_hz": SAMPLE_RATE,
        "cpu_threads": threads,
        "max_abs_error_limit": MAX_ABS_ERROR,
        "runner_sha256": sha256(runner),
        "codes_report_sha256": sha256(args.codes_report),
        "input_sha256": sha256(input_path),
        "cpu": {"model_sha256": sha256(args.cpu), **reference},
        "vulkan": [],
    }
    for index, path in enumerate(args.vulkan, start=1):
        result, pcm = run_decoder(runner, path.resolve(strict=True), input_path, output_dir / f"vulkan-{index}", threads, timeout)
        row = {"model": path.name, "model_sha256": sha256(path), **result}
        if reference_pcm is not None and pcm is not None:
            row["pcm_comparison"] = compare_pcm(reference_pcm, pcm)
            row["warm_forward_speed_ratio"] = reference["warm_forward_median_ms"] / result["warm_forward_median_ms"]
        report["vulkan"].append(row)

    encoded = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    (output_dir / "report.json").write_text(encoded, encoding="utf-8")
    print(encoded, end="")
    if reference_pcm is None:
        raise SystemExit(2)


if __name__ == "__main__":
    main()
