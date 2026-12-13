#!/usr/bin/env python3
"""Collect the opt-in resident Light5/GenieX hardware conversation experiment.

The supplied transcript excludes ASR. AudioTrack playback is muted; the complete
PCM is retained for local inspection. Log properties are restored on exit.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import selectors
import shlex
import subprocess
import time


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--server-port", type=int)
    parser.add_argument("--mode", choices=("current-cpu", "fp32-cpu", "gpu", "npu"), required=True)
    parser.add_argument("--llm", choices=("npu", "gpu"), default="npu")
    parser.add_argument("--turns", type=int, default=10, choices=range(1, 11))
    parser.add_argument("--no-interruptions", action="store_true")
    probes = parser.add_mutually_exclusive_group()
    probes.add_argument("--playback-probe", action="store_true", help="Run GPU phrase-boundary, cancellation and CPU fallback probes instead of the LLM conversation")
    probes.add_argument("--live-probe", action="store_true", help="Validate the GPU model through the live-conversation resolver")
    parser.add_argument("--timeout", type=int, default=900)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if (args.playback_probe or args.live_probe) and args.mode != "gpu":
        parser.error("GPU playback probes require --mode gpu")
    args.output.mkdir(parents=True, exist_ok=False)
    adb = [args.adb] + (["-P", str(args.server_port)] if args.server_port else []) + ["-s", args.serial]

    def shell(values, **kwargs):
        return subprocess.run(adb + ["shell", shlex.join(values)], check=True, **kwargs)

    def read(values):
        return shell(values, capture_output=True, text=True, timeout=30).stdout.strip()

    def sample(label):
        for name, command in (("app-memory", ["dumpsys", "meminfo", "-s", "io.github.ninbyo02.lami"]),
                              ("llm-memory", ["dumpsys", "meminfo", "-s", "io.github.ninbyo02.lami:geniex"]),
                              ("thermal", ["dumpsys", "thermalservice"])):
            with (args.output / f"{label}-{name}.txt").open("w") as stream:
                shell(command, stdout=stream, stderr=subprocess.STDOUT, timeout=30)

    packages = read(["cmd", "package", "list", "packages", "-U", "io.github.ninbyo02.lami"])
    uid = re.search(r"^package:io\.github\.ninbyo02\.lami uid:(\d+)$", packages, re.M)
    if uid is None:
        raise RuntimeError("LAMI is not installed")
    properties = {key: read(["getprop", key]) for key in ("log.tag", "log.tag.LamiLiveTiming")}
    (args.output / "log-properties-before.json").write_text(json.dumps(properties, indent=2))
    options = {"light5Resident": "true", "light5ResidentMode": args.mode, "light5ResidentTurns": str(args.turns),
               "light5ResidentLlm": args.llm,
               "light5ResidentInterruptions": str(not args.no_interruptions).lower(),
               "class": "io.github.ninbyo02.lami.tts.LamiLight5ResidentConversationInstrumentedTest#residentConversationAndInterruption"}
    if args.playback_probe:
        options.update(light5GpuPlayback="true", **{
            "class": "io.github.ninbyo02.lami.tts.LamiSupertonicGpuPlaybackInstrumentedTest#shortOpeningsAndFallbackKeepPlaybackFed"})
    if args.live_probe:
        options.update(light5GpuLive="true", **{
            "class": "io.github.ninbyo02.lami.tts.LamiSupertonicGpuPlaybackInstrumentedTest#liveConversationUsesGpuStartupBuffer"})
    command = ["am", "instrument", "-w", "-r"]
    for key, value in options.items():
        command += ["-e", key, value]
    command += ["io.github.ninbyo02.lami.test/androidx.test.runner.AndroidJUnitRunner"]
    (args.output / "command.json").write_text(json.dumps(adb + ["shell", shlex.join(command)], indent=2))
    rows, remote = [], None
    process = logcat = None
    timed_out = False
    capture_errors = []
    began = time.monotonic()
    try:
        for key, value in (("log.tag", "I"), ("log.tag.LamiLiveTiming", "DEBUG")):
            shell(["setprop", key, value])
        sample("before")
        with (args.output / "logcat.log").open("w") as log, (args.output / "instrumentation.log").open("w") as out:
            logcat = subprocess.Popen(adb + ["logcat", "-T", "1", "-v", "epoch", "--uid=" + uid[1]],
                                      stdout=log, stderr=subprocess.STDOUT)
            process = subprocess.Popen(adb + ["shell", shlex.join(command)], stdout=subprocess.PIPE,
                                       stderr=subprocess.STDOUT, bufsize=0)
            selector = selectors.DefaultSelector()
            selector.register(process.stdout, selectors.EVENT_READ)
            pending = b""
            while True:
                if time.monotonic() - began > args.timeout:
                    timed_out = True
                    process.terminate()
                    shell(["am", "force-stop", "io.github.ninbyo02.lami"])
                    raise TimeoutError("The resident conversation timed out")
                events = selector.select(1)
                if not events and process.poll() is not None:
                    break
                for key, _ in events:
                    chunk = key.fileobj.read(65_536)
                    if not chunk:
                        selector.unregister(key.fileobj)
                        continue
                    pending += chunk
                    while b"\n" in pending:
                        raw, pending = pending.split(b"\n", 1)
                        line = raw.decode(errors="replace")
                        out.write(line + "\n"); out.flush()
                        if line.startswith("INSTRUMENTATION_STATUS: light5_resident_ready="):
                            data = json.loads(line.split("=", 1)[1]); remote = data["folder"]
                            print("Resident models ready:", args.mode, data.get("setup_ms", "unmeasured"), "ms", flush=True)
                            (args.output / "metadata.json").write_text(json.dumps(data, ensure_ascii=False, indent=2))
                        if line.startswith("INSTRUMENTATION_STATUS: light5_resident_turn="):
                            row = json.loads(line.split("=", 1)[1]); rows.append(row)
                            (args.output / "report.json").write_text(json.dumps(rows, ensure_ascii=False, indent=2))
                            print(json.dumps({k: row[k] for k in ("serial", "interruption", "audio_presented_ms", "enqueue_to_pcm_ms", "cancel_ms", "audio_stop_ms", "thermal_status")}), flush=True)
                            sample("turn-" + str(row["serial"]))
                if not selector.get_map() and process.poll() is not None:
                    break
            if pending:
                out.write(pending.decode(errors="replace"))
            process.wait(timeout=10)
            selector.close()
        sample("after")
    finally:
        if process is not None and process.poll() is None:
            process.terminate(); process.wait(timeout=10)
            shell(["am", "force-stop", "io.github.ninbyo02.lami"])
        if logcat is not None:
            logcat.terminate(); logcat.wait(timeout=10)
        for key, value in properties.items():
            shell(["setprop", key, value])
        if remote and not timed_out:
            files = ["metadata.json", "report.json"] + [f"turn-{row['serial']}.{ext}" for row in rows for ext in ("json", "f32le")]
            hashes = {}
            for name in files:
                captured = subprocess.run(adb + ["exec-out", "run-as", "io.github.ninbyo02.lami", "cat", remote + "/" + name],
                                          capture_output=True, timeout=30)
                if captured.returncode:
                    capture_errors.append({"name": name, "error": captured.stderr.decode(errors="replace")[:1000]})
                    continue
                (args.output / name).write_bytes(captured.stdout)
                hashes[name] = hashlib.sha256(captured.stdout).hexdigest()
            (args.output / "captured-sha256.json").write_text(json.dumps(hashes, indent=2))
            if capture_errors:
                (args.output / "capture-errors.json").write_text(json.dumps(capture_errors, indent=2))
    result = (args.output / "instrumentation.log").read_text()
    print(result[-1800:], flush=True)
    if "OK (1 test)" not in result:
        raise SystemExit("Instrumentation did not pass; partial evidence was retained")
    if capture_errors:
        raise SystemExit("Instrumentation passed but artifact capture was incomplete; see capture-errors.json")


if __name__ == "__main__":
    main()
