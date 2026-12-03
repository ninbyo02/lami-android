#!/usr/bin/env python3
"""Replay weather routing, including optional device predictions. No forecast requests are sent."""

import argparse
from collections import Counter
import json
import math
from pathlib import Path
import subprocess
import sys
import tempfile
import time


HERE = Path(__file__).resolve().parent
WEATHER_TOOL = "get_weather_forecast"
DEFAULT_EVALUATION_NOW = "2026-11-17T11:00:00Z"


def score(rows, key, label):
    true_positive = sum(
        row["expected_tool"] == WEATHER_TOOL and row[key] == label for row in rows
    )
    false_positive = sum(row["expected_tool"] is None and row[key] == label for row in rows)
    positive = sum(row["expected_tool"] == WEATHER_TOOL for row in rows)
    return {
        "correct_calls": true_positive,
        "missed_calls": positive - true_positive,
        "false_calls": false_positive,
        "correct_skips": len(rows) - positive - false_positive,
    }


def score_arguments(rows, key):
    correct = 0
    wrong = 0
    missing = 0
    unsupported = 0
    for row in rows:
        request = row[key]
        if row["expected_tool"] == WEATHER_TOOL:
            expected = {"day_offset": row["day_offset"], "place": row["place"]}
            if "target_date" in row:
                expected["target_date"] = row["target_date"]
            if request is not None and all(request.get(key) == value for key, value in expected.items()):
                correct += 1
            elif request is None:
                missing += 1
            else:
                wrong += 1
        elif row.get("day_offset") == -1 and request is not None and request["day_offset"] == -1:
            unsupported += 1
    return {
        "correct": correct,
        "wrong": wrong,
        "missing": missing,
        "unsupported_date_preserved": unsupported,
    }


def read_candidate_predictions(path, cases):
    predictions = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        item = json.loads(line)
        case_id = item["id"]
        selected = item["selected"]
        if case_id in predictions or (selected is not None and type(selected) is not bool):
            raise ValueError(f"Expected one boolean or null decision for {case_id}")
        for key in ("score", "threshold", "duration_ms"):
            if key in item and (
                type(item[key]) not in (int, float) or not math.isfinite(item[key]) or
                (key == "duration_ms" and item[key] < 0)
            ):
                raise ValueError(f"Invalid {key} for {case_id}")
        predictions[case_id] = item
    expected = {case["id"] for case in cases}
    if expected != predictions.keys():
        raise ValueError(f"Prediction IDs differ: missing {sorted(expected - predictions.keys())}, "
                         f"extra {sorted(predictions.keys() - expected)}")
    return predictions


def app_weather_requests(classpath, cases, directory, resolver="localWeatherRequest", *, use_context=True):
    source = directory / "WeatherRouteQuery.java"
    source.write_text(
        """import io.github.ninbyo02.lami.ui.screens.home.LocalWeatherRequestKt;
class WeatherRouteQuery {
    public static void main(String[] args) {
        for (int i = 0; i < args.length; i += 3) {
            var request = LocalWeatherRequestKt.localWeatherRequest(args[i],
                args[i + 1].isEmpty() ? null : args[i + 1],
                args[i + 2].isEmpty() ? null : args[i + 2]);
            System.out.println(request == null ? "-" : request.getDayOffset() + "\\t" +
                (request.getPlace() == null ? "" : request.getPlace()));
        }
    }
}
""".replace("localWeatherRequest(args", f"{resolver}(args"),
        encoding="utf-8",
    )
    context_keys = ("previous_user", "previous_assistant")
    texts = [
        case.get(key, "") if use_context or key == "text" else ""
        for case in cases for key in ("text", *context_keys)
    ]
    return run_app_weather_query(classpath, source, texts)


