import io
import json
import pathlib
import queue
import shlex
import subprocess
import tempfile
import unittest
from types import SimpleNamespace
from unittest import mock

import collect_live_measurement as collector
from live_measurement import parse_battery, parse_numeric_line, parse_pss, stats, summarize, validate_record


def event(stage, at, ident=1, **values):
    return dict(type="timing", trace_id=ident, stage=stage, elapsed_ms=at, realtime_ms=at, **values)


def router(**overrides):
    return dict(type="router", request_id=40, kind=3, queue_ms=5, service_ms=35, current=True,
                cache="hit", tokenizer_open_ms=-1, htp_open_ms=-1, encode_ms=2,
                graph_start_ms=150, graph_ms=20, **overrides)


class NumericSchemaTest(unittest.TestCase):
    def test_known_events_are_sanitized_and_unknown_text_is_rejected(self):
        line = "trace_id=7 stage=question_accepted elapsed_ms=20 realtime_ms=120 speech_boundary_ms=100"
        self.assertEqual(100, parse_numeric_line(line)["speech_boundary_ms"])
        for bad in [line + " transcript=秘密", line + " user=someone", line + " token", line + " trace_id=8",
                    line + " type=timing", line.replace("question_accepted", "arbitrary_text"),
                    line.replace("speech_boundary_ms=100", "speech_boundary_ms=200"), "x" * 5000]:
            with self.subTest(bad=bad[:100]):
                self.assertIsNone(parse_numeric_line(bad))

    def test_unknown_structured_fields_and_bad_numbers_fail(self):
        for values in [dict(text="private"), dict(trace_id=True), dict(realtime_ms=-1),
                       dict(realtime_ms=2**64), dict(elapsed_ms=float("nan")), dict(status="private text")]:
            with self.subTest(values=values), self.assertRaises(ValueError):
                validate_record(event("audio_presented", 100) | values)

    def test_microphone_fields_must_belong_to_their_stage_and_precede_it(self):
        accepted = "trace_id=7 stage=question_accepted elapsed_ms=20 realtime_ms=120 speech_boundary_ms=100"
        self.assertEqual(60, parse_numeric_line(accepted + " mic_pause_ms=60")["mic_pause_ms"])
        for suffix in ["mic_pause_ms=101", "mic_interrupt_start_ms=60", "mic_pause_ms=private"]:
            self.assertIsNone(parse_numeric_line(accepted + " " + suffix))
        self.assertIsNone(parse_numeric_line("trace_id=7 stage=cancelled elapsed_ms=20 realtime_ms=120 mic_interrupt_start_ms=121"))

    def test_attachment_preparation_stages_locate_failures_without_exporting_media(self):
        for stage in ["media_request_started", "captured_media_saved", "chat_rows_ready", "geniex_call"]:
            line = f"trace_id=1 stage={stage} elapsed_ms=20 realtime_ms=120"
            self.assertEqual(stage, parse_numeric_line(line)["stage"])
            self.assertIsNone(parse_numeric_line(line + " image_path=/private/image.jpg"))

    def test_legacy_missing_boundary_and_compute_owner_remain_unknown(self):
        row = parse_numeric_line("trace_id=1 stage=question_accepted elapsed_ms=0 realtime_ms=100")
        compute = parse_numeric_line("requested_backend=npu mutex_wait_ms=5 call_start_ms=110 call_ms=20")
        self.assertIsNotNone(row)
        self.assertNotIn("trace_id", compute)
        report = summarize([row, event("audio_presented", 200), compute])
        self.assertIsNone(report["turns"][0]["speech_end_to_output_ms"])
        self.assertIsNone(report["turns"][0]["npu_requests"])
        self.assertEqual(1, report["requested_backends"]["npu"])

    def test_compute_and_router_fields_are_typed(self):
        compute = parse_numeric_line("trace_id=4 requested_backend=cpu mutex_wait_ms=7 call_start_ms=100 call_ms=20")
        self.assertEqual("cpu", compute["requested_backend"])
        line = " ".join(f"{k}={str(v).lower() if isinstance(v, bool) else v}" for k, v in router().items() if k != "type")
        self.assertEqual(router(), parse_numeric_line(line))

    def test_probe_and_sensor_unknowns_are_not_zero(self):
        sample = validate_record(dict(type="sample", realtime_ms=1, sampling_ms=2, thermal_status=None,
                                      app_pss_kib=None, battery_temperature_c=None))
        report = summarize([sample])
        self.assertIsNone(report["app_pss_kib"]["p50"])
        self.assertIsNone(report["thermal_status_max"])
        self.assertIsNone(report["battery_temperature_c"]["max"])


