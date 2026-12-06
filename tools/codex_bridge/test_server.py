import http.client
import json
from pathlib import Path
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
            self.bridge.run(self.payload(user=user), answer.append, lambda: None)
            self.assertEqual("こんにちは", "".join(answer))
            self.assertTrue(FakeRpc.instances[-1].closed)
        methods = [[m for m, p in r.calls] for r in FakeRpc.instances]
        self.assertIn("thread/start", methods[0])
        self.assertIn("thread/resume", methods[1])
        self.assertIn("thread/start", methods[2])
        self.assertNotIn("thread/resume", methods[2])
        self.assertEqual("selected-qwen-model", FakeRpc.instances[0].model)
        self.assertEqual("lami_local_strata", FakeRpc.instances[0].source.provider_id)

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
        self.assertNotIn("private-fixture-token", text)
        self.assertNotIn("api.openai.com", text)

    @patch.object(server, "Rpc", FakeRpc)
    def test_failed_turn_does_not_report_success_and_closes_the_process(self):
        FakeRpc.failure = True
        with self.assertRaisesRegex(server.BridgeError, "offline"):
            self.bridge.run(self.payload(), lambda text: None, lambda: None)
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
        finally:
            httpd.shutdown()
            httpd.server_close()
            thread.join()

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