def app_weather_followups(classpath, cases, directory):
    if not any("turn_memory" in case for case in cases):
        return [None] * len(cases)
    source = directory / "WeatherFollowupQuery.java"
    source.write_text(
        """import io.github.ninbyo02.lami.ui.screens.home.LocalWeatherRequestKt;
import io.github.ninbyo02.lami.ui.screens.home.LocalWeatherTurnMemory;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

class WeatherFollowupQuery {
    public static void main(String[] args) {
        for (int i = 0; i < args.length; i += 6) {
            if (args[i + 2].isEmpty()) {
                System.out.println("-");
                continue;
            }
            var memory = new LocalWeatherTurnMemory(args[i + 1].isEmpty() ? null : args[i + 1],
                LocalDate.parse(args[i + 2]), ZoneId.of(args[i + 3]), Boolean.parseBoolean(args[i + 4]));
            var request = LocalWeatherRequestKt.localWeatherFollowupRequest(args[i], memory, Instant.parse(args[i + 5]));
            System.out.println(request == null ? "-" : request.getDayOffset() + "\\t" +
                (request.getPlace() == null ? "" : request.getPlace()) + "\\t" +
                (request.getTargetDate() == null ? "" : request.getTargetDate()));
        }
    }
}
""",
        encoding="utf-8",
    )
    inputs = []
    for case in cases:
        memory = case.get("turn_memory", {})
        inputs.extend((
            case["text"], memory.get("place") or "", memory.get("date", ""),
            memory.get("time_zone", ""), str(memory.get("awaiting_place", False)).lower(),
            case.get("now", DEFAULT_EVALUATION_NOW),
        ))
    return run_app_weather_query(classpath, source, inputs)


def app_named_weather_trial(classpath, rows, validated_requests, trusted_requests, directory):
    source = directory / "NamedWeatherTrialQuery.java"
    source.write_text(
        """import io.github.ninbyo02.lami.ui.screens.home.LayaWeatherTurnKt;
import io.github.ninbyo02.lami.ui.screens.home.LocalWeatherRequest;
import java.time.LocalDate;

class NamedWeatherTrialQuery {
    private static LocalWeatherRequest readRequest(String[] args, int index) {
        if (args[index].isEmpty()) return null;
        return new LocalWeatherRequest(args[index + 1].isEmpty() ? null : args[index + 1],
            Integer.parseInt(args[index]), args[index + 2].isEmpty() ? null : LocalDate.parse(args[index + 2]));
    }

    public static void main(String[] args) {
        for (int i = 0; i < args.length; i += 7) {
            var legacy = readRequest(args, i);
            var typed = readRequest(args, i + 3);
            var verdict = args[i + 6].isEmpty() ? null : Boolean.valueOf(args[i + 6]);
            var eligible = LayaWeatherTurnKt.eligibleLayaWeatherRequest(typed);
            var request = typed == null ? null :
                eligible ? LayaWeatherTurnKt.confirmedLayaWeatherRequest(legacy, typed, verdict) : legacy;
            System.out.println((eligible ? "true" : "false") + "\\t" + (request == null ? "-" :
                request.getDayOffset() + "\\t" + (request.getPlace() == null ? "" : request.getPlace()) + "\\t" +
                (request.getTargetDate() == null ? "" : request.getTargetDate())));
        }
    }
}
""",
        encoding="utf-8",
    )
    inputs = []
    for row, typed in zip(rows, validated_requests, strict=True):
        for request in (row["app_arguments"], typed):
            if request is None:
                inputs.extend(("", "", ""))
            else:
                inputs.extend((str(request["day_offset"]), request["place"] or "", request.get("target_date", "")))
        verdict = row["candidate"]["selected"]
        inputs.append("" if verdict is None else str(verdict).lower())

    output = subprocess.check_output(["java", "-cp", classpath, str(source), *inputs], text=True)
    for row, trusted_request, line in zip(rows, trusted_requests, output.splitlines(), strict=True):
        eligibility, request = line.split("\t", 1)
        row["named_trial_used_laya"] = trusted_request is None and eligibility == "true"
        row["named_trial_arguments"] = trusted_request or app_weather_request_from_output(request)
        row["named_trial_external_call"] = network_route(row["named_trial_arguments"])
        row["named_trial_new_external_call"] = (
            row["named_trial_external_call"] if row["app_external_call"] is None else None
        )


def run_app_weather_query(classpath, source, inputs):
    output = subprocess.check_output(["java", "-cp", classpath, str(source), *inputs], text=True)
    return [app_weather_request_from_output(line) for line in output.splitlines()]


