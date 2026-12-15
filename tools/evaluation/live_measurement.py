"""Numeric-only live timing schema and summaries. No transcript/audio fields exist."""
from __future__ import annotations

import math
import re
from collections import Counter, defaultdict

from geniex_latency import GENIEX_STAGES, summarize_geniex

LONG = (0, 2**63 - 1)
OPTIONAL_TIME = (-1, 2**63 - 1)
PCM_PREPARATION_STAGES = set("tts_pcm_preparation_started tts_pcm_preparation_first_pcm "
                             "tts_pcm_preparation_ready tts_pcm_preparation_committed "
                             "tts_pcm_preparation_reused tts_pcm_preparation_discarded".split())
STAGES = set("question_accepted answer_first_token inference_first_token inference_finished answer_ready "
             "tts_queued tts_prepare_start tts_prepare_end tts_synthesis_start tts_first_pcm audio_track_play "
             "audio_presented audio_track_drained audio_track_interrupted audio_track_released tts_finished "
             "cancelled inference_failed no_audio supertonic_mutex_wait_start supertonic_mutex_wait_end "
             "tts_android_fallback geniex_request media_request_started captured_media_saved "
             "chat_rows_ready geniex_call reply_preparation_reused".split()) | PCM_PREPARATION_STAGES
STATUSES = set("local_complete fallback_complete no_speech failed closed cancelled voice_unavailable "
               "local_interrupted drained interrupted not_started".split())
SCHEMAS = {
    "timing": ({"trace_id": LONG, "stage": STAGES, "elapsed_ms": LONG, "realtime_ms": LONG,
                "speech_boundary_ms": OPTIONAL_TIME, "mic_pause_ms": LONG, "mic_interrupt_start_ms": LONG,
                "request_id": LONG, "status": STATUSES, "head_start_ms": LONG, "preparation_id": LONG,
                "underruns": (0, 1_000_000)},
               {"trace_id", "stage", "elapsed_ms", "realtime_ms"}),
    "geniex": ({"stage": GENIEX_STAGES, "request_id": LONG, "realtime_ms": LONG},
               {"stage", "request_id", "realtime_ms"}),
    "compute": ({"trace_id": LONG, "requested_backend": {"npu", "cpu"}, "mutex_wait_ms": LONG,
                 "call_start_ms": LONG, "call_ms": LONG},
                {"requested_backend", "mutex_wait_ms", "call_start_ms", "call_ms"}),
    "router": ({"request_id": LONG, "kind": (1, 3), "queue_ms": LONG, "service_ms": LONG,
                "current": bool, "cache": {"off", "miss", "hit"}, "tokenizer_open_ms": OPTIONAL_TIME,
                "htp_open_ms": OPTIONAL_TIME, "encode_ms": OPTIONAL_TIME, "graph_start_ms": OPTIONAL_TIME,
                "graph_ms": OPTIONAL_TIME},
               {"request_id", "kind", "queue_ms", "service_ms", "current", "cache", "tokenizer_open_ms",
                "htp_open_ms", "encode_ms", "graph_start_ms", "graph_ms"}),
    "client": ({"request_id": LONG, "kind": (1, 3), "outcome": {"reply", "cancelled", "send_failed",
                "service_disconnected", "service_unavailable", "binding_died", "bind_failed"},
                "bind_ms": OPTIONAL_TIME, "round_trip_ms": LONG},
               {"request_id", "kind", "outcome", "bind_ms", "round_trip_ms"}),
    "sample": ({"realtime_ms": LONG, "sampling_ms": LONG, "battery_temperature_c": "temperature",
                "battery_level": (0, 100), "charging": bool, "thermal_status": (0, 6),
                "app_pss_kib": LONG, "main_pss_kib": LONG, "laya_pss_kib": LONG,
                "process_count": (0, 64), "missing_pss_processes": (0, 64)}, {"realtime_ms", "sampling_ms"}),
    "probe": ({"schema": (1, 1), "phase": {"voice_only", "serial", "concurrent"}, "round": (0, 9),
               "trace_id": LONG, "started_ms": LONG, "voice_started_ms": LONG, "first_pcm_ms": OPTIONAL_TIME,
               "total_ms": LONG, "session_preparation_ms": LONG, "warmup_excluded": bool,
               "laya_start_ms": OPTIONAL_TIME, "laya_end_ms": OPTIONAL_TIME,
               "laya_decision": {"LOCAL_LLM", "SERVER_LLM", "DEVICE_ACTION", "TOOL", "ASK_USER"},
               "npu_requests": LONG, "cpu_requests": LONG, "underruns": LONG, "output_observed": bool,
               "muted": bool, "success": bool},
              {"schema", "phase", "round", "trace_id", "started_ms", "voice_started_ms", "first_pcm_ms",
               "total_ms", "session_preparation_ms", "warmup_excluded", "laya_start_ms", "laya_end_ms",
               "laya_decision", "npu_requests", "cpu_requests", "underruns", "output_observed", "muted", "success"}),
}


