#!/usr/bin/env python3
"""Stage/build a silent Light5 CPU/GPU replay; run only with an explicit ADB serial.

The replay measures fixed-shape denoising plus vocoding, including GPU transfers.
It does not install an APK, play audio, train a model, or change LAMI settings.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import shutil
import statistics
import subprocess
import sys

from probe_supertonic_light5_gpu import VECTOR_INPUTS, VOICE_SHA256, require, sha256, write_json

ROOT = Path(__file__).resolve().parent
LITERT_ARM64 = {
    "libLiteRt.so": "e5b7e3413a8b428b1a1b669f368cf613058868bc7b63e10d0b9c2e6ba55c97d8",
    "libLiteRtClGlAccelerator.so": "c200369269a3994b646a8d0ac56ff29127c6ce742abcfd345a7d478eab3b6c6d",
}


def checksum_list(directory):
    files = sorted(path for path in directory.rglob("*") if path.is_file() and path.name != "SHA256SUMS")
    (directory / "SHA256SUMS").write_text("".join(f"{sha256(path)}  {path.relative_to(directory).as_posix()}\n" for path in files))


def verify(directory):
    for line in (directory / "SHA256SUMS").read_text().splitlines():
        digest, name = line.split("  ", 1)
        path = (directory / name).resolve(strict=True)
        require(path.is_relative_to(directory.resolve()), "Checksum path escapes the bundle")
        require(sha256(path) == digest, f"Checksum mismatch: {name}")


def summarize(log, exit_code, repeats):
    events = []
    for line in log.read_text().splitlines():
        try:
            event = json.loads(line)
        except json.JSONDecodeError:
            continue
        if isinstance(event, dict) and "event" in event:
            events.append(event)
    times = [event["offline_core_pcm_ms"] for event in events if event.get("phase") == "measured"]
    complete = any(event.get("event") == "complete" for event in events)
    passed = exit_code == 0 and complete and len(times) == repeats
    return {"status": "passed" if passed else "failed", "exit_code": exit_code, "events": events,
            "median_core_ms": statistics.median(times) if passed else None}


def stage(args):
    import numpy as np
    import onnxruntime as ort

    sys.path.insert(0, str(ROOT.parent))
    from provision_tts_comparison_models import validate_supertonic
    bundle = validate_supertonic(args.runtime_model)
    require(sha256(args.runtime_model / "voice.bin") == VOICE_SHA256, "Selected learned voice differs")
    source = json.loads((args.exports / "export.json").read_text())
    require(source["status"] == "passed", "LiteRT conversion did not pass")
    baseline = args.output / "baseline"
    baseline.mkdir()
    options = ort.SessionOptions()
    options.intra_op_num_threads = args.threads
    options.inter_op_num_threads = 1
    sessions = {}
    for name in ("vector_estimator", "vocoder"):
        model = args.runtime_model / f"{name}.int8.onnx"
        shutil.copy2(model, baseline / model.name)
        sessions[name] = ort.InferenceSession(str(model), sess_options=options, providers=["CPUExecutionProvider"])
    cases = sorted({row["case"] for row in source["models"] if not args.case or row["case"] in args.case})
    require(bool(cases), "No matching conversion cases")
    receipt = {"status": "running", "scope": "fixed-shape core only; CPU frontend excluded", "cases": [],
               "runtime_bundle_sha256": bundle.content_sha256, "voice_sha256": VOICE_SHA256,
               "onnxruntime_reference_version": ort.__version__, "script_sha256": sha256(Path(__file__)),
               "android_speedup_established": False, "audio_playback": False, "training_performed": False}
    for case in cases:
        rows = [row for row in source["models"] if row["case"] == case]
        require({row["stage"] for row in rows} == {"vector_estimator", "vocoder"}, "Both stages are required")
        destination = args.output / case
        destination.mkdir()
        fixture_hashes = {row["fixture_sha256"] for row in rows}
        require(len(fixture_hashes) == 1, "Stage fixtures differ")
        for row in rows:
            model = args.exports / row["model"]
            require(sha256(model) == row["model_sha256"], "LiteRT model differs")
            require(row["input_names"] == list(VECTOR_INPUTS if row["stage"] == "vector_estimator" else ("latent",)), "Unexpected conversion bindings")
            shutil.copy2(model, destination / f"{row['stage']}.tflite")
        fixture = Path(rows[0]["fixture"])
        require(sha256(fixture) in fixture_hashes, "Fixture differs")
        with np.load(fixture, allow_pickle=False) as data:
            def save(name, value):
                value = np.ascontiguousarray(value, dtype="<f4")
                require(np.isfinite(value).all(), f"Nonfinite fixture: {name}")
                value.tofile(destination / f"{name}.f32le")
                (destination / f"{name}.shape").write_text(" ".join(str(size) for size in value.shape) + "\n")
            for name in VECTOR_INPUTS:
                save(name, data[name])
            for step in range(5):
                save(f"vector-step{step}", data["vector_steps"][step])
            save("pcm_fp32", data["pcm_fp32"])
            latent = data["noisy_latent"].copy()
            inputs = {name: data[name].copy() for name in VECTOR_INPUTS}
            for step in range(5):
                inputs.update(noisy_latent=latent, current_step=np.array([step], np.float32))
                latent = sessions["vector_estimator"].run(None, inputs)[0]
            pcm = sessions["vocoder"].run(None, {"latent": latent})[0].reshape(-1)
            save("pcm_int8", pcm)
            latent_frames = data["noisy_latent"].shape[-1]
        receipt["cases"].append({"case": case, "fixture_sha256": rows[0]["fixture_sha256"],
                                 "latent_frames": latent_frames,
                                 "models": {row["stage"]: row["model_sha256"] for row in rows}})
    receipt["status"] = "passed"
    write_json(args.output / "manifest.json", receipt)
    checksum_list(args.output)
    print(f"Staged {len(cases)} cases in {args.output}")


def build(args):
    runtime = args.output / "runtime-arm64"
    runtime.mkdir()
    for name, digest in LITERT_ARM64.items():
        require(sha256(args.android_runtime / name) == digest, f"Expected pinned LiteRT 2.3.0: {name}")
        shutil.copy2(args.android_runtime / name, runtime / name)
    shutil.copy2(args.android_ort_library, runtime / "libonnxruntime.so")
    include = args.output / "include/litert/build_common/build_config.h"
    include.parent.mkdir(parents=True)
    config = (args.sdk / "litert/build_common/build_config.h.in").read_text()
    config = config.replace("#cmakedefine01 LITERT_BUILD_CONFIG_DISABLE_GPU", "#define LITERT_BUILD_CONFIG_DISABLE_GPU 0")
    config = config.replace("#cmakedefine01 LITERT_BUILD_CONFIG_DISABLE_NPU", "#define LITERT_BUILD_CONFIG_DISABLE_NPU 1")
    include.write_text(config)
    compiler = args.ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang++"
    sources = {"litert": ROOT / "supertonic_light5_litert_probe.cpp", "ort": ROOT / "supertonic_light5_ort_probe.cpp"}
    ort_headers = ROOT.parents[1] / "app/src/main/cpp/ort27"
    common = ["-std=c++17", "-O2", "-Wall", "-Wextra"]
    litert_includes = [f"-I{args.output / 'include'}", f"-I{args.sdk}"]
    recipes = [
        ("light5-litert-arm64", [str(compiler), *common, *litert_includes, str(sources["litert"]), f"-L{runtime}", "-lLiteRt", "-static-libstdc++", "-Wl,-z,max-page-size=16384"]),
        ("light5-ort-arm64", [str(compiler), *common, f"-I{ort_headers}", str(sources["ort"]), str(runtime / "libonnxruntime.so"), "-static-libstdc++", "-Wl,-z,max-page-size=16384"]),
    ]
    if args.host_runtime:
        host_runtime = args.output / "runtime-host"
        host_runtime.mkdir(exist_ok=True)
        shutil.copy2(args.host_runtime / "libLiteRt.so", host_runtime / "libLiteRt.so")
        recipes.append(("light5-litert-host-cpu", ["clang++", *common, *litert_includes, "-DLAMI_HOST_CPU_ONLY", str(sources["litert"]),
                                                 f"-L{host_runtime}", "-lLiteRt", "-Wl,-rpath,$ORIGIN/runtime-host"]))
    if args.host_ort_library:
        host_runtime = args.output / "runtime-host"
        host_runtime.mkdir(exist_ok=True)
        # ORT's Python wheel ships a versioned filename but its ELF SONAME is
        # libonnxruntime.so.1. Keep the local replay independent of that layout.
        host_ort = host_runtime / "libonnxruntime.so.1"
        shutil.copy2(args.host_ort_library, host_ort)
        recipes.append(("light5-ort-host-cpu", ["clang++", *common, f"-I{ort_headers}", str(sources["ort"]),
                                              str(host_ort), "-Wl,-rpath,$ORIGIN/runtime-host"]))
    receipt = {"status": "running", "sources": {name: sha256(path) for name, path in sources.items()},
               "script_sha256": sha256(Path(__file__)), "builds": []}
    for name, command in recipes:
        target = args.output / name
        command += ["-o", str(target)]
        with (args.output / f"{name}.log").open("w") as log:
            subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, check=True)
        receipt["builds"].append({"name": name, "sha256": sha256(target), "command": command})
        write_json(args.output / "build.json", receipt)
    receipt["status"] = "passed"
    write_json(args.output / "build.json", receipt)
    checksum_list(args.output)
    print(f"Built {len(recipes)} native runners in {args.output}")


def run(args):
    require(re.fullmatch(r"[a-zA-Z0-9:._-]+", args.serial) is not None, "Invalid ADB serial")
    verify(args.bundle)
    verify(args.build)
    build_receipt = json.loads((args.build / "build.json").read_text())
    manifest = json.loads((args.bundle / "manifest.json").read_text())
    require(build_receipt["status"] == manifest["status"] == "passed", "Unverified build or payload")
    adb = [str(args.adb), "-s", args.serial]
    def capture(*command):
        return subprocess.check_output([*adb, *command], text=True).strip()
    require(capture("get-state") == "device", "Requested phone is not connected")
    require(capture("shell", "getprop", "ro.product.cpu.abi") == "arm64-v8a", "An arm64 phone is required")
    model = capture("shell", "getprop", "ro.product.model")
    require(model == args.expected_model, f"Expected {args.expected_model}, found {model}")
    receipt = {"status": "running", "serial": args.serial, "model": model, "results": [],
               "int8_reference": args.int8_reference,
               "build_sha256": sha256(args.build / "build.json"), "payload_sha256": sha256(args.bundle / "manifest.json"),
               "scope": "fixed-shape denoiser plus vocoder; not app first audio or NPU overlap",
               "app_settings_changed": False, "audio_playback": False, "training_performed": False}
    write_json(args.output / "report.json", receipt)
    for name, command in (("properties", ["shell", "getprop"]), ("thermal-before", ["shell", "dumpsys", "thermalservice"])):
        (args.output / f"{name}.txt").write_text(capture(*command) + "\n")
    remote = capture("shell", "mktemp", "-d", "/data/local/tmp/lami-light5-gpu.XXXXXX")
    require(re.fullmatch(r"/data/local/tmp/lami-light5-gpu\.[a-zA-Z0-9]+", remote) is not None, "Unexpected temporary directory")
    try:
        for source, name in ((args.bundle, "payload"), (args.build, "build")):
            subprocess.run([*adb, "push", str(source), f"{remote}/{name}"], check=True, stdout=subprocess.DEVNULL)
            (args.output / f"{name}-device-checksums.txt").write_text(capture("shell", f"cd {remote}/{name} && sha256sum -c SHA256SUMS") + "\n")
        subprocess.run([*adb, "shell", "chmod", "700", f"{remote}/build/light5-litert-arm64", f"{remote}/build/light5-ort-arm64"], check=True)
        for case_index, case in enumerate(manifest["cases"]):
            name = case["case"]
            require(name in ("opening", "greeting", "appliance"), "Unexpected case name")
            if args.case and name not in args.case:
                continue
            modes = args.backend or ["onnx_cpu_int8", "litert_cpu_fp32", "litert_gpu_fp32"]
            modes = list(modes)
            if case_index % 2:
                modes.reverse()
            for mode in modes:
                prefix = f"{name}-{mode}"
                fixture = f"{remote}/payload/{name}"
                output = f"{remote}/{prefix}.f32le"
                if mode == "onnx_cpu_int8":
                    command = [f"{remote}/build/light5-ort-arm64", f"{remote}/payload/baseline/vector_estimator.int8.onnx",
                               f"{remote}/payload/baseline/vocoder.int8.onnx", fixture, str(args.threads), str(args.warmups), str(args.repeats), output,
                               "int8-device-repeatability" if args.int8_reference == "device-repeatability" else "int8"]
                else:
                    command = [f"{remote}/build/light5-litert-arm64", f"{remote}/build/runtime-arm64", f"{fixture}/vector_estimator.tflite",
                               f"{fixture}/vocoder.tflite", fixture, "gpu-fp32" if mode == "litert_gpu_fp32" else "cpu",
                               str(args.threads), str(args.warmups), str(args.repeats), output]
                # All remote tokens above are generated from validated names,
                # integers and the mktemp path; no user text enters this shell.
                shell = f"LD_LIBRARY_PATH={remote}/build/runtime-arm64 " + " ".join(command)
                with (args.output / f"{prefix}.log").open("w") as log:
                    result = subprocess.run([*adb, "shell", shell], stdout=log, stderr=subprocess.STDOUT)
                row = dict(summarize(args.output / f"{prefix}.log", result.returncode, args.repeats), case=name, backend=mode)
                receipt["results"].append(row)
                write_json(args.output / "report.json", receipt)
                if row["status"] == "passed" or any(event.get("event") == "diagnostic_pcm" for event in row["events"]):
                    subprocess.run([*adb, "pull", output, str(args.output / f"{prefix}.f32le")], check=True, stdout=subprocess.DEVNULL)
        receipt["status"] = "passed" if all(row["status"] == "passed" for row in receipt["results"]) else "failed"
        (args.output / "thermal-after.txt").write_text(capture("shell", "dumpsys", "thermalservice") + "\n")
        write_json(args.output / "report.json", receipt)
    finally:
        subprocess.run([*adb, "shell", "rm", "-rf", remote], check=False)
    require(receipt["status"] == "passed", "Some device probes failed; inspect the preserved report and logs")
    print(f"Saved device measurements in {args.output}")


def host(args):
    verify(args.bundle)
    verify(args.build)
    build = args.build.resolve()
    bundle = args.bundle.resolve()
    manifest = json.loads((bundle / "manifest.json").read_text())
    receipt = {"status": "running", "scope": "host C++ replay; CPU only; Android runtime not executed",
               "build_sha256": sha256(build / "build.json"), "payload_sha256": sha256(bundle / "manifest.json"), "results": []}
    for case in manifest["cases"]:
        name = case["case"]
        for mode in ("onnx_cpu_int8", "litert_cpu_fp32"):
            prefix = f"{name}-{mode}"
            pcm = args.output.resolve() / f"{prefix}.f32le"
            if mode == "onnx_cpu_int8":
                command = [build / "light5-ort-host-cpu", bundle / "baseline/vector_estimator.int8.onnx",
                           bundle / "baseline/vocoder.int8.onnx", bundle / name,
                           args.threads, args.warmups, args.repeats, pcm, "int8"]
            else:
                command = [build / "light5-litert-host-cpu", build / "runtime-host", bundle / name / "vector_estimator.tflite",
                           bundle / name / "vocoder.tflite", bundle / name, "cpu", args.threads, args.warmups, args.repeats, pcm]
            with (args.output / f"{prefix}.log").open("w") as log:
                result = subprocess.run([str(value) for value in command], stdout=log, stderr=subprocess.STDOUT)
            row = dict(summarize(args.output / f"{prefix}.log", result.returncode, args.repeats), case=name, backend=mode)
            receipt["results"].append(row)
            write_json(args.output / "report.json", receipt)
            print(prefix, row["status"], row["median_core_ms"], flush=True)
    receipt["status"] = "passed" if all(row["status"] == "passed" for row in receipt["results"]) else "failed"
    write_json(args.output / "report.json", receipt)
    require(receipt["status"] == "passed", "Host validation failed; inspect the preserved logs")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("stage", "build", "run", "host"):
        sub = commands.add_parser(name)
        sub.add_argument("--output", type=Path, required=True)
        if name == "stage":
            sub.add_argument("--exports", type=Path, required=True)
            sub.add_argument("--runtime-model", type=Path, required=True)
            sub.add_argument("--case", action="append", choices=("opening", "greeting", "appliance"))
            sub.add_argument("--threads", type=int, default=6)
        elif name == "build":
            sub.add_argument("--sdk", type=Path, required=True, help="LiteRT 2.3.0 C/C++ SDK")
            sub.add_argument("--ndk", type=Path, required=True)
            sub.add_argument("--android-runtime", type=Path, required=True)
            sub.add_argument("--android-ort-library", type=Path, required=True)
            sub.add_argument("--host-runtime", type=Path)
            sub.add_argument("--host-ort-library", type=Path)
        else:
            if name == "run":
                sub.add_argument("--serial", required=True)
                sub.add_argument("--expected-model", default="NX733J")
                sub.add_argument("--adb", type=Path, default=Path("adb"))
                sub.add_argument("--case", choices=("opening", "greeting", "appliance"), action="append")
                sub.add_argument("--backend", choices=("onnx_cpu_int8", "litert_cpu_fp32", "litert_gpu_fp32"), action="append")
                sub.add_argument("--int8-reference", choices=("host", "device-repeatability"), default="host",
                                 help="Keep host waveform differences visible; optionally gate INT8 timing on same-device repeatability")
            sub.add_argument("--bundle", type=Path, required=True)
            sub.add_argument("--build", type=Path, required=True)
            sub.add_argument("--threads", type=int, default=6)
            sub.add_argument("--warmups", type=int, default=2)
            sub.add_argument("--repeats", type=int, default=5)
    args = parser.parse_args()
    require(not args.output.exists(), "Output already exists; choose a fresh directory")
    args.output.mkdir(parents=True)
    def record_failure(kind, value, traceback):
        filename = {"build": "build.json", "stage": "manifest.json", "run": "report.json", "host": "report.json"}[args.command]
        path = args.output / filename
        receipt = json.loads(path.read_text()) if path.is_file() else {}
        receipt.update(status="failed", failure={"type": kind.__name__, "message": str(value)})
        write_json(path, receipt)
        sys.__excepthook__(kind, value, traceback)
    sys.excepthook = record_failure
    {"stage": stage, "build": build, "run": run, "host": host}[args.command](args)


if __name__ == "__main__":
    main()
