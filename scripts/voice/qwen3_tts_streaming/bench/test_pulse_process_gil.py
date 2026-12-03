"""Opt-in real null-sink test; no model, no speakers, no busy CPU loop."""
import argparse
import ctypes
import hashlib
import json
import subprocess
from pathlib import Path
import time

import numpy as np

from pulse_null import PulseNullSink as ThreadSink
from pulse_null_process import PulseNullSink as ProcessSink


def run(kind, sink_class, capture_dir):
    rate = 24000
    values = (.1 * np.sin(np.arange(round(1.4 * rate), dtype=np.float64) * (2 * np.pi * 440 / rate))).astype(np.float32)
    events = []
    sink = sink_class(origin_ns=0, rate=rate, startup_ms=480, capacity_ms=2000,
        startup_deadline_ms=2000, on_event=events.append)
    capture_dir.mkdir(parents=True, exist_ok=True)
    capture_path = capture_dir / (kind + "-monitor.f32")
    capture_error = capture_dir / (kind + "-monitor.stderr")
    name = sink.name if kind == "same_process_thread" else sink._owned["name"]
    capture = capture_path.open("wb")
    error_file = capture_error.open("wb")
    # Recorder is stopped before EOS/drain unloads this owned sink.
    command = ["parec", "--record", "--raw",
        "--server=unix:/run/user/1000/pulse/native", "--device=" + name + ".monitor",
        "--rate=24000", "--format=float32le", "--channels=1",
        "--latency-msec=20", "--process-time-msec=10"]
    recorder = subprocess.Popen(command, stdout=capture, stderr=error_file)
    try:
        time.sleep(.1)
        if recorder.poll() is not None:
            raise RuntimeError("Owned null-monitor recorder failed to start")
        origin = time.monotonic_ns()
        sink.origin_ns = origin
        sink.put(values)
        # Release the GIL initially so both implementations establish playback.
        time.sleep(.1)
        held_start = time.monotonic_ns()
        libc = ctypes.PyDLL(None)
        libc.usleep.argtypes = [ctypes.c_uint]
        libc.usleep.restype = ctypes.c_int
        result = libc.usleep(600000)  # PyDLL intentionally retains the parent GIL.
        held_end = time.monotonic_ns()
        if result != 0:
            raise RuntimeError("usleep was interrupted")
        time.sleep(1.7)
        if recorder.poll() is None:
            recorder.terminate()
        recorder.wait(2)
        capture.close()
        error_file.close()
        sink.end_input()
        sink.drain(10)
        report = sink.report()
        monitored = np.fromfile(capture_path, dtype="<f4")
        active = np.flatnonzero(np.abs(monitored) > 1e-4)
        if not active.size:
            raise AssertionError("Null monitor captured no signal")
        silent = np.abs(monitored[active[0]:active[-1] + 1]) <= 1e-4
        edges = np.diff(np.concatenate(([False], silent, [False])).astype(np.int8))
        starts, ends = np.flatnonzero(edges == 1), np.flatnonzero(edges == -1)
        gaps = [dict(start_frame=int(active[0] + first), frames=int(last - first),
            duration_ms=float((last - first) * 1000 / rate)) for first, last in zip(starts, ends)
            if last - first >= rate // 100]
        monitor = dict(path=str(capture_path), frames=len(monitored), signal_first_frame=int(active[0]),
            signal_last_frame=int(active[-1]), internal_silence_threshold=1e-4, minimum_gap_ms=10,
            internal_gaps=gaps, internal_gap_total_ms=sum(gap["duration_ms"] for gap in gaps),
            recorder_command=command, recorder_exit_code=recorder.returncode,
            measurement="Actual owned null-sink monitor PCM captured by separate parec process; not acoustic speaker output")
        if report["submitted_frames"] != len(values):
            raise AssertionError("PCM sample count mismatch")
        if not report["default_sink_unchanged"] or not report["owned_module_unloaded"]:
            raise AssertionError("Null-sink cleanup/default validation failed")
        return dict(kind=kind, report=report, callback_events=events,
            pcm_frames=len(values), pcm_f32_sha256=hashlib.sha256(values.astype("<f4").tobytes()).hexdigest(),
            monitor=monitor, origin_ns=origin, gil_hold_start_ns=held_start, gil_hold_end_ns=held_end,
            gil_hold_ms=(held_end - held_start) / 1e6,
            source="pre-generated synthetic 440Hz sine; no model inference",
            claim_limit="Tests sender isolation with queued PCM, not synthesis throughput or acoustic playback")
    finally:
        if recorder.poll() is None:
            recorder.terminate()
            recorder.wait(2)
        capture.close()
        error_file.close()
        sink.cancel()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    captures = args.output.parent / (args.output.stem + "-captures")
    results = [run("same_process_thread", ThreadSink, captures), run("separate_process", ProcessSink, captures)]
    thread, process = results
    checks = dict(same_source_pcm=thread["pcm_f32_sha256"] == process["pcm_f32_sha256"],
        hold_exercised=all(row["gil_hold_ms"] >= 590 for row in results),
        threaded_gap_reproduced=thread["report"]["recovered_underrun_count"] >= 1,
        independent_thread_gap_captured=thread["monitor"]["internal_gap_total_ms"] >= 300,
        independent_process_no_gap=not process["monitor"]["internal_gaps"],
        isolated_no_recovered_gap=process["report"]["recovered_underrun_count"] == 0,
        both_defaults_preserved=all(row["report"]["default_sink_unchanged"] for row in results),
        both_modules_cleaned=all(row["report"]["owned_module_unloaded"] for row in results))
    output = dict(passed=all(checks.values()), checks=checks, cases=results)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(output, ensure_ascii=False, indent=2) + "\n")
    print(json.dumps(dict(passed=output["passed"], checks=checks,
        cases=[dict(kind=row["kind"], gil_hold_ms=row["gil_hold_ms"],
            underruns=row["report"]["recovered_underrun_count"],
            underrun_total_ms=row["report"]["recovered_underrun_total_ms"],
            monitor_gap_total_ms=row["monitor"]["internal_gap_total_ms"]) for row in results]), ensure_ascii=False), flush=True)
    raise SystemExit(0 if output["passed"] else 1)
