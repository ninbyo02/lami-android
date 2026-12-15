"""Numeric GenieX request timings. Session residency is not evidence of a KV cache hit."""
from __future__ import annotations

from collections import Counter, defaultdict

GENIEX_STAGES = set("""
geniex_request_created geniex_client_bound geniex_service_accepted geniex_service_start
geniex_inputs_ready geniex_sdk_ready geniex_session_open_start geniex_session_open_end
geniex_session_reset_start geniex_session_reset_failed geniex_session_reused
geniex_session_prepared_used geniex_prompt_ready geniex_media_mapping_start geniex_media_ready
geniex_stream_start geniex_first_token geniex_generation_done geniex_session_retained
geniex_session_cancel_retained geniex_session_released geniex_prepare_submitted
geniex_session_prepare_start geniex_text_session_prepared geniex_session_prepared
geniex_session_prepare_cancelled geniex_session_prepare_failed
""".split())

# All clocks are Android elapsedRealtime. In particular, the SDK stream interval
# contains tokenization/prefill/first decode and callback work, not just prefill.
SPANS = {
    "client_bind_ms": ("geniex_request_created", "geniex_client_bound"),
    "client_submit_ms": ("geniex_client_bound", "geniex_service_accepted"),
    "service_wait_ms": ("geniex_service_accepted", "geniex_service_start"),
    "input_preparation_ms": ("geniex_service_start", "geniex_inputs_ready"),
    "sdk_initialization_ms": ("geniex_inputs_ready", "geniex_sdk_ready"),
    "session_open_ms": ("geniex_session_open_start", "geniex_session_open_end"),
    "prompt_to_first_token_ms": ("geniex_prompt_ready", "geniex_first_token"),
    "stream_to_first_token_ms": ("geniex_stream_start", "geniex_first_token"),
    "request_to_first_token_ms": ("geniex_request_created", "geniex_first_token"),
    "service_to_first_token_ms": ("geniex_service_accepted", "geniex_first_token"),
    "first_token_to_generation_done_ms": ("geniex_first_token", "geniex_generation_done"),
}
METRICS = (*SPANS, "session_reset_ms", "prompt_format_ms")


def summarize_geniex(records, stats):
    grouped = defaultdict(list)
    accepted_times = defaultdict(set)
    linked = defaultdict(set)
    for row in records:
        if row["type"] == "geniex":
            grouped[row["request_id"]].append(row)
        elif row["type"] == "timing":
            if row["stage"] == "question_accepted":
                accepted_times[row["trace_id"]].add(row["realtime_ms"])
            elif row["stage"] == "geniex_request" and "request_id" in row:
                linked[row["request_id"]].add(row["trace_id"])
    accepted = {ident: next(iter(values)) if len(values) == 1 else None
                for ident, values in accepted_times.items()}
    requests = []
    preparations = []
    for request_id, events in sorted(grouped.items()):
        timestamps = defaultdict(set)
        for event in events:
            timestamps[event["stage"]].add(event["realtime_ms"])
        # Exact duplicate log rows are harmless. Conflicting rows for a stage do
        # not yield a made-up zero or a deceptively short latency.
        def stamp(stage):
            values = timestamps.get(stage, set())
            return next(iter(values)) if len(values) == 1 else None
        def between(a, b):
            return b - a if a is not None and b is not None and b >= a else None
        def span(start, end):
            return between(stamp(start), stamp(end))
        if "geniex_prepare_submitted" in timestamps or "geniex_session_prepare_start" in timestamps:
            ready = stamp("geniex_text_session_prepared")
            if ready is None:
                ready = stamp("geniex_session_prepared")
            preparations.append({
                "owner_id": request_id,
                "preparation_ms": between(stamp("geniex_session_prepare_start"), ready),
                "submitted_to_prepared_ms": between(stamp("geniex_prepare_submitted"), ready),
                "prepared": ready is not None,
            })
        if not ({"geniex_request_created", "geniex_service_accepted", "geniex_service_start",
                 "geniex_stream_start", "geniex_first_token"} & timestamps.keys()):
            continue
        if stamp("geniex_session_open_end") is not None:
            mode = "reopened_after_reset_failure" if stamp("geniex_session_reset_failed") is not None else "opened"
            session_ready = stamp("geniex_session_open_end")
        elif stamp("geniex_session_reused") is not None:
            mode, session_ready = "resident_reset", stamp("geniex_session_reused")
        elif stamp("geniex_session_prepared_used") is not None:
            mode, session_ready = "prepared", stamp("geniex_session_prepared_used")
        else:
            mode, session_ready = "unknown", None
        reset_end = stamp("geniex_session_reused")
        if reset_end is None:
            reset_end = stamp("geniex_session_reset_failed")
        traces = sorted(ident for ident in linked[request_id] if ident in accepted)
        first_token = stamp("geniex_first_token")
        requests.append({
            "request_id": request_id, "trace_ids": traces, "session_mode": mode,
            "ambiguous_acceptance_trace_ids": [ident for ident in traces if accepted[ident] is None],
            "first_token_observed": first_token is not None,
            "generation_done_observed": stamp("geniex_generation_done") is not None,
            "ambiguous_stages": sorted(stage for stage, values in timestamps.items() if len(values) > 1),
            **{name: span(start, end) for name, (start, end) in SPANS.items()},
            "session_reset_ms": between(stamp("geniex_session_reset_start"), reset_end),
            "prompt_format_ms": between(session_ready, stamp("geniex_prompt_ready")),
            # A prepared reply may already have its first token before acceptance.
            # Keep that sign; this is not a duration to feed into nonnegative stats.
            "first_token_relative_to_acceptance": [
                {"trace_id": ident, "offset_ms": first_token - accepted[ident]}
                for ident in traces if first_token is not None and accepted[ident] is not None],
        })
    linked_requests = [row for row in requests if row["trace_ids"]]
    return {
        "requests": requests, "preparations": preparations,
        "request_count": len(requests), "linked_request_count": len(linked_requests),
        "unlinked_request_count": len(requests) - len(linked_requests),
        "session_mode_counts": dict(Counter(row["session_mode"] for row in requests)),
        "all_request_metrics": {name: stats(row[name] for row in requests) for name in METRICS},
        "linked_request_metrics": {name: stats(row[name] for row in linked_requests) for name in METRICS},
        "limits": [
            "Stream-to-first-token includes SDK tokenization, prefill, first decode and callback work; prefill alone is not measured.",
            "Service wait includes scheduling, previous cancelled work, model preparation and the native lock.",
            "Resident-reset means the model was retained and its context reset; it is not proof of prompt/KV-cache reuse.",
            "Unlinked requests may be discarded preparations or missing trace links; they are not labeled as accepted conversation turns.",
            "Negative first-token offsets mean the token was ready before question acceptance; they are not negative processing durations.",
            "Missing or conflicting stages stay null. A completed model request does not prove audible playback.",
        ],
    }
