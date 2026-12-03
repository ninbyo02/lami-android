#!/usr/bin/env python3
"""Compile and benchmark a fixed-16 Qwen3-TTS PCM graph on SM8750."""

import argparse
import csv
import json
import os
from pathlib import Path
import re
import shlex
import statistics
import subprocess
import tempfile
import uuid
import wave

import numpy as np

from benchmark_qwen3_tts_vulkan_decoder import FRAMES, SAMPLE_RATE, SAMPLES, compare_pcm, sha256


SDK_VERSION = "2.50.40.260831"
SDK_HOST = "x86_64-linux-clang"
SDK_ANDROID = "aarch64-android"


def prepare_int32_codes(source: Path, destination: Path, frames: int = FRAMES) -> None:
    """Narrow only code-index tensors. Every Qwen code lies in [0, 2047]."""
    import onnx
    from onnx import TensorProto

    model = onnx.load(source)
    graph = model.graph
    if len(graph.input) != 1 or graph.input[0].name != "codes" or len(graph.output) != 1 or graph.output[0].name != "pcm":
        raise ValueError("Unexpected fixed-shape Qwen decoder inputs or outputs")
    if (graph.input[0].type.tensor_type.elem_type != TensorProto.INT64 or
            [dimension.dim_value for dimension in graph.input[0].type.tensor_type.shape.dim] != [1, 16, frames]):
        raise ValueError(f"Expected fixed{frames} INT64 Qwen codes")

    indices = {"codes"}
    gathers = 0
    for node in graph.node:
        inputs = [i for i, name in enumerate(node.input) if name in indices]
        if not inputs:
            continue
        if node.op_type == "Gather" and inputs == [1]:
            gathers += 1
        elif node.op_type in {"Slice", "Squeeze", "Transpose"} and inputs == [0] and len(node.output) == 1:
            indices.add(node.output[0])
        else:
            raise ValueError(f"Unexpected consumer of the Qwen code indices: {node.op_type} {inputs}")
    if gathers != 16:
        raise ValueError(f"Expected 16 codebook gathers, got {gathers}")
    for value in (*graph.input, *graph.value_info):
        if value.name in indices:
            if value.type.tensor_type.elem_type != TensorProto.INT64:
                raise ValueError(f"Unexpected Qwen code index type: {value.name}")
            value.type.tensor_type.elem_type = TensorProto.INT32

    onnx.checker.check_model(model)
    onnx.save_model(model, destination)


def record(command, log_path: Path, **kwargs) -> None:
    with log_path.open("w", encoding="utf-8") as log:
        subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, check=True, **kwargs)


def host_env(sdk: Path) -> dict:
    return {**os.environ, "LD_LIBRARY_PATH": str(sdk / "lib" / SDK_HOST)}


