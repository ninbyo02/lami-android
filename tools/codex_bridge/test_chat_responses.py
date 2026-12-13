import contextlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import itertools
import json
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch
import urllib.error
import urllib.request

from chat_responses import ChatResponsesAdapter, chat_request
from sources import Source, SourceError, validate_gpu_admission


class ChatResponsesTest(unittest.TestCase):
    @contextlib.contextmanager
    def upstream(self, chunks, done=True, *, max_request_images=None, status=200):
        captured = []

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                captured.append((self.path, json.loads(self.rfile.read(int(self.headers["Content-Length"])))))
                self.send_response(status)
                if status != 200:
                    self.send_header("Content-Type", "application/json")
                    self.end_headers()
                    self.wfile.write(json.dumps(chunks).encode())
                    return
                self.send_header("Content-Type", "text/event-stream")
                self.end_headers()
                for chunk in chunks:
                    self.wfile.write(b"data: " + json.dumps(chunk).encode() + b"\n\n")
                if done:
                    self.wfile.write(b"data: [DONE]\n\n")

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
        thread.start()
        adapter = ChatResponsesAdapter(Source("lemonade", f"http://127.0.0.1:{server.server_port}/api/v1"),
                                       "selected-loom", max_request_images=max_request_images)
        try:
            yield adapter, captured
        finally:
            adapter.close()
            server.shutdown()
            server.server_close()
            thread.join()

    def request(self, adapter, **extra):
        source = adapter.provider_source()
        payload = {"model": "selected-loom", "input": "こんにちは", "stream": True, **extra}
        req = urllib.request.Request(source.base_url + "/responses", data=json.dumps(payload).encode(),
            headers={"Authorization": "Bearer " + source.api_key, "Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=3) as response:
            data = response.read().decode()
        if not payload["stream"]:
            return json.loads(data)
        return [json.loads(line[6:]) for line in data.splitlines() if line.startswith("data: ")]

    def test_realistic_text_stream_keeps_model_and_emits_terminal_completion(self):
        chunks = [{"choices": [{"delta": {"reasoning_content": "internal"}}]},
                  {"choices": [{"delta": {"content": "こんにちは。"}}]},
                  {"choices": [{"delta": {}, "finish_reason": "stop"}],
                   "usage": {"prompt_tokens": 12, "completion_tokens": 7, "total_tokens": 19}}]
        with self.upstream(chunks) as (adapter, captured):
            events = self.request(adapter)
        self.assertEqual("response.completed", events[-1]["type"])
        self.assertEqual("こんにちは。", events[-1]["response"]["output"][0]["content"][0]["text"])
        self.assertEqual("selected-loom", events[-1]["response"]["model"])
        self.assertEqual(19, events[-1]["response"]["usage"]["total_tokens"])
        self.assertEqual(list(range(len(events))), [e["sequence_number"] for e in events])
        self.assertEqual("/api/v1/chat/completions", captured[0][0])
        self.assertEqual("selected-loom", captured[0][1]["model"])
        self.assertNotIn("internal", json.dumps(events))

    def test_stream_truncation_never_reports_success_even_after_finish_reason(self):
        chunks = [{"choices": [{"delta": {"content": "partial"}, "finish_reason": "stop"}]}]
        with self.upstream(chunks, done=False) as (adapter, _):
            events = self.request(adapter)
        self.assertEqual("response.failed", events[-1]["type"])
        self.assertNotIn("response.completed", [e["type"] for e in events])

    def test_backend_error_reaches_the_client_without_completed_event(self):
        chunks = [{"error": {"message": "GPU memory exhausted", "type": "backend_error"}}]
        with self.upstream(chunks) as (adapter, _):
            events = self.request(adapter)
        self.assertEqual("response.failed", events[-1]["type"])
        self.assertEqual("GPU memory exhausted", events[-1]["response"]["error"]["message"])

    def test_reasoning_only_stream_sends_keepalive_before_visible_text(self):
        chunks = [{"choices": [{"delta": {"reasoning_content": "thinking"}}]},
                  {"choices": [{"delta": {"content": "ready"}, "finish_reason": "stop"}]}]
        with self.upstream(chunks) as (adapter, _):
            source = adapter.provider_source()
            request = urllib.request.Request(source.base_url + "/responses",
                data=json.dumps({"model": "selected-loom", "input": "test", "stream": True}).encode(),
                headers={"Authorization": "Bearer " + source.api_key, "Content-Type": "application/json"})
            with patch("chat_responses.time.monotonic", side_effect=itertools.count(0, 11).__next__):
                with urllib.request.urlopen(request, timeout=3) as response:
                    text = response.read().decode()
        self.assertIn(": lami-inference\n\n", text)
        self.assertLess(text.index(": lami-inference"), text.index('"delta": "ready"'))
        self.assertIn("event: response.completed", text)

    def test_incomplete_function_call_is_never_released_for_execution(self):
        chunks = [{"choices": [{"delta": {"tool_calls": [{"index": 0, "id": "call-1",
            "function": {"name": "exec_command", "arguments": '{"cmd":"incomplete'}}]}, "finish_reason": "length"}]}]
        with self.upstream(chunks) as (adapter, _):
            events = self.request(adapter, tools=[{"type": "function", "name": "exec_command",
                "parameters": {"type": "object", "properties": {"cmd": {"type": "string"}}}}])
        self.assertEqual("response.failed", events[-1]["type"])
        self.assertNotIn("response.output_item.done", [e["type"] for e in events])

    def test_invalid_json_is_never_released_even_with_successful_finish_reason(self):
        for arguments in ('{"cmd":"truncated', '["not an object"]'):
            with self.subTest(arguments=arguments):
                chunks = [{"choices": [{"delta": {"tool_calls": [{"index": 0, "id": "bad-call",
                    "function": {"name": "exec_command", "arguments": arguments}}]}, "finish_reason": "tool_calls"}]}]
                with self.upstream(chunks) as (adapter, _):
                    events = self.request(adapter, tools=[{"type": "function", "name": "exec_command"}])
                self.assertEqual("response.failed", events[-1]["type"])
                self.assertIn("invalid JSON tool arguments", events[-1]["response"]["error"]["message"])
                self.assertNotIn("response.output_item.done", [e["type"] for e in events])

    def test_broken_saved_tool_history_can_continue_without_replaying_the_command(self):
        history = [
            {"role": "user", "content": "Update the game"},
            {"type": "function_call", "name": "exec_command", "call_id": "bad-call", "arguments": '{"cmd":"truncated'},
            {"type": "function_call_output", "call_id": "bad-call", "output": "Error parsing function call"},
            {"type": "function_call", "name": "exec_command", "call_id": "good-call", "arguments": '{"cmd":"pwd"}'},
            {"type": "function_call_output", "call_id": "good-call", "output": "/workspace"},
            {"role": "user", "content": "続けてください"},
        ]
        chunks = [{"choices": [{"delta": {"content": "続けます。"}, "finish_reason": "stop"}]}]
        with self.upstream(chunks) as (adapter, captured):
            events = self.request(adapter, input=history)
        body = captured[0][1]
        self.assertEqual("response.completed", events[-1]["type"])
        self.assertIn("It did not execute", body["messages"][1]["content"])
        self.assertNotIn("truncated", json.dumps(body))
        calls = [call for message in body["messages"] for call in message.get("tool_calls", [])]
        self.assertEqual(["good-call"], [call["id"] for call in calls])
        self.assertEqual({"cmd": "pwd"}, json.loads(calls[0]["function"]["arguments"]))
        outputs = [message["tool_call_id"] for message in body["messages"] if message["role"] == "tool"]
        self.assertEqual(["good-call"], outputs)
        self.assertEqual("続けてください", body["messages"][-1]["content"])
        self.assertEqual('{"cmd":"truncated', history[1]["arguments"])

    def test_private_transport_requires_its_own_token_and_rejects_browser_origins(self):
        with self.upstream([]) as (adapter, captured):
            for headers in ({}, {"Authorization": "Bearer wrong"},
                            {"Authorization": "Bearer " + adapter.token, "Origin": "https://example.com"}):
                request = urllib.request.Request(adapter.provider_source().base_url + "/responses",
                    data=b'{}', headers={"Content-Type": "application/json", **headers})
                with self.assertRaises(urllib.error.HTTPError) as raised:
                    urllib.request.urlopen(request, timeout=3)
                self.assertEqual(403, raised.exception.code)
            self.assertEqual([], captured)

    def test_cancellation_closes_upstream_even_during_reasoning_or_prefill(self):
        cancelled = threading.Event()
        stop = threading.Event()

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                self.rfile.read(int(self.headers["Content-Length"]))
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.end_headers()
                try:
                    while not stop.wait(0.02):
                        self.wfile.write(b": waiting for prefill\n\n")
                        self.wfile.flush()
                except OSError:
                    cancelled.set()

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
        thread.start()
        adapter = ChatResponsesAdapter(Source("lemonade", f"http://127.0.0.1:{server.server_port}/v1"), "selected-loom")
        try:
            source = adapter.provider_source()
            request = urllib.request.Request(source.base_url + "/responses",
                data=json.dumps({"model": "selected-loom", "input": "test", "stream": True}).encode(),
                headers={"Authorization": "Bearer " + source.api_key, "Content-Type": "application/json"})
            with urllib.request.urlopen(request, timeout=3) as response:
                response.readline()
            self.assertTrue(cancelled.wait(2), "Upstream kept generating after Codex disconnected")
        finally:
            stop.set()
            adapter.close()
            server.shutdown()
            server.server_close()
            thread.join()

    def test_custom_namespaced_tool_round_trip_with_real_tool_output(self):
        arguments = json.dumps({"input": "*** Begin Patch\n*** End Patch"})
        chunks = [{"choices": [{"delta": {"tool_calls": [{"index": 0, "id": "call-1", "type": "function",
                    "function": {"name": "functions.apply_patch", "arguments": arguments[:14]}}]}}]},
                  {"choices": [{"delta": {"tool_calls": [{"index": 0, "function": {"arguments": arguments[14:]}}]},
                                "finish_reason": "tool_calls"}]}]
        tools = [{"type": "namespace", "name": "functions", "tools": [
            {"type": "custom", "name": "apply_patch", "description": "Apply a patch"}]}]
        with self.upstream(chunks) as (adapter, captured):
            events = self.request(adapter, tools=tools)
        call = events[-1]["response"]["output"][0]
        self.assertEqual("custom_tool_call", call["type"])
        self.assertEqual("functions", call["namespace"])
        self.assertEqual("apply_patch", call["name"])
        self.assertEqual("*** Begin Patch\n*** End Patch", call["input"])
        body, _ = chat_request({"model": "selected-loom", "tools": tools, "input": [
            {"role": "user", "content": "Create a file"}, call,
            {"type": "custom_tool_call_output", "call_id": "call-1", "output": "Success"}]})
        self.assertEqual("call-1", body["messages"][-1]["tool_call_id"])
        self.assertEqual("Success", body["messages"][-1]["content"])
        self.assertEqual("functions.apply_patch", body["messages"][-2]["tool_calls"][0]["function"]["name"])
        self.assertEqual("functions.apply_patch", captured[0][1]["tools"][0]["function"]["name"])

    def test_input_images_and_assistant_history_use_chat_content_types(self):
        body, _ = chat_request({"model": "selected-loom", "input": [
            {"role": "developer", "content": [{"type": "input_text", "text": "Use Japanese"}]},
            {"role": "assistant", "content": [{"type": "output_text", "text": "前の回答"}]},
            {"role": "user", "content": [{"type": "input_text", "text": "見て"},
                {"type": "input_image", "image_url": "data:image/png;base64,YQ=="}]}]})
        self.assertEqual("system", body["messages"][0]["role"])
        self.assertEqual("前の回答", body["messages"][1]["content"])
        self.assertEqual("image_url", body["messages"][2]["content"][1]["type"])

    def test_screenshot_history_is_bounded_without_changing_saved_turns_or_tool_calls(self):
        history = [{"role": "user", "content": "ゲームを修正してください"}]
        urls = []
        for i in range(9):
            if i == 4:
                attachments = ["data:image/png;base64,attachment-1", "data:image/png;base64,attachment-2"]
                history.append({"role": "user", "content": [
                    {"type": "input_text", "text": "この2枚を参考にしてください"},
                    *[{"type": "input_image", "image_url": url} for url in attachments]]})
                urls.extend(attachments)
            url = f"data:image/png;base64,screenshot-{i}"
            urls.append(url)
            history.extend([
                {"type": "function_call", "name": "view_image", "call_id": f"image-{i}",
                 "arguments": json.dumps({"path": f"/workspace/screenshot-{i}.png"})},
                {"type": "function_call_output", "call_id": f"image-{i}", "output": [
                    {"type": "input_text", "text": f"Screenshot {i}"},
                    {"type": "input_image", "image_url": url}]}])
        history.append({"role": "user", "content": "完成しましたか"})
        saved = json.dumps(history, ensure_ascii=False)
        chunks = [{"choices": [{"delta": {"content": "続けます。"}, "finish_reason": "stop"}]}]
        with self.upstream(chunks, max_request_images=8) as (adapter, captured):
            events = self.request(adapter, input=history)
        messages = captured[0][1]["messages"]
        retained = [p["image_url"]["url"] for m in messages if isinstance(m["content"], list)
                    for p in m["content"] if p["type"] == "image_url"]
        self.assertEqual("response.completed", events[-1]["type"])
        self.assertEqual(urls[3:], retained)
        self.assertEqual(8, len(retained))
        self.assertEqual([f"image-{i}" for i in range(9)],
                         [m["tool_call_id"] for m in messages if m["role"] == "tool"])
        self.assertEqual([f"image-{i}" for i in range(9)],
                         [c["id"] for m in messages for c in m.get("tool_calls", [])])
        self.assertIn("Earlier image omitted", json.dumps(messages[2]))
        self.assertIn("Screenshot 0", json.dumps(messages[2]))
        self.assertEqual("完成しましたか", messages[-1]["content"])
        self.assertEqual(saved, json.dumps(history, ensure_ascii=False))
        unlimited, _ = chat_request({"model": "selected-loom", "input": history})
        self.assertEqual(11, sum(p["type"] == "image_url" for m in unlimited["messages"]
                                if isinstance(m["content"], list) for p in m["content"]))

    def test_current_attachments_and_entire_latest_image_result_are_preserved(self):
        image = lambda name: {"type": "input_image", "image_url": f"data:image/png;base64,{name}"}
        history = [
            {"role": "user", "content": [image(f"old-{i}") for i in range(6)]},
            {"role": "user", "content": [image("current")]},
            {"type": "function_call_output", "call_id": "latest", "output": [image(f"latest-{i}") for i in range(3)]},
        ]
        body, _ = chat_request({"model": "selected-loom", "input": history}, max_request_images=4)
        self.assertFalse(any(p["type"] == "image_url" for p in body["messages"][0]["content"]))
        self.assertEqual("data:image/png;base64,current", body["messages"][1]["content"][0]["image_url"]["url"])
        self.assertEqual(3, len(body["messages"][2]["content"]))
        with self.assertRaisesRegex(ValueError, "3枚"):
            chat_request({"model": "selected-loom", "input": history}, max_request_images=3)

    def test_excess_current_images_are_rejected_as_400_without_sending_to_upstream(self):
        images = [{"type": "input_image", "image_url": f"data:image/png;base64,{i}"} for i in range(9)]
        with self.upstream([], max_request_images=8) as (adapter, captured):
            with self.assertRaises(urllib.error.HTTPError) as raised:
                self.request(adapter, input=[{"role": "user", "content": images}])
            self.assertEqual(400, raised.exception.code)
            error = json.loads(raised.exception.read())["error"]
            self.assertEqual("invalid_request_error", error["type"])
            self.assertIn("8枚", error["message"])
            self.assertEqual([], captured)

    def test_image_limit_does_not_change_text_only_requests_and_requires_positive_integer(self):
        request = {"model": "selected-loom", "input": "こんにちは"}
        self.assertEqual(chat_request(request), chat_request(request, max_request_images=8))
        for value in (0, -1, True, 1.5, "8"):
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, "positive integer"):
                chat_request(request, max_request_images=value)

    def test_upstream_status_is_preserved_instead_of_retryable_502(self):
        message = "image input: total image tokens (8368) exceed per-request limit (8192)"
        for status in (400, 413, 429, 503):
            with self.subTest(status=status), self.upstream({"error": {"message": message}}, status=status) as (adapter, captured):
                with self.assertRaises(urllib.error.HTTPError) as raised:
                    self.request(adapter)
                self.assertEqual(status, raised.exception.code)
                self.assertEqual(message, json.loads(raised.exception.read())["error"]["message"])
                self.assertEqual(1, len(captured))

    def test_selected_model_cannot_be_changed_at_the_private_endpoint(self):
        with self.upstream([]) as (adapter, captured):
            with self.assertRaises(urllib.error.HTTPError):
                self.request(adapter, model="another-model")
            self.assertEqual([], captured)

    def test_non_streaming_completion_and_output_limit_status(self):
        chunks = [{"choices": [{"delta": {"content": "partial"}, "finish_reason": "length"}]}]
        with self.upstream(chunks) as (adapter, _):
            response = self.request(adapter, stream=False)
        self.assertEqual("incomplete", response["status"])
        self.assertEqual("max_output_tokens", response["incomplete_details"]["reason"])

    def test_gpu_admission_blocks_other_workloads_but_counts_own_loom_memory(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            (path / "mem_info_vram_total").write_text(str(32768 * 1048576))
            (path / "mem_info_vram_used").write_text(str(29000 * 1048576))
            guard = {"gpu_memory_guard": {"device": directory, "required_free_mib": 28000}}
            source = Source("lemonade", "http://127.0.0.1:13305/api/v1")
            health = {"all_models_loaded": [{"model_name": "selected-loom", "recipe": "loom",
                "backend_alive": True, "backend_url": "http://127.0.0.1:8001/v1"}]}
            for own_mib in (128, 28000):
                status = {"server": {"resources": {"pools": [{"memory": {"retained": {"committed_bytes": own_mib * 1048576}}}]}}}
                responses = [io.BytesIO(json.dumps(x).encode()) for x in (health, status)]
                with patch("sources.urllib.request.urlopen", side_effect=responses):
                    if own_mib == 128:
                        with self.assertRaisesRegex(SourceError, "GPUメモリが不足"):
                            validate_gpu_admission(guard, source, "selected-loom")
                    else:
                        validate_gpu_admission(guard, source, "selected-loom")


if __name__ == "__main__":
    unittest.main()
