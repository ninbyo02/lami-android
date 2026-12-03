#!/usr/bin/env python3
"""Experimental K8 closed-loop feedback with preserved RNG draws and native CP."""
import argparse
import ctypes
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import time

DATA = Path("/home/sato/project/lami-android-voice-dataset")
DEFAULT_BUNDLE = DATA / "releases/prepared-hai-android-v1"
DEFAULT_CHECKPOINT = DATA / "releases/lami-cute-0.6b-partial-v1-rc1/model"
ORIGINAL_VALIDATOR = Path(__file__).with_name("full_feedback_reference.py")
DEFAULT_VALIDATOR = Path(__file__).with_name("prefix_validator.py")
DEFAULT_PREDICTOR = Path("/mnt/cache/lami-qwen-bf16-20261114/cp-bf16-storage-fp32.pte")


def digest(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--library", type=Path, required=True)
    parser.add_argument("--quant-cache-dir", type=Path, help="Optional GGML packed-weight cache directory")
    parser.add_argument("--quant-cache-mode", choices=("read-only", "read-write"), default="read-only",
                        help="Cache access when --quant-cache-dir is present; defaults to read-only")
    parser.add_argument("--mode", choices=("exact", "bf16-dot", "bf16-dot2", "q8_0", "q6_k", "q5_k", "q4_k"), required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--bundle", type=Path, default=DEFAULT_BUNDLE)
    parser.add_argument("--checkpoint", type=Path, default=DEFAULT_CHECKPOINT)
    parser.set_defaults(reference_validator=DEFAULT_VALIDATOR)
    parser.add_argument("--predictor", type=Path, default=DEFAULT_PREDICTOR)
    parser.add_argument("--texts-json", type=Path, default=Path(__file__).with_name("fixtures.json"))
    parser.add_argument("--delegate-threads", type=int, choices=range(1, 9), default=1)
    parser.add_argument("--projection-threads", type=int, choices=range(1, 9), default=4)
    parser.add_argument("--max-frames", type=int, choices=range(2, 257), default=128)
    args = parser.parse_args()
    if args.quant_cache_dir is None and args.quant_cache_mode != "read-only":
        parser.error("--quant-cache-mode read-write requires --quant-cache-dir")
    if args.quant_cache_dir is not None:
        if args.mode not in ("q8_0", "q6_k", "q5_k", "q4_k"):
            parser.error("Packed-weight cache requires a GGML quantized mode")
        if args.quant_cache_mode == "read-only" and not args.quant_cache_dir.is_dir():
            parser.error("Read-only packed-weight cache directory must already exist")
    if args.output_dir.exists():
        parser.error("Use a new output directory")
    texts = json.loads(args.texts_json.read_text())
    if not isinstance(texts, list) or not 1 <= len(texts) <= 32 or any(
            not isinstance(text, str) or not 1 <= len(text) <= 120 for text in texts):
        parser.error("Expected 1..32 Japanese fixture strings of 1..120 characters")
    for path in (args.library, args.predictor, args.reference_validator,
                 args.bundle / "voice-text-bundle.json", args.checkpoint / "config.json"):
        if not path.is_file():
            parser.error(f"Missing input: {path}")
    os.environ["HF_HUB_OFFLINE"] = "1"
    os.environ["TRANSFORMERS_OFFLINE"] = "1"
    os.environ.setdefault("TOKENIZERS_PARALLELISM", "false")
    os.environ.setdefault("OPENBLAS_NUM_THREADS", "1")

    import numpy as np
    import torch
    from executorch.extension.pybindings import portable_lib
    from executorch.runtime import Runtime

    torch.set_num_interop_threads(1)
    portable_lib._unsafe_reset_threadpool(2)
    spec = importlib.util.spec_from_file_location("reviewed_feedback", args.reference_validator)
    validator = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(validator)
    library = ctypes.CDLL(str(args.library.resolve()), mode=ctypes.RTLD_LOCAL)
    pointer = ctypes.POINTER(ctypes.c_float)
    library.lami_cp_open.argtypes = [ctypes.c_char_p, ctypes.c_int, ctypes.c_int, ctypes.c_char_p]
    library.lami_cp_open.restype = ctypes.c_void_p
    if args.quant_cache_dir is not None:
        if not hasattr(library, "lami_cp_open_cached"):
            parser.error("Library lacks packed-cache support; rebuild it or omit --quant-cache-dir")
        library.lami_cp_open_cached.argtypes = [ctypes.c_char_p, ctypes.c_int, ctypes.c_int,
                                               ctypes.c_char_p, ctypes.c_char_p, ctypes.c_int]
        library.lami_cp_open_cached.restype = ctypes.c_void_p
    library.lami_cp_step.argtypes = [ctypes.c_void_p, pointer, pointer, pointer, ctypes.c_int,
                                    pointer, pointer, pointer]
    library.lami_cp_step.restype = ctypes.c_int
    library.lami_cp_close.argtypes = [ctypes.c_void_p]
    library.lami_cp_close.restype = None
    library.lami_cp_last_error.argtypes = []
    library.lami_cp_last_error.restype = ctypes.c_char_p

    def error():
        value = library.lami_cp_last_error()
        return value.decode(errors="replace") if value else "Native Code Predictor failed"

    class NativeProgram:
        def __init__(self):
            started = time.perf_counter()
            parameters = (str(args.predictor.resolve()).encode(), args.delegate_threads,
                          args.projection_threads, args.mode.encode())
            if args.quant_cache_dir is None:
                self.handle = library.lami_cp_open(*parameters)
            else:
                self.handle = library.lami_cp_open_cached(
                    *parameters, str(args.quant_cache_dir.resolve()).encode(),
                    1 if args.quant_cache_mode == "read-only" else 2)
            self.open_ms = (time.perf_counter() - started) * 1000
            if not self.handle:
                raise RuntimeError(error())
            self.calls = []

        def load_method(self, name):
            if name != "forward":
                raise ValueError("Unexpected native predictor method")
            return self

        def execute(self, inputs):
            if len(inputs) != 7:
                raise ValueError("Expected seven predictor inputs")
            hidden, keys, values, cosine, sine, mask, position = inputs
            if tuple(keys.shape) != (5, 1, 8, 16, 128) or tuple(values.shape) != tuple(keys.shape):
                raise ValueError("Native predictor requires the 16-slot delta-cache contract")
            arrays = [np.ascontiguousarray(value.detach().cpu().numpy(), dtype=np.float32).reshape(-1)
                      for value in (hidden, cosine, sine)]
            if [array.size for array in arrays] != [1024, 128, 128]:
                raise ValueError("Unexpected predictor hidden/rotary dimensions")
            slot = int(position.item())
            expected_mask = np.where(np.arange(16) <= slot, np.float32(0), np.float32(-1e9))
            if not np.array_equal(mask.numpy().reshape(-1), expected_mask):
                raise ValueError("Unexpected predictor causal mask")
            outputs = [np.empty(1024, np.float32), np.empty(5120, np.float32), np.empty(5120, np.float32)]
            started = time.perf_counter()
            status = library.lami_cp_step(self.handle, *(a.ctypes.data_as(pointer) for a in arrays), slot,
                                          *(a.ctypes.data_as(pointer) for a in outputs))
            self.calls.append((time.perf_counter() - started) * 1000)
            if status != 0:
                raise RuntimeError(error())
            if not all(np.isfinite(array).all() for array in outputs):
                raise RuntimeError("Non-finite native predictor output")
            return (torch.from_numpy(outputs[0].reshape(1, 1, 1024)),
                    torch.from_numpy(outputs[1].reshape(5, 1, 8, 1, 128)),
                    torch.from_numpy(outputs[2].reshape(5, 1, 8, 1, 128)))

        def close(self):
            if self.handle:
                library.lami_cp_close(self.handle)
                self.handle = None

    programs = []

    class Adapter:
        def get(self):
            return self

        def load_program(self, path):
            if Path(path).resolve() == args.predictor.resolve():
                native = NativeProgram()
                programs.append(native)
                return native
            return Runtime.get().load_program(path)

    validator.Runtime = Adapter()
    args.output_dir.mkdir(parents=True)
    started = time.perf_counter()
    report = None
    try:
        with torch.inference_mode():
            report = validator.validate(
                args.bundle.resolve(), args.checkpoint.resolve(), texts,
                candidate=args.predictor.resolve(), output_dir=args.output_dir / "audio",
                max_frames=args.max_frames, cp_capacity=16, cp_delta_outputs=True)
        native_calls = [value for program in programs for value in program.calls]
        if len(native_calls) != sum(case["codec_frames"] for case in report["cases"]) * 8:
            raise RuntimeError("Expected exactly eight CP forward calls per emitted frame")
        report.update(
            scope="Host closed-loop K8 Talker->native CP->Talker with real omitted embeddings and eagerK8 waveform decode; no Android test",
            original_reference_validator_sha256=digest(ORIGINAL_VALIDATOR),
            kernel=args.mode, native_library_sha256=digest(args.library),
            quant_cache_dir=str(args.quant_cache_dir.resolve()) if args.quant_cache_dir else None,
            quant_cache_mode=args.quant_cache_mode if args.quant_cache_dir else "disabled",
            predictor_sha256=digest(args.predictor), reference_validator_sha256=digest(args.reference_validator),
            bundle_manifest_sha256=digest(args.bundle / "voice-text-bundle.json"),
            source_checkpoint=str(args.checkpoint.resolve()), fixture_texts=texts,
            delegate_threads=args.delegate_threads, projection_threads=args.projection_threads,
            case_timing_scope="Program loads excluded; no inference warmup; first case can include page/cache/weight-packing initialization",
            other_executorch_threads=2, native_open_ms=[p.open_ms for p in programs],
            native_cp_calls=len(native_calls), native_cp_total_ms=sum(native_calls),
            native_cp_median_ms=float(np.median(native_calls)) if native_calls else None,
            elapsed_seconds_including_model_load=time.perf_counter() - started,
            quality_acceptance="pending ASR/listening; code identity is evaluated separately")
        (args.output_dir / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
        print(json.dumps({"mode": args.mode, "status": report["host_validation"],
                          "cases": report["cases"], "native_cp_total_ms": report["native_cp_total_ms"]},
                         ensure_ascii=False), flush=True)
    finally:
        for program in programs:
            program.close()
    if report is None or report["host_validation"] != "passed":
        raise SystemExit("One or more fixtures did not reach EOS; missing audio is not accepted")


if __name__ == "__main__":
    main()
