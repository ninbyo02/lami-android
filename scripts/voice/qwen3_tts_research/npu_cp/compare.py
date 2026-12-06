"""Evaluate HTP body with independent seed-stream code checking and state error."""
import argparse
import csv
import importlib.util
import json
from pathlib import Path
from collections import defaultdict

import numpy as np

parser = argparse.ArgumentParser()
parser.add_argument("mode")
parser.add_argument("--reference-root",type=Path,required=True)
parser.add_argument("--source",type=Path,required=True)
parser.add_argument("heads", type=Path)
parser.add_argument("--ort", action="store_true")
parser.add_argument("--vendor", action="store_true")
parser.add_argument("--ort-model", default="cp-delta16.onnx")
args = parser.parse_args()
root = args.reference_root.resolve(strict=True)
spec = importlib.util.spec_from_file_location("measure", Path(__file__).resolve().with_name("replay_sample.py"))
measure = importlib.util.module_from_spec(spec)
spec.loader.exec_module(measure)
meta = json.loads((root / "heldout/inputs.json").read_text())
rows = len(meta)
states_path = root / "heldout/replay-teacher.f32"
teacher = np.fromfile(states_path, dtype="<f4").reshape(rows, 11264)
dtype = np.dtype([("logits", "<f4", 2048), ("token", "<i4")])
frames = [meta[offset]["packed_frame"] for offset in range(0, rows, 16)]
reference = np.fromfile(root / "teacher.tokens.bin", dtype=dtype).reshape(-1, 15)
draws = measure.java_draws(reference.shape[0])
target = reference["token"][frames]
for frame in frames:
    scores = reference["logits"][frame]
    assert [measure.sample_scores(row, draw) for row, draw in zip(scores, draws[frame], strict=True)] == reference["token"][frame].tolist()

def comparison(candidate):
    assert candidate.shape == teacher.shape and np.isfinite(candidate).all()
    report = {}
    for label, start, end in (("hidden", 0, 1024), ("keys", 1024, 6144), ("values", 6144, 11264)):
        truth, actual = teacher[:, start:end], candidate[:, start:end]
        delta = actual - truth
        relative = np.linalg.norm(delta, axis=1) / np.linalg.norm(truth, axis=1)
        denom = np.linalg.norm(actual, axis=1) * np.linalg.norm(truth, axis=1)
        with_nonzero_denom = denom > 0.0
        cosine = np.sum(actual * truth, axis=1)[with_nonzero_denom] / denom[with_nonzero_denom]
        report[label] = {"max_abs": float(np.max(np.abs(delta))),
                         "relative_l2_median": float(np.median(relative)),
                         "relative_l2_max": float(np.max(relative)),
                         "min_cosine": float(np.min(cosine)) if cosine.size else None,
                         "zero_candidate_rows": int(np.sum(np.linalg.norm(actual, axis=1) == 0.0))}
    matches = np.zeros_like(target, dtype=np.bool_)
    for head in range(15):
        weights = np.memmap(args.heads / f"cp.head.{head}.f32", mode="r", dtype="<f4", shape=(2048, 1024))
        logits = candidate[head + 1::16, :1024] @ weights.T
        proposals = [measure.sample_scores(logits[i], draws[f, head]) for i, f in enumerate(frames)]
        matches[:, head] = np.asarray(proposals) == target[:, head]
    report["sampled_codes_match"] = int(matches.sum())
    report["samples"] = int(target.size)
    report["match_by_frame"] = matches.sum(axis=1).tolist()
    report["match_by_head"] = matches.sum(axis=0).tolist()
    return report

if args.ort:
    import onnxruntime as ort
    options = ort.SessionOptions()
    options.intra_op_num_threads = 4
    options.inter_op_num_threads = 1
    session = ort.InferenceSession(str(root / args.ort_model),
                                   providers=["CPUExecutionProvider"], sess_options=options)
    output = []
    for line in (root / "heldout/input-list.txt").read_text().splitlines():
        tensors = {}
        for specifier, input_ in zip(line.split(), session.get_inputs(), strict=True):
            name, raw = specifier.split(":=")
            assert input_.name == name
            tensors[name] = np.fromfile(raw, dtype="<f4").reshape(input_.shape)
        output.append(np.concatenate([tensor.ravel() for tensor in session.run(None, tensors)]))
    report = {"ort": comparison(np.stack(output))}
elif args.vendor:
    profile = root / args.mode / "vendor"
    output = profile / "output"
    data = []
    residual_only = args.mode == "w8a16-residual"
    calls_per_frame = 15 if residual_only else 16
    vendor_rows = rows // 16 * calls_per_frame
    for index in range(rows):
        if residual_only and index % 16 == 0:
            directory = root / "fp16/vendor/output" / f"Result_{index}"
        else:
            vendor_index = index - index // 16 - 1 if residual_only else index
            directory = output / f"Result_{vendor_index}"
        data.append(np.concatenate([
            np.fromfile(directory / f"{name}.raw", dtype="<f4")
            for name in ("next_hidden", "next_keys", "next_values")]))
    report = {"forced": comparison(np.stack(data)), "benchmark_calls_per_frame": calls_per_frame}
    if residual_only:
        report["scope"] = "FP16 output at position 0, W8A16 outputs and timed calls only at positions 1–15; all fixed teacher KV"
        report["w8a16_zero_hidden_rows"] = int((np.linalg.norm(np.stack(data).reshape(-1,16,11264)[:,1:,:1024], axis=-1) == 0).sum())
    groups = defaultdict(list)
    init = defaultdict(list)
    for entry in csv.reader((profile / "profile.csv").open()):
        if len(entry) != 7 or entry[3].strip() != "US":
            continue
        stage, source = entry[1].strip(), entry[4].strip()
        label = entry[6].strip() if source == "BACKEND" else source
        if stage == "EXECUTE":
            groups[label].append(int(entry[2]) / 1000)
        if stage == "INIT":
            init[label].append(int(entry[2]) / 1000)
    assert len(groups["NETRUN"]) == len(groups["Accelerator (execute) time"]) == vendor_rows * 2
    report["init_ms"] = init
    for label, samples in groups.items():
        assert len(samples) == vendor_rows * 2
        warm = np.asarray(samples[vendor_rows:])
        report[label] = {"first_ms": samples[0], "warm_median_ms": float(np.median(warm)),
                         "warm_p95_ms": float(np.quantile(warm, .95)),
                         "warm_frame_median_ms": float(np.median(warm.reshape(-1,calls_per_frame).sum(axis=1)))}
else:
    source = args.source.resolve(strict=True)
    timings = list(csv.DictReader((source / "result.csv").open()))
    assert len(timings) == rows * 2 * len({r["repeat"] for r in timings})
    report = {"positions": rows, "frame_ids": frames, "first_step_ms": float(timings[0]["step_ms"])}
    for key, value in (("forced", "0"), ("stateful", "1")):
        report[key] = comparison(np.fromfile(source / f"result.{key}.f32", dtype="<f4").reshape(rows, 11264))
        warm = [row for row in timings if row["mode"] == value and row["repeat"] != "0"]
        for metric in ("graph_ms", "step_ms"):
            times = np.asarray([float(row[metric]) for row in warm])
            report[key][metric] = {"median": float(np.median(times)), "p95": float(np.quantile(times, .95))}
        times = np.asarray([float(row["step_ms"]) for row in warm]).reshape(-1, 16).sum(axis=1)
        report[key]["frame_body_ms"] = {"median": float(np.median(times)), "p95": float(np.quantile(times, .95))}
print(json.dumps(report, indent=2, allow_nan=False))