def validate_record(record):
    if not isinstance(record, dict) or record.get("type") not in SCHEMAS:
        raise ValueError("unknown numeric record")
    kind = record["type"]
    fields, required = SCHEMAS[kind]
    if set(record) - {"type"} - fields.keys() or not required <= record.keys():
        raise ValueError("unknown or missing fields")
    result = {"type": kind}
    for key, value in record.items():
        if key == "type":
            continue
        rule = fields[key]
        if value is None and ((kind == "sample" and key not in required) or
                              (kind == "probe" and key in {"underruns", "laya_decision"})):
            result[key] = None
        elif isinstance(rule, tuple):
            if isinstance(value, str) and re.fullmatch(r"-?\d{1,19}", value):
                value = int(value)
            if type(value) is not int or not rule[0] <= value <= rule[1]:
                raise ValueError("invalid numeric value")
            result[key] = value
        elif rule is bool:
            if isinstance(value, str) and value in {"true", "false"}:
                value = value == "true"
            if type(value) is not bool:
                raise ValueError("invalid boolean")
            result[key] = value
        elif rule == "temperature":
            if type(value) not in {int, float} or not math.isfinite(value) or not -50 <= value <= 150:
                raise ValueError("invalid battery temperature")
            result[key] = value
        else:
            if not isinstance(value, str) or value not in rule:
                raise ValueError("invalid enumeration")
            result[key] = value
    if kind == "timing" and "speech_boundary_ms" in result and (
            result["stage"] != "question_accepted" or result["speech_boundary_ms"] > result["realtime_ms"]):
        raise ValueError("invalid speech boundary")
    if kind == "timing" and "mic_pause_ms" in result and (
            result["stage"] != "question_accepted" or result["mic_pause_ms"] > result.get("speech_boundary_ms", -1)):
        raise ValueError("invalid microphone pause")
    if kind == "timing" and "mic_interrupt_start_ms" in result and (
            result["stage"] != "cancelled" or result["mic_interrupt_start_ms"] > result["realtime_ms"]):
        raise ValueError("invalid microphone interruption onset")
    if kind == "timing" and "head_start_ms" in result and result["stage"] != "reply_preparation_reused":
        raise ValueError("invalid reply preparation head start")
    if kind == "timing" and ((result["stage"] in PCM_PREPARATION_STAGES) != ("preparation_id" in result)):
        raise ValueError("PCM preparation stages require their numeric owner")
    return result


def parse_numeric_line(line):
    """Reject entire lines with text, unknown fields or duplicate keys; never retain raw logs."""
    if len(line) > 4096:
        return None
    tokens = line.strip().split()
    geniex = bool(tokens and tokens[0] in GENIEX_STAGES)
    values = {"stage": tokens.pop(0)} if geniex else {}
    for token in tokens:
        key, sep, value = token.partition("=")
        if not sep or key in values:
            return None
        values[key] = value
    kind = ("geniex" if geniex else "timing" if "stage" in values else
            "compute" if "requested_backend" in values else "router" if "service_ms" in values else
            "client" if "outcome" in values else None)
    if kind is None or "type" in values:
        return None
    if geniex:
        # GenieX logs an absolute elapsedRealtime under elapsed_ms; other live
        # timing rows use elapsed_ms relative to their trace. Normalize only here.
        if "elapsed_ms" not in values or "realtime_ms" in values:
            return None
        values["realtime_ms"] = values.pop("elapsed_ms")
    try:
        return validate_record(dict(values, type=kind))
    except ValueError:
        return None


def stats(values):
    values = sorted(v for v in values if v is not None and math.isfinite(v) and v >= 0)
    if not values:
        return {"n": 0, "p50": None, "p95": None, "min": None, "max": None}
    # Nearest rank, including p50. Small-sample p95 is descriptive, not a stable tail estimate.
    return {"n": len(values), "p50": values[math.ceil(len(values) * .50) - 1],
            "p95": values[math.ceil(len(values) * .95) - 1], "min": values[0], "max": values[-1]}


