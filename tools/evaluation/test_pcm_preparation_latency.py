import unittest

from live_measurement import PCM_PREPARATION_STAGES, parse_numeric_line, summarize


def timing(stage, at, trace=1, **values):
    return dict(type="timing", trace_id=trace, stage=stage, elapsed_ms=at, realtime_ms=at, **values)


def prepared(stage, at, trace=99, ident=10):
    return timing("tts_pcm_preparation_" + stage, at, trace=trace, preparation_id=ident)


class PcmPreparationLatencyTest(unittest.TestCase):
    def test_preparation_fields_are_numeric_and_required_only_on_preparation_stages(self):
        for stage in PCM_PREPARATION_STAGES:
            line = f"trace_id=99 stage={stage} elapsed_ms=20 realtime_ms=120 preparation_id=10"
            self.assertEqual(10, parse_numeric_line(line)["preparation_id"])
            self.assertIsNone(parse_numeric_line(line + " text=private"))
            self.assertIsNone(parse_numeric_line(line.replace(" preparation_id=10", "")))
            self.assertIsNone(parse_numeric_line(line.replace("preparation_id=10", "preparation_id=private")))
        self.assertIsNone(parse_numeric_line(
            "trace_id=1 stage=answer_first_token elapsed_ms=20 realtime_ms=120 preparation_id=10"))

    def test_preparation_trace_links_to_accepted_reply_by_id_and_keeps_negative_offset(self):
        rows = [prepared("started", 10), prepared("first_pcm", 30), prepared("ready", 50),
                timing("question_accepted", 70, trace=1), prepared("committed", 75, trace=1),
                prepared("reused", 80, trace=1), timing("audio_presented", 100, trace=1)]
        report = summarize(list(reversed(rows)))
        self.assertEqual(1, len(report["turns"]))
        item = report["pcm_preparations"]["candidates"][0]
        self.assertEqual([1], item["trace_ids"])
        self.assertEqual("reused", item["state"])
        self.assertEqual(20, item["start_to_first_pcm_ms"])
        self.assertEqual(40, item["start_to_ready_ms"])
        self.assertEqual(30, item["ready_to_reuse_ms"])
        self.assertEqual([{"trace_id": 1, "offset_ms": -40}], item["first_pcm_relative_to_acceptance"])
        self.assertEqual(30, report["turns"][0]["accepted_to_output_ms"])

    def test_simultaneous_discarded_and_used_candidates_do_not_cross_link(self):
        rows = [prepared("started", 10, ident=10), prepared("first_pcm", 20, ident=10),
                prepared("discarded", 30, ident=10), prepared("started", 10, trace=100, ident=11),
                prepared("ready", 25, trace=100, ident=11), timing("question_accepted", 40),
                prepared("committed", 41, trace=1, ident=11), prepared("reused", 42, trace=1, ident=11)]
        report = summarize(rows)["pcm_preparations"]
        by_id = {row["preparation_id"]: row for row in report["candidates"]}
        self.assertEqual([], by_id[10]["trace_ids"])
        self.assertEqual("discarded", by_id[10]["state"])
        self.assertEqual([1], by_id[11]["trace_ids"])
        self.assertEqual("reused", by_id[11]["state"])
        self.assertIsNone(by_id[11]["start_to_first_pcm_ms"])
        self.assertEqual({"discarded": 1, "reused": 1}, report["state_counts"])

    def test_missing_started_stage_and_conflicting_acceptance_stay_unknown(self):
        rows = [prepared("first_pcm", 20), prepared("ready", 30), prepared("ready", 30),
                timing("question_accepted", 40), timing("question_accepted", 45),
                prepared("committed", 50, trace=1), prepared("reused", 60, trace=1)]
        report = summarize(rows)["pcm_preparations"]
        item = report["candidates"][0]
        self.assertFalse(item["started_observed"])
        self.assertIsNone(item["start_to_first_pcm_ms"])
        self.assertIsNone(item["start_to_ready_ms"])
        self.assertEqual(30, item["ready_to_reuse_ms"])
        self.assertEqual([1], item["ambiguous_acceptance_trace_ids"])
        self.assertEqual([], item["first_pcm_relative_to_acceptance"])
        self.assertEqual(0, report["metrics"]["start_to_first_pcm_ms"]["n"])

    def test_reused_and_discarded_is_a_conflict_not_a_successful_reuse(self):
        rows = [prepared("started", 10), prepared("ready", 30),
                prepared("reused", 40), prepared("discarded", 50)]
        report = summarize(rows)["pcm_preparations"]
        self.assertEqual({"conflicting": 1}, report["state_counts"])
        self.assertEqual([], report["candidates"][0]["trace_ids"])

    def test_conflicting_or_reversed_pcm_times_do_not_become_zero(self):
        rows = [prepared("started", 50), prepared("first_pcm", 40),
                prepared("ready", 60), prepared("ready", 65), prepared("reused", 70)]
        item = summarize(rows)["pcm_preparations"]["candidates"][0]
        self.assertIsNone(item["start_to_first_pcm_ms"])
        self.assertIsNone(item["start_to_ready_ms"])
        self.assertIsNone(item["ready_to_reuse_ms"])
        self.assertEqual(["ready"], item["ambiguous_stages"])


if __name__ == "__main__":
    unittest.main()
