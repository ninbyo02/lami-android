#!/usr/bin/env python3
"""Measure Qwen3-TTS component parity and resident latency on LiteRT and ExecuTorch."""

import argparse
import hashlib
from importlib.metadata import version
import json
import os
from pathlib import Path
import platform
import statistics
import time

from ai_edge_litert.compiled_model import CompiledModel, HardwareAccelerator, Options, CpuOptions, GpuOptions
from ai_edge_litert.interpreter import Interpreter
from executorch.extension.pybindings import portable_lib
from executorch.runtime import Runtime
import numpy as np
import torch

from benchmark_qwen3_tts_onnx_code_predictor import selected_code


SAMPLES_PER_FRAME = 1920
CODEC_WINDOW = 64
CODEC_CONTEXT = 25


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def timed(run):
    started = time.perf_counter_ns()
    output = run()
    return output, (time.perf_counter_ns() - started) / 1e6


def compared_times(calls, repeats):
    outputs = {name: call() for name, call in calls.items()}
    times = {name: [] for name in calls}
    for trial in range(repeats):
        order = tuple(calls) if trial % 2 == 0 else tuple(reversed(calls))
        for name in order:
            _, duration = timed(calls[name])
            times[name].append(duration)
    return outputs, times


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


def check_pcm(pcm, frames):
    if (pcm.shape != (frames * SAMPLES_PER_FRAME,) or pcm.dtype != np.float32
            or not np.isfinite(pcm).all() or np.max(np.abs(pcm)) > 1.0
            or not np.any(np.abs(pcm) > 1e-5)):
        raise ValueError("Decoder returned invalid PCM")


def waveform_difference(reference, candidate):
    delta = candidate.astype(np.float64) - reference
    return {
        "max_abs": float(np.max(np.abs(delta))),
        "rms": float(np.sqrt(np.mean(delta ** 2))),
        "correlation": float(np.corrcoef(reference, candidate)[0, 1]),
    }


def benchmark_decoder(args, reference):
    model_options = Options(
        hardware_accelerators=HardwareAccelerator.CPU if args.accelerator == "cpu" else HardwareAccelerator.GPU,
        cpu_options=CpuOptions(num_threads=args.threads),
        gpu_options=GpuOptions(enforce_f32=True) if args.accelerator == "gpu" else None,
    )
    model, compile_ms = timed(lambda: CompiledModel.from_file(str(args.tflite), options=model_options))
    with model:
        fully_accelerated = model.is_fully_accelerated()
        inputs = model.create_input_buffers(0)
        outputs = model.create_output_buffers(0)
        if len(inputs) != 1 or len(outputs) != 1:
            raise ValueError("Expected a single-input, single-output LiteRT decoder")

        def litert_decode(codes):
            pieces = []
            for start, end, context in windows(codes.shape[-1]):
                padded = np.zeros((1, 16, CODEC_WINDOW), np.int32)
                padded[..., :end - start + context] = codes[..., start - context:end]
                inputs[0].write(padded)
                model.run_by_index(0, inputs, outputs)
                pcm = outputs[0].read(CODEC_WINDOW * SAMPLES_PER_FRAME, np.float32)
                pieces.append(pcm[context * SAMPLES_PER_FRAME:(end - start + context) * SAMPLES_PER_FRAME])
            return np.concatenate(pieces)

        def executorch_decode(codes):
            return reference.execute((torch.from_numpy(codes),))[0].numpy().reshape(-1).copy()

        cases = []
        for path in args.codes:
            codes = load_codes(path)
            frames = codes.shape[-1]
            calls = {
                "executorch_dynamic": lambda: executorch_decode(codes),
                "litert_fixed64": lambda: litert_decode(codes),
            }
            if frames < CODEC_WINDOW:
                padded_codes = np.pad(codes, ((0, 0), (0, 0), (0, CODEC_WINDOW - frames)))
                calls["executorch_fixed64_control"] = lambda: executorch_decode(padded_codes)[:frames * SAMPLES_PER_FRAME]
            waveforms, times = compared_times(calls, args.repeats)
            for pcm in waveforms.values():
                check_pcm(pcm, frames)
            parity = {name: waveform_difference(waveforms["executorch_dynamic"], waveforms[name])
                      for name in calls if name != "executorch_dynamic"}
            row = {
                "input": str(path), "codes_sha256": hashlib.sha256(codes.astype("<i8", copy=False).tobytes()).hexdigest(),
                "frames": frames, "audio_duration_ms": frames * 80,
                "median_ms": {name: statistics.median(values) for name, values in times.items()},
                "trials_ms": times, "parity": parity,
            }
            print(json.dumps({name: row[name] for name in ("frames", "median_ms", "parity")}), flush=True)
            cases.append(row)
    return {
        "scope": "host resident codec decoding; fixed64 LiteRT with right padding and 25-frame left context",
        "accelerator_requested": args.accelerator, "fully_accelerated": fully_accelerated,
        "litert_compile_ms": compile_ms, "cases": cases,
        "parity_passed": all(row["parity"]["litert_fixed64"]["max_abs"] <= args.max_abs
                             and row["parity"]["litert_fixed64"]["rms"] <= args.rms for row in cases),
    }


def windows(frames):
    start = 0
    while start < frames:
        context = min(start, CODEC_CONTEXT)
        end = min(frames, start + CODEC_WINDOW - context)
        yield start, end, context
        start = end