def summarize(records):
    records = [validate_record(r) for r in records]
    traces = defaultdict(list)
    for r in records:
        if r["type"] == "timing":
            traces[r["trace_id"]].append(r)
    turns = []
    for ident, events in traces.items():
        events.sort(key=lambda e: e["realtime_ms"])
        first = {}
        for event in events:
            first.setdefault(event["stage"], event)
        accepted = first.get("question_accepted")
        if accepted is None:
            continue  # a capture beginning mid-turn is never presented as an end-to-end sample
        def stamp(stage):
            return first.get(stage, {}).get("realtime_ms")
        def span(start, end):
            a, b = stamp(start), stamp(end)
            return b - a if a is not None and b is not None and b >= a else None
        boundary = accepted.get("speech_boundary_ms", -1)
        mic_pause = accepted.get("mic_pause_ms")
        output = stamp("audio_presented")
        terminal_event = next((e for e in events if e["stage"] in {"cancelled", "inference_failed", "no_audio", "tts_finished"}), None)
        terminal = terminal_event.get("status") if terminal_event else None
        terminal_stage = terminal_event["stage"] if terminal_event else None
        cancelled = stamp("cancelled") if terminal_stage == "cancelled" else None
        mic_interrupt = terminal_event.get("mic_interrupt_start_ms") if cancelled is not None else None
        # Freeze at the first terminal event, as the app does. Closing a completed
        # conversation cannot retroactively turn its last response into an interruption.
        valid_output = output is not None and (terminal_event is None or output <= terminal_event["realtime_ms"])
        releases = [e["realtime_ms"] for e in events if e["stage"] == "audio_track_released" and
                    e.get("status") == "interrupted" and cancelled is not None and e["realtime_ms"] >= cancelled]
        track_play = stamp("audio_track_play")
        track_release = max(releases) if releases and track_play is not None and track_play <= cancelled else None
        valid_mic_interrupt = (track_release is not None and mic_interrupt is not None and
                               max(accepted["realtime_ms"], track_play) <= mic_interrupt <= cancelled)
        status = "interrupted" if terminal_stage == "cancelled" or terminal in {"cancelled", "closed"} else (
            "failed" if terminal_stage == "inference_failed" or terminal in {"failed", "voice_unavailable", "local_interrupted"} else
            "completed" if terminal in {"local_complete", "fallback_complete"} else
            "no_audio" if terminal_stage == "no_audio" or terminal == "no_speech" else "incomplete")
        compute = [r for r in records if r["type"] == "compute" and r.get("trace_id") == ident]
        turns.append({"trace_id": ident, "accepted_ms": accepted["realtime_ms"], "status": status,
            "boundary_known": boundary >= 0,
            "speech_end_to_output_ms": output - boundary if boundary >= 0 and valid_output and output >= boundary else None,
            "mic_pause_to_boundary_ms": boundary - mic_pause if mic_pause is not None else None,
            "mic_pause_to_output_ms": output - mic_pause if mic_pause is not None and valid_output and output >= boundary else None,
            "accepted_to_output_ms": output - accepted["realtime_ms"] if valid_output and output >= accepted["realtime_ms"] else None,
            "stop_request_to_track_release_ms": track_release - cancelled if track_release is not None else None,
            "mic_interrupt_to_stop_request_ms": cancelled - mic_interrupt if valid_mic_interrupt else None,
            "mic_interrupt_to_track_release_ms": track_release - mic_interrupt if valid_mic_interrupt else None,
            "voice_queue_ms": span("tts_queued", "tts_prepare_start"),
            "accepted_to_first_text_ms": span("question_accepted", "answer_first_token"),
            "first_text_to_tts_queued_ms": span("answer_first_token", "tts_queued"),
            "reply_preparation_head_start_ms": first.get("reply_preparation_reused", {}).get("head_start_ms"),
            "first_voice_mutex_wait_ms": span("supertonic_mutex_wait_start", "supertonic_mutex_wait_end"),
            "npu_requests": sum(r["requested_backend"] == "npu" for r in compute) if compute else None,
            "cpu_requests": sum(r["requested_backend"] == "cpu" for r in compute) if compute else None,
            "underruns": max((e["underruns"] for e in events if "underruns" in e), default=None)})
    routers = [r for r in records if r["type"] == "router"]
    computes = [r for r in records if r["type"] == "compute"]
    overlap = []
    for router in routers:
        if not router["current"] or router["graph_start_ms"] < 0 or router["graph_ms"] < 0:
            continue
        for compute in computes:
            if compute["requested_backend"] != "npu":
                continue
            start = max(router["graph_start_ms"], compute["call_start_ms"])
            end = min(router["graph_start_ms"] + router["graph_ms"], compute["call_start_ms"] + compute["call_ms"])
            if end > start:
                overlap.append({"laya_request_id": router["request_id"], "tts_trace_id": compute.get("trace_id"),
                                "host_call_overlap_ms": end - start})
    samples = sorted((r for r in records if r["type"] == "sample"), key=lambda r: r["realtime_ms"])
    temperatures = [s["battery_temperature_c"] for s in samples if s.get("battery_temperature_c") is not None]
    probes = [r for r in records if r["type"] == "probe"]
    return {"schema": 1, "quantiles": "nearest_rank", "turns": turns,
        "coverage": {"accepted_turns": len(turns), "unknown_boundary_turns": sum(not t["boundary_known"] for t in turns),
                     "response_samples": sum(t["speech_end_to_output_ms"] is not None for t in turns),
                     "mic_response_samples": sum(t["mic_pause_to_output_ms"] is not None for t in turns),
                     "mic_stop_samples": sum(t["mic_interrupt_to_track_release_ms"] is not None for t in turns),
                     "backend_linked_turns": sum(t["npu_requests"] is not None for t in turns),
                     "stop_samples": sum(t["stop_request_to_track_release_ms"] is not None for t in turns)},
        "turn_status_counts": dict(Counter(t["status"] for t in turns)),
        "metrics": {name: stats(t[name] for t in turns) for name in ["speech_end_to_output_ms", "mic_pause_to_boundary_ms",
                    "mic_pause_to_output_ms", "accepted_to_output_ms", "stop_request_to_track_release_ms",
                    "mic_interrupt_to_stop_request_ms", "mic_interrupt_to_track_release_ms", "voice_queue_ms",
                    "first_voice_mutex_wait_ms", "accepted_to_first_text_ms",
                    "first_text_to_tts_queued_ms", "reply_preparation_head_start_ms", "underruns"]},
        "geniex": summarize_geniex(records, stats),
        "pcm_preparations": summarize_pcm_preparations(records),
        "requested_backends": dict(Counter(r["requested_backend"] for r in computes)),
        "laya": {"requests": len(routers), "cache_counts": dict(Counter(r["cache"] for r in routers)),
                 "expired_or_cancelled": sum(not r["current"] for r in routers),
                 "graph_ms": stats(r["graph_ms"] for r in routers if r["current"]),
                 "queue_ms": stats(r["queue_ms"] for r in routers),
                 "round_trip_ms": stats(r["round_trip_ms"] for r in records if r["type"] == "client" and r["outcome"] == "reply"
                                        and r["request_id"] in {q["request_id"] for q in routers})},
        "laya_tts_host_call_overlaps": overlap,
        "battery_temperature_c": {"first": temperatures[0] if temperatures else None,
                                  "last": temperatures[-1] if temperatures else None,
                                  "max": max(temperatures) if temperatures else None},
        "thermal_status_max": max((s["thermal_status"] for s in samples if s.get("thermal_status") is not None), default=None),
        "app_pss_kib": stats(s.get("app_pss_kib") for s in samples),
        "sample_count": len(samples),
        "probe_by_phase": {phase: {"n": sum(r["phase"] == phase for r in probes),
                    "failed": sum(not r["success"] for r in probes if r["phase"] == phase),
                    "first_pcm_ms": stats(r["first_pcm_ms"] for r in probes if r["phase"] == phase and r["success"]),
                    "first_pcm_from_trial_start_ms": stats(r["voice_started_ms"] - r["started_ms"] + r["first_pcm_ms"]
                        for r in probes if r["phase"] == phase and r["success"]),
                    "laya_round_trip_ms": stats(r["laya_end_ms"] - r["laya_start_ms"] for r in probes
                        if r["phase"] == phase and r["laya_start_ms"] >= 0 and r["laya_end_ms"] >= r["laya_start_ms"]),
                    "total_ms": stats(r["total_ms"] for r in probes if r["phase"] == phase and r["success"])}
                           for phase in ["voice_only", "serial", "concurrent"]},
        "limits": ["Speech end is the recognizer boundary callback; output onset is a device-side presentation estimate, not acoustic onset.",
                   "Microphone timestamps come from detected PCM activity. They include VAD confirmation and are not acoustic ground truth.",
                   "Stop-request timing begins at the accepted cancellation request. Microphone stop timing starts at detected voice activity.",
                   "Host-call overlap includes CPU work/backpressure and is not simultaneous NPU kernel execution or utilization.",
                   "Temperature is battery temperature, not SoC or skin temperature; unavailable values stay null.",
                   "P95 with fewer than 20 samples is descriptive only; no model quality or operation success rate is inferred."]}


