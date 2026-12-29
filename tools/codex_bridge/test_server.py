import contextlib
import hashlib
import http.client
import json
from pathlib import Path
import queue
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch

import server
from sources import Source, SourceError, codex_arguments, model_context


class FakeRpc:
    instances = []
    failure = False

    def __init__(self, config, source, model, context):
        self.calls = []
        self.source, self.model = source, model
        self.closed = False
        self.active_turn = None
        self.events = iter([
            {"method": "item/agentMessage/delta", "params": {"threadId": "pc-thread", "itemId": "answer", "delta": "こんにちは"}},
            {"method": "item/completed", "params": {"threadId": "pc-thread", "item": {"id": "answer", "type": "agentMessage", "text": "こんにちは"}}},
            {"method": "turn/completed", "params": {"threadId": "pc-thread", "turn": {"id": "turn-1", "status": "failed" if self.failure else "completed", "error": {"message": "offline"}}}},
        ])
        self.instances.append(self)

    def call(self, method, params, *args):
        self.calls.append((method, params))
        if method.startswith("thread/"):
            return {"thread": {"id": "pc-thread"}}
        return {"turn": {"id": "turn-1"}}

    def send(self, *args, **kwargs):
        pass

    def receive(self, deadline, heartbeat):
        heartbeat()
        return next(self.events)

    def close(self):
        self.closed = True


class BridgeTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.config = {"state_dir": self.directory.name, "workspace": self.directory.name, "token": "test-token-" * 5,
            "sources": {
                "strata": {"base_url": "http://127.0.0.1:18080/v1", "client_base_urls": ["http://pc.test:18080/v1"]},
                "lemonade": {"base_url": "http://127.0.0.1:13305/api/v1", "client_base_urls": ["http://pc.test:13305/api/v1"]},
                "ollama": {"base_url": "http://127.0.0.1:11434/v1", "client_base_urls": ["http://pc.test:11434/v1"]},
                "openai_compatible": {"base_url": "http://127.0.0.1:8765/v1",
                    "client_base_urls": ["http://pc.test:8765/v1"], "api_key": "yasakani-fixture"},
            }}
        self.metadata = patch.object(server, "model_context", return_value=32768)
        self.metadata.start()
        self.bridge = server.Bridge(self.config)
        FakeRpc.instances = []
        FakeRpc.failure = False

    def tearDown(self):
        self.metadata.stop()
        self.directory.cleanup()

    def payload(self, **kw):
        return {"model": "selected-qwen-model", "lami_codex": {"provider": "strata", "base_url": "http://pc.test:18080/v1/"},
                "messages": [{"role": "user", "content": "依頼"}], **kw}

    @patch.object(server, "Rpc", FakeRpc)
    def test_same_chat_resumes_and_different_chat_starts_fresh_without_duplicate_text(self):
        for user in ["phone:chat1", "phone:chat1", "phone:chat2"]:
            answer = []
            report = self.bridge.run(self.payload(user=user), answer.append, lambda: None)
            self.assertEqual("こんにちは", "".join(answer))
            self.assertEqual("こんにちは", report)
            self.assertTrue(FakeRpc.instances[-1].closed)
        methods = [[m for m, p in r.calls] for r in FakeRpc.instances]
        self.assertIn("thread/start", methods[0])
        self.assertIn("thread/resume", methods[1])
        self.assertIn("thread/start", methods[2])
        self.assertNotIn("thread/resume", methods[2])
        self.assertEqual("selected-qwen-model", FakeRpc.instances[0].model)
        self.assertEqual("lami_local_strata", FakeRpc.instances[0].source.provider_id)

    @patch.object(server, "Rpc", FakeRpc)
    def test_legacy_conversation_resumes_under_the_opaque_id(self):
        legacy_user = "lami:a1b2c3d4e5f60718:7"
        opaque = "lami-chat-v2:cc57af0a-7307-4bcb-9e8c-ac1f9c943a7d"
        model = "モデル🙂"
        request = self.payload(model=model)
        preflight = {"model": model, "lami_codex": request["lami_codex"]}
        with server.ThreadingHTTPServer(("127.0.0.1", 0), server.Handler) as httpd:
            httpd.bridge = self.bridge
            worker = threading.Thread(target=httpd.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
            worker.start()
            try:
                for headers, status in (({}, 401), ({"Authorization": "Bearer " + self.config["token"]}, 200)):
                    with contextlib.closing(http.client.HTTPConnection(*httpd.server_address, timeout=6)) as client:
                        client.request("POST", server.CONVERSATION_MIGRATION_PATH, json.dumps(preflight), headers)
                        response = client.getresponse()
                        migration = json.loads(response.read())
                        self.assertEqual(status, response.status)
            finally:
                httpd.shutdown()
                worker.join()

        old_storage_input = json.dumps(["local-v1", legacy_user, "strata", "http://127.0.0.1:18080/v1", model])
        self.assertEqual(old_storage_input, json.dumps(["local-v1", legacy_user])[:-1] + migration["session_key_suffix"])
        self.bridge.run({**request, "user": legacy_user}, lambda text: None, lambda: None)
        route = dict(request["lami_codex"], legacy_session_key=hashlib.sha256(old_storage_input.encode()).hexdigest(),
                     legacy_session_scope=migration["session_key_scope"])
        migrated_request = {**request, "user": opaque, "lami_codex": route}
        self.assertNotIn(legacy_user, json.dumps(migrated_request))
        wrong_scope = dict(route, legacy_session_scope="another source")
        with self.assertRaisesRegex(server.BridgeError, "推論接続先"):
            self.bridge.run({**migrated_request, "lami_codex": wrong_scope}, lambda text: None, lambda: None)
        self.bridge.run(migrated_request, lambda text: None, lambda: None)
        self.bridge.run({**request, "user": opaque}, lambda text: None, lambda: None)
        methods = [[method for method, _ in rpc.calls] for rpc in FakeRpc.instances]
        self.assertIn("thread/start", methods[0])
        self.assertIn("thread/resume", methods[1])
        self.assertIn("thread/resume", methods[2])

    @patch.object(server, "Rpc", FakeRpc)
    def test_resuming_sends_current_instructions_and_new_request_without_replaying_history(self):
        messages = [{"role": "system", "content": "日本語で答えてください。"},
                    {"role": "user", "content": "HTMLでシューティングゲームを作って。"}]
        self.bridge.run(self.payload(user="phone:history", messages=messages), lambda text: None, lambda: None)
        messages += [{"role": "assistant", "content": "ゲームの古いソース全文"},
                     {"role": "user", "content": "こんにちは"}]
        self.bridge.run(self.payload(user="phone:history", messages=messages), lambda text: None, lambda: None)
        rpc = FakeRpc.instances[-1]
        self.assertIn("thread/resume", [method for method, _ in rpc.calls])
        turn = next(params for method, params in rpc.calls if method == "turn/start")
        self.assertEqual([{"type": "text", "text": "[system]\n日本語で答えてください。"},
                          {"type": "text", "text": "[user]\nこんにちは"}], turn["input"])

    @patch.object(server, "Rpc", FakeRpc)
    def test_failed_turn_is_not_submitted_again_when_the_user_sends_a_new_message(self):
        messages = [{"role": "user", "content": "ゲーム作成の前の依頼"}]
        FakeRpc.failure = True
        with self.assertRaisesRegex(server.BridgeError, "offline"):
            self.bridge.run(self.payload(user="phone:failed", messages=messages), lambda text: None, lambda: None)
        FakeRpc.failure = False
        messages += [{"role": "user", "content": "こんにちは"}]
        self.bridge.run(self.payload(user="phone:failed", messages=messages), lambda text: None, lambda: None)
        turn = next(params for method, params in FakeRpc.instances[-1].calls if method == "turn/start")
        self.assertEqual([{"type": "text", "text": "こんにちは"}], turn["input"])

    @patch.object(server, "Rpc", FakeRpc)
    def test_resuming_keeps_new_image_attachments(self):
        self.bridge.run(self.payload(user="phone:image"), lambda text: None, lambda: None)
        image = "data:image/png;base64,aGVsbG8="
        messages = [{"role": "user", "content": "前の依頼"},
                    {"role": "assistant", "content": "前の回答"},
                    {"role": "user", "content": [{"type": "text", "text": "新しい画像を見て"},
                                                  {"type": "image_url", "image_url": {"url": image}}]}]
        self.bridge.run(self.payload(user="phone:image", messages=messages), lambda text: None, lambda: None)
        turn = next(params for method, params in FakeRpc.instances[-1].calls if method == "turn/start")
        self.assertEqual([{"type": "text", "text": "新しい画像を見て"},
                          {"type": "image", "url": image}], turn["input"])

    @patch.object(server, "Rpc", FakeRpc)
    def test_models_and_services_do_not_share_a_codex_thread(self):
        selections = [self.payload(user="same-chat"), self.payload(user="same-chat", model="another-model"),
            self.payload(user="same-chat", lami_codex={"provider": "lemonade", "base_url": "http://pc.test:13305/api/v1"}),
            self.payload(user="same-chat", model="gpt-oss:20b", lami_codex={"provider": "ollama", "base_url": "http://pc.test:11434/v1"}),
            self.payload(user="same-chat")]
        for payload in selections:
            self.bridge.run(payload, lambda text: None, lambda: None)
        methods = [[method for method, _ in r.calls] for r in FakeRpc.instances]
        self.assertTrue(all("thread/start" in methods[i] for i in range(4)))
        self.assertEqual("gpt-oss:20b", FakeRpc.instances[3].model)
        self.assertEqual("lami_local_ollama", FakeRpc.instances[3].source.provider_id)
        self.assertIn("thread/resume", methods[4])

    @patch.object(server, "Rpc", FakeRpc)
    def test_openai_compatible_uses_only_configured_endpoint_and_separate_upstream_key(self):
        payload = self.payload(model="qwen4-35b-a3b-max-quality-32gb",
            lami_codex={"provider": "openai_compatible", "base_url": "http://pc.test:8765/v1/"})
        self.bridge.run(payload, lambda text: None, lambda: None)
        rpc = FakeRpc.instances[-1]
        self.assertEqual("qwen4-35b-a3b-max-quality-32gb", rpc.model)
        self.assertEqual("openai_compatible", rpc.source.name)
        self.assertEqual("http://127.0.0.1:8765/v1", rpc.source.base_url)
        self.assertEqual("yasakani-fixture", rpc.source.api_key)
        args = codex_arguments("/usr/bin/codex", rpc.source, rpc.model, 65536)
        self.assertIn('model_provider="lami_local_openai_compatible"', args)
        self.assertIn('env_key = "LAMI_CODEX_LOCAL_KEY"', " ".join(args))
        self.assertNotIn("yasakani-fixture", " ".join(args))
        self.assertNotIn(self.config["token"], " ".join(args))
        for url in ("http://other.test:8765/v1", "https://pc.test:8765/v1",
                    "http://pc.test:8766/v1", "http://pc.test:8765/other/v1",
                    "http://pc.test:8765/v1?redirect=1"):
            with self.assertRaises(SourceError):
                self.bridge.run(self.payload(lami_codex={"provider": "openai_compatible", "base_url": url}),
                    lambda text: None, lambda: None)
        self.assertEqual(1, len(FakeRpc.instances))

    def test_image_limit_setting_reaches_the_selected_chat_adapter(self):
        model = "qwen4-35b-a3b-max-quality-32gb"
        self.config["codex"] = "/usr/bin/codex"
        setting = self.config["sources"]["openai_compatible"]
        setting.update(responses_via_chat_models=[model], max_request_images=8)
        source = Source("openai_compatible", setting["base_url"], setting["api_key"])
        with patch.object(server, "ChatResponsesAdapter") as adapter, \
                patch.object(server.subprocess, "Popen", side_effect=OSError("fixture process failure")):
            adapter.return_value.provider_source.return_value = source
            with self.assertRaisesRegex(OSError, "fixture process failure"):
                server.Rpc(self.config, source, model, 131072)
            adapter.assert_called_once_with(source, model, max_request_images=8)
            adapter.return_value.close.assert_called_once()

    def test_lemonade_uses_the_model_context_up_to_the_bridge_limit(self):
        import io
        source = Source("lemonade", "http://127.0.0.1:13305/api/v1")
        for advertised, expected in ((131072, 131072), (262144, 262144), (1048576, 262144)):
            with self.subTest(advertised=advertised):
                models = {"data": [{"id": "chosen-model", "context_length": advertised}]}
                with patch("sources.urllib.request.urlopen", return_value=io.BytesIO(json.dumps(models).encode())):
                    context = model_context(source, "chosen-model")
                self.assertEqual(expected, context)
                args = codex_arguments("/usr/bin/codex", source, "chosen-model", context)
                self.assertIn(f"model_context_window={expected}", args)

    def test_ollama_uses_native_metadata_and_rejects_models_without_tools(self):
        import io
        source = Source("ollama", "http://127.0.0.1:11434/v1", context_window=65536)
        models = {"data": [{"id": "chosen-model"}]}
        details = {"capabilities": ["completion", "tools"], "model_info": {"qwen.context_length": 131072}}
        for capable in (True, False):
            details["capabilities"] = ["completion", "tools"] if capable else ["completion"]
            with patch("sources.urllib.request.urlopen", side_effect=[io.BytesIO(json.dumps(models).encode()), io.BytesIO(json.dumps(details).encode())]) as fetch:
                if capable:
                    self.assertEqual(65536, model_context(source, "chosen-model"))
                else:
                    with self.assertRaisesRegex(SourceError, "ツール呼び出し"):
                        model_context(source, "chosen-model")
                self.assertEqual("http://127.0.0.1:11434/api/show", fetch.call_args.args[0].full_url)
                self.assertEqual({"model": "chosen-model"}, json.loads(fetch.call_args.args[0].data))

    @patch.object(server, "Rpc", FakeRpc)
    def test_unknown_endpoints_and_legacy_alias_never_start_codex(self):
        for selection in [{"provider": "openai", "base_url": "https://api.openai.com/v1"},
                          {"provider": "strata", "base_url": "http://other.test:18080/v1"},
                          {"provider": "strata", "base_url": "http://pc.test:18080/v1?redirect=1"}]:
            with self.assertRaises(SourceError):
                self.bridge.run(self.payload(lami_codex=selection), lambda text: None, lambda: None)
        with self.assertRaises(SourceError):
            self.bridge.run(self.payload(model="codex-pc"), lambda text: None, lambda: None)
        self.assertEqual([], FakeRpc.instances)

    def test_local_provider_args_carry_the_selected_model_without_openai_credentials(self):
        source = Source("strata", "http://127.0.0.1:18080/v1", "private-fixture-token")
        args = codex_arguments("/usr/bin/codex", source, "selected-qwen-model", 32768)
        text = " ".join(args)
        self.assertIn('model="selected-qwen-model"', args)
        self.assertIn('model_provider="lami_local_strata"', args)
        self.assertIn('"responses"', text)
        self.assertIn("requires_openai_auth = false", text)
        self.assertIn("request_max_retries = 2", text)
        self.assertIn("stream_max_retries = 2", text)
        self.assertNotIn("private-fixture-token", text)
        self.assertNotIn("api.openai.com", text)

    @patch.object(server, "Rpc", FakeRpc)
    def test_failed_turn_does_not_report_success_and_closes_the_process(self):
        FakeRpc.failure = True
        with self.assertRaisesRegex(server.BridgeError, "offline"):
            self.bridge.run(self.payload(), lambda text: None, lambda: None)
        self.assertTrue(FakeRpc.instances[-1].closed)

    def test_retry_discards_unfinished_text_and_does_not_restart_the_user_task(self):
        class ReconnectingRpc(FakeRpc):
            def __init__(self, *args):
                super().__init__(*args)
                self.events = iter([
                    {"method": "item/agentMessage/delta", "params": {"itemId": "abandoned", "delta": "incomplete answer"}},
                    {"method": "error", "params": {"willRetry": True, "message": "stream disconnected"}},
                    {"method": "item/agentMessage/delta", "params": {"itemId": "answer", "delta": "復旧しました"}},
                    {"method": "item/completed", "params": {"item": {"id": "answer", "type": "agentMessage", "text": "復旧しました"}}},
                    {"method": "turn/completed", "params": {"turn": {"id": "turn-1", "status": "completed"}}},
                ])
        answer = []
        with patch.object(server, "Rpc", ReconnectingRpc):
            self.bridge.run(self.payload(), answer.append, lambda: None)
        self.assertEqual("復旧しました", "".join(answer))
        self.assertEqual(1, sum(method == "turn/start" for method, _ in FakeRpc.instances[-1].calls))

    def test_busy_event_queue_still_runs_keepalive_and_detects_cancellation(self):
        rpc = server.Rpc.__new__(server.Rpc)
        rpc.events = queue.Queue()
        event = {"method": "item/agentMessage/delta", "params": {"delta": "token"}}
        for _ in range(5):
            rpc.events.put(event)
        beats = []
        for _ in range(3):
            self.assertEqual(event, rpc.receive(server.ExecutionBudget({}), lambda: beats.append(True)))
        self.assertEqual(3, len(beats))
        def disconnected():
            raise BrokenPipeError("phone disconnected")
        with self.assertRaises(BrokenPipeError):
            rpc.receive(server.ExecutionBudget({}), disconnected)

    def test_read_loop_is_steered_in_the_same_turn_and_can_finish(self):
        path = Path(self.directory.name) / "game.html"
        path.write_text("<html>original</html>")
        class CorrectingRpc(FakeRpc):
            def __init__(self, *args):
                super().__init__(*args)
                self.steered = False
                self.events = iter([
                    {"method": "item/completed", "params": {"threadId": "pc-thread", "turnId": "turn-1", "item": {
                        "id": f"read-{i}", "type": "commandExecution", "status": "completed", "exitCode": 0,
                        "command": "cat game.html", "commandActions": [{"type": "read", "path": str(path)}],
                        "aggregatedOutput": "<html>original</html>"}}} for i in range(6)
                ] + [
                    {"method": "item/completed", "params": {"item": {"id": "answer", "type": "agentMessage", "text": "確認しました"}}},
                    {"method": "turn/completed", "params": {"turn": {"id": "turn-1", "status": "completed"}}},
                ])

            def send(self, method, params, **kwargs):
                self.calls.append((method, params))
                if method == "turn/steer":
                    self.steered = True

        answer = []
        with patch.object(server, "Rpc", CorrectingRpc):
            self.bridge.run(self.payload(), answer.append, lambda: None)
        rpc = FakeRpc.instances[-1]
        self.assertTrue(rpc.steered)
        steer = next(p for method, p in rpc.calls if method == "turn/steer")
        self.assertEqual("turn-1", steer["expectedTurnId"])
        self.assertEqual("pc-thread", steer["threadId"])
        self.assertEqual(1, sum(method == "turn/start" for method, _ in rpc.calls))
        self.assertIn("調整しています", "".join(answer))
        self.assertIn("確認しました", "".join(answer))

    def test_active_rpc_can_run_past_the_previous_thirty_minute_limit(self):
        now = [0.0]
        budget = server.ExecutionBudget({}, clock=lambda: now[0])
        rpc = server.Rpc.__new__(server.Rpc)
        rpc.events = queue.Queue()
        event = {"method": "item/agentMessage/delta", "params": {"delta": "working"}}
        for elapsed in range(0, 3601, 500):
            now[0] = elapsed
            rpc.events.put(event)
            self.assertEqual(event, rpc.receive(budget, lambda: None))

    def test_unrelated_turn_events_do_not_extend_the_idle_limit(self):
        now = [0.0]
        budget = server.ExecutionBudget({}, clock=lambda: now[0])
        rpc = server.Rpc.__new__(server.Rpc)
        rpc.active_turn = {"threadId": "active-thread", "turnId": "active-turn"}
        rpc.events = queue.Queue()
        now[0] = 500
        rpc.events.put({"method": "item/completed", "params": {"threadId": "another-thread"}})
        rpc.receive(budget, lambda: None)
        now[0] = 600
        with self.assertRaisesRegex(server.BridgeError, "進捗がない"):
            budget.check()

    def test_timeout_closes_rpc_and_preserves_saved_edits(self):
        path = Path(self.directory.name) / "game.html"
        now = [0.0]
        budget = server.ExecutionBudget({"timeout_seconds": 2}, clock=lambda: now[0])
        class TimedOutRpc(FakeRpc):
            def receive(self, deadline, heartbeat):
                path.write_text("<html>saved edit</html>")
                now[0] = 3
                deadline.check()
        with patch.object(server, "Rpc", TimedOutRpc), patch.object(server, "ExecutionBudget", return_value=budget):
            with self.assertRaisesRegex(server.BridgeError, "保存済みの変更"):
                self.bridge.run(self.payload(), lambda text: None, lambda: None)
        self.assertEqual("<html>saved edit</html>", path.read_text())
        self.assertTrue(FakeRpc.instances[-1].closed)

    def test_unexecuted_markup_is_not_published_and_real_saved_html_is_attached_after_retry(self):
        workspace = Path(self.directory.name)

        class RetryRpc(FakeRpc):
            turns = 0

            def call(self, method, params, *args):
                result = super().call(method, params, *args)
                if method == 'turn/start':
                    self.turns += 1
                    text = '<tool_call>\n<function=write>not executed</tool_call>' if self.turns == 1 else 'game.htmlを修正しました。'
                    if self.turns == 2:
                        (workspace / 'game.html').write_text('<html>実際の更新版</html>')
                    self.events = iter([
                        {'method': 'item/agentMessage/delta', 'params': {'threadId': 'pc-thread', 'itemId': 'answer', 'delta': text}},
                        {'method': 'item/completed', 'params': {'threadId': 'pc-thread', 'item': {'id': 'answer', 'type': 'agentMessage', 'text': text}}},
                        {'method': 'turn/completed', 'params': {'threadId': 'pc-thread', 'turn': {'id': 'turn-1', 'status': 'completed'}}},
                    ])
                return result

        with patch.object(server, 'Rpc', RetryRpc):
            answer = []
            self.bridge.run(self.payload(), answer.append, lambda: None)
        text = ''.join(answer)
        self.assertNotIn('<tool_call>', text)
        self.assertIn('```html\n<html>実際の更新版</html>\n```', text)
        self.assertEqual(2, FakeRpc.instances[-1].turns)
        self.assertIn('exec_command', [p for m, p in FakeRpc.instances[-1].calls if m == 'turn/start'][1]['input'][0]['text'])

    def test_invalid_javascript_is_sent_back_to_the_same_model_and_only_the_fixed_file_is_attached(self):
        workspace = Path(self.directory.name)

        class RepairRpc(FakeRpc):
            turns = 0

            def call(self, method, params, *args):
                result = super().call(method, params, *args)
                if method == 'turn/start':
                    self.turns += 1
                    code = 'const = ;' if self.turns == 1 else 'const fixed = true;'
                    (workspace / 'game.html').write_text('<html><script>' + code + '</script></html>')
                    self.events = iter([
                        {'method': 'item/completed', 'params': {'threadId': 'pc-thread', 'item': {'id': 'answer', 'type': 'agentMessage', 'text': 'game.htmlを保存しました。'}}},
                        {'method': 'turn/completed', 'params': {'threadId': 'pc-thread', 'turn': {'id': 'turn-1', 'status': 'completed'}}},
                    ])
                return result

        with patch.object(server, 'Rpc', RepairRpc):
            answer = []
            self.bridge.run(self.payload(), answer.append, lambda: None)
        text = ''.join(answer)
        rpc = FakeRpc.instances[-1]
        self.assertEqual('selected-qwen-model', rpc.model)
        self.assertEqual('strata', rpc.source.name)
        self.assertEqual(2, rpc.turns)
        self.assertIn('SyntaxError', [p for m, p in rpc.calls if m == 'turn/start'][1]['input'][0]['text'])
        self.assertIn('<html><script>const fixed = true;</script></html>', text)
        self.assertNotIn('const = ;', text)

    @patch.object(server, "Rpc", FakeRpc)
    def test_disconnected_phone_interrupts_and_closes_codex(self):
        def disconnected():
            raise BrokenPipeError()
        with self.assertRaises(BrokenPipeError):
            self.bridge.run(self.payload(user="phone:chat"), lambda text: None, disconnected)
        self.assertTrue(FakeRpc.instances[-1].closed)
        self.assertIsNotNone(FakeRpc.instances[-1].active_turn)

    def test_does_not_download_images_or_accept_unhandled_audio(self):
        for part in [{"type": "image_url", "image_url": {"url": "http://private/image"}}, {"type": "input_audio", "input_audio": {"data": "x"}}]:
            with self.assertRaises(server.BridgeError):
                server.input_items([{"role": "user", "content": [part]}])

    def test_http_auth_and_origin_are_checked_before_running_codex(self):
        httpd = server.ThreadingHTTPServer(("127.0.0.1", 0), server.Handler)
        httpd.bridge = self.bridge
        thread = threading.Thread(target=httpd.serve_forever, daemon=True)
        thread.start()
        try:
            for headers, expected in [({}, 401), ({"Authorization": "Bearer invalid"}, 401), ({"Authorization": "Bearer " + self.config["token"], "Origin": "https://example.com"}, 403), ({"Authorization": "Bearer " + self.config["token"]}, 200)]:
                client = http.client.HTTPConnection(*httpd.server_address)
                client.request("GET", "/v1/models", headers=headers)
                response = client.getresponse()
                self.assertEqual(expected, response.status)
                data = json.loads(response.read())
                if expected == 200:
                    self.assertEqual([], data["data"])
                    self.assertEqual("codex", data["execution_service"])
                client.close()
            with patch.object(self.bridge, "check_codex_startup") as check_startup:
                with contextlib.closing(http.client.HTTPConnection(*httpd.server_address)) as client:
                    client.request("GET", "/health")
                    self.assertEqual(401, client.getresponse().status)
                check_startup.assert_not_called()
                with contextlib.closing(http.client.HTTPConnection(*httpd.server_address)) as client:
                    client.request("GET", "/health", headers={"Authorization": "Bearer " + self.config["token"]})
                    response = client.getresponse()
                    self.assertEqual(200, response.status)
                    status = json.loads(response.read())
                    self.assertEqual(["http://pc.test:11434/v1"], status["client_base_urls"]["ollama"])
                    self.assertNotIn("yasakani-fixture", json.dumps(status))
                check_startup.assert_called_once_with()
        finally:
            httpd.shutdown()
            httpd.server_close()
            thread.join()

    def test_health_reports_unavailable_until_configured_codex_answers_initialize(self):
        root = Path(self.directory.name)
        codex = root / "codex-fixture"
        self.config["codex"] = str(codex)
        with server.ThreadingHTTPServer(("127.0.0.1", 0), server.Handler) as httpd:
            httpd.bridge = self.bridge
            thread = threading.Thread(target=httpd.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
            thread.start()

            def health():
                with contextlib.closing(http.client.HTTPConnection(*httpd.server_address, timeout=3)) as client:
                    client.request("GET", "/health", headers={"Authorization": "Bearer " + self.config["token"]})
                    response = client.getresponse()
                    return response.status, json.loads(response.read())

            try:
                status, body = health()
                self.assertEqual(503, status)
                self.assertEqual("codex_unavailable", body["error"]["code"])

                codex.write_text(f"#!{sys.executable}\nimport sys, time\nsys.stdin.readline()\ntime.sleep(10)\n")
                codex.chmod(0o700)
                status, body = health()
                self.assertEqual(503, status)
                self.assertEqual("codex_unavailable", body["error"]["code"])

                codex.write_text(f"#!{sys.executable}\n" + """import json, sys
request = json.loads(sys.stdin.readline())
assert sys.argv[1] == 'app-server'
assert request['method'] == 'initialize'
print(json.dumps({'id': request['id'], 'result': {'userAgent': 'fixture/1.0'}}), flush=True)
""")
                status, body = health()
                self.assertEqual(200, status)
                self.assertEqual("ok", body["status"])
                self.assertEqual({"strata", "lemonade", "ollama", "openai_compatible"}, set(body["sources"]))
                self.assertEqual([], list(root.glob("health-*")))
            finally:
                httpd.shutdown()
                thread.join()

    def test_stream_attaches_unchanged_verified_html_and_keeps_the_report_for_speech(self):
        workspace = Path(self.config["workspace"])
        source = '<!doctype html>\n<html><script>const text = "保存済み";</script></html>'
        (workspace / "game.html").write_text(source)
        (workspace / "unrelated.html").write_text("<html>unrelated</html>")

        class ReportingRpc(FakeRpc):
            def __init__(self, *args):
                super().__init__(*args)
                self.events = iter([
                    {"method": "item/completed", "params": {"item": {
                        "type": "agentMessage", "id": "progress", "phase": "commentary", "text": "ファイルを確認します。",
                    }}},
                    {"method": "item/completed", "params": {"item": {
                        "type": "commandExecution", "id": "html-check", "status": "completed", "exitCode": 0,
                        "cwd": str(workspace), "command": "/bin/bash -lc 'python3 .lami/check_html.py game.html'",
                        "aggregatedOutput": json.dumps({"file": "game.html", "ok": True, "errors": []}),
                    }}},
                    {"method": "item/completed", "params": {"item": {
                        "type": "agentMessage", "id": "final", "phase": "final_answer", "text": "検証が完了しました。",
                    }}},
                    {"method": "item/completed", "params": {"item": {
                        "type": "agentMessage", "id": "partial", "phase": "partial_answer", "text": "差分を表示します。",
                    }}},
                    {"method": "turn/completed", "params": {"turn": {"id": "turn-1", "status": "completed"}}},
                ])

        httpd = server.ThreadingHTTPServer(("127.0.0.1", 0), server.Handler)
        httpd.bridge = self.bridge
        thread = threading.Thread(target=httpd.serve_forever, daemon=True)
        thread.start()
        try:
            with patch.object(server, "Rpc", ReportingRpc), contextlib.closing(http.client.HTTPConnection(*httpd.server_address, timeout=3)) as client:
                client.request("POST", "/v1/chat/completions", json.dumps(self.payload(stream=True, user="phone:checked")), {
                    "Authorization": "Bearer " + self.config["token"],
                    "Content-Type": "application/json",
                })
                response = client.getresponse()
                self.assertEqual(200, response.status)
                chunks = [json.loads(line[6:]) for line in response.read().decode().splitlines()
                          if line.startswith("data: {")]
            self.assertEqual("ファイルを確認します。\n\n検証が完了しました。\n\n差分を表示します。"
                             f"\n\nダウンロード用HTML（PCの保存ファイル）: game.html\n\n```html\n{source}\n```",
                             "".join(chunk["choices"][0]["delta"].get("content", "") for chunk in chunks))
            self.assertTrue(all("lami_codex_report" not in chunk for chunk in chunks[:-1]))
            self.assertEqual("stop", chunks[-1]["choices"][0]["finish_reason"])
            self.assertEqual("検証が完了しました。", chunks[-1]["lami_codex_report"])
            self.assertTrue(all("lami_codex_html" not in chunk for chunk in chunks[:-1]))
            self.assertEqual("game.html", chunks[-1]["lami_codex_html"][0]["path"])
            self.assertEqual(1, chunks[-1]["lami_codex_html"][0]["version"])
        finally:
            httpd.shutdown()
            httpd.server_close()
            thread.join()

    def test_verified_html_history_download_and_restore_through_bridge_routes(self):
        workspace = Path(self.directory.name)
        game = workspace / "game.html"
        original = b"\xef\xbb\xbf<html>\r\n<p>first</p>\r\n</html>"
        broken = b"<html><script>const = ;</script></html>"

        class EditingRpc(FakeRpc):
            contents = original

            def call(self, method, params, *args):
                result = super().call(method, params, *args)
                if method == "turn/start":
                    game.write_bytes(self.contents)
                    self.events = iter([
                        {"method": "item/completed", "params": {"item": {
                            "type": "agentMessage", "id": "answer", "text": "game.html を更新しました。",
                        }}},
                        {"method": "turn/completed", "params": {"turn": {"id": "turn-1", "status": "completed"}}},
                    ])
                return result

        with server.ThreadingHTTPServer(("127.0.0.1", 0), server.Handler) as httpd:
            httpd.bridge = self.bridge
            worker = threading.Thread(target=httpd.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
            worker.start()

            def request(method, path, payload=None, chat="phone:versions", legacy_chat=None):
                headers = {"Authorization": "Bearer " + self.config["token"], "X-LAMI-Conversation": chat}
                if legacy_chat is not None:
                    headers[server.LEGACY_CHAT_KEY_HEADER] = legacy_chat
                with contextlib.closing(http.client.HTTPConnection(*httpd.server_address, timeout=6)) as client:
                    client.request(method, path, None if payload is None else json.dumps(payload), headers)
                    response = client.getresponse()
                    return response.status, json.loads(response.read())

            def edit(contents):
                EditingRpc.contents = contents
                status, response = request("POST", "/v1/chat/completions", self.payload(user="phone:versions"))
                self.assertEqual(200, status)
                return response

            try:
                with patch.object(server, "Rpc", EditingRpc):
                    first = edit(original)["lami_codex_html"][0]
                    self.assertEqual({"id": first["id"], "path": "game.html", "version": 1}, first)
                    self.assertEqual(first, edit(original)["lami_codex_html"][0])
                    second = edit(b"<html>second</html>")["lami_codex_html"][0]
                    self.assertEqual({**first, "version": 2}, second)
                    failed = edit(broken)
                    self.assertEqual(second, failed["lami_codex_html"][0])
                    self.assertIn("<html>second</html>", failed["choices"][0]["message"]["content"])
                    self.assertNotIn("const = ;", failed["choices"][0]["message"]["content"])

                api = "/v1/html-artifacts/" + first["id"]
                self.assertEqual(404, request("GET", api, chat="other:chat")[0])
                self.assertEqual([2, 1], [row["version"] for row in request("GET", api)[1]["versions"]])
                self.assertEqual((200, {"version": 2, "source": "<html>second</html>"}), request("GET", api + "/latest"))
                self.assertEqual((200, {"version": 1, "source": original.decode()}), request("GET", api + "/1"))
                self.assertEqual(409, request("POST", api + "/restore", {"version": 1, "expected_version": 1})[0])
                self.assertEqual(broken, game.read_bytes())
                opaque = "lami-chat-v2:cc57af0a-7307-4bcb-9e8c-ac1f9c943a7d"
                legacy = server.conversation_key("phone:versions")
                self.assertEqual(404, request("GET", api, chat=opaque)[0])
                self.assertEqual([2, 1], [row["version"] for row in request("GET", api, chat=opaque, legacy_chat=legacy)[1]["versions"]])
                self.assertEqual((200, {"version": 3}), request(
                    "POST", api + "/restore", {"version": 1, "expected_version": 2}, chat=opaque, legacy_chat=legacy))
                self.assertEqual(original, game.read_bytes())
                self.assertEqual([game], list(workspace.glob("*.html")))
                self.assertEqual(1, request("GET", api)[1]["versions"][0]["restored_from"])
                self.assertEqual((200, {"version": 3, "source": original.decode()}), request("GET", api + "/latest"))
            finally:
                httpd.shutdown()
                worker.join()

    def test_kernel_write_boundary_blocks_sibling_and_symlink_writes(self):
        root = Path(self.directory.name)
        allowed = root / "allowed"
        allowed.mkdir()
        outside = root / "outside"
        outside.write_text("unchanged")
        (allowed / "escape").symlink_to(outside)
        code = """from pathlib import Path
import sys
p=Path(sys.argv[1]);(p/'allowed'/'ok').write_text('ok')
for target in [p/'outside',p/'allowed'/'escape']:
    try: target.write_text('bad')
    except PermissionError: pass
    else: raise SystemExit('write boundary failed')
"""
        subprocess.run([sys.executable, str(Path(server.__file__).with_name("sandbox_runner.py")),
                        str(allowed), "--", sys.executable, "-c", code, str(root)], check=True)
        self.assertEqual("unchanged", outside.read_text())
        self.assertEqual("ok", (allowed / "ok").read_text())


if __name__ == "__main__":
    unittest.main()