class MeasurementSummaryTest(unittest.TestCase):
    def test_detected_microphone_pause_and_stop_include_work_before_the_existing_anchors(self):
        rows = [event("question_accepted", 100, speech_boundary_ms=80, mic_pause_ms=20),
                event("audio_track_play", 110), event("audio_presented", 150),
                event("cancelled", 230, mic_interrupt_start_ms=180),
                event("audio_track_released", 250, status="interrupted")]
        report = summarize(rows)
        turn = report["turns"][0]
        self.assertEqual(60, turn["mic_pause_to_boundary_ms"])
        self.assertEqual(130, turn["mic_pause_to_output_ms"])
        self.assertEqual(50, turn["mic_interrupt_to_stop_request_ms"])
        self.assertEqual(70, turn["mic_interrupt_to_track_release_ms"])
        self.assertEqual(20, turn["stop_request_to_track_release_ms"])
        rows[-2]["mic_interrupt_start_ms"] = 105
        self.assertIsNone(summarize(rows)["turns"][0]["mic_interrupt_to_track_release_ms"])

    def test_closing_a_finished_conversation_does_not_reclassify_its_last_turn(self):
        report=summarize([event("question_accepted",100,speech_boundary_ms=80),event("audio_presented",150),
                          event("tts_finished",200,status="local_complete"),event("cancelled",250)])
        self.assertEqual("completed",report["turns"][0]["status"])
        self.assertEqual(70,report["turns"][0]["speech_end_to_output_ms"])
        self.assertIsNone(report["turns"][0]["stop_request_to_track_release_ms"])

    def test_end_to_end_queue_and_mutex_use_different_anchors(self):
        report = summarize([event("question_accepted", 100, speech_boundary_ms=80),
            event("tts_queued", 120), event("tts_prepare_start", 150),
            event("supertonic_mutex_wait_start", 160), event("supertonic_mutex_wait_end", 170),
            event("audio_presented", 200), event("tts_finished", 300, status="local_complete")])
        turn = report["turns"][0]
        self.assertEqual(120, turn["speech_end_to_output_ms"])
        self.assertEqual(100, turn["accepted_to_output_ms"])
        self.assertEqual(30, turn["voice_queue_ms"])
        self.assertEqual(10, turn["first_voice_mutex_wait_ms"])
        self.assertEqual("completed", turn["status"])

    def test_stop_uses_last_interrupted_release_not_early_interruption_callback(self):
        rows = [event("question_accepted", 100), event("audio_track_play", 110),
                event("audio_track_released", 120, status="drained"), event("cancelled", 200),
                event("audio_track_interrupted", 201), event("audio_track_released", 210, status="interrupted"),
                event("audio_track_released", 230, status="interrupted"),
                event("tts_finished", 300, status="local_complete")]
        report = summarize(list(reversed(rows)))
        self.assertEqual(30, report["turns"][0]["stop_request_to_track_release_ms"])
        self.assertEqual("interrupted", report["turns"][0]["status"])

    def test_no_native_release_or_no_started_output_is_not_zero_stop_latency(self):
        for release in [None, "not_started", "drained"]:
            rows = [event("question_accepted", 100), event("cancelled", 200)]
            if release:
                rows += [event("audio_track_released", 210, status=release)]
            self.assertIsNone(summarize(rows)["turns"][0]["stop_request_to_track_release_ms"])

    def test_late_output_from_cancelled_owner_cannot_improve_response_latency(self):
        report = summarize([event("question_accepted", 100, speech_boundary_ms=80), event("cancelled", 150),
                            event("audio_track_play", 160), event("audio_presented", 170),
                            event("audio_track_released", 180, status="interrupted")])
        self.assertIsNone(report["turns"][0]["speech_end_to_output_ms"])
        self.assertIsNone(report["turns"][0]["stop_request_to_track_release_ms"])

    def test_missing_header_and_unknown_boundary_do_not_invent_end_to_end_samples(self):
        report = summarize([event("audio_presented", 100), event("question_accepted", 100, ident=2, speech_boundary_ms=-1),
                            event("audio_presented", 150, ident=2)])
        self.assertEqual(1, len(report["turns"]))
        self.assertEqual(0, report["metrics"]["speech_end_to_output_ms"]["n"])
        self.assertEqual(1, report["coverage"]["unknown_boundary_turns"])

    def test_failure_and_silence_are_retained_as_distinct_outcomes(self):
        rows = []
        for ident, status in enumerate(["failed", "voice_unavailable", "no_speech", "local_complete"], 1):
            rows += [event("question_accepted", 100, ident), event("tts_finished", 120, ident, status=status)]
        report = summarize(rows)
        self.assertEqual({"failed": 2, "no_audio": 1, "completed": 1}, report["turn_status_counts"])
        self.assertEqual(0, report["metrics"]["speech_end_to_output_ms"]["n"])

    def test_other_turn_compute_requests_do_not_count_for_this_turn(self):
        compute = dict(type="compute", trace_id=2, requested_backend="npu", mutex_wait_ms=0, call_start_ms=100, call_ms=50)
        report = summarize([event("question_accepted", 100), compute])
        self.assertIsNone(report["turns"][0]["npu_requests"])

    def test_host_call_overlap_is_labeled_and_expired_router_is_excluded(self):
        compute = dict(type="compute", trace_id=1, requested_backend="npu", mutex_wait_ms=0, call_start_ms=160, call_ms=30)
        report = summarize([router(), compute, router() | {"request_id": 41, "current": False}])
        self.assertEqual([{"laya_request_id": 40, "tts_trace_id": 1, "host_call_overlap_ms": 10}],
                         report["laya_tts_host_call_overlaps"])
        self.assertEqual(1, report["laya"]["expired_or_cancelled"])

    def test_client_round_trip_requires_matching_service_request(self):
        client = dict(type="client", request_id=40, kind=3, outcome="reply", bind_ms=1, round_trip_ms=50)
        report = summarize([router(), client, client | {"request_id": 41, "round_trip_ms": 1000}])
        self.assertEqual(50, report["laya"]["round_trip_ms"]["p50"])

    def test_quantiles_and_empty_data_do_not_masquerade_as_zero(self):
        self.assertEqual(50, stats(range(1, 101))["p50"])
        self.assertEqual(95, stats(range(1, 101))["p95"])
        self.assertIsNone(stats([])["p95"])
        self.assertEqual(0, stats([0])["p50"])

    def test_probe_comparison_includes_the_serial_classifier_wait(self):
        row = dict(type="probe", schema=1, phase="serial", round=0, trace_id=1, started_ms=100,
            voice_started_ms=240, first_pcm_ms=50, total_ms=400, session_preparation_ms=1,
            warmup_excluded=True, laya_start_ms=100, laya_end_ms=230,
            laya_decision="DEVICE_ACTION", npu_requests=1, cpu_requests=0, underruns=0,
            output_observed=True, muted=True, success=True)
        phase = summarize([row])["probe_by_phase"]["serial"]
        self.assertEqual(50, phase["first_pcm_ms"]["p50"])
        self.assertEqual(190, phase["first_pcm_from_trial_start_ms"]["p50"])
        self.assertEqual(130, phase["laya_round_trip_ms"]["p50"])
        phase = summarize([row | dict(success=False)])["probe_by_phase"]["serial"]
        self.assertEqual(0, phase["first_pcm_from_trial_start_ms"]["n"])


