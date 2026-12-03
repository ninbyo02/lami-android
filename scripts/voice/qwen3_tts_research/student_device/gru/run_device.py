#!/usr/bin/env python3
"""Measure the actual compound init+GRU chain. Root must grant phone lease first."""
import argparse, hashlib, json, math, shlex, subprocess, time
from pathlib import Path

p = argparse.ArgumentParser()
for key in ["serial", "model-dir", "output", "runner"]:
    p.add_argument("--" + key, required=True)
p.add_argument("--steps", type=int, choices=[12, 14], default=14)
p.add_argument("--threads", default="1,2,4")
p.add_argument("--warmup", type=int, default=2)
p.add_argument("--repeats", type=int, default=5)
a = p.parse_args()
threads = [int(x) for x in a.threads.split(",")]
if not threads or len(set(threads)) != len(threads) or any(t not in [1, 2, 4] for t in threads):
    p.error("Threads must be unique values from 1,2,4")
if not 0 <= a.warmup <= 20 or not 1 <= a.repeats <= 100:
    p.error("Invalid iteration count")
if not a.serial or not all(c.isalnum() or c in ".:_-" for c in a.serial):
    p.error("Invalid serial")
root = Path(__file__).resolve().parent
model_dir = Path(a.model_dir).resolve(strict=True)
paths = {"runner": Path(a.runner).resolve(strict=True)}
for name in ["init.pte"] + [f"step-{i}.pte" for i in range(a.steps)] + [
    "fixture-inputs.f32", "fixture-embeddings.f32",
    "fixture-reference-logits.f32", "fixture-reference-states.f32", "manifest.json"]:
    paths[name] = model_dir / name
def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()
identities = {name: {"path": str(path), "bytes": path.stat().st_size, "sha256": sha(path)}
              for name, path in paths.items()}
manifest = json.loads(paths["manifest.json"].read_text())
if manifest.get("tail_steps") != a.steps:
    raise ValueError("Manifest tail step count mismatch")
expected_models = {"init.pte"} | {f"step-{i}.pte" for i in range(a.steps)}
if {x["file"] for x in manifest["artifacts"]} != expected_models:
    raise ValueError("Manifest compound model file set mismatch")
for artifact in manifest["artifacts"]:
    actual = identities[artifact["file"]]
    if any(actual[key] != artifact[key] for key in ["bytes", "sha256"]):
        raise ValueError("Manifest model identity mismatch: " + artifact["file"])
for name, shape in manifest["fixture_shapes"].items():
    if identities[name]["bytes"] != math.prod(shape) * 4:
        raise ValueError("Manifest fixture size mismatch: " + name)
out = Path(a.output).resolve()
out.mkdir(parents=True, exist_ok=False)
adb = ["adb", "-s", a.serial]
remote = None
receipt = {"scope": "Standalone init plus actual full GRU state-feedback chain; teacher embedding inputs; no audio/model quality or concurrent LLM claim",
           "serial": a.serial, "inputs": identities, "source_manifest": manifest, "runs": [],
           "no_affinity_or_scheduling_changes": True}
def snapshot(name):
    state = {"time_ns": time.time_ns(), "scope": "Read-only sibling shell snapshot, not in-process scheduler tracing"}
    for key, command in [("battery", "dumpsys battery"),
                         ("shell_context", "cat /proc/self/cpuset /proc/self/status"),
                         ("thermal", "dumpsys thermalservice")]:
        state[key] = subprocess.check_output(adb + ["shell", command], text=True, timeout=20)
    (out / f"context-{name}.json").write_text(json.dumps(state, indent=2) + "\n")
try:
    snapshot("before")
    candidate = subprocess.check_output(adb + ["shell", "mktemp", "-d", "/data/local/tmp/lami-student-gru.XXXXXX"], text=True).strip()
    if not candidate.startswith("/data/local/tmp/lami-student-gru.") or any(c not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789/._-" for c in candidate):
        raise RuntimeError("Unexpected remote temporary path")
    remote = candidate
    receipt["remote_owned"] = remote
    for name, path in paths.items():
        subprocess.run(adb + ["push", str(path), remote + "/" + name], check=True, stdout=subprocess.DEVNULL)
    subprocess.run(adb + ["shell", "chmod", "755", remote + "/runner"], check=True)
    for threads_count in threads:
        t = threads_count
        args = [remote + "/runner", "--model-dir", remote,
                "--inputs", remote + "/fixture-inputs.f32",
                "--embeddings", remote + "/fixture-embeddings.f32",
                "--expected-logits", remote + "/fixture-reference-logits.f32",
                "--expected-states", remote + "/fixture-reference-states.f32",
                "--output-logits", remote + f"/logits-{t}.f32",
                "--output-states", remote + f"/states-{t}.f32",
                "--report", remote + f"/report-{t}.json",
                "--threads", str(t), "--steps", str(a.steps),
                "--warmup", str(a.warmup), "--repeats", str(a.repeats)]
        start = time.monotonic()
        row = {"threads": t}
        receipt["runs"].append(row)
        with (out / f"run-{t}.log").open("w") as log:
            proc = subprocess.run(adb + ["shell", shlex.join(args)], stdout=log, stderr=subprocess.STDOUT, timeout=120)
        row.update(exit_code=proc.returncode, elapsed_seconds=time.monotonic() - start)
        for name in [f"logits-{t}.f32", f"states-{t}.f32", f"report-{t}.json"]:
            pulled = subprocess.run(adb + ["pull", remote + "/" + name, str(out / name)], stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)
            row[name + "_collected"] = pulled.returncode == 0
        if proc.returncode != 0:
            break
    snapshot("after")
finally:
    if remote:
        cleaned = subprocess.run(adb + ["shell", "rm", "-rf", "--", remote])
        receipt["temporary_files_removed"] = cleaned.returncode == 0 and subprocess.run(adb + ["shell", "test", "!", "-e", remote]).returncode == 0
    receipt["passed"] = (len(receipt["runs"]) == len(threads) and all(
        x.get("exit_code") == 0 and all(x.get(f"{prefix}-{x['threads']}.{extension}_collected")
        for prefix, extension in [("logits", "f32"), ("states", "f32"), ("report", "json")])
        for x in receipt["runs"]))
    (out / "receipt.json").write_text(json.dumps(receipt, indent=2) + "\n")
    print(json.dumps({"output": str(out), "passed": receipt["passed"], "runs": receipt["runs"],
                      "temporary_files_removed": receipt.get("temporary_files_removed")}))
raise SystemExit(0 if receipt["passed"] else 1)
