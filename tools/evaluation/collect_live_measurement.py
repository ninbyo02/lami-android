#!/usr/bin/env python3
"""Prepare, capture and summarize numeric LAMI measurements. No conversation export."""
from __future__ import annotations

import argparse
import json
import pathlib
import queue
import re
import shlex
import subprocess
import threading
import time

from live_measurement import parse_battery, parse_numeric_line, parse_pss, summarize, validate_record

PACKAGE = "io.github.ninbyo02.lami"
NUMERIC_LOG_TAGS = ("LamiLiveTiming", "LamiLiveCompute", "LayaRouterTiming")
SCENARIOS = {
    "voice_fresh": {"repetitions": 3, "seconds": 180, "instructions": "音声のみで会話を新しく開始し、『朝の支度を三つ短く教えて』。会話の開始後、最初の依頼を測る。OSのディスクキャッシュが冷たいという意味ではない。"},
    "voice_warm": {"repetitions": 10, "seconds": 300, "instructions": "同じ会話・モデル・音声経路で『朝の支度を三つ短く教えて』を10回。返答が終わってから次を話す。"},
    "interrupt": {"repetitions": 5, "seconds": 180, "instructions": "『朝の支度を五つ、理由も付けて説明して』の読み上げ中に『待って』。5回。認識されなかった回も手動件数へ残す。"},
    "hesitation": {"repetitions": 5, "seconds": 180, "instructions": "『朝の支度を早めたい』の語尾を少し伸ばし、約1秒置いて『工夫を三つ教えて』と続ける。先に返答した回を手動件数へ残す。"},
    "backchannel": {"repetitions": 5, "seconds": 180, "instructions": "長めの読み上げ中に『うん』『そうなんだ』など相槌を打つ。途中で返答が止まった回を手動件数へ残す。"},
    "sustained": {"repetitions": 20, "seconds": 600, "instructions": "音声のみで10分。同じ短い依頼を20回、返答終了後に繰り返す。開始時の充電状態と音声経路を保つ。"},
    "camera": {"repetitions": 5, "seconds": 180, "instructions": "音声のみの計測後、カメラをオンにして固定の色図形カードを示し、『形と色を短く説明して』。同じカード・角度で5回。"},
}
MANUAL_COUNTERS = ("premature_answers", "missed_interrupts", "false_interrupts")


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False) + "\n")


class Device:
    def __init__(self, executable, serial):
        self.prefix = [executable, "-s", serial]

    def read(self, *args, timeout=10):
        result = subprocess.run(self.prefix + list(args), capture_output=True, timeout=timeout)
        if result.returncode:
            raise RuntimeError("ADB read failed")
        return result.stdout.decode("utf-8", errors="replace")

    def optional(self, *args):
        try:
            return self.read(*args, timeout=5)
        except (RuntimeError, subprocess.TimeoutExpired):
            return ""

    def metadata(self):
        state = self.read("get-state").strip()
        if state != "device":
            raise RuntimeError("ADB device is not ready")
        listing = self.read("shell", "cmd", "package", "list", "packages", "-U", PACKAGE)
        match = re.search(r"^package:" + re.escape(PACKAGE) + r" uid:(\d+)\s*$", listing, re.M)
        if not match:
            raise RuntimeError("LAMI package UID unavailable")
        def prop(name):
            value = self.read("shell", "getprop", name).strip()
            return value if re.fullmatch(r"[A-Za-z0-9._ -]{1,80}", value) else "unknown"
        paths = self.read("shell", "pm", "path", PACKAGE).strip().splitlines()
        if len(paths) != 1 or not re.fullmatch(r"package:/data/app/[A-Za-z0-9_+=./~-]+/base\.apk", paths[0]):
            raise RuntimeError("Expected a single installed base APK")
        digest = self.read("shell", "sha256sum", paths[0][8:]).split()[0]
        if not re.fullmatch(r"[a-f0-9]{64}", digest):
            raise RuntimeError("Installed APK hash unavailable")
        return {"uid": int(match[1]), "device_model": prop("ro.product.model"), "soc": prop("ro.soc.model"),
                "api": prop("ro.build.version.sdk"), "apk_sha256": digest}

    def sample(self):
        started = time.monotonic()
        uptime = self.optional("shell", "cat", "/proc/uptime").split()
        if not uptime or not re.fullmatch(r"\d+(?:\.\d+)?", uptime[0]):
            return None
        data = {"type": "sample", "realtime_ms": int(float(uptime[0]) * 1000)}
        data.update(parse_battery(self.optional("shell", "dumpsys", "battery")))
        thermal = self.optional("shell", "dumpsys", "thermalservice")
        status = re.search(r"Thermal Status:\s*(\d+)", thermal)
        data["thermal_status"] = int(status[1]) if status and 0 <= int(status[1]) <= 6 else None
        processes = []
        for line in self.optional("shell", "ps", "-A", "-o", "PID,NAME").splitlines():
            fields = line.split()
            if len(fields) == 2 and fields[0].isdigit() and re.fullmatch(re.escape(PACKAGE) + r"(?::[A-Za-z0-9_]+)?", fields[1]):
                processes.append((fields[0], fields[1]))
        if len(processes) > 64:
            raise RuntimeError("Unexpected process count")
        memories = [(name, parse_pss(self.optional("shell", "dumpsys", "meminfo", pid))) for pid, name in processes]
        valid = [pss for _, pss in memories if pss is not None]
        data.update(process_count=len(processes), missing_pss_processes=len(memories) - len(valid),
                    app_pss_kib=sum(valid) if memories and len(valid) == len(memories) else None,
                    main_pss_kib=next((pss for name, pss in memories if name == PACKAGE), None),
                    laya_pss_kib=next((pss for name, pss in memories if name == PACKAGE + ":laya"), None),
                    sampling_ms=int((time.monotonic() - started) * 1000))
        return validate_record(data)


