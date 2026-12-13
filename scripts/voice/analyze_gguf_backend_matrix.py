#!/usr/bin/env python3
"""Summarize measured backend placement and fixed-text contention without treating PCM as playback."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import statistics


def median(rows, get):
    values = [get(row) for row in rows]
    return statistics.median(value for value in values if value is not None)


def summarize(rows):
    result = {
        "trials": len(rows),
        "llm_tokens_per_second_median": median(rows, lambda row: row["decode_tokens_per_second"]),
        "llm_tokens_per_second_range": [min(row["decode_tokens_per_second"] for row in rows), max(row["decode_tokens_per_second"] for row in rows)],
        "llm_ttft_ms_median": median(rows, lambda row: row["ttft_ms"]),
        "llm_total_ms_median": median(rows, lambda row: row["total_ms"]),
        "output_token_counts": sorted({row["output_tokens"] for row in rows}),
        "answer_sha256": sorted({hashlib.sha256(row["answer"].encode()).hexdigest() for row in rows}),
        "process_pss_mib_median": median(rows, lambda row: row["after"]["pss_kib"] / 1024),
        "battery_temperature_c_range": [min(row["before"]["battery_tenths_c"] for row in rows) / 10,
                                        max(row["after"]["battery_tenths_c"] for row in rows) / 10],
        "android_thermal_statuses": sorted({row[key]["thermal_status"] for row in rows for key in ("before", "after")}),
        "all_foreground_checks_passed": all(row["foreground"]["resumed"] and row["foreground"]["window_focused"] for row in rows),
    }
    if rows[0].get("speech"):
        result.update({
            "tts_first_pcm_ms_median": median(rows, lambda row: row["speech"]["first_pcm_ms"]),
            "tts_all_pcm_ms_median": median(rows, lambda row: row["speech"]["all_pcm_ms"]),
            "first_pcm_from_llm_start_ms_median": median(rows, lambda row: row["speech"]["start_from_llm_ms"] + row["speech"]["first_pcm_ms"]),
            "pcm_frame_counts": sorted({row["speech"]["frames"] for row in rows}),
            "pcm_float32_sha256": sorted({row["speech"]["float32_sha256"] for row in rows}),
            "clipped_samples": sum(row["speech"]["clipped_samples"] for row in rows),
        })
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    args = parser.parse_args()
    root = args.root
    output = {"scope": "NX733J_SM8750_pinned_llama_core_fixed_prompt_and_fixed_text_Light5",
              "generation": {"sampler": "greedy", "context_tokens": 4096, "cpu_threads": 4,
                             "batch": 512, "ubatch": 64, "maximum_output_tokens": 48},
              "placement": {}, "llm_alone": {}, "concurrent": {}, "trial_provenance": {}}
    for row in json.loads((root / "placement-final/report.json").read_text()):
        backends = sorted(set(re.findall(r"SPLIT #\d+: (\S+)", "\n".join(row["placement_splits"]))))
        secondary = "OpenCL" if row["mode"] == "npu-gpu" else "HTP0" if row["mode"] == "gpu-npu" else None
        output["placement"][row["mode"]] = {"observed_scheduled_backends": backends,
            "secondary_execution_observed": secondary in backends if secondary else None,
            "diagnostic_timings_excluded_from_ranking": True}
    for directory in ("speed-final", "concurrent-fp32-cpu", "concurrent-npu", "concurrent-gpu", "concurrent-gpu-confirmed"):
        path = root / directory / "report.json"
        if not path.exists():
            continue
        rows = json.loads(path.read_text())
        groups = {}
        for row in rows:
            if row.get("output_tokens", 0) > 0:
                groups.setdefault(row["mode"], []).append(row)
        result_path = path.parent / "result.json"
        recovery_path = path.parent / "recovery.json"
        output["trial_provenance"][directory] = {
            "report_sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
            "result": json.loads(result_path.read_text()) if result_path.exists() else None,
            "recovery": json.loads(recovery_path.read_text()) if recovery_path.exists() else None,
        }
        for mode, samples in groups.items():
            if directory == "speed-final":
                output["llm_alone"][mode] = summarize(samples)
            else:
                key = mode + "+tts-" + samples[0]["tts_requested"]
                # The completed confirmation replaces the earlier collector-interrupted NPU/GPU group.
                output["concurrent"][key] = summarize(samples) | {"source_directory": directory}
    npu_log = (root / "concurrent-npu/logcat.log").read_text(errors="replace")
    events = [float(value) for value in re.findall(r"backend=npu latent_frames=92[^\n]* execute_ms=([\d.]+)", npu_log)]
    output["npu_tts_denoiser_native_ms"] = {
        "first_standalone_warmup": events[0] if events else None,
        "with_llm_npu": events[1:4],
        "with_llm_gpu_four_layers": events[4:7],
        "scope": "same_text_same_shape; includes QNN execution waits, not hardware PMU timings",
    }
    output["limitations"] = [
        "One prompt, three repeats per timed condition; backend rounding changes the last sentence and yields 41 vs 42 tokens.",
        "GPU language-model placement is limited to four layers; other weights stay on CPU.",
        "Two-device priority is requested; neither mixed condition showed secondary execution for this model/prompt.",
        "Temperature and power/clock state are logged or bounded, not fully controlled; order is sequential.",
        "Concurrent speech uses a fixed phrase starting at the first LLM token, not generated text or AudioTrack playback.",
        "NPU Light5 and FP32 CPU/GPU differ in acceleration coverage and arithmetic; subjective quality is outside this probe.",
        "The first GPU-TTS collector was terminated after all six trial rows; the NPU/GPU winner was repeated with complete JUnit success.",
    ]
    (root / "comparison.json").write_text(json.dumps(output, ensure_ascii=False, indent=2) + "\n")
    print(json.dumps({"placement": output["placement"],
                      "alone": {k: {s: v[s] for s in ("llm_tokens_per_second_median", "llm_ttft_ms_median")} for k, v in output["llm_alone"].items()},
                      "concurrent": {k: {s: v[s] for s in ("llm_tokens_per_second_median", "tts_first_pcm_ms_median")} for k, v in output["concurrent"].items()}}, ensure_ascii=False))


if __name__ == "__main__":
    main()
