#!/usr/bin/env python3
"""Isolated CLI probe; no APK/preferences/UI changes. Root schedules this invocation."""
import argparse, subprocess, json, time, hashlib, shlex
from pathlib import Path
p = argparse.ArgumentParser()
p.add_argument("--serial", required=True)
p.add_argument("--output", type=Path, required=True)
for name in ["sdk", "context", "runner", "fixture"]:
    p.add_argument("--" + name, type=Path, required=True)
a = p.parse_args()
if not a.serial or not all(c.isalnum() or c in ".:_-" for c in a.serial):
    p.error("Invalid device serial")
sdk = a.sdk.resolve(strict=True)
fixture = a.fixture.resolve(strict=True)
sources = [(sdk / "lib/aarch64-android" / lib, "lib/" + lib) for lib in
           ["libQnnHtp.so", "libQnnSystem.so", "libQnnHtpV79Stub.so", "libQnnHtpPrepare.so"]]
sources += [(sdk / "lib/hexagon-v79/unsigned/libQnnHtpV79Skel.so", "dsp/libQnnHtpV79Skel.so"),
            (a.runner.resolve(strict=True), "resident"), (a.context.resolve(strict=True), "context.bin"),
            (fixture / "replay-input.f32", "input.f32"), (fixture / "replay-teacher.f32", "teacher.f32")]
def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()
identities = [{"path": str(source), "remote_name": name, "bytes": source.stat().st_size,
               "sha256": sha(source)} for source, name in sources]
out = a.output.resolve()
out.mkdir(parents=True, exist_ok=False)
adb = ["adb", "-s", a.serial]
def run(args, **kwargs):
    return subprocess.run(adb + args, check=True, **kwargs)
remote = None
start = time.monotonic()
receipt = {"serial": a.serial, "inputs": identities, "sdk": sdk.name,
           "precision_request": "FP32 converter; HTP graph may internally lower to FP16; measured output must determine quality",
           "scope": "Resident CP body and KV update; held-out teacher input embeddings; CPU heads/sample selection excluded"}
try:
    candidate = subprocess.check_output(adb + ["shell", "mktemp", "-d", "/data/local/tmp/lami-cp-npu-next.XXXXXX"], text=True).strip()
    if not candidate.startswith("/data/local/tmp/lami-cp-npu-next.") or any(c not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789/._-" for c in candidate):
        raise RuntimeError("Unexpected remote temporary path")
    remote = candidate
    receipt["remote_owned"] = remote
    run(["shell", "mkdir", remote + "/lib", remote + "/dsp"])
    for source, name in sources:
        run(["push", str(source), remote + "/" + name], stdout=subprocess.DEVNULL)
    run(["shell", "chmod", "755", remote + "/resident"])
    command = "cd " + shlex.quote(remote) + " && " + shlex.join(
        ["env", "LD_LIBRARY_PATH=" + remote + "/lib", "ADSP_LIBRARY_PATH=" + remote + "/dsp",
         "LAMI_NPU_REPEATS=2", "./resident", "context.bin", "input.f32", "teacher.f32", "result"])
    with (out / "resident.log").open("w") as f:
        result = subprocess.run(adb + ["shell", command], stdout=f, stderr=subprocess.STDOUT, timeout=90)
    receipt["exit_code"] = result.returncode
    if result.returncode == 0:
        for suffix in ["csv", "forced.f32", "stateful.f32"]:
            run(["pull", remote + "/result." + suffix, str(out / ("result." + suffix))], stdout=subprocess.DEVNULL)
        receipt["outputs_collected"] = True
finally:
    receipt["elapsed_seconds"] = time.monotonic() - start
    if remote:
        cleaned = subprocess.run(adb + ["shell", "rm", "-rf", "--", remote])
        receipt["temporary_files_removed"] = cleaned.returncode == 0 and subprocess.run(adb + ["shell", "test", "!", "-e", remote]).returncode == 0
    receipt["passed"] = receipt.get("exit_code") == 0 and receipt.get("outputs_collected", False)
    (out / "receipt.json").write_text(json.dumps(receipt, indent=2) + "\n")
    print(json.dumps(receipt))
raise SystemExit(0 if receipt["passed"] else 1)