def pump(stream, sink, source, counters, flags):
    oversize = False
    while True:
        line = stream.readline(4097)
        if not line:
            return
        if len(line) > 4096 or oversize:
            oversize = not line.endswith("\n")
            counters["ignored_lines"] += 1
            continue
        record = None
        if source == "instrument":
            if re.fullmatch(r"OK \(1 test\)\s*", line):
                flags["instrument_ok"] = True
            prefix = "INSTRUMENTATION_STATUS: live_duplex_probe="
            if line.startswith(prefix):
                try:
                    record = validate_record(dict(json.loads(line[len(prefix):]), type="probe"))
                except (ValueError, TypeError):
                    counters["invalid_probe_rows"] += 1
        else:
            record = parse_numeric_line(line)
        if record is not None:
            try:
                sink.put_nowait(record)
            except queue.Full:
                counters["dropped_records"] += 1
        else:
            counters["ignored_lines"] += 1


def complete_probe(rows, rounds, junit_ok):
    expected = {(phase, index) for phase in ["voice_only", "serial", "concurrent"] for index in range(rounds)}
    if not junit_ok or len(rows) != len(expected) or {(r["phase"], r["round"]) for r in rows} != expected:
        return False
    for row in rows:
        if (not row["success"] or not row["muted"] or not row["warmup_excluded"] or
                row["npu_requests"] < 1 or row["first_pcm_ms"] < 0 or row["total_ms"] < row["first_pcm_ms"]):
            return False
        if row["phase"] != "voice_only" and (row["laya_decision"] != "DEVICE_ACTION" or
                not row["started_ms"] <= row["laya_start_ms"] <= row["laya_end_ms"]):
            return False
        if row["phase"] == "serial" and row["voice_started_ms"] < row["laya_end_ms"]:
            return False
    return True


def capture(args):
    if not 10 <= args.seconds <= 1800 or not 2 <= args.interval <= 30:
        raise ValueError("seconds must be 10..1800 and interval 2..30")
    if args.command == "probe" and not 1 <= args.rounds <= 10:
        raise ValueError("rounds must be 1..10")
    device = Device(args.adb, args.serial)
    metadata = device.metadata()
    args.output.mkdir(parents=True, exist_ok=False)
    metadata.update(schema=1, mode=args.command, scenario=args.scenario if args.command == "record" else "laya_tts_probe",
                    declared_llm_route=args.llm_route, declared_voice=args.voice,
                    declared_output=args.audio_route, declared_camera=args.camera,
                    condition_note="Declared by the operator; model selection is not inferred from an APK hash.")
    initial_sample = device.sample()
    if initial_sample is None:
        raise RuntimeError("Device uptime unavailable")
    metadata["window_start_ms"] = initial_sample["realtime_ms"]
    write_json(args.output / "conditions.json", metadata)
    if not getattr(args, "numeric_logs", False):
        return capture_ready(args, device, metadata, initial_sample)
    saved = {"log.tag." + tag: device.read("shell", "getprop", "log.tag." + tag).rstrip("\r\n")
             for tag in NUMERIC_LOG_TAGS}
    write_json(args.output / "logging-levels-before.json", saved)
    touched = []
    try:
        for key in saved:
            touched.append(key)
            device.read("shell", shlex.join(["setprop", key, "D"]))
        return capture_ready(args, device, metadata, initial_sample)
    finally:
        restored = {}
        for key in reversed(touched):
            try:
                device.read("shell", shlex.join(["setprop", key, saved[key]]))
                restored[key] = device.read("shell", "getprop", key).rstrip("\r\n") == saved[key]
            except (OSError, RuntimeError, subprocess.TimeoutExpired):
                restored[key] = False
        write_json(args.output / "logging-restoration.json", restored)
        if not all(restored.values()):
            raise RuntimeError("Numeric log level restoration incomplete")


