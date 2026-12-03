#!/usr/bin/env python3
"""Replay the trained Japanese Talker with matched teacher-forced inputs."""

import argparse
from importlib.metadata import version
import json
import mmap
from pathlib import Path
from statistics import median
from time import perf_counter_ns

from ai_edge_litert.compiled_model import CompiledModel, CpuOptions, GpuOptions, HardwareAccelerator, Options
from ai_edge_litert.interpreter import Interpreter
from ai_edge_litert import schema_py_generated as schema
import numpy as np
from transformers import AutoTokenizer

from run_qwen3_tts_litert import (JavaRandom, TalkerSignature, choose, load_tables, prepare_text, project_head, sha256,
                                 talker_prefill_inputs)


def timed(run, *args):
    start = perf_counter_ns()
    result = run(*args)
    return result, (perf_counter_ns() - start) / 1e6


def sample_with_captured_history(logits, codes):
    rng = JavaRandom(42)
    seen = set()
    sampled = []
    for index, row in enumerate(logits):
        sampled.append(choose(row.copy(), rng, allow_eos=index >= 2, repeated=seen))
        if index < len(codes):
            seen.add(int(codes[index, 0]))
            for _ in range(15):
                rng.next_double()
    return sampled


def native_signature_order(model):
    with model.open("rb") as stream, mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as mapping:
        flat = schema.Model.GetRootAsModel(mapping)
        signatures = {}
        for index in range(flat.SignatureDefsLength()):
            signature = flat.SignatureDefs(index)
            graph = flat.Subgraphs(signature.SubgraphIndex())
            names = {signature.Inputs(i).TensorIndex(): signature.Inputs(i).Name().decode()
                     for i in range(signature.InputsLength())}
            signatures[signature.SignatureKey().decode()] = [names[graph.Inputs(i)] for i in range(graph.InputsLength())]
    return signatures