class DeviceCollectionTest(unittest.TestCase):
    def test_numeric_log_tags_are_restored_on_success_and_on_collection_failure(self):
        for fail in [False, True]:
            class FakeDevice:
                prefix=["unused"]
                props={"log.tag": "S"}
                writes=[]
                def metadata(self):return dict(uid=1)
                def sample(self):return dict(type="sample",realtime_ms=100,sampling_ms=1)
                def read(self,*args):
                    if args[:2]==("shell","getprop"):return self.props.get(args[2],"")
                    command=shlex.split(args[1])
                    assert command[0]=="setprop"
                    self.props[command[1]]=command[2]
                    self.writes.append(command[1])
                    return ""
            device=FakeDevice()
            with tempfile.TemporaryDirectory() as temp:
                args=SimpleNamespace(command="record",seconds=10,interval=2,adb="unused",serial="unused",numeric_logs=True,
                    output=pathlib.Path(temp)/"run",scenario="voice_warm",llm_route="local_npu",voice="supertonic_npu",audio_route="speaker",camera="off")
                with mock.patch.object(collector,"Device",return_value=device), mock.patch.object(collector,"capture_ready",side_effect=RuntimeError("fixture") if fail else None,return_value=0):
                    if fail:
                        with self.assertRaises(RuntimeError):collector.capture(args)
                    else:self.assertEqual(0,collector.capture(args))
                self.assertEqual("S",device.props["log.tag"])
                self.assertTrue(all(device.props["log.tag."+tag]=="" for tag in collector.NUMERIC_LOG_TAGS))
                self.assertEqual(set("log.tag."+tag for tag in collector.NUMERIC_LOG_TAGS),set(device.writes))
                self.assertTrue(all(json.loads((args.output/"logging-restoration.json").read_text()).values()))

    def test_probe_requires_all_phases_actual_npu_requests_and_junit_success(self):
        rows = [dict(type="probe", schema=1, phase=phase, round=0, trace_id=index, started_ms=100,
            voice_started_ms=140, first_pcm_ms=50, total_ms=200, session_preparation_ms=1,
            warmup_excluded=True, laya_start_ms=100, laya_end_ms=130,
            laya_decision=None if phase == "voice_only" else "DEVICE_ACTION", npu_requests=1,
            cpu_requests=0, underruns=0, output_observed=True, muted=True, success=True)
            for index,phase in enumerate(["voice_only", "serial", "concurrent"],1)]
        self.assertTrue(collector.complete_probe(rows, 1, True))
        self.assertFalse(collector.complete_probe(rows, 1, False))
        self.assertFalse(collector.complete_probe(rows[:2], 1, True))
        for bad in [dict(npu_requests=0), dict(muted=False), dict(first_pcm_ms=-1),
                    dict(laya_decision="ASK_USER"), dict(voice_started_ms=110), dict(success=False)]:
            with self.subTest(bad=bad):
                self.assertFalse(collector.complete_probe([rows[0], rows[1] | bad, rows[2]], 1, True))

    def test_probe_reader_rejects_an_unexpected_text_field(self):
        sink=queue.Queue()
        counters=dict(ignored_lines=0,dropped_records=0,invalid_probe_rows=0)
        raw='INSTRUMENTATION_STATUS: live_duplex_probe={"schema":1,"text":"private"}\nOK (1 test)\n'
        flags={}
        collector.pump(io.StringIO(raw),sink,"instrument",counters,flags)
        self.assertTrue(flags["instrument_ok"])
        self.assertEqual(1,counters["invalid_probe_rows"])
        self.assertTrue(sink.empty())

    def test_capture_failure_closes_reader_and_preserves_failure_in_numeric_report(self):
        class Process:
            stdout = io.StringIO("private text that must never be saved\n")
            stopped = False
            def poll(self): return 0 if self.stopped else None
            def terminate(self): self.stopped = True
            def wait(self, timeout): return 0
        process = Process()
        device = mock.Mock(prefix=["fake-adb"])
        device.metadata.return_value = dict(uid=1, device_model="fixture", soc="fixture", api="35", apk_sha256="a" * 64)
        device.sample.side_effect = [dict(type="sample", realtime_ms=100, sampling_ms=1), RuntimeError("fixture")]
        with tempfile.TemporaryDirectory() as temp:
            args = SimpleNamespace(command="record", seconds=10, interval=2, adb="unused", serial="unused",
                output=pathlib.Path(temp)/"run", scenario="interrupt", llm_route="local_npu",
                voice="supertonic_npu", audio_route="speaker", camera="off")
            with mock.patch.object(collector, "Device", return_value=device), mock.patch.object(collector.subprocess, "Popen", return_value=process) as popen:
                self.assertEqual(2, collector.capture(args))
                self.assertIn("LamiLiveTiming:D", popen.call_args.args[0])
                self.assertIn("*:S", popen.call_args.args[0])
            self.assertTrue(process.stopped)
            data=json.loads((args.output/"measurement.json").read_text())
            self.assertEqual("device_read_failed", data["capture_status"])
            self.assertNotIn("private text", (args.output/"numeric-events.jsonl").read_text())

    def test_invalid_probe_rounds_do_not_start_a_device_process(self):
        with mock.patch.object(collector, "Device") as device:
            with self.assertRaises(ValueError):
                collector.capture(SimpleNamespace(command="probe", seconds=10, interval=2, rounds=0))
            device.assert_not_called()

    def test_battery_and_pss_parsers_handle_android_versions_and_missing_permissions(self):
        self.assertEqual({"battery_temperature_c": 32.1, "battery_level": 80, "charging": True},
                         parse_battery("temperature: 321\nlevel: 80\nstatus: 2\n"))
        self.assertIsNone(parse_battery("Permission denied")["battery_temperature_c"])
        self.assertEqual(123, parse_pss(" TOTAL PSS: 123 TOTAL RSS: 999"))
        self.assertEqual(456, parse_pss(" TOTAL 456 0 0 0"))
        self.assertIsNone(parse_pss("TOTAL RSS: 999"))

    def test_process_sampling_sums_only_this_apps_readable_processes(self):
        class FakeDevice(collector.Device):
            def optional(self, *args):
                return {("shell", "cat", "/proc/uptime"): "12.5 30.0",
                    ("shell", "ps", "-A", "-o", "PID,NAME"): "PID NAME\n1 io.github.ninbyo02.lami\n2 io.github.ninbyo02.lami:laya\n3 unrelated.private.app\n",
                    ("shell", "dumpsys", "meminfo", "1"): "TOTAL PSS: 100",
                    ("shell", "dumpsys", "meminfo", "2"): "TOTAL PSS: 200"}.get(args, "")
        row = FakeDevice("adb", "test").sample()
        self.assertEqual(300, row["app_pss_kib"])
        self.assertEqual(100, row["main_pss_kib"])
        self.assertEqual(200, row["laya_pss_kib"])
        self.assertEqual(2, row["process_count"])
        self.assertIsNone(row["battery_temperature_c"])

    def test_reader_discards_free_text_and_queue_overflow_is_visible(self):
        sink = queue.Queue(maxsize=1)
        counters = dict(ignored_lines=0, dropped_records=0, invalid_probe_rows=0)
        raw = "private conversation\ntrace_id=1 stage=cancelled elapsed_ms=1 realtime_ms=1\n" * 2
        collector.pump(io.StringIO(raw), sink, "log", counters, {})
        self.assertEqual(1, counters["dropped_records"])
        self.assertNotIn("private", json.dumps(sink.get()))

    def test_missing_manual_counts_are_unknown_and_rates_require_a_denominator(self):
        data = dict(attempts=None, premature_answers=None, missed_interrupts=None)
        self.assertIsNone(collector.manual_result(data)["missed_interrupts_percent"])
        self.assertEqual(20, collector.manual_result(data | {"attempts": 5, "missed_interrupts": 1})["missed_interrupts_percent"])
        self.assertIsNone(collector.manual_result(data)["false_interrupts"])
        self.assertEqual(40, collector.manual_result(data | {"attempts": 5, "false_interrupts": 2})["false_interrupts_percent"])
        for bad in [data | {"transcript": "private"}, data | {"attempts": 0},
                    data | {"attempts": True}, data | {"missed_interrupts": 1}]:
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                collector.manual_result(bad)

    def test_prepare_is_offline_and_cli_can_summarize_unknown_samples(self):
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            command = ["python3", str(pathlib.Path(collector.__file__)), "prepare", "--output", str(root / "plan")]
            result = subprocess.run(command, capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stderr)
            plan = json.loads((root / "plan/plan.json").read_text())
            self.assertIsNone(plan["manual_counts"]["attempts"])
            source = root / "events.jsonl"
            source.write_text(json.dumps(event("question_accepted", 100, speech_boundary_ms=-1)) + "\n")
            result = subprocess.run(command[:2] + ["summarize", str(source), "--output", str(root / "summary.json")], capture_output=True)
            self.assertEqual(0, result.returncode)
            self.assertIsNone(json.loads((root / "summary.json").read_text())["metrics"]["speech_end_to_output_ms"]["p50"])


if __name__ == "__main__":
    unittest.main()