def capture_ready(args, device, metadata, initial_sample):
    messages = queue.Queue(maxsize=4096)
    counters = {"ignored_lines": 0, "dropped_records": 0, "invalid_probe_rows": 0}
    flags = {"instrument_ok": False}
    log = subprocess.Popen(device.prefix + ["logcat", "--uid=" + str(metadata["uid"]), "-v", "raw", "-T", "1",
        "LamiLiveTiming:I", "LamiLiveCompute:I", "LayaRouterTiming:I", "*:S"],
        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, errors="replace")
    processes = [log]
    threads = [threading.Thread(target=pump, args=(log.stdout, messages, "log", counters, flags), daemon=True)]
    instrument = None
    if args.command == "probe":
        instrument = subprocess.Popen(device.prefix + ["shell", "am", "instrument", "-w", "-r", "-e", "class",
            "io.github.ninbyo02.lami.tts.LayaTtsMeasurementInstrumentedTest", "-e", "liveDuplexProbe", "true",
            "-e", "liveDuplexRounds", str(args.rounds), PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, errors="replace")
        processes.append(instrument)
        threads.append(threading.Thread(target=pump, args=(instrument.stdout, messages, "instrument", counters, flags), daemon=True))
    for thread in threads:
        thread.start()
    records = [initial_sample]
    status = "captured"
    deadline = time.monotonic() + args.seconds
    next_sample = time.monotonic()
    print("数値ログを収集中です。固定した会話シナリオを実行してください。音声・文章・画像は取得しません。", flush=True)
    try:
        while time.monotonic() < deadline:
            if log.poll() is not None:
                status = "logcat_ended"
                break
            if instrument is not None and instrument.poll() is not None:
                break
            if time.monotonic() >= next_sample:
                sample = device.sample()
                if sample is not None:
                    records.append(sample)
                next_sample = time.monotonic() + args.interval
            try:
                records.append(messages.get(timeout=.1))
            except queue.Empty:
                pass
            if len(records) >= 100_000:
                status = "record_limit"
                break
    except KeyboardInterrupt:
        status = "capture_interrupted"
    except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired):
        status = "device_read_failed"
    finally:
        # An interrupted probe owns this instrumentation process. Stop its target to end native work.
        # Passive recording never stops the app or changes any preference/property.
        if instrument is not None and instrument.poll() is None:
            device.optional("shell", "am", "force-stop", PACKAGE)
            status = "probe_incomplete" if status == "captured" else status
        for process in processes:
            if process.poll() is None:
                process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
        for thread in threads:
            thread.join(timeout=2)
        while not messages.empty():
            records.append(messages.get_nowait())
    # Drop historic numeric events returned by logcat's single-line tail. Unanchored
    # client replies are used only when a matching in-window graph was observed.
    cutoff = metadata["window_start_ms"]
    records = [r for r in records if r.get("realtime_ms", r.get("call_start_ms", r.get("graph_start_ms", cutoff))) >= cutoff]
    probe_rows = [r for r in records if r["type"] == "probe"]
    if instrument is not None and not complete_probe(probe_rows, args.rounds, flags["instrument_ok"]):
        status = "probe_incomplete"
    with (args.output / "numeric-events.jsonl").open("w") as output:
        for record in records:
            output.write(json.dumps(record, allow_nan=False) + "\n")
    report = summarize(records)
    if status == "captured" and args.command == "record" and not report["turns"]:
        status = "no_usable_live_turns"
    elif status == "captured" and args.command == "record" and not (report["coverage"]["response_samples"] or report["coverage"]["stop_samples"]):
        status = "no_usable_latency_samples"
    if any(counters[k] for k in ["dropped_records", "invalid_probe_rows"]):
        status = "incomplete_evidence"
    report.update(capture_status=status, capture_counters=counters, conditions=metadata)
    write_json(args.output / "measurement.json", report)
    print("保存先:", args.output / "measurement.json", "状態:", status)
    return 0 if status == "captured" else 2