def run_talker(prefill, decode, prefix, feedback, main_head, fixture_dir=None, orders=None, resident=False):
    cache_length = int(decode.inputs["mask"]["shape"][-1])
    prefill_length = int(prefill.inputs["embeddings"]["shape"][1])
    if len(prefix) + len(feedback) > cache_length:
        raise ValueError("Fixture exceeds Talker prefill or KV capacity")

    # Leave the last prefix embedding for decode, whose signature exposes logits.
    # Padded prefill cache rows are hidden by the decode mask until overwritten.
    active = len(prefix) - 1
    embeddings, positions, mask = talker_prefill_inputs(prefix, prefill_length, cache_length)
    slots = np.arange(cache_length, dtype=np.int32)
    if resident:
        cache, prefill_ms = timed(prefill.resident_prefill, embeddings, positions, mask)
    else:
        cache, prefill_ms = timed(prefill, embeddings, positions, mask, prefill.cache)
    if fixture_dir is not None:
        fixture_dir.mkdir()
        for signature, data in (
                (prefill, dict(embeddings=embeddings, input_pos=positions, mask=mask, **prefill.cache)),
                (decode, dict(embeddings=prefix[-1].reshape(1, 1, 1024), input_pos=np.asarray([active], np.int32),
                              mask=np.where(slots <= active, np.float32(0), np.float32(-1e9))[None, None, None], **cache))):
            order = orders[signature.name]
            if set(order) != set(signature.inputs) or len(order) != len(signature.inputs):
                raise ValueError(f"Native input order disagrees with {signature.name}")
            with (fixture_dir / (signature.name + ".input")).open("xb") as output:
                for key in order:
                    output.write(np.ascontiguousarray(data[key]).tobytes())
            (fixture_dir / (signature.name + ".inputs.json")).write_text(json.dumps(order) + "\n")

    logits, durations = [], []
    for position, embedding in enumerate([prefix[-1], *feedback], start=active):
        mask = np.where(slots <= position, np.float32(0), np.float32(-1e9))[None, None, None]
        inputs = embedding.reshape(1, 1, 1024), np.asarray([position], np.int32), mask, cache
        if resident:
            (output, cache), elapsed = timed(decode.resident_decode, *inputs)
        else:
            cache, elapsed = timed(decode, *inputs)
            output = cache.pop("logits")
        hidden = output.reshape(-1)[3072:]
        if hidden.shape != (1024,) or not np.isfinite(hidden).all():
            raise ValueError("Talker returned an invalid hidden state")
        logits.append(project_head(main_head, hidden))
        durations.append(elapsed)
    return np.stack(logits), prefill_ms, durations


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("bundle", "model", "codes", "report", "logits"):
        parser.add_argument(f"--{name}", required=True, type=Path)
    parser.add_argument("--text", required=True)
    parser.add_argument("--backend", choices=("cpu", "gpu-fp32", "gpu-fp16"), default="cpu")
    parser.add_argument("--reference-logits", type=Path)
    parser.add_argument("--fixture-dir", type=Path, help="Write first CPU prefill/decode input tensors for the native probe")
    parser.add_argument("--resident-cache", action="store_true", help="Keep GPU decode K/V between calls")
    parser.add_argument("--steps", type=int, default=5)
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--threads", type=int, default=2)
    args = parser.parse_args()
    if (args.steps < 1 or args.repeats < 2 or args.threads < 1 or args.logits.exists() or args.report.exists()
            or (args.fixture_dir is not None and (args.backend != "cpu" or args.fixture_dir.exists()))
            or (args.resident_cache and args.backend == "cpu")):
        parser.error("Expected positive steps and threads, at least two repeats and new output files")
    codes = np.load(args.codes, allow_pickle=False)
    if codes.dtype != np.int64 or codes.ndim != 2 or codes.shape[1] != 16 or len(codes) < args.steps:
        parser.error("Expected enough captured frame-major INT64 codes [frames,16]")
    codes = codes[:args.steps]
    if np.any(codes < 0) or np.any(codes >= 2048):
        parser.error("Captured codes must be in 0..2047")
    projected, embedding, main_head, _, residual_tables = load_tables(args.bundle)
    tokenizer = AutoTokenizer.from_pretrained(args.bundle / "text_frontend", local_files_only=True)
    prefix, pad = prepare_text(tokenizer, args.text, projected, embedding)
    feedback = []
    for row in codes:
        summed = embedding[row[0]].copy()
        for table, index in zip(residual_tables, row[1:], strict=True):
            summed += table[index]
        feedback.append(summed + pad)

    start = perf_counter_ns()
    interpreter = Interpreter(model_path=str(args.model), num_threads=args.threads)
    compiled = None
    if args.backend != "cpu":
        options = Options(hardware_accelerators=HardwareAccelerator.GPU,
                          cpu_options=CpuOptions(num_threads=args.threads),
                          gpu_options=GpuOptions(enforce_f32=args.backend == "gpu-fp32"))
        compiled = CompiledModel.from_file(str(args.model), options=options)
        if not compiled.is_fully_accelerated():
            raise RuntimeError("LiteRT did not fully delegate the Talker model to GPU")
    prefill = TalkerSignature(interpreter, compiled, "prefill_32")
    decode = TalkerSignature(interpreter, compiled, "decode")
    load_ms = (perf_counter_ns() - start) / 1e6
    elapsed_prefill, elapsed_decode = [], []
    first_logits = None
    repeated_exactly = True
    reference = None if args.reference_logits is None else np.load(args.reference_logits, allow_pickle=False)
    orders = None if args.fixture_dir is None else native_signature_order(args.model)
    for trial in range(args.repeats):
        fixture_dir = args.fixture_dir if trial == 0 else None
        logits, prefill_ms, decode_ms = run_talker(prefill, decode, prefix, feedback, main_head, fixture_dir, orders,
                                                  args.resident_cache)
        if first_logits is None:
            first_logits = logits
        else:
            repeated_exactly &= bool(np.array_equal(first_logits, logits))
        elapsed_prefill.append(prefill_ms)
        elapsed_decode.append(decode_ms)
    with args.logits.open("xb") as stream:
        np.save(stream, logits, allow_pickle=False)
    sampled = sample_with_captured_history(logits, codes)
    report = {
        "scope": "Japanese Talker prefill and teacher-forced decode",
        "model": str(args.model), "model_sha256": sha256(args.model), "model_bytes": args.model.stat().st_size,
        "codes_sha256": sha256(args.codes), "text": args.text, "prefill_tokens": len(prefix),
        "litert": version("ai-edge-litert"), "backend": args.backend, "threads": args.threads,
        "full_gpu_delegation": compiled is not None, "load_ms": load_ms,
        "resident_decode_cache": args.resident_cache,
        "repeat_logits_bit_exact": repeated_exactly,
        "kv_bytes_each_direction": sum(array.nbytes for array in decode.cache.values()),
        "prefill_ms": elapsed_prefill, "decode_ms": elapsed_decode,
        "warm_prefill_median_ms": median(elapsed_prefill[1:]),
        "warm_decode_median_ms": median(sample for trial in elapsed_decode[1:] for sample in trial),
        "candidate_sampled_codes": sampled, "recorded_main_codes": codes[:, 0].tolist(),
    }
    if reference is not None:
        if reference.shape != logits.shape or not np.isfinite(reference).all():
            raise ValueError("Reference logits do not match fixture output")
        error = logits.astype(np.float64) - reference
        report["reference_logit_max_abs"] = float(np.abs(error).max())
        report["reference_logit_rms"] = float(np.sqrt(np.square(error).mean()))
        reference_samples = sample_with_captured_history(reference, codes)
        report["reference_sampled_codes"] = reference_samples
        report["sampled_code_mismatches"] = sum(left != right for left, right in zip(sampled, reference_samples, strict=True))
    with args.report.open("x") as stream:
        json.dump(report, stream, ensure_ascii=False, indent=2)
        stream.write("\n")
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
