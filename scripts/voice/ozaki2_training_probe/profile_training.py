#!/usr/bin/env python3
"""Profile the existing frozen Supertonic/WavLM TTL objective on the host.

Computes features/objectives only from the existing train split. The original
validator also checks validation metadata and file hashes. No deployed voice,
optimizer checkpoint, split, Android app, or original training source is changed.
Run with clone/model-port/.venv/bin/python from lami-supertonic-voice.
"""
import argparse
import contextlib
import hashlib
import json
import os
from pathlib import Path
import platform
import resource
import statistics
import sys
import time

os.environ.setdefault("HF_HUB_OFFLINE", "1")
os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")

import numpy as np
import torch


def write_json(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2, allow_nan=False) + "\n")


def sha(path):
    h = hashlib.sha256()
    with Path(path).open("rb") as f:
        for block in iter(lambda: f.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def event(name, **data):
    print(json.dumps({"event": name, **data}, ensure_ascii=False, allow_nan=False), flush=True)


def load_problem(clone, sample_count=3):
    for folder in ("model-port", "training", "reports/qwen-clear-high-20261124"):
        sys.path.insert(0, str(clone / folder))
    from frozen_supertonic3 import FrozenSupertonic3, load_style_json
    from wavlm_style_loss import WavlmStyleLoss
    from voice_target_loss import VoiceTargetLoss
    from train_usual_voice_expanded import read_teacher, normalized_te_drift, validate_data

    dataset = clone / "reports/qwen-expanded-20261110"
    rows = [json.loads(s) for s in (dataset / "train.jsonl").read_text().splitlines() if s]
    # Validate the provenance/hash/split contract already used by the trainer.
    validation_metadata = [json.loads(s) for s in (dataset / "validation.jsonl").read_text().splitlines() if s]
    validate_data(rows, validation_metadata, json.loads((dataset / "teacher-provenance.json").read_text()))
    ordered = sorted(rows, key=lambda row: row["duration_sec"])
    selected = [ordered[0], ordered[len(ordered) // 2], ordered[-1]][:sample_count]
    model = FrozenSupertonic3(device="cpu", conversion="community")
    wv = WavlmStyleLoss(device="cpu")
    quality = VoiceTargetLoss("cpu")
    initial, dp = load_style_json(clone / "runs/usual-qwen-expanded-001/step-0100.json", "cpu")
    calibration_path = clone / "runs/qwen-clear-high-20261124/clear-high/calibration.json"
    calibration = json.loads(calibration_path.read_text())
    assert all(not p.requires_grad for module in (model, wv, quality) for p in module.parameters())
    event("models_loaded", samples=[row["id"] for row in selected])
    # The original objective uses the centroid of all 29 train references.
    reference_stats = {}
    targets = {}
    with torch.no_grad():
        for row in rows:
            audio = read_teacher(row["audio"], "cpu")
            reference_stats[row["id"]] = tuple(v.detach() for v in wv.stats(audio, 24000))
            if row in selected:
                targets[row["id"]] = {key: value.detach() for key, value in quality.stats(audio, 24000).items()}
        centroid = tuple(torch.stack([reference_stats[row["id"]][k] for row in rows]).mean(0) for k in range(2))
        prepared = []
        for row in selected:
            prompt = model.prepare_prompt(row["text"], dp, lang="ja", seed=42, speed=1.)
            baseline = model.text_encoder(prompt.ids, initial, prompt.mask).detach()
            prepared.append({"row": row, "prompt": prompt, "te_baseline": baseline})

    def objective(sample, ttl, return_components=False):
        prompt = sample["prompt"]
        with torch.profiler.record_function("stage/synthesis"):
            audio = model.waveform_forward(prompt.ids, prompt.mask, ttl, prompt.latent,
                                           prompt.latent_mask, steps=5).reshape(1, -1)
            audio = audio[..., :min(audio.shape[-1], int(prompt.predicted_seconds * model.sample_rate))]
        with torch.profiler.record_function("stage/wavlm"):
            stats = wv.stats(audio, 44100)
            paired = wv.distance(stats, reference_stats[sample["row"]["id"]])
            speaker = .5 * paired + .5 * wv.distance(stats, centroid)
        with torch.profiler.record_function("stage/pitch_spectral"):
            q = quality.stats(audio, 44100)
            target = targets[sample["row"]["id"]]
            pitch = quality.pitch_distance(q, target)
            spectral = quality.spectral_distance(q, target)
        with torch.profiler.record_function("stage/retention_anchor"):
            te = normalized_te_drift(model.text_encoder(prompt.ids, ttl, prompt.mask),
                                     sample["te_baseline"], prompt.mask)
            anchor = .02 * torch.nn.functional.mse_loss(ttl, initial) / (.001 ** 2)
            loss = speaker + calibration["pitch_weight"] * pitch + calibration["spectral_weight"] * spectral
            loss = loss + calibration["TE_weight"] * te + anchor
        if return_components:
            return loss, audio, {"speaker": speaker, "weighted_pitch": calibration["pitch_weight"] * pitch,
                                 "weighted_spectral": calibration["spectral_weight"] * spectral,
                                 "weighted_retention": calibration["TE_weight"] * te, "anchor": anchor}
        return loss, audio

    provenance = {
        "initial_style_sha256": sha(clone / "runs/usual-qwen-expanded-001/step-0100.json"),
        "train_manifest_sha256": sha(dataset / "train.jsonl"),
        "calibration_sha256": sha(calibration_path),
        "sources": {str(path.relative_to(clone)): sha(path) for path in [
            clone / "model-port/frozen_supertonic3.py", clone / "training/wavlm_style_loss.py",
            clone / "reports/qwen-clear-high-20261124/voice_target_loss.py",
            clone / "reports/qwen-clear-high-20261124/train_clear_high.py"]},
        "synthesis_models": {name: sha(clone / "model-port/models" / name) for name in [
            "text_encoder.onnx", "vector_estimator.onnx", "vocoder.onnx", "duration_predictor.onnx"]},
        "objective": "Unmodified clear-high objective, archived calibrated weights, full train29 centroid; no optimizer update",
        "held_out_audio_features_computed": False,
        "test_split_accessed": False,
        "validation_access": "metadata and file hashes through the original dataset validator only",
    }
    return model, wv, quality, initial, prepared, objective, provenance


def all_modules(model, wv):
    for prefix, root in (("tts", model), ("wavlm", wv)):
        for name, module in root.named_modules():
            if name:
                yield prefix + "." + name, module


@contextlib.contextmanager
def annotate_modules(model, wv):
    handles = []
    active = {}
    for name, module in all_modules(model, wv):
        if type(module).__name__ not in ("OnnxMatMul", "Linear", "OnnxConv", "Conv1d", "Conv2d", "ConvTranspose1d"):
            continue
        def pre(mod, args, name=name):
            scope = torch.profiler.record_function("module/" + name)
            scope.__enter__()
            active.setdefault(id(mod), []).append(scope)
        def post(mod, args, output):
            active[id(mod)].pop().__exit__(None, None, None)
        handles.extend([module.register_forward_pre_hook(pre), module.register_forward_hook(post)])
    try:
        yield
    finally:
        for handle in handles:
            handle.remove()


def run_step(sample, initial, objective):
    ttl = initial.detach().clone().requires_grad_()
    started = time.perf_counter()
    loss, audio = objective(sample, ttl)
    forwarded = time.perf_counter()
    with torch.profiler.record_function("stage/backward"):
        loss.backward()
    ended = time.perf_counter()
    assert torch.isfinite(ttl.grad).all() and ttl.grad.norm() > 0
    return {"forward_ms": (forwarded - started) * 1000, "backward_ms": (ended - forwarded) * 1000,
            "total_ms": (ended - started) * 1000, "loss": float(loss.detach()),
            "gradient_norm": float(ttl.grad.norm()), "audio_samples": audio.numel()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--clone-root", type=Path, default=Path("/home/sato/project/lami-supertonic-voice/clone"))
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--repeats", type=int, default=3)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    torch.set_num_threads(4)
    torch.set_num_interop_threads(2)
    torch.manual_seed(42)
    np.random.seed(42)
    started = time.perf_counter()
    model, wv, quality, initial, samples, objective, provenance = load_problem(args.clone_root)
    result = {"schema": 1, "scope": "host CPU; device unavailable; no deployed artifacts modified",
              "python": sys.version, "torch": torch.__version__, "platform": platform.platform(),
              "threads": torch.get_num_threads(), "interop_threads": torch.get_num_interop_threads(),
              "provenance": provenance, "samples": []}
    for sample in samples:
        row = sample["row"]
        event("warmup", sample=row["id"])
        run_step(sample, initial, objective)
        measured = [run_step(sample, initial, objective) for _ in range(args.repeats)]
        event("measured", sample=row["id"], median_ms=statistics.median(m["total_ms"] for m in measured))
        with annotate_modules(model, wv), torch.profiler.profile(
                activities=[torch.profiler.ProfilerActivity.CPU], record_shapes=True) as profiler:
            profiled = run_step(sample, initial, objective)
        events = profiler.key_averages()
        aten = [e for e in events if e.key.startswith("aten::")]
        aten_self = sum(e.self_cpu_time_total for e in aten)
        def entry(e):
            return {"name": e.key, "calls": e.count, "self_cpu_ms": e.self_cpu_time_total / 1000,
                    "inclusive_cpu_ms": e.cpu_time_total / 1000}
        shape_entries = []
        for e in profiler.key_averages(group_by_input_shape=True):
            if e.key in ("aten::mm", "aten::bmm", "aten::addmm", "aten::convolution_backward", "aten::mkldnn_convolution"):
                shape_entries.append({**entry(e), "input_shapes": e.input_shapes})
        item = {"id": row["id"], "teacher_duration_sec": row["duration_sec"],
                "predicted_duration_sec": sample["prompt"].predicted_seconds, "measurements": measured,
                "median_total_ms": statistics.median(m["total_ms"] for m in measured),
                "profiled_step": profiled, "aten_self_cpu_ms": aten_self / 1000,
                "operators": sorted([entry(e) for e in aten], key=lambda e: -e["self_cpu_ms"])[:25],
                "stages": [entry(e) for e in events if e.key.startswith("stage/")],
                "candidate_modules": sorted([entry(e) for e in events if e.key.startswith("module/")],
                                             key=lambda e: -e["inclusive_cpu_ms"])[:40],
                "matrix_and_convolution_shapes": sorted(shape_entries, key=lambda e: -e["self_cpu_ms"])[:35]}
        result["samples"].append(item)
        write_json(args.output / "profile.json", result)
        del profiler
    result.update(elapsed_sec=time.perf_counter() - started,
                  process_peak_rss_mib=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024)
    write_json(args.output / "profile.json", result)
    event("complete", output=str(args.output / "profile.json"), elapsed_sec=result["elapsed_sec"],
          process_peak_rss_mib=result["process_peak_rss_mib"])


if __name__ == "__main__":
    main()