def manual_result(data):
    required = {"attempts", "premature_answers", "missed_interrupts"}
    if not isinstance(data, dict) or not required <= data.keys() or data.keys() - required - {"false_interrupts"}:
        raise ValueError("manual counts must contain only known counters")
    attempts = data["attempts"]
    if attempts is not None and (type(attempts) is not int or not 1 <= attempts <= 100_000):
        raise ValueError("invalid attempts")
    result = dict(data)
    for name in MANUAL_COUNTERS:
        value = data.get(name)
        if value is not None and (attempts is None or type(value) is not int or not 0 <= value <= attempts):
            raise ValueError("invalid manual count")
        result[name] = value
        result[name + "_percent"] = 100 * value / attempts if attempts is not None and value is not None else None
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    prepare = sub.add_parser("prepare", help="Create a frozen plan without contacting a phone")
    prepare.add_argument("--output", type=pathlib.Path, required=True)
    analyze = sub.add_parser("summarize")
    analyze.add_argument("events", type=pathlib.Path)
    analyze.add_argument("--output", type=pathlib.Path, required=True)
    analyze.add_argument("--manual-counts", type=pathlib.Path)
    for command in ["record", "probe"]:
        p = sub.add_parser(command)
        p.add_argument("--serial", required=True)
        p.add_argument("--adb", default="adb")
        p.add_argument("--output", type=pathlib.Path, required=True)
        p.add_argument("--seconds", type=int, default=600 if command == "probe" else 180)
        p.add_argument("--interval", type=int, default=5)
        p.add_argument("--numeric-logs", action="store_true", help="Temporarily enable only three numeric tags and restore them on exit")
        if command == "record":
            p.add_argument("--llm-route", choices=["unknown", "local_npu", "local_cpu", "local_gpu", "server"], default="unknown")
            p.add_argument("--voice", choices=["supertonic_npu", "supertonic_cpu", "supertonic_gpu", "android"], default="supertonic_npu")
            p.add_argument("--audio-route", choices=["speaker", "headset", "muted"], default="speaker")
            p.add_argument("--camera", choices=["off", "on"], default="off")
            p.add_argument("--scenario", choices=sorted(SCENARIOS), required=True)
        else:
            p.set_defaults(llm_route="not_used", voice="fixed_supertonic_npu", audio_route="muted", camera="off")
            p.add_argument("--rounds", type=int, default=3)
    args = parser.parse_args()
    try:
        if args.command == "prepare":
            args.output.mkdir(parents=True, exist_ok=False)
            manual_counts = dict.fromkeys(("attempts", *MANUAL_COUNTERS))
            write_json(args.output / "plan.json", {"schema": 1, "target": "NX733J / existing Laya and Supertonic NPU",
                "scenarios": SCENARIOS, "order": ["voice_fresh", "voice_warm", "hesitation", "backchannel", "interrupt", "sustained", "camera"],
                "automatic_probe": {"rounds": 3, "phases": ["voice_only", "serial", "concurrent"], "muted": True},
                "manual_counts": manual_counts,
                "notes": ["Enable Settings > Live conversation > response time display before passive recording.",
                          "Keep model/voice/output/charging state constant; use a new output directory per run.",
                          "Missing samples are unknown, not zero. Manual counts are required for recognition/interrupt miss rates."]})
            write_json(args.output / "manual-counts.json", manual_counts)
            print(args.output / "plan.json")
            return 0
        if args.command == "summarize":
            records = [json.loads(line) for line in args.events.read_text().splitlines() if line.strip()]
            report = summarize(records)
            if args.manual_counts is not None:
                report["manual_counts"] = manual_result(json.loads(args.manual_counts.read_text()))
            write_json(args.output, report)
            return 0
        return capture(args)
    except (OSError, ValueError, RuntimeError, subprocess.TimeoutExpired) as error:
        parser.exit(2, type(error).__name__ + ": 計測を完了できません。端末・APK・出力先を確認してください。\n")


if __name__ == "__main__":
    raise SystemExit(main())
