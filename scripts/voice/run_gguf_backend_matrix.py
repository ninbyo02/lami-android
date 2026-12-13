#!/usr/bin/env python3
"""Collect the opt-in, foreground-only GGUF/Light5 backend probe."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import selectors
import shlex
import subprocess
import time

PACKAGE = "io.github.ninbyo02.lami"
CLASS = PACKAGE + ".geniex.GenieXBackendMatrixInstrumentedTest#fixedPromptAndOptionalConcurrentLight5"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--adb", default="/home/sato/Android/Sdk/platform-tools/adb")
    parser.add_argument("--server-port", type=int, default=5041)
    parser.add_argument("--modes", default="npu,npu-gpu,gpu,gpu-npu,cpu")
    parser.add_argument("--tts", choices=("none", "fp32-cpu", "gpu", "npu", "int8-cpu"), default="none")
    parser.add_argument("--repeats", type=int, choices=range(1, 6), default=3)
    parser.add_argument("--tokens", type=int, default=48)
    parser.add_argument("--gpu-layers", type=int, choices=(4, 8, 12, 16), default=4)
    parser.add_argument("--placement", action="store_true", help="Diagnostic execution only; exclude these timings from ranking")
    parser.add_argument("--library", type=Path, default=Path("artifacts/gguf-backend-matrix/probe/liblami_backend_probe.so"))
    parser.add_argument("--timeout", type=int, default=840)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    if not 8 <= args.tokens <= 128 or any(x not in ("npu", "npu-gpu", "gpu", "gpu-npu", "cpu") for x in args.modes.split(',')):
        parser.error("Invalid modes or token budget")
    if args.placement and args.tts != "none":
        parser.error("Placement diagnostics must run without TTS")
    if args.gpu_layers != 4 and args.modes != "gpu":
        parser.error("Use --modes gpu for the isolated layer sweep")
    options = {"backendMatrix": "true", "backendMatrixModes": args.modes, "backendMatrixTts": args.tts,
               "backendMatrixRepeats": str(args.repeats), "backendMatrixTokens": str(args.tokens),
               "backendMatrixGpuLayers": str(args.gpu_layers),
               "backendMatrixPlacement": str(args.placement).lower(), "class": CLASS}
    command = ["am", "instrument", "-w", "-r"]
    for key, value in options.items():
        command += ["-e", key, value]
    command += [PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"]
    if args.dry_run:
        print(json.dumps({"command": command, "timings_rankable": not args.placement,
                          "scope": "pinned_llama_core_and_fixed_text_tts_contention_not_chat_latency"}, ensure_ascii=False, indent=2))
        return
    args.output.mkdir(parents=True, exist_ok=False)
    adb = [args.adb, "-P", str(args.server_port), "-s", args.serial]

    def shell(parts, **kwargs):
        return subprocess.run(adb + ["shell", shlex.join(parts)], check=True, timeout=30, **kwargs)

    def read(parts):
        return shell(parts, capture_output=True, text=True).stdout.strip()

    properties = {key: read(["getprop", key]) for key in ("log.tag", "log.tag.LamiLiveTiming")}
    packages = read(["cmd", "package", "list", "packages", "-U", PACKAGE])
    uid = re.search(r"^package:io\.github\.ninbyo02\.lami uid:(\d+)$", packages, re.M)
    if not uid:
        raise RuntimeError("LAMI is not installed")
    library_sha = hashlib.file_digest(args.library.open("rb"), "sha256").hexdigest()
    (args.output / "run.json").write_text(json.dumps({"options": options, "library_sha256": library_sha,
        "log_properties_before": properties, "scope": "pinned_llama_core_and_fixed_text_tts_contention_not_chat_latency"}, indent=2))
    # Release any idle production inference service so it cannot compete with the probe.
    shell(["am", "force-stop", PACKAGE])
    subprocess.run(adb + ["push", str(args.library), "/data/local/tmp/liblami_backend_probe.so"], check=True, capture_output=True, timeout=30)
    shell(["run-as", PACKAGE, "mkdir", "-p", "files/diagnostics/backend-matrix"])
    shell(["run-as", PACKAGE, "cp", "/data/local/tmp/liblami_backend_probe.so", "files/diagnostics/backend-matrix/liblami_backend_probe.so"])
    rows, folders, output_lines = [], [], []
    started = time.monotonic()
    process = logcat = None
    failure = None
    try:
        shell(["setprop", "log.tag", "I"])
        shell(["setprop", "log.tag.LamiLiveTiming", "DEBUG"])
        with (args.output / "logcat.log").open("w") as log, (args.output / "instrumentation.log").open("w") as out:
            logcat = subprocess.Popen(adb + ["logcat", "-T", "1", "-v", "epoch", "--uid=" + uid[1]], stdout=log, stderr=subprocess.STDOUT)
            process = subprocess.Popen(adb + ["shell", shlex.join(command)], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, bufsize=0)
            selector = selectors.DefaultSelector()
            selector.register(process.stdout, selectors.EVENT_READ)
            pending = b""
            while selector.get_map():
                if time.monotonic() - started > args.timeout:
                    raise TimeoutError("Backend matrix exceeded its foreground test window")
                for key, _ in selector.select(1):
                    data = key.fileobj.read(65_536)
                    if not data:
                        selector.unregister(key.fileobj)
                        continue
                    pending += data
                    while b"\n" in pending:
                        raw, pending = pending.split(b"\n", 1)
                        line = raw.decode(errors="replace")
                        out.write(line + "\n"); out.flush(); output_lines.append(line)
                        if line.startswith("INSTRUMENTATION_STATUS: backend_matrix_"):
                            kind, value = line.split("=", 1)
                            row = json.loads(value)
                            if row.get("folder") and row["folder"] not in folders:
                                folders.append(row["folder"])
                            if kind.endswith(("trial", "unsupported")):
                                rows.append(row)
                                (args.output / "report.json").write_text(json.dumps(rows, ensure_ascii=False, indent=2))
                                print(json.dumps({k: row[k] for k in ("mode", "tts_requested", "trial", "supported", "decode_tokens_per_second", "ttft_ms", "error") if k in row}, ensure_ascii=False), flush=True)
            if pending:
                line = pending.decode(errors="replace"); out.write(line); output_lines.append(line)
            process.wait(timeout=10)
            selector.close()
        if process.returncode or not any(line.startswith("OK (") for line in output_lines):
            raise RuntimeError("Instrumentation did not finish successfully; inspect instrumentation.log")
        if any(row.get("output_tokens", 0) > 0 and row["mode"].startswith("gpu") and
               row.get("gpu_weight_layers") != args.gpu_layers for row in rows):
            raise RuntimeError("Reported GPU layer count does not match the request; check the test APK version")
    except Exception as error:
        failure = str(error)
    finally:
        if process is not None and process.poll() is None:
            process.terminate(); process.wait(timeout=10)
            shell(["am", "force-stop", PACKAGE])
        if logcat is not None:
            logcat.terminate(); logcat.wait(timeout=10)
        for key, value in properties.items():
            shell(["setprop", key, value])
        for index, folder in enumerate(folders):
            result = subprocess.run(adb + ["exec-out", "run-as", PACKAGE, "cat", folder + "/report.json"], capture_output=True, timeout=30)
            if result.returncode == 0:
                (args.output / f"device-report-{index}.json").write_bytes(result.stdout)
        native_events = []
        active = None
        log_path = args.output / "logcat.log"
        if log_path.exists():
            for line in log_path.read_text(errors="replace").splitlines():
                marker = re.search(r"trial_begin mode=(\S+) tts=(\S+) trial=(\d+)", line)
                if marker:
                    active = {"mode": marker[1], "tts": marker[2], "trial": int(marker[3]),
                              "gpu_denoise_events": 0, "npu_denoise_events": 0, "explicit_cpu_fallback_events": 0}
                elif "trial_end mode=" in line and active is not None:
                    native_events.append(active); active = None
                elif active is not None:
                    active["gpu_denoise_events"] += int("gpu_denoise fully_non_cpu=1" in line)
                    active["npu_denoise_events"] += int("backend=npu latent_frames=" in line)
                    active["explicit_cpu_fallback_events"] += int("backend=cpu latent_frames=" in line or "gpu_fallback reason=" in line)
        (args.output / "native-tts-events.json").write_text(json.dumps(native_events, indent=2))
        result = {"instrumentation_passed": failure is None, "error": failure, "rows": len(rows),
                  "supported_rows": sum(row.get("supported") is True for row in rows), "placement_diagnostic": args.placement,
                  "successful_generation_rows": sum(row.get("output_tokens", 0) > 0 and row.get("decode_tokens_per_second", 0) > 0 for row in rows),
                  "elapsed_seconds": time.monotonic() - started,
                  "log_properties_restored": {key: read(["getprop", key]) == value for key, value in properties.items()}}
        (args.output / "result.json").write_text(json.dumps(result, indent=2))
        print(json.dumps(result), flush=True)
    if failure:
        raise RuntimeError(failure)


if __name__ == "__main__":
    main()
