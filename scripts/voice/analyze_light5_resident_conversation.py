#!/usr/bin/env python3
"""Summarize captured resident Light5 conversations without treating interrupted audio as complete."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import statistics


def summarize(folder: Path):
    turns = json.loads((folder / "report.json").read_text())
    sessions, calls = {}, {}
    current = None
    cache_hits = gpu_calls = gpu_fallbacks = trimmed = 0
    for line in (folder / "logcat.log").read_text().splitlines():
        match = re.search(r"geniex_service_start request_id=(\d+)", line)
        if match:
            current = match[1]
            sessions[current] = {}
        match = re.search(r"geniex_session_(reused|open_start|open_end|cancel_retained) request_id=(\d+) elapsed_ms=(\d+)", line)
        if match:
            sessions.setdefault(match[2], {})[match[1]] = int(match[3])
        match = re.search(r"decoding_speed=([0-9.]+)", line)
        if match and current:
            sessions.setdefault(current, {})["decoding_tokens_per_second"] = float(match[1])
        match = re.search(r"Generation finished: reason=\w+ input_tokens=(\d+) output_tokens=(\d+)", line)
        if match and current:
            sessions.setdefault(current, {}).update(input_tokens=int(match[1]), output_tokens=int(match[2]))
        match = re.search(r"trace_id=(\d+) requested_backend=(\w+).*call_ms=(\d+)", line)
        if match:
            calls.setdefault(match[1], []).append({"requested_backend": match[2], "ms": int(match[3])})
        cache_hits += "cache=hit" in line and "LamiSupertonic:" in line
        gpu_calls += "gpu_denoise fully_non_cpu=1" in line
        gpu_fallbacks += "gpu_fallback " in line
        match = re.search(r"supertonic_leading_quiet_trim frames=(\d+)", line)
        if match:
            trimmed += int(match[1])
    completed, interrupted, memory = [], [], []
    for turn in turns:
        turn["llm"] = sessions.get(str(turn["request_id"]), {})
        if "open_end" in turn["llm"] and "open_start" in turn["llm"]:
            turn["llm"]["model_open_ms"] = turn["llm"]["open_end"] - turn["llm"]["open_start"]
        trace = re.search(r"trace_id=(\d+)", turn["trace"][0])
        turn["native_calls"] = calls.get(trace[1], []) if trace else []
        startup = {}
        for event in turn["trace"]:
            match = re.search(r"stage=audio_startup_buffer_(start|end) elapsed_ms=(\d+)", event)
            if match:
                startup[match[1]] = int(match[2])
        turn["startup_buffer_wait_ms"] = startup["end"] - startup["start"] if len(startup) == 2 else None
        for name in ("app-memory", "llm-memory"):
            source = folder / f"turn-{turn['serial']}-{name}.txt"
            match = re.search(r"TOTAL PSS:\s+(\d+)", source.read_text()) if source.is_file() else None
            if match:
                turn[name + "_pss_kib"] = int(match[1])
        if "app-memory_pss_kib" in turn and "llm-memory_pss_kib" in turn:
            turn["combined_pss_kib"] = turn["app-memory_pss_kib"] + turn["llm-memory_pss_kib"]
            memory.append(turn["combined_pss_kib"])
        (completed if turn["interruption"] is None else interrupted).append(turn)

    def stats(values):
        return {"median": statistics.median(values), "min": min(values), "max": max(values)} if values else None

    native = [call["ms"] for row in completed for call in row["native_calls"]]
    result = {
        "folder": str(folder), "metadata": json.loads((folder / "metadata.json").read_text()),
        "instrumentation_passed": "OK (1 test)" in (folder / "instrumentation.log").read_text(),
        "completed_turns": len(completed), "interrupted_turns": len(interrupted),
        "audio_presented_ms": stats([row["audio_presented_ms"] for row in completed]),
        "enqueue_to_pcm_ms": stats([row["enqueue_to_pcm_ms"] for row in completed]),
        "startup_buffer_wait_ms": stats([row["startup_buffer_wait_ms"] for row in completed
                                          if row["startup_buffer_wait_ms"] is not None]),
        "first_token_ms": stats([row["first_token_ms"] for row in completed]),
        "native_phrase_ms": stats(native),
        "llm_decode_tokens_per_second": stats([row["llm"]["decoding_tokens_per_second"] for row in completed
                                                if "decoding_tokens_per_second" in row["llm"]]),
        "app_pss_kib": stats([row["app_pss_kib"] for row in turns]),
        "combined_app_llm_pss_kib": stats(memory),
        "battery_temperature_c": stats([row["battery_temperature_c"] for row in turns]),
        "thermal_statuses": sorted(set(row["thermal_status"] for row in turns)),
        "underruns_before_source_eos": [row["underruns_before_source_eos"] for row in completed],
        "model_open_count_after_prewarm": sum("open_start" in row["llm"] for row in turns),
        "retained_cancel_count": sum("cancel_retained" in row["llm"] for row in interrupted),
        "cpu_phrase_cache_hits": cache_hits, "gpu_denoise_calls": gpu_calls, "gpu_fallbacks": gpu_fallbacks,
        "leading_quiet_removed_ms": trimmed / 24.0,
        "interruptions": [{key: row.get(key) for key in ("serial", "interruption", "audio_stop_ms", "cancel_ms", "llm_active_at_stop")}
                          for row in interrupted],
        "turns": turns,
    }
    return result


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("folders", type=Path, nargs="+")
    p.add_argument("--output", type=Path, required=True)
    args = p.parse_args()
    reports = [summarize(folder) for folder in args.folders]
    args.output.write_text(json.dumps(reports, ensure_ascii=False, indent=2))
    for report in reports:
        print(json.dumps({key: value for key, value in report.items() if key not in ("turns", "metadata")}, ensure_ascii=False))


if __name__ == "__main__":
    main()
