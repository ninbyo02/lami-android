#!/usr/bin/env python3
"""CPU/ROCm feasibility probe for Light5; exports real inputs for mobile GPU tests.

This is a host experiment, not an Android performance measurement. It never
trains weights, opens an audio device, installs an APK, or changes app settings.
"""

from __future__ import annotations

import argparse
from contextlib import nullcontext
import hashlib
import importlib.util
import json
import math
import os
from pathlib import Path
import statistics
import sys
import time


VOICE_SHA256 = "45caed700f66663368ee21a6ca3f93e98d5d1461a397596004e40930ca9aa159"
STYLE_SHA256 = "27bc8ad62115e6f1365d8351c52aefc03ba76e79ee09f237a0e36b0b0e342e73"
VECTOR_SHA256 = "883ac868ea0275ef0e991524dc64f16b3c0376efd7c320af6b53f5b780d7c61c"
VOCODER_SHA256 = "085de76dd8e8d5836d6ca66826601f615939218f90e519f70ee8a36ed2a4c4ba"
CASES = (
    ("opening", "はい。"),
    ("greeting", "こんにちは。ラミィです。"),
    ("appliance", "エアコンを冷房二十六度にして、風量を自動にしました。"),
)
VECTOR_INPUTS = ("noisy_latent", "text_emb", "style_ttl", "latent_mask", "text_mask", "current_step", "total_step")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha256(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def write_json(path, data):
    scratch = path.with_suffix(path.suffix + ".tmp")
    scratch.write_text(json.dumps(data, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
    scratch.replace(path)


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


def parity(actual, expected):
    import numpy as np
    require(actual.shape == expected.shape, f"Output shapes differ: {actual.shape} != {expected.shape}")
    require(np.isfinite(actual).all() and np.isfinite(expected).all(), "Nonfinite output")
    delta = actual.astype(np.float64) - expected.astype(np.float64)
    relative = float(np.linalg.norm(delta) / max(np.linalg.norm(expected), 1e-12))
    maximum = float(np.abs(delta).max(initial=0))
    return {"shape": list(actual.shape), "max_abs": maximum, "relative_l2": relative,
            "passed": maximum <= 0.002 and relative <= 0.01}


def timing_summary(rows):
    result = {}
    for key in rows[0]:
        values = sorted(row[key] for row in rows)
        result[key] = {"median_ms": statistics.median(values), "min_ms": values[0],
                       "max_ms": values[-1], "samples_ms": values}
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model-port", type=Path, required=True)
    parser.add_argument("--runtime-model", type=Path, required=True)
    parser.add_argument("--style-json", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--device", default="cuda:0")
    parser.add_argument("--threads", type=int, default=2)
    parser.add_argument("--warmups", type=int, default=2)
    parser.add_argument("--repeats", type=int, default=5)
    parser.add_argument("--case", choices=[name for name, _ in CASES], action="append")
    parser.add_argument("--cpu-only", action="store_true", help="Prepare fixtures and CPU baselines without loading GPU graphs")
    args = parser.parse_args()
    require(1 <= args.threads <= 8 and 1 <= args.repeats <= 50 and 0 <= args.warmups <= 10, "Invalid benchmark bounds")
    require(not args.output.exists(), f"Output already exists: {args.output}")
    args.output.mkdir(parents=True)
    # Keep all new compiler caches out of the shared model/training environments.
    cache = args.output.resolve() / "cache"
    for name, folder in (("MIOPEN_USER_DB_PATH", "miopen"), ("MIOPEN_CUSTOM_CACHE_DIR", "miopen"),
                         ("PYTORCH_KERNEL_CACHE_PATH", "torch-kernels"), ("TORCHINDUCTOR_CACHE_DIR", "inductor")):
        target = cache / folder
        target.mkdir(parents=True, exist_ok=True)
        os.environ[name] = str(target)

    import numpy as np
    import onnxruntime as ort
    started = time.perf_counter()
    report = {"status": "preparing", "scope": "host_model_inference_only", "android_speedup_established": False,
              "phone_access": False, "audio_playback": False, "training_performed": False,
              "settings": {"steps": 5, "seed": 42, "sid": 0, "speed": 1.0, "threads": args.threads,
                           "warmups": args.warmups, "repeats": args.repeats, "sample_rate_hz": 44100},
              "timing_boundary": "CPU frontend through complete offline PCM; not streaming or acoustic onset",
              "randomness": "Identical NumPy seed-42 noise for all compared paths; not sherpa's native RNG",
              "limitations": ["Host AMD GPU is not the phone's Adreno GPU", "Other existing GPU jobs are not stopped",
                              "FP32 GPU uses original vector/vocoder graphs; INT8 is a separate speed reference",
                              "Numerical parity does not establish subjective voice quality"], "cases": []}
    destination = args.output / "report.json"

    def save():
        report["elapsed_seconds"] = time.perf_counter() - started
        write_json(destination, report)

    def record_failure(kind, value, traceback):
        report["status"] = "interrupted" if kind is KeyboardInterrupt else "failed"
        report["failure"] = {"type": kind.__name__, "message": str(value)}
        save()
        sys.__excepthook__(kind, value, traceback)

    sys.excepthook = record_failure
    save()
    require(sha256(args.runtime_model / "voice.bin") == VOICE_SHA256, "Expected the selected learned LAMI voice")
    require(sha256(args.style_json) == STYLE_SHA256, "Selected style JSON differs")
    source_models = args.model_port / "models"
    require(sha256(source_models / "vector_estimator.onnx") == VECTOR_SHA256, "FP32 vector model differs")
    require(sha256(source_models / "vocoder.onnx") == VOCODER_SHA256, "FP32 vocoder model differs")
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from provision_tts_comparison_models import validate_supertonic
    runtime_bundle = validate_supertonic(args.runtime_model)
    style = json.loads(args.style_json.read_text())
    ttl = np.asarray(style["style_ttl"]["data"], np.float32).reshape(1, 50, 256)
    dp = np.asarray(style["style_dp"]["data"], np.float32).reshape(1, 8, 16)
    helper = load_module("light5_probe_tokenizer", args.model_port / "source/supertonic_embeddings_trainer/pipeline/helper.py")
    tokenizer = helper.UnicodeProcessor(str(source_models / "unicode_indexer.json"))
    config = json.loads((source_models / "tts.json").read_text())
    chunk_samples = config["ae"]["base_chunk_size"] * config["ttl"]["chunk_compress_factor"]
    channels = config["ttl"]["latent_dim"] * config["ttl"]["chunk_compress_factor"]
    report["provenance"] = {"runtime_bundle_sha256": runtime_bundle.content_sha256,
                            "voice_sha256": VOICE_SHA256, "style_json_sha256": STYLE_SHA256,
                            "fp32_vector_sha256": VECTOR_SHA256, "fp32_vocoder_sha256": VOCODER_SHA256,
                            "model_port_loader_sha256": sha256(args.model_port / "frozen_supertonic3.py"),
                            "probe_script_sha256": sha256(Path(__file__))}

    def session(path):
        options = ort.SessionOptions()
        options.intra_op_num_threads = args.threads
        options.inter_op_num_threads = 1
        options.log_severity_level = 3
        return ort.InferenceSession(str(path), sess_options=options, providers=["CPUExecutionProvider"])

    print("Opening verified CPU ONNX models", flush=True)
    sessions = {name: session(args.runtime_model / f"{name}.int8.onnx")
                for name in ("duration_predictor", "text_encoder", "vector_estimator", "vocoder")}
    sessions.update(fp32_vector=session(source_models / "vector_estimator.onnx"), fp32_vocoder=session(source_models / "vocoder.onnx"))
    report["cpu_session_load_ms"] = (time.perf_counter() - started) * 1000
    torch = None
    gpu_vector = gpu_vocoder = None
    if not args.cpu_only:
        import torch
        torch.set_num_threads(args.threads)
        torch.set_num_interop_threads(1)
        require(torch.cuda.is_available(), "No ROCm/CUDA GPU is available")
        device = torch.device(args.device)
        free, total = torch.cuda.mem_get_info(device)
        require(free >= 2 * 1024**3, "Less than 2 GiB free on GPU; existing workloads were left untouched")
        report["gpu"] = {"name": torch.cuda.get_device_name(device), "device": args.device,
                         "torch_version": torch.__version__, "hip_version": torch.version.hip,
                         "free_bytes_before": free, "total_bytes": total}
        torch.cuda.set_device(device)
        torch.backends.cuda.matmul.allow_tf32 = False
        torch.backends.cudnn.allow_tf32 = False
        loader = load_module("light5_probe_port", args.model_port / "frozen_supertonic3.py")
        print("Loading FP32 vector and vocoder onto GPU; no training", flush=True)
        load_start = time.perf_counter()
        gpu_vector = loader.load_frozen_graph(source_models / "vector_estimator.onnx", args.device)
        gpu_vocoder = loader.load_frozen_graph(source_models / "vocoder.onnx", args.device)
        torch.cuda.synchronize(device)
        report["gpu"]["conversion_and_weight_load_ms"] = (time.perf_counter() - load_start) * 1000

    save()
    for case_index, (name, text) in enumerate(CASES):
        if args.case and name not in args.case:
            continue
        ids, text_mask = tokenizer([text], ["ja"])
        ids, text_mask = np.asarray(ids, np.int64), np.asarray(text_mask, np.float32)

        def frontend():
            seconds = float(sessions["duration_predictor"].run(None, {"text_ids": ids, "style_dp": dp, "text_mask": text_mask})[0].reshape(()))
            require(math.isfinite(seconds) and seconds > 0, "Invalid predicted duration")
            frames = max(1, math.ceil(int(seconds * 44100) / chunk_samples))
            latent = np.random.default_rng(42).standard_normal((1, channels, frames), dtype=np.float32)
            embedding = sessions["text_encoder"].run(None, {"text_ids": ids, "style_ttl": ttl, "text_mask": text_mask})[0]
            return seconds, latent, embedding

        seconds, noise, embedding = frontend()
        latent_mask = np.ones((1, 1, noise.shape[2]), np.float32)
        total_step = np.array([5], np.float32)
        base = dict(text_emb=embedding, style_ttl=ttl, latent_mask=latent_mask, text_mask=text_mask, total_step=total_step)
        outputs = []
        latent = noise
        for step in range(5):
            latent = sessions["fp32_vector"].run(None, dict(base, noisy_latent=latent, current_step=np.array([step], np.float32)))[0]
            outputs.append(latent.copy())
        reference = sessions["fp32_vocoder"].run(None, {"latent": latent})[0].reshape(-1)
        fixture = args.output / f"{name}-inputs.npz"
        np.savez(fixture, text_ids=ids, text_mask=text_mask, style_ttl=ttl, style_dp=dp, noisy_latent=noise,
                 text_emb=embedding, latent_mask=latent_mask, current_step=np.array([0], np.float32), total_step=total_step,
                 vector_steps=np.stack(outputs), vocoder_input=latent, pcm_fp32=reference)
        case = {"name": name, "text": text, "text_tokens": ids.shape[1], "latent_frames": noise.shape[2],
                "predicted_seconds": seconds, "fixture": fixture.name, "fixture_sha256": sha256(fixture), "paths": {}}
        report["cases"].append(case)
        paths = ["onnx_cpu_int8", "onnx_cpu_fp32"]
        if torch is not None:
            paths += ["torch_gpu_vector_cpu_vocoder", "torch_gpu_vector_and_vocoder"]
        if case_index % 2:
            paths.reverse()
        for path in paths:
            print(f"Benchmark {name}: {path}; tokens={ids.shape[1]}, latent={noise.shape[2]}", flush=True)
            is_gpu = path.startswith("torch_gpu")

            def run():
                if is_gpu:
                    torch.cuda.synchronize(device)
                begin = time.perf_counter()
                _, current, emb = frontend()
                after_frontend = time.perf_counter()
                if is_gpu:
                    current = torch.from_numpy(current).to(device)
                    fixed = [torch.from_numpy(x).to(device) for x in (emb, ttl, latent_mask, text_mask)]
                    total = torch.from_numpy(total_step).to(device)
                    for step in range(5):
                        current = gpu_vector(current, *fixed, torch.full((1,), float(step), device=device), total)
                    torch.cuda.synchronize(device)
                else:
                    vector = sessions["vector_estimator"] if path == "onnx_cpu_int8" else sessions["fp32_vector"]
                    for step in range(5):
                        current = vector.run(None, dict(base, text_emb=emb, noisy_latent=current, current_step=np.array([step], np.float32)))[0]
                after_vector = time.perf_counter()
                if path == "torch_gpu_vector_and_vocoder":
                    pcm = gpu_vocoder(current).detach().cpu().numpy().reshape(-1)
                    torch.cuda.synchronize(device)
                else:
                    if is_gpu:
                        current = current.detach().cpu().numpy()
                    vocoder = sessions["vocoder"] if path == "onnx_cpu_int8" else sessions["fp32_vocoder"]
                    pcm = vocoder.run(None, {"latent": current})[0].reshape(-1)
                end = time.perf_counter()
                return pcm, {"frontend_ms": (after_frontend - begin) * 1000,
                             "vector_5_steps_ms": (after_vector - after_frontend) * 1000,
                             "vocoder_and_readback_ms": (end - after_vector) * 1000,
                             "offline_pcm_ready_ms": (end - begin) * 1000}

            context = torch.inference_mode() if torch is not None else nullcontext()
            with context:
                cold_pcm, cold = run()
                for _ in range(args.warmups):
                    run()
                times = []
                for _ in range(args.repeats):
                    pcm, timing = run()
                    require(np.isfinite(pcm).all(), "Nonfinite PCM")
                    times.append(timing)
            comparison = parity(pcm, reference)
            case["paths"][path] = {"cold": cold, "warm": timing_summary(times), "parity_vs_cpu_fp32": comparison,
                                    "requires_fp32_parity": path != "onnx_cpu_int8",
                                    "pcm_samples": pcm.size, "pcm_peak": float(np.abs(pcm).max()),
                                    "clipped_fraction": float(np.mean(np.abs(pcm) >= 1))}
            if path != "onnx_cpu_int8":
                require(comparison["passed"], f"Numerical parity failed: {name}/{path}: {comparison}")
            save()
            print(f"  warm offline PCM median={statistics.median(x['offline_pcm_ready_ms'] for x in times):.2f} ms; parity={comparison['passed']}", flush=True)
        if torch is not None:
            report["gpu"]["peak_allocated_bytes"] = torch.cuda.max_memory_allocated(device)
            report["gpu"]["peak_reserved_bytes"] = torch.cuda.max_memory_reserved(device)
    report["status"] = "passed"
    save()
    print(f"Saved {destination}", flush=True)


if __name__ == "__main__":
    main()