def benchmark_predictor(args, reference):
    captures = json.loads((args.capture_dir / "manifest.json").read_text())
    source_sha256 = captures["sha256"]["cp-stateless-fp32-cache32-et14.pte"]
    if sha256(args.pte) != source_sha256:
        raise ValueError("Capture refers to a different ExecuTorch code predictor")
    runner_model, load_ms = timed(lambda: Interpreter(model_path=str(args.tflite), num_threads=args.threads))
    runner_model.allocate_tensors()
    runner = runner_model.get_signature_runner()
    rotary = json.loads(args.rotary.read_text())
    heads = [np.memmap(args.rotary.parent / f"cp.head.{index}.f32",
                       dtype="<f4", mode="r", shape=(2048, 1024)) for index in range(15)]
    fixture = []
    for row in captures["records"]:
        with np.load(args.capture_dir / row["file"], allow_pickle=False) as saved:
            inputs = {name: saved[name].copy() for name in saved.files if name != "executorch_hidden"}
            expected = saved["executorch_hidden"].copy().reshape(-1)
        position = row["position"]
        keys = np.stack([inputs[f"kv_cache_k_{i}"].transpose(0, 2, 1, 3) for i in range(5)])
        values = np.stack([inputs[f"kv_cache_v_{i}"].transpose(0, 2, 1, 3) for i in range(5)])
        et_inputs = (
            torch.from_numpy(inputs["embeddings"]),
            torch.from_numpy(np.ascontiguousarray(keys)),
            torch.from_numpy(np.ascontiguousarray(values)),
            torch.tensor(rotary["rope_cos"][position], dtype=torch.float32).reshape(1, 1, 128),
            torch.tensor(rotary["rope_sin"][position], dtype=torch.float32).reshape(1, 1, 128),
            torch.from_numpy(inputs["mask"]),
            torch.tensor([position], dtype=torch.int64),
        )
        fixture.append((inputs, et_inputs, expected))
    if not fixture:
        raise ValueError("No captured predictor inputs")

    def executorch_replay():
        return [reference.execute(et_inputs)[0].numpy().reshape(-1).copy() for _, et_inputs, _ in fixture]

    def litert_replay():
        return [runner(**inputs)["hidden"].reshape(-1).copy() for inputs, _, _ in fixture]

    hidden, times = compared_times({"executorch": executorch_replay, "litert": litert_replay}, args.repeats)
    errors = []
    capture_errors = []
    sampled = 0
    mismatches = 0
    for row, (_, _, captured), baseline, candidate in zip(
        captures["records"], fixture, hidden["executorch"], hidden["litert"], strict=True
    ):
        if not np.isfinite(candidate).all():
            raise ValueError("LiteRT predictor returned nonfinite hidden values")
        denom = max(np.linalg.norm(baseline.astype(np.float64)), 1e-30)
        errors.append(float(np.linalg.norm(candidate.astype(np.float64) - baseline) / denom))
        capture_errors.append(float(np.linalg.norm(captured.astype(np.float64) - baseline) / denom))
        if (head := row["selected_head"]) is not None:
            draw = row["sampling_draw"]
            baseline_code = selected_code(heads[head], baseline, draw)
            if baseline_code != row["selected_code"]:
                raise ValueError("Replayed baseline did not reproduce the captured selected code")
            mismatches += selected_code(heads[head], candidate, draw) != baseline_code
            sampled += 1
    median = {name: statistics.median(values) / len(fixture) for name, values in times.items()}
    result = {
        "scope": "host resident code predictor only; teacher-forced inputs; sampler check outside timing",
        "steps": len(fixture), "litert_load_ms": load_ms, "median_ms_per_step": median,
        "trials_ms_per_replay": times, "max_hidden_relative_l2": max(errors),
        "max_baseline_vs_capture_relative_l2": max(capture_errors),
        "same_draw_code_comparisons": sampled, "same_draw_code_mismatches": mismatches,
    }
    print(json.dumps(result), flush=True)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pte", type=Path, required=True)
    parser.add_argument("--tflite", type=Path, required=True)
    parser.add_argument("--threads", type=int, default=2)
    parser.add_argument("--repeats", type=int, default=6)
    parser.add_argument("--report", type=Path, required=True)
    stage = parser.add_subparsers(dest="stage", required=True)
    decoder = stage.add_parser("decoder")
    decoder.add_argument("--codes", type=Path, action="append", required=True)
    decoder.add_argument("--accelerator", choices=("cpu", "gpu"), default="cpu")
    decoder.add_argument("--max-abs", type=float, default=1e-4)
    decoder.add_argument("--rms", type=float, default=1e-5)
    predictor = stage.add_parser("predictor")
    predictor.add_argument("--capture-dir", type=Path, required=True)
    predictor.add_argument("--rotary", type=Path, required=True)
    args = parser.parse_args()
    if args.threads < 1 or args.repeats < 2 or args.report.exists():
        parser.error("Invalid thread count or repeats, or report already exists")

    torch.set_num_threads(args.threads)
    torch.set_num_interop_threads(1)
    portable_lib._unsafe_reset_threadpool(args.threads)
    program, load_ms = timed(lambda: Runtime.get().load_program(args.pte))
    reference, method_ms = timed(lambda: program.load_method("forward"))
    with torch.inference_mode():
        result = benchmark_decoder(args, reference) if args.stage == "decoder" else benchmark_predictor(args, reference)
    report = {
        "host": platform.platform(), "affinity": sorted(os.sched_getaffinity(0)), "threads": args.threads,
        "litert_version": version("ai-edge-litert"), "executorch_version": version("executorch"),
        "executorch_program_load_ms": load_ms, "executorch_method_load_ms": method_ms,
        "executorch_sha256": sha256(args.pte), "litert_sha256": sha256(args.tflite), **result,
    }
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    if result.get("parity_passed") is False:
        raise SystemExit("Waveform parity thresholds were exceeded")


if __name__ == "__main__":
    main()
