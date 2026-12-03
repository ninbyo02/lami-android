#!/usr/bin/env python3
"""Compare the Qwen3-TTS QAT talker with identical Japanese hidden/KV inputs."""

import argparse
import hashlib
import json
import os
from pathlib import Path
from statistics import median
from time import perf_counter_ns

import numpy as np
import torch
from executorch.extension.pybindings import portable_lib
from executorch.runtime import Runtime
from transformers import AutoTokenizer

from run_qwen3_tts_onnx_feedback import OnnxProgram


def load_matrix(bundle, stem, rows):
    return np.memmap(bundle / f"{stem}.f32", dtype="<f4", mode="r", shape=(rows, 1024))


def prefill(bundle, text):
    tokenizer = AutoTokenizer.from_pretrained(bundle / "text_frontend", local_files_only=True)
    ids = tokenizer.encode(f"<|im_start|>assistant\n{text}<|im_end|>\n<|im_start|>assistant\n")
    projected = load_matrix(bundle, "text_frontend/projected-text", 151936)
    embedding = load_matrix(bundle, "main.embedding", 3072)
    pad, bos, eos = projected[[151671, 151672, 151673]]
    codec_tags = [2154, 2156, 2058, 2157, 3000, 2148]
    rows = [projected[index].copy() for index in ids[:3]]
    rows.extend((bos if index == 5 else pad) + embedding[tag] for index, tag in enumerate(codec_tags))
    rows.extend(projected[index] + embedding[2148] for index in ids[3:-5])
    rows.extend((eos + embedding[2148], pad + embedding[2149]))
    if len(rows) >= 256:
        raise ValueError("Japanese prompt exceeds the Talker cache capacity")
    return rows


def measure(method, args):
    start = perf_counter_ns()
    outputs = tuple(tensor.clone() for tensor in method.execute(args))
    return outputs, (perf_counter_ns() - start) / 1e6


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bundle", type=Path, required=True)
    parser.add_argument("--onnx", type=Path, required=True)
    parser.add_argument("--text", default="こんにちは。")
    parser.add_argument("--report", type=Path, required=True)
    args = parser.parse_args()
    if args.report.exists():
        parser.error("refusing to overwrite existing report")
    config = json.loads((args.bundle / "voice-text-bundle.json").read_text())
    pte = args.bundle / "stateless-28-int4-cache256-et14.pte"
    with pte.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != config["sha256"][pte.name]:
            raise ValueError("LAMI baseline Talker SHA-256 mismatch")
    torch.set_num_threads(2)
    torch.set_num_interop_threads(1)
    portable_lib._unsafe_reset_threadpool(2)
    program = Runtime.get().load_program(pte)
    methods = {"executorch": program.load_method("forward"), "onnxruntime": OnnxProgram(args.onnx)}
    keys = torch.zeros(28, 1, 8, 256, 128)
    values = torch.zeros_like(keys)
    rows = []
    with torch.inference_mode():
        for position, hidden in enumerate(prefill(args.bundle, args.text)):
            cosine, sine = (torch.tensor(config[name][position]).repeat(3).reshape(3, 1, 1, 128)
                            for name in ("rope_cos", "rope_sin"))
            mask = torch.where(torch.arange(256) <= position, 0., -1e9).reshape(1, 1, 1, -1)
            inputs = (torch.from_numpy(hidden).reshape(1, 1, 1024), keys, values, cosine, sine, mask,
                      torch.tensor([position]))
            output, elapsed = {}, {}
            order = tuple(methods) if position % 2 == 0 else tuple(reversed(methods))
            for name in order:
                output[name], elapsed[name] = measure(methods[name], inputs)
            errors = {}
            for name, expected, actual in zip(("hidden", "keys", "values"), output["executorch"],
                                              output["onnxruntime"], strict=True):
                if expected.shape != actual.shape or not torch.isfinite(actual).all():
                    raise ValueError(f"Invalid {name} output")
                difference = expected.double() - actual.double()
                errors[name] = {"max_abs": float(difference.abs().max()),
                                "rms": float(difference.square().mean().sqrt())}
            rows.append({"position": position, "elapsed_ms": elapsed, "errors": errors})
            _, keys, values = output["executorch"]
    report = {
        "scope": "host CPU Japanese prefill, identical ExecuTorch-produced KV input for both runtimes",
        "text": args.text, "threads": 2, "affinity": sorted(os.sched_getaffinity(0)),
        "median_ms_excluding_first": {name: median(row["elapsed_ms"][name] for row in rows[1:]) for name in methods},
        "max_abs": {name: max(row["errors"][name]["max_abs"] for row in rows) for name in rows[0]["errors"]},
        "rows": rows,
    }
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n")
    print(json.dumps({name: value for name, value in report.items() if name != "rows"}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
