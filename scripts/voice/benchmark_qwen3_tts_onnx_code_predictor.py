#!/usr/bin/env python3
"""Export and compare the FP32 Qwen3-TTS code predictor on captured voice inputs."""

import argparse
import hashlib
import importlib.util
import json
import math
import os
from pathlib import Path
from statistics import median
from time import perf_counter_ns

import numpy as np


INPUT_NAMES = ("hidden", "keys", "values", "cosine", "sine", "mask", "position")
OUTPUT_NAMES = ("next_hidden", "next_keys", "next_values")


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def export(args):
    import torch

    torch.set_num_threads(args.threads)
    torch.set_num_interop_threads(1)
    if args.output.exists():
        raise ValueError(f"Refusing to overwrite {args.output}")
    from qwen_tts import Qwen3TTSModel

    spec = importlib.util.spec_from_file_location("lami_cp_export", args.reference_exporter)
    exporter = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(exporter)
    qwen = Qwen3TTSModel.from_pretrained(
        str(args.model), local_files_only=True, device_map="cpu", dtype=torch.float32, attn_implementation="eager",
    )
    model = qwen.model.talker.code_predictor.model.eval()
    wrapper = exporter.StatelessCodePredictor(model).eval()
    hidden = torch.zeros(1, 1, 1024)
    keys = torch.zeros(5, 1, 8, 32, 128)
    cosine, sine = model.rotary_emb(hidden, torch.tensor([[0]]))
    mask = torch.full((1, 1, 1, 32), -1e9)
    mask[..., 0] = 0
    inputs = (hidden, keys, torch.zeros_like(keys), cosine, sine, mask, torch.tensor([0]))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with torch.no_grad():
        graph = torch.export.export(wrapper, inputs, strict=False)
        torch.onnx.export(graph, (), args.output, input_names=INPUT_NAMES, output_names=OUTPUT_NAMES,
                          opset_version=18, dynamo=True, external_data=False)
    print(f"Exported {args.output} ({args.output.stat().st_size} bytes, SHA-256 {sha256(args.output)})")


def read_fixtures(directory, bundle, *, case=None, frame=None):
    manifest = json.loads((directory / "manifest.json").read_text())
    config = json.loads((bundle / "voice-text-bundle.json").read_text())
    for row in manifest["records"]:
        if (case is not None and row["case"] != case) or (frame is not None and row["frame"] != frame):
            continue
        path = directory / row["file"]
        if sha256(path) != row["sha256"]:
            raise ValueError(f"Unexpected captured input hash: {path}")
        position = row["position"]
        with np.load(path, allow_pickle=False) as fixture:
            if fixture["input_ids"].shape != (1,) or fixture["input_ids"].item() != position:
                raise ValueError(f"Unexpected captured position: {path}")
            keys, values = [np.stack([fixture[f"kv_cache_{kind}_{layer}"].transpose(0, 2, 1, 3)
                                     for layer in range(5)]) for kind in ("k", "v")]
            args = (fixture["embeddings"], keys, values,
                    np.array(config["rope_cos"][position], dtype=np.float32)[None, None],
                    np.array(config["rope_sin"][position], dtype=np.float32)[None, None],
                    fixture["mask"], np.array([position], dtype=np.int64))
        yield row, tuple(np.ascontiguousarray(value) for value in args)


def measure(call):
    started = perf_counter_ns()
    result = call()
    return result, (perf_counter_ns() - started) / 1e6