def app_weather_request_from_output(line):
    if line == "-":
        return None
    day_offset, place, *dates = line.split("\t")
    request = {"day_offset": int(day_offset), "place": place or None}
    if dates and dates[0]:
        request["target_date"] = dates[0]
    return request


def network_route(request):
    return WEATHER_TOOL if request is not None and request["day_offset"] in range(3) else None


def score_by_group(rows, key, label):
    return {
        group: score([row for row in rows if row.get("group", "ungrouped") == group], key, label)
        for group in sorted({row.get("group", "ungrouped") for row in rows})
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--training-dir", type=Path, default=HERE.parents[1] / "laya-lami-train")
    parser.add_argument("--cases", type=Path, default=HERE / "laya_weather_cases.jsonl")
    parser.add_argument("--threads", type=int, default=4)
    parser.add_argument(
        "--app-classpath",
        help="Also run the built app's Kotlin parser. Pass Standard Debug Kotlin classes and kotlin-stdlib.jar.",
    )
    parser.add_argument(
        "--predictions", type=Path,
        help="JSONL decisions with id, selected (boolean or null), optional score, threshold and duration_ms.",
    )
    parser.add_argument(
        "--named-trial", action="store_true",
        help="Also replay the app's limited trial selector for named places. Requires predictions and app classes.",
    )
    parser.add_argument("--output", type=Path, required=True, help="Write per-case and summary JSON")
    args = parser.parse_args()

    sys.path.insert(0, str(args.training_dir.resolve() / "evaluation-20261006"))
    import numpy as np
    import onnxruntime as ort
    from benchmark_sm8750 import ENTROPY_ONNX, INPUTS, checked_logits, latency_summary, sha256, write_json
    from route_sm8750 import encode_requests

    cases = [json.loads(line) for line in args.cases.read_text(encoding="utf-8").splitlines()]
    if not cases or args.threads < 1:
        parser.error("Provide at least one case and a positive thread count")
    if len({case["id"] for case in cases}) != len(cases):
        parser.error("Case IDs must be unique")
    if args.named_trial and (not args.app_classpath or not args.predictions):
        parser.error("--named-trial requires --app-classpath and --predictions")
    predictions = read_candidate_predictions(args.predictions, cases) if args.predictions else None
    options = ort.SessionOptions()
    options.intra_op_num_threads = args.threads
    options.inter_op_num_threads = 1
    started = time.perf_counter()
    session = ort.InferenceSession(str(ENTROPY_ONNX), sess_options=options, providers=["CPUExecutionProvider"])
    init_ms = (time.perf_counter() - started) * 1000
    input_names = {item.name for item in session.get_inputs()}
    rows = []
    inference_ms = []
    with tempfile.TemporaryDirectory(prefix="laya-weather-evaluation-") as directory:
        path = Path(directory)
        # Match the deployed Android API, which supplies only the latest user text.
        labels, _, _ = encode_requests([case["text"] for case in cases], path)
        for index, case in enumerate(cases):
            inputs = {
                name: np.fromfile(path / f"{index:04d}_{name}.raw", dtype=raw_type).reshape(shape).astype(model_type)
                for name, (raw_type, model_type, shape) in INPUTS.items()
            }
            if "qtype" in input_names:
                inputs["qtype"] = np.zeros(1, dtype=np.int64)
            started = time.perf_counter()
            output, = session.run(["logits"], inputs)
            duration_ms = (time.perf_counter() - started) * 1000
            logits = checked_logits(output, (1, 5), case["id"])
            inference_ms.append(duration_ms)
            rows.append({**case, "route": labels[int(logits.argmax())], "host_graph_ms": duration_ms})
        if args.app_classpath:
            legacy_requests = app_weather_requests(args.app_classpath, cases, path)
            continuations = app_weather_followups(args.app_classpath, cases, path)
            for row, legacy_request, continuation in zip(rows, legacy_requests, continuations, strict=True):
                request = continuation or legacy_request
                row["app_route"] = WEATHER_TOOL if request else None
                row["app_arguments"] = request
                row["app_external_call"] = network_route(request)
        if predictions is not None:
            for row in rows:
                candidate = predictions[row["id"]]
                row["candidate"] = candidate
                row["candidate_route"] = WEATHER_TOOL if candidate["selected"] is True else None
            if args.app_classpath:
                resolved = app_weather_requests(
                    args.app_classpath, cases, path, "localWeatherRequestAfterLaya", use_context=False,
                )
                pending = app_weather_requests(args.app_classpath, cases, path, "pendingLocalWeatherLocationRequest")
                trusted_requests = [
                    continuation if "turn_memory" in row else clarification
                    for row, clarification, continuation in zip(rows, pending, continuations, strict=True)
                ]
                for row, request, continuation, trusted_request in zip(
                    rows, resolved, continuations, trusted_requests, strict=True,
                ):
                    decision = row["candidate"]["selected"]
                    row["candidate_preflight_passed"] = trusted_request is None and request is not None
                    row["candidate_used_clarification"] = continuation is None and trusted_request is not None
                    row["candidate_used_trusted_followup"] = continuation is not None
                    candidate_request = trusted_request
                    if candidate_request is None and request is not None:
                        if decision is True:
                            candidate_request = request
                        elif decision is None:
                            candidate_request = row["app_arguments"]
                    row["candidate_used_legacy_fallback"] = (
                        row["candidate_preflight_passed"] and decision is None and candidate_request is not None
                    )
                    row["candidate_arguments"] = candidate_request
                    row["candidate_external_call"] = network_route(row["candidate_arguments"])
                if args.named_trial:
                    app_named_weather_trial(args.app_classpath, rows, resolved, trusted_requests, path)

    comparisons = {label: score(rows, "route", label) for label in ("tool", "server_llm")}
    arguments = {}
    if args.app_classpath:
        comparisons["app_router"] = score(rows, "app_route", WEATHER_TOOL)
        comparisons["app_external_call"] = score(rows, "app_external_call", WEATHER_TOOL)
        arguments["app_router"] = score_arguments(rows, "app_arguments")
    by_group = {}
    if predictions is not None:
        comparisons["candidate_intent"] = score(rows, "candidate_route", WEATHER_TOOL)
        by_group["candidate_intent"] = score_by_group(rows, "candidate_route", WEATHER_TOOL)
        if args.app_classpath:
            comparisons["candidate_external_call"] = score(rows, "candidate_external_call", WEATHER_TOOL)
            arguments["candidate"] = score_arguments(rows, "candidate_arguments")
            by_group["candidate_external_call"] = score_by_group(rows, "candidate_external_call", WEATHER_TOOL)
    if args.named_trial:
        comparisons["named_trial_external_call"] = score(rows, "named_trial_external_call", WEATHER_TOOL)
        comparisons["named_trial_laya_eligible"] = score(
            [row for row in rows if row["named_trial_used_laya"]], "named_trial_external_call", WEATHER_TOOL,
        )
        comparisons["named_trial_new_external_call"] = score(
            [row for row in rows if row["app_external_call"] is None], "named_trial_new_external_call", WEATHER_TOOL,
        )
        arguments["named_trial"] = score_arguments(rows, "named_trial_arguments")
        by_group["named_trial_external_call"] = score_by_group(rows, "named_trial_external_call", WEATHER_TOOL)
    candidate_times = [row["candidate"]["duration_ms"] for row in rows
                       if "candidate" in row and "duration_ms" in row["candidate"]]
    result = {
        "provider": "CPUExecutionProvider",
        "onnxruntime_version": ort.__version__,
        "model_sha256": sha256(ENTROPY_ONNX),
        "cases_sha256": sha256(args.cases),
        "candidate_predictions_sha256": sha256(args.predictions) if args.predictions else None,
        "host_init_ms": init_ms,
        "first_graph_ms": inference_ms[0],
        "host_graph_latency_excluding_first": latency_summary(inference_ms[1:]) if len(rows) > 1 else None,
        "label_counts": dict(Counter(row["route"] for row in rows)),
        "selection_by_label": comparisons,
        "argument_comparison": arguments,
        "candidate_selection_by_group": by_group,
        "candidate_abstentions": sum(item["selected"] is None for item in predictions.values()) if predictions else None,
        "candidate_reported_latency": latency_summary(candidate_times) if candidate_times else None,
        "rows": rows,
    }
    write_json(args.output, result)
    print(json.dumps(result["selection_by_label"], indent=2), flush=True)


if __name__ == "__main__":
    main()
