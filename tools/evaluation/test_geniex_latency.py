import io
import json
import queue
import unittest

import collect_live_measurement as collector
from live_measurement import parse_numeric_line, summarize, validate_record


def timing(stage, at, trace=1, **values):
    return dict(type="timing", trace_id=trace, stage=stage, elapsed_ms=at, realtime_ms=at, **values)


def geniex(stage, at, request=42):
    return dict(type="geniex", stage="geniex_" + stage, request_id=request, realtime_ms=at)


class GenieXLatencyTest(unittest.TestCase):
    def test_raw_sdk_clock_is_normalized_without_changing_existing_trace_clock(self):
        self.assertEqual(geniex("first_token", 1800), parse_numeric_line(
            "geniex_first_token request_id=42 elapsed_ms=1800"))
        live = parse_numeric_line("trace_id=1 stage=answer_first_token elapsed_ms=20 realtime_ms=1800")
        self.assertEqual(20, live["elapsed_ms"])
        self.assertEqual(1800, live["realtime_ms"])

    def test_sdk_rows_reject_unknown_text_fields_duplicates_and_non_numeric_values(self):
        line = "geniex_first_token request_id=42 elapsed_ms=1800"
        for bad in [line + " text=private", line + " model_path=/private/model", line + " request_id=43",
                    line + " stage=geniex_stream_start", line + " type=geniex", line + " realtime_ms=1800",
                    line.replace("first_token", "private"), line.replace("1800", "-1"),
                    line.replace("42", "true"), "prefix " + line]:
            with self.subTest(line=bad):
                self.assertIsNone(parse_numeric_line(bad))
        with self.assertRaises(ValueError):
            validate_record(geniex("first_token", 1800) | {"prompt": "private"})

    def test_cold_request_breakdown_separates_open_and_sdk_generation(self):
        stages = [("request_created", 100), ("client_bound", 110), ("service_accepted", 112),
                  ("service_start", 300), ("inputs_ready", 305), ("sdk_ready", 315),
                  ("session_open_start", 315), ("session_open_end", 1000),
                  ("prompt_ready", 1020), ("stream_start", 1022), ("first_token", 1800),
                  ("generation_done", 2100)]
        rows = [geniex(stage, at) for stage, at in stages]
        rows += [timing("question_accepted", 90), timing("geniex_request", 100, request_id=42)]
        result = summarize(list(reversed(rows)))["geniex"]
        request = result["requests"][0]
        self.assertEqual([1], request["trace_ids"])
        self.assertEqual("opened", request["session_mode"])
        self.assertEqual(10, request["client_bind_ms"])
        self.assertEqual(2, request["client_submit_ms"])
        self.assertEqual(188, request["service_wait_ms"])
        self.assertEqual(5, request["input_preparation_ms"])
        self.assertEqual(10, request["sdk_initialization_ms"])
        self.assertEqual(685, request["session_open_ms"])
        self.assertEqual(20, request["prompt_format_ms"])
        self.assertEqual(778, request["stream_to_first_token_ms"])
        self.assertEqual(1700, request["request_to_first_token_ms"])
        self.assertEqual(300, request["first_token_to_generation_done_ms"])
        self.assertIsNone(request["session_reset_ms"])
        self.assertNotIn("prefill_ms", request)
        self.assertEqual(1700, result["linked_request_metrics"]["request_to_first_token_ms"]["p50"])

    def test_resident_reset_does_not_claim_prefix_cache_reuse(self):
        rows = [geniex("session_reset_start", 100), geniex("session_reused", 104),
                geniex("prompt_ready", 110), geniex("stream_start", 111), geniex("first_token", 300)]
        request = summarize(rows)["geniex"]["requests"][0]
        self.assertEqual("resident_reset", request["session_mode"])
        self.assertEqual(4, request["session_reset_ms"])
        self.assertEqual(6, request["prompt_format_ms"])
        self.assertIsNone(request["session_open_ms"])
        self.assertIsNone(request["request_to_first_token_ms"])
        self.assertNotIn("cache_hit", request)

    def test_failed_reset_and_reopen_are_not_reported_as_resident_reuse(self):
        rows = [geniex("service_start", 10), geniex("session_reset_start", 20),
                geniex("session_reset_failed", 40), geniex("session_open_start", 50),
                geniex("session_open_end", 150), geniex("prompt_ready", 155)]
        request = summarize(rows)["geniex"]["requests"][0]
        self.assertEqual("reopened_after_reset_failure", request["session_mode"])
        self.assertEqual(20, request["session_reset_ms"])
        self.assertEqual(100, request["session_open_ms"])
        self.assertFalse(request["first_token_observed"])

    def test_prepared_first_token_before_acceptance_preserves_signed_offset(self):
        rows = [geniex("request_created", 50), geniex("service_start", 60),
                geniex("session_prepared_used", 70), geniex("stream_start", 80),
                geniex("first_token", 90), timing("question_accepted", 150),
                timing("reply_preparation_reused", 151, head_start_ms=101),
                timing("geniex_request", 151, request_id=42), timing("answer_first_token", 152),
                timing("tts_queued", 170)]
        report = summarize(rows)
        request = report["geniex"]["requests"][0]
        self.assertEqual("prepared", request["session_mode"])
        self.assertEqual([{"trace_id": 1, "offset_ms": -60}], request["first_token_relative_to_acceptance"])
        self.assertEqual(40, request["request_to_first_token_ms"])
        self.assertEqual(2, report["turns"][0]["accepted_to_first_text_ms"])
        self.assertEqual(18, report["turns"][0]["first_text_to_tts_queued_ms"])
        self.assertEqual(101, report["turns"][0]["reply_preparation_head_start_ms"])

    def test_request_ids_not_time_proximity_link_retries_and_other_turns(self):
        rows = [timing("question_accepted", 100, trace=1), timing("question_accepted", 100, trace=2),
                timing("geniex_request", 101, trace=1, request_id=42),
                timing("geniex_request", 102, trace=1, request_id=43),
                timing("geniex_request", 101, trace=2, request_id=44),
                geniex("request_created", 101, request=42),
                geniex("request_created", 102, request=43), geniex("first_token", 150, request=43),
                geniex("request_created", 101, request=44), geniex("first_token", 200, request=44),
                geniex("request_created", 101, request=45), geniex("first_token", 999, request=45)]
        report = summarize(rows)["geniex"]
        by_id = {row["request_id"]: row for row in report["requests"]}
        self.assertEqual([1], by_id[42]["trace_ids"])
        self.assertEqual([1], by_id[43]["trace_ids"])
        self.assertEqual([2], by_id[44]["trace_ids"])
        self.assertEqual([], by_id[45]["trace_ids"])
        self.assertIsNone(by_id[42]["request_to_first_token_ms"])
        self.assertEqual(2, report["linked_request_metrics"]["request_to_first_token_ms"]["n"])
        self.assertEqual(3, report["all_request_metrics"]["request_to_first_token_ms"]["n"])
        self.assertEqual(1, report["unlinked_request_count"])

    def test_missing_acceptance_does_not_turn_a_partial_trace_into_a_linked_sample(self):
        rows = [timing("geniex_request", 100, request_id=42), geniex("request_created", 90),
                geniex("first_token", 200)]
        report = summarize(rows)
        self.assertEqual([], report["turns"])
        self.assertEqual(0, report["geniex"]["linked_request_count"])
        self.assertEqual(1, report["geniex"]["all_request_metrics"]["request_to_first_token_ms"]["n"])

    def test_missing_reversed_and_conflicting_stages_stay_unknown(self):
        rows = [geniex("request_created", 200), geniex("first_token", 190),
                geniex("stream_start", 100), geniex("stream_start", 100), geniex("stream_start", 110)]
        report = summarize(rows)["geniex"]
        request = report["requests"][0]
        self.assertIsNone(request["request_to_first_token_ms"])
        self.assertIsNone(request["stream_to_first_token_ms"])
        self.assertEqual(["geniex_stream_start"], request["ambiguous_stages"])
        self.assertEqual(0, report["all_request_metrics"]["stream_to_first_token_ms"]["n"])
        self.assertIsNone(report["all_request_metrics"]["stream_to_first_token_ms"]["p50"])
        # A repeated identical log line alone does not invalidate a measurement.
        rows.pop()
        self.assertEqual(90, summarize(rows)["geniex"]["requests"][0]["stream_to_first_token_ms"])

    def test_prewarm_owner_is_not_counted_as_an_inference_request(self):
        rows = [geniex("prepare_submitted", 1, request=500),
                geniex("session_prepare_start", 10, request=500),
                geniex("text_session_prepared", 110, request=500),
                geniex("service_start", 150), geniex("session_prepared_used", 160),
                geniex("first_token", 200)]
        report = summarize(rows)["geniex"]
        self.assertEqual(1, report["request_count"])
        self.assertEqual([dict(owner_id=500, preparation_ms=100, submitted_to_prepared_ms=109, prepared=True)],
                         report["preparations"])

    def test_conflicting_acceptance_time_suppresses_offset_without_losing_id_link(self):
        rows = [geniex("first_token", 150), timing("geniex_request", 110, request_id=42),
                timing("question_accepted", 100), timing("question_accepted", 100)]
        request = summarize(rows)["geniex"]["requests"][0]
        self.assertEqual([{"trace_id": 1, "offset_ms": 50}], request["first_token_relative_to_acceptance"])
        rows.append(timing("question_accepted", 200))
        request = summarize(rows)["geniex"]["requests"][0]
        self.assertEqual([1], request["trace_ids"])
        self.assertEqual([1], request["ambiguous_acceptance_trace_ids"])
        self.assertEqual([], request["first_token_relative_to_acceptance"])

    def test_preparation_head_start_is_allowed_only_on_its_stage(self):
        line = "trace_id=1 stage=reply_preparation_reused elapsed_ms=0 realtime_ms=100 head_start_ms=80"
        self.assertEqual(80, parse_numeric_line(line)["head_start_ms"])
        self.assertIsNone(parse_numeric_line(line.replace("reply_preparation_reused", "answer_first_token")))
        self.assertIsNone(parse_numeric_line(line.replace("head_start_ms=80", "head_start_ms=private")))

    def test_pump_keeps_numeric_sdk_events_and_discards_complete_private_lines(self):
        sink = queue.Queue()
        counters = dict(ignored_lines=0, dropped_records=0, invalid_probe_rows=0)
        raw = ("geniex_request_created request_id=42 elapsed_ms=100\n"
               "geniex_first_token request_id=42 elapsed_ms=200 text=private\n"
               "private conversation\n"
               "geniex_first_token request_id=42 elapsed_ms=200\n")
        collector.pump(io.StringIO(raw), sink, "log", counters, {})
        rows = [sink.get_nowait() for _ in range(sink.qsize())]
        self.assertEqual(2, len(rows))
        self.assertNotIn("private", json.dumps(rows))
        self.assertEqual(100, summarize(rows)["geniex"]["requests"][0]["request_to_first_token_ms"])


if __name__ == "__main__":
    unittest.main()
