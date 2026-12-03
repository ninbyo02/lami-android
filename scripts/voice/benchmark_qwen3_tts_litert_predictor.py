#!/usr/bin/env python3
"""Replay captured LAMI Code Predictor steps with verified LiteRT CPU or GPU placement."""

import argparse
from importlib.metadata import version
import json
from pathlib import Path
import platform
from statistics import median
from time import perf_counter_ns

from ai_edge_litert.compiled_model import CompiledModel, CpuOptions, GpuOptions, HardwareAccelerator, Options
from ai_edge_litert import schema_py_generated as schema
import numpy as np

from benchmark_qwen3_tts_onnx_code_predictor import read_fixtures, selected_code, sha256


def elapsed(start):
    return (perf_counter_ns() - start) / 1e6


def load_capture(args):
    manifest = json.loads((args.capture / "manifest.json").read_text())
    heads = {}
    fixtures = []
    for row, inputs in read_fixtures(args.capture, args.bundle, case=args.case, frame=args.frame):
        embeddings, keys, values, cosine, sine, mask, _ = inputs
        position = row["position"]
        if (index := row["selected_head"]) is not None and index not in heads:
            path = args.bundle / f"cp.head.{index}.f32"
            if sha256(path) != manifest["sha256"][path.name]:
                raise ValueError(f"Invalid capture head: {path}")
            heads[index] = np.memmap(path, dtype="<f4", mode="r", shape=(2048, 1024))
        write_mask = np.zeros((1, 1, 32, 1), np.float32)
        write_mask[0, 0, position, 0] = 1.0
        with np.load(args.capture / row["file"], allow_pickle=False) as saved:
            expected = saved["executorch_hidden"].reshape(-1).copy()
        fixtures.append((row, {"embeddings": embeddings, "cosine": cosine.reshape(1, 1, 1, 128),
                              "sine": sine.reshape(1, 1, 1, 128), "mask": mask, "write_mask": write_mask,
                              **{f"kv_cache_{kind}_{i}": cache[i]
                                 for kind, cache in (("k", keys), ("v", values)) for i in range(len(cache))}}, expected))
    if not fixtures or (args.resident_cache and [row["position"] for row, _, _ in fixtures] != list(range(16))):
        raise ValueError("Expected captured steps; resident-cache mode needs one full 16-step frame")
    return fixtures, heads


def make_buffers(model, signature, names, kind):
    allocate = model.create_input_buffer_by_name if kind == "input" else model.create_output_buffer_by_name
    return {name: allocate(signature, name) for name in names}


