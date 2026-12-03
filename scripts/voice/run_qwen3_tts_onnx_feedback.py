#!/usr/bin/env python3
"""Run LAMI's reviewed Japanese Qwen3-TTS feedback loop with optional ONNX stages."""

import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
from time import perf_counter
import wave

import numpy as np
import onnxruntime as ort
import torch
from executorch.extension.pybindings import portable_lib
from executorch.runtime import Runtime


PROGRAMS = {
    "stateless-28-int4-cache256-et14.pte": "talker",
    "cp-stateless-fp32-cache32-et14.pte": "predictor",
    "speech-decoder-dynamic-et14.pte": "decoder",
}


class OnnxProgram:
    def __init__(self, path):
        options = ort.SessionOptions()
        options.intra_op_num_threads = 2
        options.inter_op_num_threads = 1
        options.add_session_config_entry("session.intra_op.allow_spinning", "0")
        self.session = ort.InferenceSession(str(path), sess_options=options, providers=["CPUExecutionProvider"])
        self.input_names = tuple(item.name for item in self.session.get_inputs())

    def load_method(self, name):
        if name != "forward":
            raise ValueError(f"Unexpected Qwen method {name}")
        return self

    def execute(self, inputs):
        values = {name: tensor.numpy() for name, tensor in zip(self.input_names, inputs, strict=True)}
        return tuple(torch.from_numpy(array) for array in self.session.run(None, values))


class ReplayRuntime:
    def __init__(self, models):
        self.models = models
        self.initialization_ms = {}

    def get(self):
        return self

    def load_program(self, path):
        stage = PROGRAMS[path.name]
        started = perf_counter()
        program = OnnxProgram(self.models[stage]) if stage in self.models else Runtime.get().load_program(path)
        self.initialization_ms[stage] = (perf_counter() - started) * 1000
        return program


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def compare(baseline, candidate, index):
    filename = f"case-{index}"
    expected = np.load(baseline / f"{filename}-codes.npy", allow_pickle=False)
    measured = np.load(candidate / f"{filename}-codes.npy", allow_pickle=False)
    comparable = min(len(expected), len(measured))
    errors = np.argwhere(expected[:comparable] != measured[:comparable])
    result = {"identical_codes": np.array_equal(expected, measured),
              "first_different_code": errors[0].tolist() if len(errors) else None,
              "baseline_frames": len(expected), "candidate_frames": len(measured)}
    if not result["identical_codes"]:
        return result
    pcm = []
    for directory in (baseline, candidate):
        path = directory / f"{filename}.wav"
        if not path.exists():
            return result
        with wave.open(str(path), "rb") as wav:
            pcm.append(np.frombuffer(wav.readframes(wav.getnframes()), dtype="<i2"))
    difference = pcm[0].astype(np.float64) - pcm[1]
    result["wav_pcm16_max_abs"] = float(np.max(np.abs(difference)))
    result["wav_pcm16_rms"] = float(np.sqrt(np.mean(difference ** 2)))
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reference-validator", type=Path, required=True, help="Existing check_cp_full_feedback.py")
    parser.add_argument("--bundle", type=Path, required=True, help="Verified LAMI Qwen3-TTS bundle")
    parser.add_argument("--model", type=Path, required=True, help="Local Qwen3-TTS source checkpoint")
    parser.add_argument("--talker", type=Path)
    parser.add_argument("--predictor", type=Path)
    parser.add_argument("--decoder", type=Path)
    parser.add_argument("--text", action="append", required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    args = parser.parse_args()
    models = {stage: path for stage in ("talker", "predictor", "decoder") if (path := getattr(args, stage))}
    if not models:
        parser.error("at least one ONNX stage is required")
    args.output_dir.mkdir(parents=True, exist_ok=True)
    if any(args.output_dir.iterdir()):
        parser.error("--output-dir must be empty")
    os.environ["HF_HUB_OFFLINE"] = "1"
    os.environ["TRANSFORMERS_OFFLINE"] = "1"

    torch.set_num_interop_threads(1)
    portable_lib._unsafe_reset_threadpool(2)
    spec = importlib.util.spec_from_file_location("lami_feedback", args.reference_validator)
    validator = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(validator)
    results = {}
    for route, stages in (("executorch", {}), ("candidate", models)):
        runtime = ReplayRuntime(stages)
        validator.Runtime = runtime
        with torch.inference_mode():
            results[route] = validator.validate(
                args.bundle, args.model, args.text, candidate=None, output_dir=args.output_dir / route, max_frames=128,
            )
        results[route]["initialization_ms"] = runtime.initialization_ms
    report = {
        "scope": "host CPU text-to-PCM using reviewed host sampler; one pass per route, no Android AudioTrack",
        "threads": 2, "affinity": sorted(os.sched_getaffinity(0)), "onnxruntime_version": ort.__version__,
        "onnx_model_sha256": {stage: digest(path) for stage, path in models.items()}, "results": results,
        "comparison": [compare(args.output_dir / "executorch", args.output_dir / "candidate", i)
                       for i in range(len(args.text))],
    }
    for stage, path in models.items():
        external = path.with_suffix(path.suffix + ".data")
        if external.is_file():
            report["onnx_model_sha256"][f"{stage}_weights"] = digest(external)
    (args.output_dir / "report.json").write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n")
    if any(result["host_validation"] != "passed" for result in results.values()):
        raise SystemExit("A Qwen feedback run did not produce PCM")


if __name__ == "__main__":
    main()
