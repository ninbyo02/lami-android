#!/usr/bin/env python3
"""Run source-level JVM controls without Gradle, Android, model weights or a phone."""
from pathlib import Path
import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import time

HERE = Path(__file__).resolve().parent
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--repo", type=Path, default=HERE.parents[3])
parser.add_argument("--output", type=Path, required=True)
parser.add_argument("--java", default=shutil.which("java"))
parser.add_argument("--gradle-cache", type=Path,
                    default=Path(os.environ.get("GRADLE_USER_HOME", str(Path.home() / ".gradle"))) / "caches/modules-2/files-2.1")
parser.add_argument("--compiler-classpath", help="Override cached compiler and all its runtime dependencies")
parser.add_argument("--classpath", help="Override Kotlin stdlib, coroutines, annotations and JVM org.json dependencies")
args = parser.parse_args()
if not args.java:
    parser.error("Java 17+ is required; pass --java")
out = args.output.resolve()
out.mkdir(parents=True, exist_ok=True)
repo = args.repo.resolve()
src = repo / "app/src/main/java/io/github/ninbyo02/lami/tts"

def cached(group, artifact, version):
    matches = sorted((args.gradle_cache / group / artifact / version).glob(f"*/{artifact}-{version}.jar"))
    if len(matches) != 1:
        parser.error(f"Expected one cached {group}:{artifact}:{version}; found {len(matches)}. "
                     "Supply --compiler-classpath and --classpath for another prepared environment; no downloads occur.")
    return str(matches[0])

common = None
if args.compiler_classpath is None or args.classpath is None:
    common = [
        cached("org.jetbrains.kotlin", "kotlin-stdlib", "2.3.0"),
        cached("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.9.0"),
        cached("org.jetbrains", "annotations", "23.0.0"),
    ]
compiler_cp = args.compiler_classpath or os.pathsep.join([
    cached("org.jetbrains.kotlin", "kotlin-compiler-embeddable", "2.3.0"),
    cached("org.jetbrains.kotlin", "kotlin-script-runtime", "2.3.0"),
    cached("org.jetbrains.kotlin", "kotlin-reflect", "2.2.21"),
    *common,
])
compile_cp = args.classpath or os.pathsep.join([
    *common, cached("org.json", "json", "20180813"),
])
subprocess.run([sys.executable, str(HERE / "create_control_test.py"),
                "--repo", str(repo), "--output", str(out)], check=True)
(out / "BuildConfig.kt").write_text(
    "package io.github.ninbyo02.lami\nobject BuildConfig { const val DEBUG = true }\n")
sources = [src / "LamiQwenTailStudent.kt", src / "LamiVoiceCodecSampler.kt",
           out / "FakeExecuTorch.kt", out / "ControlMain.kt", out / "BuildConfig.kt"]
command = [
    args.java, "-XX:ActiveProcessorCount=2", "-Xmx768m", "-cp", compiler_cp,
    "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
    "-no-stdlib", "-no-reflect", "-jvm-target", "17",
    "-classpath", compile_cp, "-d", str(out / "control.jar"), *map(str, sources),
]
(out / "compile-command.json").write_text(json.dumps(command, indent=2) + "\n")
with (out / "compile.log").open("w") as log:
    status = subprocess.run(command, stdout=log, stderr=subprocess.STDOUT).returncode
if status:
    print((out / "compile.log").read_text())
    raise SystemExit(status)
run = [args.java, "-XX:ActiveProcessorCount=2", "-cp",
       os.pathsep.join([str(out / "control.jar"), compile_cp]),
       "io.github.ninbyo02.lami.tts.ControlMainKt", str(out / f"fixtures-{time.time_ns()}")]
(out / "run-command.json").write_text(json.dumps(run, indent=2) + "\n")
with (out / "run.log").open("w") as log:
    status = subprocess.run(run, stdout=log, stderr=subprocess.STDOUT).returncode
result = (out / "run.log").read_text()
print(result, end="")
receipt = {
    "passed": status == 0,
    "exit_code": status,
    "source_sha256": {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in sources},
    "runtime_source_sha256": hashlib.sha256((src / "LamiQwenAuditionRuntime.kt").read_bytes()).hexdigest(),
    "scope": "Actual stage and sampler plus source-extracted production frame body; fake ExecuTorch boundary and debug BuildConfig; no model, audio quality or device claim",
}
if status == 0:
    receipt["results"] = json.loads(result.strip().splitlines()[-1])
(out / "receipt.json").write_text(json.dumps(receipt, indent=2) + "\n")
raise SystemExit(status)