def benchmark(args):
    import onnxruntime as ort
    import torch
    from executorch.extension.pybindings import portable_lib
    from executorch.runtime import Runtime

    torch.set_num_threads(args.threads)
    torch.set_num_interop_threads(1)
    if args.report.exists():
        raise ValueError(f"Refusing to overwrite {args.report}")
    pte = args.bundle / "cp-stateless-fp32-cache32-et14.pte"
    manifest = json.loads((args.capture / "manifest.json").read_text())
    pte_sha = sha256(pte)
    if pte_sha != manifest["sha256"][pte.name]:
        raise ValueError("Capture references a different FP32 ExecuTorch code predictor")
    portable_lib._unsafe_reset_threadpool(args.threads)
    program = Runtime.get().load_program(pte)
    reference = program.load_method("forward")
    options = ort.SessionOptions()
    options.intra_op_num_threads = args.threads
    options.inter_op_num_threads = 1
    options.add_session_config_entry("session.intra_op.allow_spinning", "0")
    candidate = ort.InferenceSession(str(args.onnx), sess_options=options, providers=["CPUExecutionProvider"])
    fixtures = list(read_fixtures(args.capture, args.bundle))
    calls = {
        "executorch": lambda values: tuple(tensor.numpy().copy() for tensor in reference.execute(
            tuple(torch.from_numpy(array) for array in values))),
        "onnxruntime": lambda values: candidate.run(list(OUTPUT_NAMES), dict(zip(INPUT_NAMES, values))),
    }
    rows = []
    with torch.inference_mode():
        for call in calls.values():
            call(fixtures[0][1])
        for index, (row, values) in enumerate(fixtures):
            output = {}
            times = {}
            order = tuple(calls) if index % 2 == 0 else tuple(reversed(calls))
            for name in order:
                output[name], times[name] = measure(lambda: calls[name](values))
            maxima = {}
            for name, expected, actual in zip(OUTPUT_NAMES, output["executorch"], output["onnxruntime"], strict=True):
                if expected.shape != actual.shape or not np.isfinite(actual).all():
                    raise ValueError(f"Invalid {name} output from ORT")
                maxima[name] = float(np.max(np.abs(expected.astype(np.float64) - actual)))
            rows.append({"capture": row["file"], "timings_ms": times, "max_abs": maxima})
    medians = {name: median(row["timings_ms"][name] for row in rows) for name in calls}
    max_abs = {name: max(row["max_abs"][name] for row in rows) for name in OUTPUT_NAMES}
    report = {
        "scope": "host CPU FP32 stateless code predictor forward only on real captured per-step inputs",
        "threads": args.threads, "affinity": sorted(os.sched_getaffinity(0)), "onnxruntime_version": ort.__version__,
        "capture_sha256": sha256(args.capture / "manifest.json"),
        "executorch_sha256": pte_sha, "onnx_sha256": sha256(args.onnx),
        "median_ms": medians, "ort_speedup": medians["executorch"] / medians["onnxruntime"],
        "max_abs": max_abs, "rows": rows,
    }
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps({key: val for key, val in report.items() if key != "rows"}, indent=2))


