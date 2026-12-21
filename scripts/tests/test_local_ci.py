"""Regression checks for local PR identity and branch policy."""
import copy
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import local_ci


REPO = "ninbyo02/lami-android"


def pull(base="future", head="feature/test"):
    return {
        "number": 1, "state": "open", "mergeable": True,
        "merge_commit_sha": "c" * 40,
        "base": {"ref": base, "sha": "a" * 40, "repo": {"full_name": REPO}},
        "head": {"ref": head, "sha": "b" * 40, "repo": {"full_name": REPO}},
    }


class LocalCiTest(unittest.TestCase):
    def test_integration_requires_matching_repo(self):
        data = pull()
        self.assertEqual(local_ci.validate_pr(data, REPO).context, "Local CI / integration")
        data["head"]["repo"]["full_name"] = "outside/fork"
        with self.assertRaises(ValueError):
            local_ci.validate_pr(data, REPO)

    def test_main_only_accepts_future(self):
        with self.assertRaises(ValueError):
            local_ci.validate_pr(pull("main", "feature/test"), REPO)
        pr = local_ci.validate_pr(pull("main", "future"), REPO)
        self.assertEqual(pr.context, "Local CI / promotion")
        self.assertEqual(pr.mode, "promote")

    def test_missing_merge_commit_fails(self):
        data = pull()
        for key, value in (("mergeable", False), ("merge_commit_sha", None), ("state", "closed")):
            invalid = copy.deepcopy(data)
            invalid[key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                local_ci.validate_pr(invalid, REPO)

    def test_status_published_to_verified_merge_and_head(self):
        pr = local_ci.validate_pr(pull(), REPO)
        with patch("local_ci.subprocess.run") as run:
            local_ci.post_status(Path("."), REPO, pr, "success", "passed")
            commands = [call.args[0] for call in run.call_args_list]
        self.assertIn(f"repos/{REPO}/statuses/{pr.merge_sha}", commands[0])
        self.assertIn(f"repos/{REPO}/statuses/{pr.head_sha}", commands[1])

    def test_different_merge_tree_rejected(self):
        pr = local_ci.validate_pr(pull(), REPO)
        with patch("local_ci.git", side_effect=["", pr.merge_sha,
                   pr.base_sha + " " + pr.head_sha, "merge-tree", "head-tree"]), \
             patch("local_ci.subprocess.run", return_value=subprocess.CompletedProcess([], 0)):
            with self.assertRaisesRegex(ValueError, "tree differs"):
                local_ci.fetch_merge(Path("."), pr)

    def test_read_pr_waits_for_actual_remote_refs(self):
        data = pull()
        pr = local_ci.validate_pr(data, REPO)
        stale = f"{pr.base_sha} refs/heads/{pr.base}\n" + f"{'d' * 40} refs/heads/{pr.head}"
        current = (f"{pr.base_sha} refs/heads/{pr.base}\n"
                   f"{pr.head_sha} refs/heads/{pr.head}\n"
                   f"{pr.merge_sha} refs/pull/{pr.number}/merge")
        with patch("local_ci.gh_json", return_value=data), \
             patch("local_ci.git", side_effect=[stale, current]), \
             patch("local_ci.time.sleep"):
            self.assertEqual(local_ci.read_pr(Path("."), REPO, pr.number), pr)

    def test_changed_merge_parents_rejected(self):
        pr = local_ci.validate_pr(pull(), REPO)
        with patch("local_ci.git", side_effect=["", pr.merge_sha, pr.head_sha + " " + pr.base_sha]):
            with self.assertRaises(ValueError):
                local_ci.fetch_merge(Path("."), pr)

    def test_stale_base_rejected(self):
        pr = local_ci.validate_pr(pull(), REPO)
        with patch("local_ci.git", side_effect=["", pr.merge_sha, pr.base_sha + " " + pr.head_sha]), \
             patch("local_ci.subprocess.run", return_value=subprocess.CompletedProcess([], 1)):
            with self.assertRaises(ValueError):
                local_ci.fetch_merge(Path("."), pr)

    def test_jni_smoke_follows_android_compilation(self):
        runner = Mock(spec=local_ci.Runner)
        runner.mode = "integration"
        runner.pr = None
        runner.reused_debug = None
        runner.gradle = ["./gradlew"]
        runner.root = Path(".")
        with patch("local_ci.require_clean"):
            local_ci.Runner.run(runner, "base", [])
        names = [call.args[0] for call in runner.step.call_args_list]
        self.assertLess(names.index("debug-checks"), names.index("rust-jni"))
        self.assertLess(names.index("rust-jni"), names.index("debug-package"))

    def test_tokenizer_paths(self):
        self.assertTrue(local_ci.matches(["app/build.gradle.kts"], local_ci.TOKENIZER_PATHS))
        self.assertTrue(local_ci.matches(["native/tokenizer_only/src/main.cpp"], local_ci.TOKENIZER_PATHS))
        self.assertFalse(local_ci.matches(["README_ja.md"], local_ci.TOKENIZER_PATHS))

    def test_reuse_requires_completed_debug_proof_and_equivalent_inputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            run = root / "verified-integration-run"
            run.mkdir()
            report = run / "result.json"
            data = {"sha": "a" * 40, "passed": True, "pr": {"number": 1},
                    "steps": [{"name": name, "exit": 0} for name in local_ci.DEBUG_PROOF_STEPS]}
            for name in local_ci.DEBUG_PROOF_STEPS:
                (run / f"{name}.log").write_text("passed")
            report.write_text(json.dumps(data))
            with patch("local_ci.git", return_value="AGENTS.md\nscripts/local_ci.py"):
                self.assertEqual(local_ci.find_debug_receipt(root, root, "b" * 40, root)["sha"], "a" * 40)
                self.assertIsNone(local_ci.find_debug_receipt(root, root, "b" * 40, root, "new-env"))
                data["environment_fingerprint"] = "new-env"
                report.write_text(json.dumps(data))
                self.assertIsNotNone(local_ci.find_debug_receipt(root, root, "b" * 40, root, "new-env"))
                self.assertIsNone(local_ci.find_debug_receipt(root, root, "b" * 40, root, "different-env"))
            with patch("local_ci.git", return_value="app/build.gradle.kts"):
                self.assertIsNone(local_ci.find_debug_receipt(root, root, "b" * 40, root))
            data["steps"].pop()
            report.write_text(json.dumps(data))
            with patch("local_ci.git", return_value=""):
                self.assertIsNone(local_ci.find_debug_receipt(root, root, "b" * 40, root))

    def test_dirty_checkout_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            subprocess.run(["git", "init", "-q", root], check=True)
            local_ci.require_clean(root)
            (root / "unsaved.txt").write_text("keep this")
            with self.assertRaises(ValueError):
                local_ci.require_clean(root)
            self.assertEqual((root / "unsaved.txt").read_text(), "keep this")


if __name__ == "__main__":
    unittest.main()
