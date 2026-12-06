#!/usr/bin/env python3
"""Compare Qwen3-TTS PCM decoder latency and waveform parity on host CPU."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import statistics
import time

import numpy as np
import onnxruntime as ort
import torch
from executorch.extension.pybindings import portable_lib
from executorch.runtime import Runtime


SAMPLES_PER_FRAME = 1920


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def load_codes(path):
    if path.suffix == ".npy":
        codes = np.load(path, allow_pickle=False)
        if codes.ndim == 2 and codes.shape[1] == 16:
            codes = codes.T[None]
    else:
        codes = np.fromfile(path, dtype="<i8").reshape(1, 16, -1)
    if (codes.dtype != np.int64 or codes.ndim != 3 or codes.shape[:2] != (1, 16)
            or not 2 <= codes.shape[-1] <= 256 or not np.all((codes >= 0) & (codes < 2048))):
        raise ValueError(f"Expected [1,16,2..256] Qwen int64 codes in {path}")
    return np.ascontiguousarray(codes)


def measure(run):
    started = time.perf_counter_ns()
    output = run()
    return output, (time.perf_counter_ns() - started) / 1e6


def run_case(path, codes, repeats, reference, candidate, max_abs_limit, rms_limit):
    frames = codes.shape[-1]
    expected_shape = (1, 1, frames * SAMPLES_PER_FRAME)
    calls = {
        "executorch": lambda: reference.execute((torch.from_numpy(codes),))[0].numpy().copy(),
        "onnxruntime": lambda: candidate.run(["pcm"], {"codes": codes})[0],
    }
    waveforms = {name: call() for name, call in calls.items()}
    for name, pcm in waveforms.items():
        if (pcm.shape != expected_shape or pcm.dtype != np.float32 or not np.isfinite(pcm).all()
                or np.max(np.abs(pcm)) > 1.0 or not np.any(np.abs(pcm) > 1e-5)):
            raise ValueError(f"{name} produced invalid PCM for {path}")
    difference = waveforms["onnxruntime"].astype(np.float64) - waveforms["executorch"]
    max_abs = float(np.max(np.abs(difference)))
    rms = float(np.sqrt(np.mean(difference ** 2)))
    times = {name: [] for name in calls}
    for trial in range(repeats):
        ordered = tuple(calls) if trial % 2 == 0 else tuple(reversed(calls))
        for name in ordered:
            _, elapsed = measure(calls[name])
            times[name].append(elapsed)
    medians = {name: statistics.median(values) for name, values in times.items()}
    return {
        "input": str(path), "codes_sha256": hashlib.sha256(codes.astype("<i8", copy=False).tobytes()).hexdigest(),
        "frames": frames, "audio_duration_ms": frames * 80, "trials_ms": times, "median_ms": medians,
        "ort_speedup": medians["executorch"] / medians["onnxruntime"], "max_abs": max_abs, "rms": rms,
        "exact": np.array_equal(waveforms["executorch"].view(np.uint32), waveforms["onnxruntime"].view(np.uint32)),
        "parity": max_abs <= max_abs_limit and rms <= rms_limit,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pte", type=Path, required=True)
    parser.add_argument("--onnx", type=Path, required=True)
    parser.add_argument("--codes", type=Path, action="append", required=True,
                        help="Accepted Qwen codes as [frames,16] NPY or [1,16,frames] little-endian int64 raw")
    parser.add_argument("--threads", type=int, default=2)
    parser.add_argument("--repeats", type=int, default=6)
    parser.add_argument("--max-abs", type=float, default=1e-4)
    parser.add_argument("--rms", type=float, default=1e-5)
    parser.add_argument("--report", type=Path, required=True)
    args = parser.parse_args()
    if args.threads < 1 or args.repeats < 2 or not (0 < args.max_abs <= 1 and 0 < args.rms <= 1):
        parser.error("invalid thread count, repeat count or waveform tolerance")
    if args.report.exists():
        parser.error("refusing to overwrite an existing report")

    torch.set_num_threads(args.threads)
    torch.set_num_interop_threads(1)
    portable_lib._unsafe_reset_threadpool(args.threads)
    runtime = Runtime.get()
    program, et_load_ms = measure(lambda: runtime.load_program(args.pte))
    reference, et_method_load_ms = measure(lambda: program.load_method("forward"))
    options = ort.SessionOptions()
    options.intra_op_num_threads = args.threads
    options.inter_op_num_threads = 1
    options.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
    options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    options.add_session_config_entry("session.intra_op.allow_spinning", "0")
    candidate, ort_load_ms = measure(lambda: ort.InferenceSession(
        str(args.onnx), sess_options=options, providers=["CPUExecutionProvider"],
    ))
    rows = []
    with torch.inference_mode():
        for path in args.codes:
            row = run_case(path, load_codes(path), args.repeats, reference, candidate, args.max_abs, args.rms)
            rows.append(row)
            print(json.dumps({name: row[name] for name in (
                "frames", "median_ms", "ort_speedup", "max_abs", "rms", "parity",
            )}), flush=True)

    report = {
        "scope": "host CPU resident waveform decoder only, after a warmup for each input and engine",
        "host": platform.platform(), "affinity": sorted(os.sched_getaffinity(0)), "threads": args.threads,
        "torch_version": torch.__version__, "onnxruntime_version": ort.__version__, "repeats": args.repeats,
        "sample_rate": 24000, "max_abs_limit": args.max_abs, "rms_limit": args.rms,
        "models": {"executorch_sha256": sha256(args.pte), "onnx_sha256": sha256(args.onnx)},
        "initialization_ms": {"executorch_program": et_load_ms, "executorch_method": et_method_load_ms,
                              "onnxruntime_session": ort_load_ms}, "cases": rows,
    }
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, indent=2) + "\n")
    if not all(row["parity"] for row in rows):
        raise SystemExit("Waveform parity thresholds were exceeded")


if __name__ == "__main__":
    main()