def prepare_qnn(args):
    import onnxruntime as ort

    fixtures = list(read_fixtures(args.capture, args.bundle, case=args.case, frame=args.frame))
    if [row["position"] for row, _ in fixtures] != list(range(16)):
        raise ValueError("Expected one complete captured frame with positions 0–15")
    options = ort.SessionOptions()
    options.intra_op_num_threads = args.threads
    options.inter_op_num_threads = 1
    session = ort.InferenceSession(str(args.onnx), sess_options=options, providers=["CPUExecutionProvider"])
    input_shapes = {
        "hidden": (1, 1, 1024), "keys": (5, 1, 8, 32, 128), "values": (5, 1, 8, 32, 128),
        "cosine": (1, 1, 128), "sine": (1, 1, 128), "mask": (1, 1, 1, 32), "position": (1,),
    }
    output_shapes = {name: input_shapes[name.removeprefix("next_")] for name in OUTPUT_NAMES}
    if not args.device_input_dir.startswith("/") or any(character.isspace() for character in args.device_input_dir):
        raise ValueError("QNN device input directory must be absolute and contain no whitespace")
    out = args.output_dir.resolve()
    out.mkdir(parents=True)
    local_lines, device_lines, positions = [], [], []
    for row, values in fixtures:
        position = row["position"]
        directory = Path(f"position-{position:02d}")
        (out / directory).mkdir()
        tensors = dict(zip(INPUT_NAMES, values, strict=True))
        for name, array in tensors.items():
            dtype = np.dtype("<i8" if name == "position" else "<f4")
            if array.shape != input_shapes[name] or array.dtype != dtype or not np.isfinite(array).all():
                raise ValueError(f"Unexpected {name} tensor at position {position}")
            array.tofile(out / directory / f"{name}.raw")
        outputs = session.run(list(OUTPUT_NAMES), tensors)
        references = {}
        for name, output in zip(OUTPUT_NAMES, outputs, strict=True):
            if output.shape != output_shapes[name] or output.dtype != np.float32 or not np.isfinite(output).all():
                raise ValueError(f"Unexpected ORT {name} reference at position {position}")
            file = directory / f"ort-{name}.raw"
            output.astype("<f4", copy=False).tofile(out / file)
            references[name] = {"file": str(file), "shape": list(output.shape), "sha256": sha256(out / file)}
        for root, lines in ((str(out), local_lines), (args.device_input_dir, device_lines)):
            lines.append(" ".join(f"{name}:={root}/{directory}/{name}.raw" for name in INPUT_NAMES))
        cache_inputs = {name: sha256(out / directory / f"{name}.raw") for name in ("keys", "values")}
        positions.append({"position": position, "capture": row["file"], "reference": references,
                          "input_cache_sha256": cache_inputs})
    for name, lines in (("inputs-host.txt", local_lines), ("inputs-device.txt", device_lines)):
        (out / name).write_text("\n".join(lines) + "\n")
    manifest = {
        "case": args.case, "frame": args.frame, "capture_sha256": sha256(args.capture / "manifest.json"),
        "onnx_sha256": sha256(args.onnx), "positions": positions,
    }
    (out / "fixture.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"Prepared {len(positions)} captured positions and ORT CPU reference tensors in {out}")


def compare_qnn(args):
    manifest = json.loads((args.fixture / "fixture.json").read_text())
    sampling = {}
    if args.capture is not None:
        capture_path = args.capture / "manifest.json"
        if sha256(capture_path) != manifest["capture_sha256"]:
            raise ValueError("Code predictor capture manifest hash mismatch")
        capture = json.loads(capture_path.read_text())
        for row in capture["records"]:
            if row["case"] != manifest["case"] or row["frame"] != manifest["frame"]:
                continue
            head_index = row["selected_head"]
            if head_index is None:
                continue
            head = args.bundle / f"cp.head.{head_index}.f32"
            if sha256(head) != capture["sha256"][head.name]:
                raise ValueError(f"Code predictor sampler head hash mismatch: {head}")
            weights = np.memmap(head, dtype="<f4", mode="r", shape=(2048, 1024))
            sampling[row["position"]] = (weights, row["sampling_draw"], row["selected_code"])
    rows = []
    for row in manifest["positions"]:
        position = row["position"]
        errors, cache_changes = {}, {}
        sampled_codes = None
        for name, expected in row["reference"].items():
            reference = args.fixture / expected["file"]
            if sha256(reference) != expected["sha256"]:
                raise ValueError(f"Reference hash mismatch: {reference}")
            actual = np.fromfile(args.output / f"Result_{position}" / f"{name}.raw", dtype="<f4")
            baseline = np.fromfile(reference, dtype="<f4")
            if baseline.size != np.prod(expected["shape"]) or actual.size != baseline.size or not np.isfinite(actual).all():
                raise ValueError(f"Invalid QNN {name} tensor at position {position}")
            delta = actual.astype(np.float64) - baseline
            denominator = np.linalg.norm(baseline.astype(np.float64))
            errors[name] = {
                "max_abs": float(np.max(np.abs(delta))), "rmse": float(np.sqrt(np.mean(delta ** 2))),
                "relative_l2": float(np.linalg.norm(delta) / denominator) if denominator else None,
            }
            if name == "next_hidden" and position in sampling:
                weights, draw, expected_code = sampling[position]
                sampled_codes = {"capture": expected_code, "ort_cpu": selected_code(weights, baseline, draw),
                                 "qnn": selected_code(weights, actual, draw)}
            if name in ("next_keys", "next_values"):
                input_name = name.removeprefix("next_")
                input_path = reference.with_name(f"{input_name}.raw")
                hashes = row.get("input_cache_sha256")
                if hashes is not None and sha256(input_path) != hashes[input_name]:
                    raise ValueError(f"Input cache hash mismatch: {input_path}")
                original = np.fromfile(input_path, dtype="<f4").reshape(expected["shape"])
                updated = actual.reshape(expected["shape"])
                unchanged = (slice(None), slice(None), slice(None), np.arange(original.shape[3]) != position)
                cache_changes[name] = float(np.max(np.abs(updated[unchanged] - original[unchanged])))
        rows.append({"position": position, "errors": errors, "outside_position_cache_max_abs": cache_changes,
                     "sampled_codes": sampled_codes})
    report = {
        "scope": "teacher-forced fixed-input Code Predictor versus ORT CPU; no feedback or audio synthesis",
        "case": manifest["case"], "frame": manifest["frame"],
        "fixture_sha256": sha256(args.fixture / "fixture.json"),
        "maximum_abs": {name: max(row["errors"][name]["max_abs"] for row in rows) for name in OUTPUT_NAMES},
        "outside_position_cache_max_abs": {
            name: max(row["outside_position_cache_max_abs"][name] for row in rows)
            for name in ("next_keys", "next_values")
        },
        "rows": rows,
    }
    if sampling:
        codes = [row["sampled_codes"] for row in rows if row["sampled_codes"] is not None]
        report["sampled_codes"] = {"comparisons": len(codes),
                                   "ort_cpu_vs_capture_mismatches": sum(code["ort_cpu"] != code["capture"] for code in codes),
                                   "qnn_vs_capture_mismatches": sum(code["qnn"] != code["capture"] for code in codes),
                                   "qnn_vs_ort_cpu_mismatches": sum(code["qnn"] != code["ort_cpu"] for code in codes)}
    with args.report.open("x", encoding="utf-8") as output:
        json.dump(report, output, indent=2, allow_nan=False)
        output.write("\n")
    print(json.dumps({name: report[name] for name in ("maximum_abs", "sampled_codes") if name in report}, indent=2))


def selected_code(weights, hidden, draw):
    logits = np.cumsum(weights * hidden.reshape(1, -1), axis=1, dtype=np.float32)[:, -1]
    ranked = sorted(range(logits.size), key=lambda token: (-float(logits[token]), token))[:50]
    peak = float(logits[ranked[0]]) / 0.9
    scores = [math.exp(float(logits[token]) / 0.9 - peak) for token in ranked]
    target = draw * sum(scores)
    cumulative = 0.0
    for token, score in zip(ranked, scores, strict=True):
        cumulative += score
        if target < cumulative:
            return token
    return ranked[-1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    build = actions.add_parser("export")
    build.add_argument("--model", type=Path, required=True, help="Local Qwen3-TTS model checkpoint")
    build.add_argument("--reference-exporter", type=Path, required=True, help="Existing export_cp_cache.py")
    build.add_argument("--output", type=Path, required=True)
    build.set_defaults(threads=2, run=export)
    replay = actions.add_parser("benchmark")
    replay.add_argument("--capture", type=Path, required=True)
    replay.add_argument("--bundle", type=Path, required=True)
    replay.add_argument("--onnx", type=Path, required=True)
    replay.add_argument("--threads", type=int, default=2)
    replay.add_argument("--report", type=Path, required=True)
    replay.set_defaults(run=benchmark)
    prepare = actions.add_parser("qnn-prepare", help="Prepare a captured frame for QNN and compute the ORT CPU reference")
    for name in ("capture", "bundle", "onnx", "output-dir"):
        prepare.add_argument(f"--{name}", type=Path, required=True)
    prepare.add_argument("--case", type=int, default=0)
    prepare.add_argument("--frame", type=int, default=16)
    prepare.add_argument("--threads", type=int, default=2)
    prepare.add_argument("--device-input-dir", default="/data/local/tmp/lami-qwen-cp/fixture")
    prepare.set_defaults(run=prepare_qnn)
    compare = actions.add_parser("qnn-compare", help="Compare QNN output tensors with the prepared ORT CPU reference")
    for name in ("fixture", "output", "report"):
        compare.add_argument(f"--{name}", type=Path, required=True)
    compare.add_argument("--capture", type=Path)
    compare.add_argument("--bundle", type=Path)
    compare.set_defaults(threads=2, run=compare_qnn)
    args = parser.parse_args()
    if args.threads < 1:
        parser.error("threads must be positive")
    if args.action == "qnn-compare" and (args.capture is None) != (args.bundle is None):
        parser.error("Pass both --capture and --bundle to compare sampled codes")
    args.run(args)


if __name__ == "__main__":
    main()