def stage_fixture(args, fixtures):
    import mmap

    row, example, expected = capture_position(fixtures, args.stage_position)
    with args.model.open("rb") as source, mmap.mmap(source.fileno(), 0, access=mmap.ACCESS_READ) as mapping:
        flatbuffer = schema.Model.GetRootAsModel(mapping)
        signature = flatbuffer.SignatureDefs(0)
        graph = flatbuffer.Subgraphs(signature.SubgraphIndex())

        def tensors(direction):
            get = signature.Inputs if direction == "input" else signature.Outputs
            size = signature.InputsLength() if direction == "input" else signature.OutputsLength()
            fields = {}
            for index in range(size):
                binding = get(index)
                tensor = graph.Tensors(binding.TensorIndex())
                if tensor.Type() != schema.TensorType.FLOAT32:
                    raise ValueError("The standalone predictor fixture requires FP32 input and output tensors")
                fields[binding.TensorIndex()] = {"name": binding.Name().decode(), "shape": tensor.ShapeAsNumpy().tolist()}
            order = graph.InputsAsNumpy() if direction == "input" else graph.OutputsAsNumpy()
            return [fields[index] for index in order]

        input_fields, output_fields = tensors("input"), tensors("output")
        signature_key = signature.SignatureKey().decode()
    args.stage_device.mkdir(parents=True, exist_ok=False)
    packed = args.stage_device / "input.f32le"
    with packed.open("xb") as stream:
        for field in input_fields:
            value = example[field["name"]]
            if value.shape != tuple(field["shape"]) or value.dtype != np.float32:
                raise ValueError(f"Invalid capture input shape or type: {field['name']}")
            stream.write(value.astype("<f4", copy=False).tobytes())
    expected.astype("<f4", copy=False).tofile(args.stage_device / "reference-hidden.f32le")
    report = {"model_sha256": sha256(args.model), "input_sha256": sha256(packed), "signature": signature_key,
              "inputs": input_fields, "outputs": output_fields, "capture": row["file"], "capture_sha256": row["sha256"]}
    if row["selected_head"] is not None:
        report["sampling"] = {name: row[name] for name in ("selected_head", "sampling_draw", "selected_code")}
    (args.stage_device / "fixture.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report, indent=2))


def capture_position(fixtures, position):
    for item in fixtures:
        if item[0]["position"] == position:
            return item
    raise ValueError(f"Capture has no step at position {position}")


def compare_device_output(args, fixtures, heads):
    staged = json.loads((args.compare_device / "fixture.json").read_text())
    row, example, expected = capture_position(fixtures, args.stage_position)
    if staged["model_sha256"] != sha256(args.model) or staged["capture_sha256"] != row["sha256"]:
        raise ValueError("Staged device model or input does not match the capture")
    actual = np.fromfile(args.device_output, dtype="<f4")
    offset = 0
    results = {}
    for field in staged["outputs"]:
        size = int(np.prod(field["shape"]))
        value = actual[offset:offset + size]
        if value.size != size or not np.isfinite(value).all():
            raise ValueError(f"Invalid or incomplete device output for {field['name']}")
        results[field["name"]] = value.reshape(field["shape"])
        offset += size
    if offset != actual.size:
        raise ValueError("Device output has trailing samples")
    hidden = results.pop("hidden").reshape(-1)
    error = hidden.astype(np.float64) - expected
    unchanged = np.arange(32) != args.stage_position
    cache_error = max(float(np.max(np.abs(cache[:, :, unchanged, :] - example[name][:, :, unchanged, :])))
                      for name, cache in results.items())
    sampled = None
    if (index := row["selected_head"]) is not None:
        sampled = selected_code(heads[index], hidden, row["sampling_draw"])
    return {"position": args.stage_position, "hidden_max_abs": float(np.max(np.abs(error))),
            "hidden_relative_l2": float(np.linalg.norm(error) / np.linalg.norm(expected.astype(np.float64))),
            "outside_position_cache_max_abs": cache_error, "expected_code": row.get("selected_code"),
            "device_code": sampled, "model_sha256": staged["model_sha256"],
            "device_output_sha256": sha256(args.device_output)}


def benchmark(args, fixtures, heads):
    is_gpu = args.backend == "gpu"
    options = Options(hardware_accelerators=HardwareAccelerator.GPU if is_gpu else HardwareAccelerator.CPU,
                      cpu_options=CpuOptions(num_threads=args.threads),
                      gpu_options=GpuOptions(enforce_f32=args.gpu_compute == "fp32") if is_gpu else None)
    started = perf_counter_ns()
    with CompiledModel.from_file(str(args.model), options=options) as model:
        compile_ms = elapsed(started)
        fully_accelerated = model.is_fully_accelerated()
        if is_gpu and not fully_accelerated:
            raise RuntimeError("LiteRT did not fully delegate this predictor to the GPU")
        signature, = model.get_signature_list()
        spec = model.get_signature_list()[signature]
        cache_names = set(fixtures[0][1]) - {"embeddings", "cosine", "sine", "mask", "write_mask"}
        if set(spec["inputs"]) != set(fixtures[0][1]) or set(spec["outputs"]) != cache_names | {"hidden"}:
            raise ValueError("Unexpected Code Predictor model signature")
        inputs = make_buffers(model, signature, spec["inputs"], "input")
        outputs = make_buffers(model, signature, spec["outputs"], "output")
        # Alternate distinct cache allocations so one run cannot overwrite its own inputs.
        feedback = make_buffers(model, signature, sorted(cache_names), "output") if args.resident_cache else None

        def replay(collect):
            result = []
            previous = None
            for row, example, _ in fixtures:
                run_inputs = inputs.copy()
                for name, data in example.items():
                    if previous is not None and name in cache_names:
                        run_inputs[name] = previous[name]
                    else:
                        inputs[name].write(data)
                run_outputs = outputs
                if feedback is not None and row["position"] % 2:
                    run_outputs = {"hidden": outputs["hidden"], **feedback}
                model.run_by_name(signature, run_inputs, run_outputs)
                hidden = run_outputs["hidden"].read(1024, np.float32)
                if not np.isfinite(hidden).all():
                    raise RuntimeError(f"Nonfinite Code Predictor output at position {row['position']}")
                if collect:
                    for name in cache_names:
                        original = example[name]
                        cache = run_outputs[name].read(original.size, np.float32).reshape(original.shape)
                        if not np.isfinite(cache).all():
                            raise RuntimeError(f"Nonfinite cache output {name} at position {row['position']}")
                    result.append(hidden)
                if feedback is not None:
                    previous = run_outputs
            return result

        started = perf_counter_ns()
        hidden_states = replay(True)
        checked_replay_ms = elapsed(started)
        trials = []
        for _ in range(args.repeats):
            started = perf_counter_ns()
            replay(False)
            trials.append(elapsed(started))
    errors = []
    sampled = []
    for (row, _, expected), hidden in zip(fixtures, hidden_states, strict=True):
        errors.append(float(np.linalg.norm(hidden.astype(np.float64) - expected) /
                            max(np.linalg.norm(expected.astype(np.float64)), 1e-30)))
        if (index := row["selected_head"]) is not None:
            draw = row["sampling_draw"]
            reference = selected_code(heads[index], expected, draw)
            if reference != row["selected_code"]:
                raise ValueError("Reference hidden state did not reproduce captured sampling")
            sampled.append({"position": row["position"], "reference": reference,
                            "candidate": selected_code(heads[index], hidden, draw)})
    return {"scope": "captured embeddings; host LiteRT step including host input write and synchronous hidden read",
            "host": platform.platform(), "litert": version("ai-edge-litert"), "backend": args.backend,
            "gpu_compute": args.gpu_compute if is_gpu else None, "fully_accelerated": fully_accelerated,
            "cache_mode": "buffer_feedback" if args.resident_cache else "capture_replay",
            "compile_ms": compile_ms, "steps": len(fixtures), "checked_replay_ms": checked_replay_ms,
            "timed_replay_ms": trials, "median_ms_per_step": median(trials) / len(fixtures),
            "max_hidden_relative_l2": max(errors), "same_draw_code_comparisons": len(sampled),
            "same_draw_code_mismatches": sum(row["reference"] != row["candidate"] for row in sampled),
            "same_draw_codes": sampled, "model_sha256": sha256(args.model),
            "capture_manifest_sha256": sha256(args.capture / "manifest.json")}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("model", "capture", "bundle"):
        parser.add_argument(f"--{name}", type=Path, required=True)
    actions = parser.add_mutually_exclusive_group(required=True)
    actions.add_argument("--backend", choices=("cpu", "gpu"))
    actions.add_argument("--stage-device", type=Path, help="Write a packed input for the native Android probe")
    actions.add_argument("--compare-device", type=Path, help="Compare packed output against a staged device fixture")
    parser.add_argument("--device-output", type=Path)
    parser.add_argument("--stage-position", type=int, choices=range(16), default=1)
    parser.add_argument("--report", type=Path)
    parser.add_argument("--gpu-compute", choices=("fp32", "auto"), default="fp32")
    parser.add_argument("--case", type=int, default=0)
    parser.add_argument("--frame", type=int, default=0)
    parser.add_argument("--threads", type=int, default=2)
    parser.add_argument("--repeats", type=int, default=5)
    parser.add_argument("--resident-cache", action="store_true")
    args = parser.parse_args()
    if ((not args.stage_device and (args.report is None or args.report.exists())) or
            (args.compare_device is not None) != (args.device_output is not None) or
            args.threads < 1 or args.repeats < 2):
        parser.error("Expected a new report and positive thread and repeat counts")
    fixtures, heads = load_capture(args)
    if args.stage_device:
        stage_fixture(args, fixtures)
        return
    result = compare_device_output(args, fixtures, heads) if args.compare_device else benchmark(args, fixtures, heads)
    rendered = json.dumps(result, indent=2, allow_nan=False)
    with args.report.open("x") as report:
        report.write(rendered + "\n")
    print(rendered)


if __name__ == "__main__":
    main()