def parse_battery(text):
    def number(key):
        m = re.search(r"^\s*" + re.escape(key) + r":\s*(-?\d+)\s*$", text, re.M)
        return int(m[1]) if m else None
    temp, level, status = number("temperature"), number("level"), number("status")
    return {"battery_temperature_c": temp / 10 if temp is not None and -500 <= temp <= 1500 else None,
            "battery_level": level if level is not None and 0 <= level <= 100 else None,
            "charging": status in {2, 5} if status is not None else None}


def parse_pss(text):
    found = re.search(r"TOTAL PSS:\s*(\d+)", text) or re.search(r"^\s*TOTAL\s+(\d+)\s", text, re.M)
    return int(found[1]) if found else None


def summarize_pcm_preparations(records):
    """Join only by preparation_id; the preparation trace has no accepted question."""
    grouped = defaultdict(list)
    accepted = defaultdict(set)
    for event in records:
        if event["type"] != "timing":
            continue
        if event["stage"] == "question_accepted":
            accepted[event["trace_id"]].add(event["realtime_ms"])
        elif event["stage"] in PCM_PREPARATION_STAGES:
            grouped[event["preparation_id"]].append(event)
    rows = []
    metric_names = ("start_to_first_pcm_ms", "start_to_ready_ms", "ready_to_reuse_ms")
    for preparation_id, events in sorted(grouped.items()):
        stamps = defaultdict(set)
        for event in events:
            stamps[event["stage"].removeprefix("tts_pcm_preparation_")].add(event["realtime_ms"])
        def stamp(stage):
            times = stamps.get(stage, set())
            return next(iter(times)) if len(times) == 1 else None
        def span(start, end):
            a, b = stamp(start), stamp(end)
            return b - a if a is not None and b is not None and b >= a else None
        linked = sorted({event["trace_id"] for event in events if event["stage"] in {
            "tts_pcm_preparation_committed", "tts_pcm_preparation_reused"} and event["trace_id"] in accepted})
        ambiguous = sorted(stage for stage, times in stamps.items() if len(times) > 1)
        state = ("conflicting" if "reused" in stamps and "discarded" in stamps else
                 "reused" if stamp("reused") is not None else
                 "discarded" if stamp("discarded") is not None else
                 "committed" if stamp("committed") is not None else
                 "ready" if stamp("ready") is not None else "incomplete")
        first_pcm = stamp("first_pcm")
        rows.append({
            "preparation_id": preparation_id, "trace_ids": linked, "state": state,
            "started_observed": stamp("started") is not None, "ambiguous_stages": ambiguous,
            "ambiguous_acceptance_trace_ids": [ident for ident in linked if len(accepted[ident]) != 1],
            "start_to_first_pcm_ms": span("started", "first_pcm"),
            "start_to_ready_ms": span("started", "ready"), "ready_to_reuse_ms": span("ready", "reused"),
            "first_pcm_relative_to_acceptance": [
                {"trace_id": ident, "offset_ms": first_pcm - next(iter(accepted[ident]))}
                for ident in linked if first_pcm is not None and len(accepted[ident]) == 1],
        })
    return {
        "candidates": rows, "candidate_count": len(rows),
        "state_counts": dict(Counter(row["state"] for row in rows)),
        "metrics": {name: stats(row[name] for row in rows) for name in metric_names},
        "limits": [
            "PCM readiness/reuse is not acoustic output onset or proof of a response-time improvement.",
            "Candidates without a captured start or final adoption remain visible; these counts alone are not a reuse rate.",
            "Negative PCM offsets mean preparation preceded question acceptance; missing/conflicting anchors stay unknown.",
        ],
    }
