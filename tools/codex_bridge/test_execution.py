from pathlib import Path
import shlex
import tempfile
import unittest

from execution import BridgeError, ExecutionBudget, ReadLoopGuard


class ExecutionBudgetTest(unittest.TestCase):
    def setUp(self):
        self.now = 0
        self.budget = ExecutionBudget({}, clock=lambda: self.now)

    def test_progress_extends_idle_time_but_never_the_total_limit(self):
        for now in range(500, 7200, 500):
            self.now = now
            self.budget.check()
            self.budget.observe({"method": "item/commandExecution/outputDelta", "params": {"delta": "working"}})
        self.now = 7200
        with self.assertRaisesRegex(BridgeError, "上限（120分）"):
            self.budget.check()

    def test_keepalives_and_usage_notifications_do_not_hide_stalls(self):
        for now in (100, 300, 599):
            self.now = now
            for event in ({"method": "thread/tokenUsage/updated"}, {"method": "log"},
                          {"method": "item/agentMessage/delta", "params": {"delta": ""}}):
                self.budget.observe(event)
            self.budget.check()
        self.now = 600
        with self.assertRaisesRegex(BridgeError, "10分間進捗がない"):
            self.budget.check()

    def test_explicit_total_and_idle_limits_are_honored(self):
        budget = ExecutionBudget({"timeout_seconds": 20, "idle_timeout_seconds": 5}, clock=lambda: self.now)
        self.now = 4
        budget.observe({"id": 1, "result": {}})
        self.now = 8
        budget.check()
        self.now = 9
        with self.assertRaisesRegex(BridgeError, "進捗がない"):
            budget.check()

    def test_invalid_limits_are_rejected_before_starting_codex(self):
        for value in (None, True, -1, 0, "1800", float("inf")):
            with self.subTest(value=value), self.assertRaisesRegex(BridgeError, "timeout_seconds"):
                ExecutionBudget({"timeout_seconds": value})


class ReadLoopGuardTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.file = self.root / "game.html"
        self.file.write_text("original")
        self.guard = ReadLoopGuard(self.root)

    def tearDown(self):
        self.directory.cleanup()

    def read(self, command="cat game.html", output="original", path=None):
        return {"type": "commandExecution", "status": "completed", "exitCode": 0,
                "command": command, "cwd": str(self.root), "aggregatedOutput": output,
                "commandActions": [{"type": "read", "path": str(path or self.file)}]}

    def browser_probe(self, number, *, action="ArrowRight"):
        script = f".lami/probe{number}.cjs"
        command = (f"cat > {script} <<'EOF'\n"
                   "const { chromium } = require('playwright');\n"
                   f"await page.goto('{self.file.as_uri()}');\n"
                   f"await page.waitForTimeout({400 + number});\n"
                   f"await page.keyboard.down('{action}');\n"
                   f"EOF\nnode {script}")
        return {"type": "commandExecution", "id": f"probe-{number}", "status": "completed", "exitCode": 0,
                "command": shlex.join(["/bin/bash", "-lc", command]), "aggregatedOutput": f"run {number}",
                "commandActions": [{"type": "unknown"}]}

    def test_repeated_read_cycles_are_corrected_then_stopped_if_they_continue(self):
        for correction in range(2):
            for i in range(6):
                self.assertEqual(i == 5, self.guard.observe(self.read(command=f"read section {i % 2}")))
            self.assertEqual(correction + 1, self.guard.corrections)
        for i in range(5):
            self.assertFalse(self.guard.observe(self.read()))
        with self.assertRaisesRegex(BridgeError, "軌道修正しても作業が進まない"):
            self.guard.observe(self.read())

    def test_different_sections_and_changing_poll_results_are_not_loops(self):
        for i in range(40):
            self.assertFalse(self.guard.observe(self.read(command=f"read section {i}")))
        for i in range(40):
            self.assertFalse(self.guard.observe(self.read(output=f"progress {i}")))

    def test_recreated_browser_probes_with_varied_delays_are_corrected_then_stopped(self):
        for number in range(11):
            self.assertEqual(number in (3, 7), self.guard.observe(self.browser_probe(number)))
        with self.assertRaisesRegex(BridgeError, "同じ確認や検証が繰り返され"):
            self.guard.observe(self.browser_probe(11))

    def test_new_browser_scenarios_and_product_edits_do_not_count_as_repetition(self):
        for number in range(8):
            self.assertFalse(self.guard.observe(self.browser_probe(number, action=f"Key{number}")))
        for number in range(8, 11):
            self.assertFalse(self.guard.observe(self.browser_probe(number)))
        self.file.write_text("a real saved edit")
        for number in range(11, 14):
            self.assertFalse(self.guard.observe(self.browser_probe(number)))
        self.assertTrue(self.guard.observe(self.browser_probe(14)))

    def test_shell_edit_resets_read_history_even_when_next_command_is_unknown(self):
        for _ in range(5):
            self.assertFalse(self.guard.observe(self.read()))
        self.file.write_text("a real saved edit")
        self.assertFalse(self.guard.observe({"type": "commandExecution", "status": "completed", "exitCode": 0}))
        self.assertEqual(0, len(self.guard.recent))
        for _ in range(5):
            self.assertFalse(self.guard.observe(self.read(output="a real saved edit")))
        self.assertTrue(self.guard.observe(self.read(output="a real saved edit")))

    def test_patch_edit_resets_read_history(self):
        for _ in range(5):
            self.guard.observe(self.read())
        self.assertFalse(self.guard.observe({"type": "fileChange", "status": "completed"}))
        self.assertEqual(0, len(self.guard.recent))

    def test_compaction_does_not_reset_known_read_loops(self):
        for i in range(6):
            self.assertFalse(self.guard.observe(self.read(command=f"read section {i % 3}")))
        self.assertFalse(self.guard.observe({"type": "contextCompaction"}))
        self.assertTrue(self.guard.observe({"type": "contextCompaction"}))

    def test_compaction_with_new_evidence_is_not_a_loop(self):
        for i in range(8):
            self.assertFalse(self.guard.observe(self.read(command=f"read section {i}")))
        for _ in range(3):
            self.assertFalse(self.guard.observe({"type": "contextCompaction"}))

    def test_external_paths_and_unknown_commands_are_not_treated_as_file_reads(self):
        for _ in range(10):
            self.assertFalse(self.guard.observe(self.read(path="/etc/hostname")))
            item = self.read()
            item["commandActions"] = [{"type": "unknown"}]
            self.assertFalse(self.guard.observe(item))

    def test_duplicate_item_notifications_are_counted_only_once(self):
        item = {**self.read(), "id": "same-completed-item"}
        for _ in range(10):
            self.assertFalse(self.guard.observe(item))
        self.assertEqual(1, len(self.guard.recent))


if __name__ == "__main__":
    unittest.main()
