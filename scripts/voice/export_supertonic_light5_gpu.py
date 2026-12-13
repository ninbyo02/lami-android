#!/usr/bin/env python3
"""Export the parity-checked Light5 FP32 stages for an isolated GPU experiment.

Run `torch` in the frozen-model-port environment, then `litert` in the existing
LiteRT Torch conversion environment. Neither command trains or changes weights.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys
import time

from probe_supertonic_light5_gpu import VECTOR_INPUTS, VECTOR_SHA256, VOCODER_SHA256, load_module, parity, require, sha256, write_json


def validation_inputs(stage, values, data):
    """Exercise changing data at a fixed shape, including every denoising step."""
    import torch

    variants = []
    if stage == "vector_estimator":
        for step in range(1, 5):
            changed = list(values)
            changed[0] = torch.from_numpy(data["vector_steps"][step - 1].copy())
            changed[5] = torch.full_like(values[5], float(step))
            variants.append((f"step_{step}", tuple(changed)))
        changed = [value.clone() for value in values]
        changed[0] = changed[0] * 0.75 + 0.01
        changed[1] = changed[1] * 0.99
        changed[2] = changed[2] + 0.001
        changed[3][..., -2:] = 0
        changed[4][..., -2:] = 0
        variants.append(("changed_latent_embedding_style_and_masks", tuple(changed)))
    else:
        variants.append(("changed_latent", (values[0] * 0.75 + 0.01,)))
    return variants


def validate_capture(original, captured, variants):
    checks = {}
    for label, sample in variants:
        comparison = parity(captured(*sample).numpy(), original(*sample).numpy())
        require(comparison["passed"], f"Capture changed {label}: {comparison}")
        checks[label] = comparison
    return checks


def export_torch(args):
    import numpy as np
    import torch

    torch.set_num_threads(args.threads)
    loader = load_module("light5_export_port", args.model_port / "frozen_supertonic3.py")
    source = args.model_port / "models"
    require(sha256(source / "vector_estimator.onnx") == VECTOR_SHA256, "Vector source differs")
    require(sha256(source / "vocoder.onnx") == VOCODER_SHA256, "Vocoder source differs")
    models = {name: loader.load_frozen_graph(source / f"{name}.onnx", "cpu") for name in ("vector_estimator", "vocoder")}

    class Vector(torch.nn.Module):
        def __init__(self, graph):
            super().__init__()
            self.network = graph

        def forward(self, noisy_latent, text_emb, style_ttl, latent_mask, text_mask, current_step, total_step):
            return self.network(noisy_latent, text_emb, style_ttl, latent_mask, text_mask, current_step, total_step)

    class Vocoder(torch.nn.Module):
        def __init__(self, graph):
            super().__init__()
            self.network = graph

        def forward(self, latent):
            return self.network(latent)

    wrappers = {"vector_estimator": Vector(models["vector_estimator"]).eval(), "vocoder": Vocoder(models["vocoder"]).eval()}
    report = {"status": "running", "torch_version": torch.__version__, "training_performed": False,
              "capture": "static_controls", "shape_policy": "Fixed to each fixture; no dynamic-shape claim",
              "script_sha256": sha256(Path(__file__)),
              "static_controls_sha256": sha256(Path(__file__).with_name("supertonic_gpu_static.py")), "programs": []}
    write_json(args.output / "export.json", report)
    for fixture in sorted(args.fixtures.glob("*-inputs.npz")):
        case = fixture.name.removesuffix("-inputs.npz")
        if args.case and case not in args.case:
            continue
        with np.load(fixture) as data:
            for stage in args.stage or ("vector_estimator", "vocoder"):
                names = VECTOR_INPUTS if stage == "vector_estimator" else ("latent",)
                values = tuple(torch.from_numpy(data[name].copy()) for name in names) if stage == "vector_estimator" else (torch.from_numpy(data["vocoder_input"].copy()),)
                expected = data["vector_steps"][0] if stage == "vector_estimator" else data["pcm_fp32"].reshape(1, -1)
                model = wrappers[stage]
                print(f"Exporting {case}/{stage}", flush=True)
                begin = time.perf_counter()
                with torch.no_grad():
                    comparison = parity(model(*values).numpy(), expected)
                    require(comparison["passed"], f"Pre-export numerical mismatch: {comparison}")
                    variants = [("fixture", values), *validation_inputs(stage, values, data)]
                    from supertonic_gpu_static import specialize
                    original = model
                    network, specialization = specialize(original.network, values)
                    model = type(original)(network).eval()
                    validate_capture(original, model, variants)
                    program = torch.export.export(model, values, strict=False)
                    captured_checks = validate_capture(model, program.module(), variants)
                    exported = program.module()(*values).numpy()
                require(parity(exported, expected)["passed"], "Export changed inference output")
                target = args.output / f"{case}-{stage}.pt2"
                torch.export.save(program, target)
                row = {"case": case, "stage": stage, "program": target.name, "program_sha256": sha256(target),
                       "fixture": str(fixture.resolve()), "fixture_sha256": sha256(fixture),
                       "input_names": list(names), "input_shapes": [list(value.shape) for value in values],
                       "parity": comparison, "capture_checks": captured_checks,
                       "specialization": specialization,
                       "elapsed_seconds": time.perf_counter() - begin}
                report["programs"].append(row)
                write_json(args.output / "export.json", report)
                print(f"  saved {target.name}; parity passed", flush=True)
    report["status"] = "passed"
    write_json(args.output / "export.json", report)


def export_litert(args):
    import numpy as np
    import torch
    import litert_torch

    torch.set_num_threads(args.threads)
    source_report = json.loads((args.programs / "export.json").read_text())
    report = {"status": "running", "torch_version": torch.__version__, "litert_torch_version": litert_torch.__version__,
              "android_speedup_established": False, "models": []}
    write_json(args.output / "export.json", report)
    for row in source_report["programs"]:
        if args.case and row["case"] not in args.case or args.stage and row["stage"] not in args.stage:
            continue
        program_path = args.programs / row["program"]
        require(sha256(program_path) == row["program_sha256"], "Exported program differs")
        fixture = Path(row["fixture"])
        require(sha256(fixture) == row["fixture_sha256"], "Fixture differs")
        with np.load(fixture) as data:
            values = tuple(torch.from_numpy(data[name].copy()) for name in row["input_names"]) if row["stage"] == "vector_estimator" else (torch.from_numpy(data["vocoder_input"].copy()),)
            expected = data["vector_steps"][0] if row["stage"] == "vector_estimator" else data["pcm_fp32"].reshape(1, -1)
            program = torch.export.load(program_path)
            model = program.module()
            # Exported GraphModule.eval() is disabled by PyTorch. These graphs
            # already contain frozen inference ops; preserve that module flag.
            for module in model.modules():
                module.training = False
            print(f"Converting {row['case']}/{row['stage']} to LiteRT", flush=True)
            begin = time.perf_counter()
            edge_model = litert_torch.convert(model, values)
            target = args.output / f"{row['case']}-{row['stage']}.tflite"
            edge_model.export(str(target))
            actual = edge_model(*(value.numpy() for value in values))
            if isinstance(actual, (list, tuple)):
                require(len(actual) == 1, "Unexpected output count")
                actual = actual[0]
            actual = np.asarray(actual)
            comparison = parity(actual, expected)
            require(comparison["passed"], f"LiteRT CPU parity failed: {comparison}")
            record = dict(row, model=target.name, model_sha256=sha256(target), model_bytes=target.stat().st_size,
                          litert_cpu_parity=comparison, conversion_seconds=time.perf_counter() - begin)
            report["models"].append(record)
            write_json(args.output / "export.json", report)
            print(f"  saved {target.name}; LiteRT CPU parity passed", flush=True)
    report["status"] = "passed"
    write_json(args.output / "export.json", report)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for command in ("torch", "litert"):
        sub = commands.add_parser(command)
        sub.add_argument("--output", type=Path, required=True)
        sub.add_argument("--case", choices=("opening", "greeting", "appliance"), action="append")
        sub.add_argument("--stage", choices=("vector_estimator", "vocoder"), action="append")
        sub.add_argument("--threads", type=int, default=2)
        if command == "torch":
            sub.add_argument("--model-port", type=Path, required=True)
            sub.add_argument("--fixtures", type=Path, required=True)
        else:
            sub.add_argument("--programs", type=Path, required=True)
    args = parser.parse_args()
    require(not args.output.exists(), "Output already exists")
    args.output.mkdir(parents=True)

    def record_failure(kind, value, traceback):
        path = args.output / "export.json"
        report = json.loads(path.read_text()) if path.is_file() else {}
        report.update(status="failed", failure={"type": kind.__name__, "message": str(value)})
        write_json(path, report)
        sys.__excepthook__(kind, value, traceback)

    sys.excepthook = record_failure
    (export_torch if args.command == "torch" else export_litert)(args)


if __name__ == "__main__":
    main()
