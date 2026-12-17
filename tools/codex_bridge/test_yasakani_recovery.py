import json
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import server
from test_server import FakeRpc
from yasakani_work import UnloadPending, WorkState


class YasakaniRecoveryTest(unittest.TestCase):
    def test_model_release_route_requires_configured_host_and_exact_model(self):
        with tempfile.TemporaryDirectory() as directory:
            base = "http://127.0.0.1:8765/v1"
            client = "http://test-pc.local:8765/v1"
            model = "test-yasakani"
            bridge = server.Bridge({
                "state_dir": directory,
                "workspace": directory,
                "sources": {"openai_compatible": {"base_url": base, "client_base_urls": [client]}},
                "yasakani_work": {"state_dir": directory, "base_url": base, "model": model},
            })
            payload = {"action": "unload", "model": model,
                       "lami_codex": {"provider": "openai_compatible", "base_url": client}}
            with self.assertRaises(server.BridgeError):
                bridge.model_release({**payload, "model": "another-model"})
            with self.assertRaises(ValueError):
                bridge.model_release({**payload, "lami_codex": {**payload["lami_codex"],
                                                               "base_url": "http://other-pc.local:8765/v1"}})
            self.assertEqual(bridge.work.unload_status()["status"], "idle")
            with bridge.work.admit():
                state = bridge.model_release(payload)
                self.assertEqual(state["status"], "pending")
                with self.assertRaises(BlockingIOError), bridge.work.release(state["id"]):
                    self.fail("The running task lost its model")
            with bridge.work.release(state["id"]):
                bridge.work.finish_unload(state["id"])
            self.assertEqual(bridge.model_release({**payload, "action": "status"})["status"], "unloaded")

    def test_pending_release_waits_for_admitted_work_and_coalesces(self):
        with tempfile.TemporaryDirectory() as directory:
            work = WorkState(directory)
            with work.admit(), work.admit():
                request = work.request_unload()
                self.assertTrue(work.busy())
                self.assertEqual(work.request_unload(), request)
                with self.assertRaises(UnloadPending), work.admit():
                    self.fail("A new turn entered after the release request")
                with self.assertRaises(BlockingIOError), work.release(request["id"]):
                    self.fail("An active turn lost its model")
            self.assertFalse(work.busy())
            reopened = WorkState(directory)
            with self.assertRaises(PermissionError), reopened.release("invalid"):
                self.fail("An unknown request acquired the release lock")
            with reopened.release(request["id"]):
                reopened.finish_unload(request["id"])
            self.assertEqual(reopened.unload_status()["status"], "unloaded")
            with reopened.admit():
                self.assertTrue(reopened.busy())

    def test_child_keeps_work_lock_after_the_launcher_closes_its_copy(self):
        with tempfile.TemporaryDirectory() as directory:
            work = WorkState(directory)
            with work.admit() as work_fd:
                child = subprocess.Popen([sys.executable, "-c", "import sys; sys.stdin.read()"],
                                         stdin=subprocess.PIPE, pass_fds=(work_fd,))
            try:
                self.assertTrue(work.busy())
                request = work.request_unload()
                with self.assertRaises(BlockingIOError), work.release(request["id"]):
                    self.fail("The launcher exited before its active child")
            finally:
                child.communicate(timeout=5)
            with work.release(request["id"]):
                work.finish_unload(request["id"])

    def test_interrupted_file_change_is_recorded_before_release_and_resume(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = Path(directory)
            control = WorkState(fixture / "control")
            target = fixture / "edited.txt"
            base = "http://127.0.0.1:8765/v1"
            model = "yasakani-test"
            config = {"state_dir": directory, "workspace": directory,
                      "sources": {"openai_compatible": {
                          "base_url": base, "client_base_urls": [base], "api_key": "test"}},
                      "yasakani_work": {"state_dir": str(control.directory), "base_url": base, "model": model}}
            payload = {"model": model, "user": "saved-conversation",
                       "lami_codex": {"provider": "openai_compatible", "base_url": base},
                       "messages": [{"role": "user", "content": "Edit and then verify the file"}]}

            class WorkRpc(FakeRpc):
                def __init__(inner, *args, work_fd):
                    self.assertIsNotNone(work_fd)
                    super().__init__(*args)

            class InterruptedRpc(WorkRpc):
                wrote = False

                def receive(inner, deadline, heartbeat):
                    self.assertTrue(control.busy())
                    if inner.wrote:
                        raise BrokenPipeError("Connection lost after editing")
                    inner.wrote = True
                    target.write_text("first edit\n")
                    control.request_unload()
                    return {"method": "item/completed", "params": {
                        "threadId": "pc-thread", "turnId": "turn-1", "item": {
                            "type": "fileChange", "id": "edit", "status": "completed",
                            "changes": [{"path": str(target), "kind": "update"}]}}}

            bridge = server.Bridge(config)
            with patch.object(server, "model_context", return_value=131072):
                with patch.object(server, "Rpc", InterruptedRpc):
                    with self.assertRaises(BrokenPipeError):
                        bridge.run(payload, self.fail, lambda: None)
                with sqlite3.connect(bridge.db) as db:
                    status, results = db.execute("SELECT state, results FROM yasakani_checkpoints").fetchone()
                self.assertEqual(status, "interrupted")
                self.assertEqual(json.loads(results)["files"], [str(target)])
                self.assertFalse(control.busy())
                with self.assertRaisesRegex(server.BridgeError, "アンロード待ち"):
                    bridge.run(payload, self.fail, lambda: None)
                request_id = control.unload_status()["id"]
                with control.release(request_id):
                    control.finish_unload(request_id)

                restarted = server.Bridge(config)
                with patch.object(server, "Rpc", WorkRpc):
                    restarted.run(payload, lambda _: None, lambda: None)
            resume = next(p for m, p in FakeRpc.instances[-1].calls if m == "thread/resume")
            self.assertEqual(resume["threadId"], "pc-thread")
            self.assertIn("previous turn was interrupted", resume["developerInstructions"])
            self.assertIn(str(target), resume["developerInstructions"])
            self.assertEqual(target.read_text(), "first edit\n")
