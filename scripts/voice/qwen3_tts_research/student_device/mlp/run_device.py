#!/usr/bin/env python3
"""Run the standalone student model at 1/2/4 threads; root schedules device lease."""
import argparse, subprocess, json, time, hashlib, shlex
from pathlib import Path

p = argparse.ArgumentParser()
for key in ["serial", "model", "inputs", "output", "runner"]:
    p.add_argument("--" + key, required=True)
p.add_argument("--expected")
p.add_argument("--tail-codebooks", type=int, choices=[12, 14], required=True)
p.add_argument("--threads", default="1,2,4")
p.add_argument("--warmup", type=int, default=2)
p.add_argument("--repeats", type=int, default=5)
a = p.parse_args()
threads = [int(v) for v in a.threads.split(",")]
if not threads or len(set(threads)) != len(threads) or any(t not in [1, 2, 4] for t in threads):
    p.error("--threads must be unique values from 1,2,4")
if not 0 <= a.warmup <= 20 or not 1 <= a.repeats <= 100:
    p.error("Invalid warmup/repeat count")
if not a.serial or not all(c.isalnum() or c in ".:_-" for c in a.serial):
    p.error("Invalid device serial")
r = Path(__file__).resolve().parent
paths = {"runner": Path(a.runner).resolve(strict=True),
         "model": Path(a.model).resolve(strict=True),
         "inputs": Path(a.inputs).resolve(strict=True)}
if a.expected:
    paths["expected"] = Path(a.expected).resolve(strict=True)
def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()
identities = {k: {"path": str(v), "bytes": v.stat().st_size, "sha256": sha(v)} for k, v in paths.items()}
out = Path(a.output).resolve()
out.mkdir(parents=True, exist_ok=False)
adb = ["adb", "-s", a.serial]
remote = None
receipt = {"scope": "CLI only; no APK, preferences or UI changes; not audio/model quality",
           "serial": a.serial, "inputs": identities, "runs": []}
try:
    candidate = subprocess.check_output(adb + ["shell", "mktemp", "-d", "/data/local/tmp/lami-student-probe.XXXXXX"], text=True).strip()
    if not candidate.startswith("/data/local/tmp/lami-student-probe.") or any(c not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789/._-" for c in candidate):
        raise RuntimeError("Unexpected remote temporary path")
    remote = candidate
    receipt["remote_owned"] = remote
    for name, path in paths.items():
        subprocess.run(adb + ["push", str(path), remote + "/" + name], check=True, stdout=subprocess.DEVNULL)
    subprocess.run(adb + ["shell", "chmod", "755", remote + "/runner"], check=True)
    for t in threads:
        args = [remote + "/runner", "--model", remote + "/model", "--inputs", remote + "/inputs",
                "--outputs", remote + f"/outputs-{t}.f32", "--report", remote + f"/report-{t}.json",
                "--threads", str(t), "--tail-codebooks", str(a.tail_codebooks),
                "--warmup", str(a.warmup), "--repeats", str(a.repeats)]
        if a.expected:
            args += ["--expected", remote + "/expected"]
        start = time.monotonic()
        row = {"threads": t}
        receipt["runs"].append(row)
        with (out / f"run-{t}.log").open("w") as log:
            proc = subprocess.run(adb + ["shell", shlex.join(args)], stdout=log, stderr=subprocess.STDOUT, timeout=120)
        row.update(exit_code=proc.returncode, elapsed_seconds=time.monotonic() - start)
        for name in [f"outputs-{t}.f32", f"report-{t}.json"]:
            pull = subprocess.run(adb + ["pull", remote + "/" + name, str(out / name)], stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)
            row[name + "_collected"] = pull.returncode == 0
        if proc.returncode != 0:
            break
finally:
    if remote:
        clean = subprocess.run(adb + ["shell", "rm", "-rf", "--", remote])
        receipt["temporary_files_removed"] = clean.returncode == 0 and subprocess.run(adb + ["shell", "test", "!", "-e", remote]).returncode == 0
    receipt["passed"] = (len(receipt["runs"]) == len(threads)
        and all(x.get("exit_code") == 0 and x.get(f"report-{x['threads']}.json_collected")
                and x.get(f"outputs-{x['threads']}.f32_collected") for x in receipt["runs"]))
    (out / "receipt.json").write_text(json.dumps(receipt, indent=2) + "\n")
    print(json.dumps(receipt))
raise SystemExit(0 if receipt["passed"] else 1)