def inspect_context(sdk: Path, context: Path, directory: Path, frames: int = FRAMES, codes_type: str = "int64",
                    graph_name: str = "model", input_name: str = "codes", output_name: str = "pcm") -> dict:
    output = directory / "context-info.json"
    record([sdk / "bin" / SDK_HOST / "qnn-context-binary-utility", "--context_binary", context,
            "--json_file", output], directory / "context-info.log", env=host_env(sdk), timeout=30)
    info = json.loads(output.read_text(encoding="utf-8"))["info"]
    if (info["backendId"] != 6 or info["socModel"] != 69 or
            info["contextMetadata"]["info"]["dspArch"] != 79 or info["numGraphs"] != 1 or
            not info["buildId"].startswith("v" + SDK_VERSION)):
        raise ValueError("Expected one QAIRT 2.50.40 graph for SM8750 HTP v79")
    graph = info["graphs"][0]["info"]
    inputs = [(row["info"]["name"], row["info"]["dataType"], row["info"]["dimensions"]) for row in graph["graphInputs"]]
    outputs = [(row["info"]["name"], row["info"]["dataType"], row["info"]["dimensions"]) for row in graph["graphOutputs"]]
    input_type = {"int32": "QNN_DATATYPE_INT_32", "int64": "QNN_DATATYPE_INT_64"}[codes_type]
    if (graph["graphName"] != graph_name or inputs != [(input_name, input_type, [1, 16, frames])] or
            outputs != [(output_name, "QNN_DATATYPE_FLOAT_32", [1, 1, frames * (SAMPLE_RATE * 80 // 1000)])]):
        raise ValueError(f"Unexpected HTP input/output contract: {inputs} -> {outputs}")
    return {"build_id": info["buildId"], "inputs": inputs, "outputs": outputs,
            "spill_fill_buffer_bytes": graph["graphBlobInfo"]["info"]["spillFillBufferSize"]}


def save_report(path: Path, report: dict) -> None:
    encoded = json.dumps(report, indent=2, allow_nan=False) + "\n"
    path.write_text(encoded, encoding="utf-8")
    print(encoded, end="")


def compile_decoder(args) -> None:
    sdk, onnx = (path.resolve(strict=True) for path in (args.sdk, args.onnx))
    python = args.python.absolute()
    out = args.output_dir.resolve()
    out.mkdir(parents=True)
    python_path = os.pathsep.join(filter(None, (str(sdk / "lib/python"), os.environ.get("PYTHONPATH"))))
    tool_env = {**host_env(sdk), "PYTHONPATH": python_path, "QNN_SDK_ROOT": str(sdk),
                "QAIRT_SDK_ROOT": str(sdk), "OMP_NUM_THREADS": "2", "OPENBLAS_NUM_THREADS": "2"}
    host_bin = sdk / "bin" / SDK_HOST
    host_lib = sdk / "lib" / SDK_HOST
    record([python, host_bin / "qnn-onnx-converter", "--input_network", onnx, "--output_path", out / "model.cpp",
            "--float_bitwidth", "16", "--preserve_io"], out / "convert.log", env=tool_env, cwd=out, timeout=300)
    record([python, host_bin / "qnn-model-lib-generator", "-c", out / "model.cpp", "-b", out / "model.bin",
            "-o", out / "lib", "-t", SDK_HOST], out / "library.log", env=tool_env, cwd=out, timeout=300)
    graph = out / "htp-graph.json"
    graph.write_text(json.dumps({"graphs": [{"graph_names": ["model"], "vtcm_mb": 8}],
                                 "devices": [{"soc_model": 69, "dsp_arch": "v79"}]}), encoding="utf-8")
    config = out / "htp-config.json"
    config.write_text(json.dumps({"backend_extensions": {
        "shared_library_path": str(host_lib / "libQnnHtpNetRunExtensions.so"),
        "config_file_path": str(graph),
    }}), encoding="utf-8")
    context_name = f"qwen-decoder-fixed{args.frames}"
    record([host_bin / "qnn-context-binary-generator", "--model", out / "lib" / SDK_HOST / "libmodel.so",
            "--backend", host_lib / "libQnnHtp.so", "--config_file", config, "--binary_file", context_name,
            "--output_dir", out, "--log_level", "info"], out / "compile.log", env=host_env(sdk), cwd=out, timeout=360)
    context = out / f"{context_name}.bin"
    save_report(out / "report.json", {"status": "host_compiled", "backend": "HTP v79 / SM8750",
                "precision": "float_bitwidth=16, preserve_io, no calibration or INT8 quantization",
                "onnx_sha256": sha256(onnx), "context_sha256": sha256(context), "context_bytes": context.stat().st_size,
                **inspect_context(sdk, context, out, args.frames, args.codes_type)})


def compile_gpu_decoder(args) -> None:
    sdk, onnx, ndk = (path.resolve(strict=True) for path in (args.sdk, args.onnx, args.ndk))
    out = args.output_dir.resolve()
    out.mkdir(parents=True)
    converted = out / "decoder-int32.onnx"
    prepare_int32_codes(onnx, converted)
    tool_env = {**host_env(sdk), "PATH": f"{ndk}{os.pathsep}{os.environ['PATH']}",
                "PYTHONPATH": os.pathsep.join(filter(None, (str(sdk / "lib/python"), os.environ.get("PYTHONPATH")))),
                "QNN_SDK_ROOT": str(sdk), "QAIRT_SDK_ROOT": str(sdk), "OMP_NUM_THREADS": "2", "OPENBLAS_NUM_THREADS": "2"}
    host_bin = sdk / "bin" / SDK_HOST
    record([args.python.absolute(), host_bin / "qnn-onnx-converter", "--input_network", converted,
            "--output_path", out / "model.cpp", "--float_bitwidth", "32", "--preserve_io"],
           out / "convert.log", env=tool_env, cwd=out, timeout=300)
    record([args.python.absolute(), host_bin / "qnn-model-lib-generator", "-c", out / "model.cpp", "-b", out / "model.bin",
            "-o", out / "lib", "-t", SDK_HOST, SDK_ANDROID], out / "library.log", env=tool_env, cwd=out, timeout=300)
    models = {architecture: out / "lib" / architecture / "libmodel.so" for architecture in (SDK_HOST, SDK_ANDROID)}
    save_report(out / "report.json", {"status": "host_compiled", "scope": "QNN fixed16 Android CPU/GPU model library",
                "precision": "float_bitwidth=32, preserve_io", "source_onnx_sha256": sha256(onnx),
                "int32_onnx_sha256": sha256(converted), "codes_shape": [1, 16, FRAMES], "codes_type": "int32",
                "pcm_shape": [1, 1, SAMPLES], "pcm_type": "float32",
                "model_sha256": {architecture: sha256(model) for architecture, model in models.items()}})


def read_profile(path: Path, warmup: int, repeats: int, require_htp: bool = True) -> dict:
    initialization = {}
    execution = {}
    with path.open(newline="", encoding="utf-8") as stream:
        for row in csv.reader(stream):
            if len(row) != 7 or row[3].strip() != "US":
                continue
            stage, source = row[1].strip(), row[4].strip()
            label = row[6].strip() if source == "BACKEND" else source
            if stage == "INIT":
                initialization.setdefault(label, []).append(int(row[2]) / 1000)
            if stage == "EXECUTE":
                execution.setdefault(label, []).append(int(row[2]) / 1000)
    accelerator = execution.get("Accelerator (execute) time")
    netrun = execution.get("NETRUN")
    if netrun is None or len(netrun) != warmup + repeats:
        raise RuntimeError("QNN profiling must show client timings for every invocation")
    if require_htp and (accelerator is None or len(accelerator) != warmup + repeats):
        raise RuntimeError("QNN HTP profiling must show accelerator timings for every invocation")
    return {"initialization_ms": initialization, "execution_ms": {
        label: {"samples_ms": times, "warm_median_ms": statistics.median(times[warmup:])}
        for label, times in execution.items() if len(times) == warmup + repeats}}


def read_reference(path: Path) -> tuple[Path, np.ndarray]:
    report = json.loads(path.read_text(encoding="utf-8"))
    codes, pcm = (path.parent / name for name in ("first16-codes-i64.bin", "cpu-0.bin"))
    if (codes.stat().st_size != 16 * FRAMES * 8 or sha256(codes) != report["input_sha256"] or
            pcm.stat().st_size != SAMPLES * 4 or sha256(pcm) != report["cpu"]["pcm_sha256"]):
        raise ValueError("Unexpected CPU fixture size or hash")
    code_ids = np.fromfile(codes, dtype="<i8")
    reference_pcm = np.fromfile(pcm, dtype="<f4")
    if (code_ids.min() < 0 or code_ids.max() >= 2048 or not np.isfinite(reference_pcm).all() or
            not np.any(reference_pcm != reference_pcm[0])):
        raise ValueError("Invalid reference codes or PCM")
    return codes, reference_pcm


def pcm_metrics(out: Path, reference: np.ndarray, candidate: np.ndarray) -> dict:
    if (candidate.size != SAMPLES or not np.isfinite(candidate).all() or
            np.max(np.abs(candidate)) > 1.00001 or not np.any(np.abs(candidate) > 1e-5) or
            not np.any(candidate != candidate[0])):
        raise RuntimeError("Invalid QNN PCM output")
    for name, samples in (("reference", reference), ("candidate", candidate)):
        with wave.open(str(out / f"{name}.wav"), "wb") as audio:
            audio.setparams((1, 2, SAMPLE_RATE, 0, "NONE", "not compressed"))
            audio.writeframes(np.rint(np.clip(samples, -1, 1) * 32767).astype("<i2").tobytes())
    delta = candidate.astype(np.float64) - reference
    ref_energy = np.mean(reference.astype(np.float64) ** 2)
    noise_energy = np.mean(delta ** 2)
    return {**compare_pcm(reference, candidate), "correlation": float(np.corrcoef(reference, candidate)[0, 1]),
            "snr_db": float(10 * np.log10(ref_energy / noise_energy)) if noise_energy else None}


def verify_execution_metadata(path: Path, backend_path: str, count: int) -> None:
    metadata = path.read_text(encoding="utf-8")
    command = re.search(r"^command: (.+)$", metadata, re.MULTILINE)
    inferences = re.search(r"^inferences_completed: (\d+)$", metadata, re.MULTILINE)
    if command is None or inferences is None or int(inferences[1]) != count:
        raise RuntimeError("QNN execution metadata does not confirm every inference completed")
    selected = re.findall(r"(?:^|\s)--backend(?:=|\s+)([^\s]+)", command[1])
    if selected != [backend_path]:
        raise RuntimeError(f"Unexpected backends in QNN execution metadata: {selected}")


def run_android(args, sdk: Path, out: Path, files: dict, model_options: list[str], backend: str,
                reader: str | None, input_name: str = "codes") -> dict:
    adb = [args.adb, "-s", args.serial]

    def phone(*command):
        return subprocess.check_output([*adb, *command], text=True, timeout=30).strip()

    if phone("get-state") != "device" or phone("shell", "getprop", "ro.soc.model") != "SM8750" or phone("shell", "getprop", "ro.product.cpu.abi") != "arm64-v8a":
        raise RuntimeError("Benchmark requires a connected SM8750 arm64 Android device")
    files = {**files, "bin/qnn-net-run": sdk / "bin" / SDK_ANDROID / "qnn-net-run",
             f"lib/{backend}": sdk / "lib" / SDK_ANDROID / backend}
    remote = "/data/local/tmp/lami-qwen-qnn-" + uuid.uuid4().hex
    backend_path = f"{remote}/lib/{backend}"
    config_args = []
    if backend == "libQnnGpu.so":
        config = out / "gpu-config.json"
        options = out / "gpu-graph.json"
        options.write_text(json.dumps({"graph_names": ["model"], "precision_mode": "fp32"}), encoding="utf-8")
        config.write_text(json.dumps({"backend_extensions": {
            "shared_library_path": f"{remote}/lib/libQnnGpuNetRunExtensions.so",
            "config_file_path": f"{remote}/gpu-graph.json",
        }}), encoding="utf-8")
        files.update({"gpu-config.json": config, "gpu-graph.json": options,
                      "lib/libQnnGpuNetRunExtensions.so": sdk / "lib" / SDK_ANDROID / "libQnnGpuNetRunExtensions.so"})
        config_args = ["--config_file", f"{remote}/gpu-config.json"]
    count = args.warmup + args.repeats
    phone("shell", "mkdir", "-p", f"{remote}/bin", f"{remote}/lib", f"{remote}/dsp")
    try:
        hashes = {name: sha256(path) for name, path in files.items()}
        for name, path in files.items():
            subprocess.run([*adb, "push", path, f"{remote}/{name}"], check=True, timeout=180)
        for name, digest in hashes.items():
            if phone("shell", "sha256sum", f"{remote}/{name}").split()[0] != digest:
                raise RuntimeError(f"Device payload hash mismatch: {name}")
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8") as listing:
            listing.write(f"{input_name}:={remote}/codes.bin\n")
            listing.flush()
            phone("push", listing.name, f"{remote}/inputs.txt")
        phone("shell", "chmod", "755", f"{remote}/bin/qnn-net-run")
        launch = [f"{remote}/bin/qnn-net-run", model_options[0], f"{remote}/{model_options[1]}",
                  "--backend", backend_path,
                  "--input_list", f"{remote}/inputs.txt", "--output_dir", f"{remote}/output", "--num_inferences",
                  str(count), "--keep_num_outputs", "1",
                  "--use_native_input_files", "--use_native_output_files", "--profiling_level", "basic", "--log_level", "info"]
        launch.extend(config_args)
        if backend != "libQnnCpu.so":
            launch.extend(("--perf_profile", args.perf_profile))
        record([*adb, "shell", f"LD_LIBRARY_PATH={remote}/lib ADSP_LIBRARY_PATH={remote}/dsp {shlex.join(launch)}"],
               out / "device.log", timeout=180)
        subprocess.run([*adb, "pull", f"{remote}/output", out], check=True, timeout=45)
    finally:
        subprocess.run([*adb, "shell", "rm", "-rf", remote], check=False, timeout=30)

    output = out / "output"
    verify_execution_metadata(output / "execution_metadata.yaml", backend_path, count)
    profile_logs = list(output.glob("qnn-profiling-data_*.log"))
    if len(profile_logs) != 1:
        raise RuntimeError("Expected one QNN profile log")
    profile_csv = out / "profile.csv"
    viewer = sdk / "bin" / SDK_HOST / "qnn-profile-viewer"
    reader_args = ["--reader", sdk / "lib" / SDK_HOST / reader] if reader else []
    record([viewer, *reader_args, "--input_log", profile_logs[0], "--output", profile_csv],
           out / "profile.log", env=host_env(sdk), timeout=30)
    profile = read_profile(profile_csv, args.warmup, args.repeats, require_htp=backend == "libQnnHtp.so")
    if backend == "libQnnGpu.so":
        gpu_profile = out / "gpu-profile.json"
        with (out / "gpu-profile.log").open("w", encoding="utf-8") as log:
            result = subprocess.run(
                [viewer, "--reader", sdk / "lib" / SDK_HOST / "libQnnGpuProfilingReader.so",
                 "--input_log", profile_logs[0], "--output", gpu_profile],
                stdout=log, stderr=subprocess.STDOUT, env=host_env(sdk), timeout=30,
            )
        profile["gpu_profile"] = gpu_profile.name if result.returncode == 0 and gpu_profile.is_file() else None
        profile["gpu_backend_evidence"] = [
            line for line in (out / "device.log").read_text(encoding="utf-8").splitlines()
            if re.search(r"Creating context for Adreno|QNN GPU API Version", line)
        ]
    return {"backend": backend, "payload_sha256": hashes, "inferences_completed": count, **profile}


def benchmark_decoder(args) -> None:
    sdk, context, cpu_report = (path.resolve(strict=True) for path in (args.sdk, args.context, args.cpu_report))
    codes, reference_pcm = read_reference(cpu_report)
    if sha256(context) != args.context_sha256:
        raise ValueError("Unexpected HTP context hash")
    out = args.output_dir.resolve()
    out.mkdir(parents=True)
    graph_name, input_name, output_name = (("qnn_partition_0", "serving_default_args_0", "serving_default_output_0_output")
                                         if args.litert_context else ("model", "codes", "pcm"))
    metadata = inspect_context(sdk, context, out, args.frames, args.codes_type, graph_name, input_name, output_name)
    context_codes = codes
    if args.frames != FRAMES or args.codes_type != "int64":
        fixture = np.fromfile(codes, dtype="<i8").reshape(16, FRAMES)
        padded = np.zeros((16, args.frames), dtype={"int32": "<i4", "int64": "<i8"}[args.codes_type])
        padded[:, :FRAMES] = fixture
        context_codes = out / "padded-codes.bin"
        padded.tofile(context_codes)
    files = {"graph.bin": context, "codes.bin": context_codes,
             "dsp/libQnnHtpV79Skel.so": sdk / "lib/hexagon-v79/unsigned/libQnnHtpV79Skel.so"}
    for library in ("libQnnSystem.so", "libQnnHtpV79Stub.so", "libQnnHtpPrepare.so", "libQnnHtpNetRunExtensions.so"):
        files[f"lib/{library}"] = sdk / "lib" / SDK_ANDROID / library
    profile = run_android(args, sdk, out, files, ["--retrieve_context", "graph.bin"],
                          "libQnnHtp.so", "libQnnHtpProfilingReader.so", input_name)
    output = out / "output" / "Result_0" / f"{output_name}.raw"
    expected_samples = args.frames * (SAMPLE_RATE * 80 // 1000)
    decoded = np.fromfile(output, dtype="<f4")
    if decoded.size != expected_samples or not np.isfinite(decoded).all():
        raise ValueError("Unexpected HTP PCM output size or values")
    candidate_pcm = decoded[:SAMPLES]
    save_report(out / "report.json", {
        "status": "executed", "scope": "SM8750 HTP, one resident fixed-code PCM graph; no CPU execution provider",
        "cpu_reference_scope": "Desktop XNNPACK; used for PCM comparison only",
        "audio_duration_ms": SAMPLES * 1000 / SAMPLE_RATE, "perf_profile": args.perf_profile,
        "fixture_frames": FRAMES, "context_frames": args.frames,
        "warmup": args.warmup, "repeats": args.repeats,
        "fixture_codes_sha256": sha256(codes),
        "reference_pcm_sha256": sha256(cpu_report.parent / "cpu-0.bin"), "output_pcm_sha256": sha256(output),
        "pcm_comparison": pcm_metrics(out, reference_pcm, candidate_pcm), **metadata, **profile,
    })


def benchmark_cpu_gpu(args) -> None:
    sdk, model, cpu_report = (path.resolve(strict=True) for path in (args.sdk, args.model, args.cpu_report))
    codes, reference_pcm = read_reference(cpu_report)
    if sha256(model) != args.model_sha256:
        raise ValueError("Unexpected Android QNN model hash")
    out = args.output_dir.resolve()
    out.mkdir(parents=True)
    codes_i32 = out / "codes.i32le"
    np.fromfile(codes, dtype="<i8").astype("<i4").tofile(codes_i32)
    backend = "libQnnGpu.so" if args.backend == "gpu" else "libQnnCpu.so"
    files = {"lib/model.so": model, "codes.bin": codes_i32,
             "lib/libQnnSystem.so": sdk / "lib" / SDK_ANDROID / "libQnnSystem.so"}
    profile = run_android(args, sdk, out, files, ["--model", "lib/model.so"], backend, None)
    output = out / "output/Result_0/pcm.raw"
    save_report(out / "report.json", {
        "status": "executed", "scope": f"SM8750 QNN {args.backend.upper()}, one resident fixed-code PCM graph; only the named backend was loaded",
        "cpu_reference_scope": "Desktop XNNPACK; used for PCM comparison only",
        "audio_duration_ms": SAMPLES * 1000 / SAMPLE_RATE, "perf_profile": args.perf_profile if args.backend == "gpu" else None,
        "gpu_graph_precision": "fp32" if args.backend == "gpu" else None,
        "warmup": args.warmup, "repeats": args.repeats, "fixture_codes_sha256": sha256(codes),
        "reference_pcm_sha256": sha256(cpu_report.parent / "cpu-0.bin"), "output_pcm_sha256": sha256(output),
        "pcm_comparison": pcm_metrics(out, reference_pcm, np.fromfile(output, dtype="<f4")), **profile,
    })


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    int32 = commands.add_parser("int32")
    int32.add_argument("--onnx", type=Path, required=True)
    int32.add_argument("--output", type=Path, required=True)
    int32.add_argument("--frames", type=int, default=FRAMES)
    compiler = commands.add_parser("compile")
    compiler.add_argument("--frames", type=int, default=FRAMES)
    compiler.add_argument("--codes-type", choices=("int64", "int32"), default="int64")
    gpu_compiler = commands.add_parser("compile-gpu")
    gpu_compiler.add_argument("--ndk", type=Path, required=True, help="Android NDK directory containing ndk-build")
    for command in (compiler, gpu_compiler):
        command.add_argument("--onnx", type=Path, required=True)
        command.add_argument("--python", type=Path, required=True, help="Python environment with QAIRT converter dependencies")
    device = commands.add_parser("benchmark")
    device.add_argument("--context", type=Path, required=True)
    device.add_argument("--context-sha256", required=True)
    device.add_argument("--frames", type=int, default=FRAMES)
    device.add_argument("--codes-type", choices=("int64", "int32"), default="int64")
    device.add_argument("--litert-context", action="store_true", help="Use LiteRT's extracted single-dispatch context names")
    gpu_device = commands.add_parser("benchmark-model")
    gpu_device.add_argument("--backend", choices=("cpu", "gpu"), required=True)
    gpu_device.add_argument("--model", type=Path, required=True)
    gpu_device.add_argument("--model-sha256", required=True)
    for command in (device, gpu_device):
        command.add_argument("--adb", default="adb")
        command.add_argument("--serial", required=True)
        command.add_argument("--cpu-report", type=Path, required=True, help="Fixed16 desktop benchmark report with CPU PCM and codes")
        command.add_argument("--warmup", type=int, default=3)
        command.add_argument("--repeats", type=int, default=10)
        command.add_argument("--perf-profile", choices=("default", "balanced", "high_performance", "burst"), default="high_performance")
    for command in (compiler, gpu_compiler, device, gpu_device):
        command.add_argument("--sdk", type=Path, required=True)
        command.add_argument("--output-dir", type=Path, required=True)
    args = parser.parse_args()
    if args.command == "int32":
        if args.onnx.resolve() == args.output.resolve() or not 2 <= args.frames <= 256:
            parser.error("Provide a different output path and a frame count in 2–256")
        prepare_int32_codes(args.onnx, args.output, args.frames)
    elif args.command == "compile":
        if not 2 <= args.frames <= 256:
            parser.error("Provide a frame count in 2–256")
        compile_decoder(args)
    elif args.command == "compile-gpu":
        compile_gpu_decoder(args)
    else:
        if args.warmup < 0 or args.repeats <= 0:
            parser.error("Warmup must be nonnegative and repeats must be positive")
        if args.command == "benchmark" and not FRAMES <= args.frames <= 256:
            parser.error(f"Benchmark context must accept at least {FRAMES} frames and at most 256 frames")
        benchmark = benchmark_decoder if args.command == "benchmark" else benchmark_cpu_gpu
        benchmark(args)


if __name__ == "__main__":
    main()
