"""Private, stateless Responses transport for a selected Chat Completions model."""
from __future__ import annotations

from dataclasses import replace
from copy import deepcopy
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import hmac
import json
import secrets
import select
import socket
import threading
import time
import urllib.error
import urllib.request
import uuid

MAX_BODY = 8 * 1024 * 1024


def content_parts(content):
    if content is None or isinstance(content, str):
        return content or ""
    parts = []
    for part in content:
        kind = part.get("type")
        if kind in ("text", "input_text", "output_text"):
            parts.append({"type": "text", "text": part["text"]})
        elif kind in ("input_image", "image_url"):
            image = part.get("image_url")
            image = image if isinstance(image, dict) else {"url": image}
            if not image.get("url"):
                raise ValueError("Image input requires an image_url.")
            if "detail" in part:
                image = {**image, "detail": part["detail"]}
            parts.append({"type": "image_url", "image_url": image})
        elif kind == "refusal":
            parts.append({"type": "text", "text": part.get("refusal", "")})
        else:
            raise ValueError(f"Unsupported Responses content: {kind}")
    if all(p["type"] == "text" for p in parts):
        return "".join(p["text"] for p in parts)
    return parts


def limit_image_history(messages, max_images):
    """Bound the inference copy of history without changing stored Codex turns."""
    if max_images is None:
        return
    if isinstance(max_images, bool) or not isinstance(max_images, int) or max_images < 1:
        raise ValueError("max_request_images must be a positive integer.")
    images = [(i, j) for i, message in enumerate(messages)
              if isinstance(message.get("content"), list)
              for j, part in enumerate(message["content"]) if part["type"] == "image_url"]
    if len(images) <= max_images:
        return
    current_user = next((i for i in range(len(messages) - 1, -1, -1)
                         if messages[i]["role"] == "user"), None)
    # Never silently discard the current attachments or any image in the newest
    # image-bearing result. Older screenshots can be reopened from their source.
    latest_images = images[-1][0]
    protected = {(i, j) for i, j in images if i in (current_user, latest_images)}
    if len(protected) > max_images:
        raise ValueError(f"この推論サーバーへ一度に送れる画像は{max_images}枚までです。"
                         "今回の添付画像や最新の画像結果を減らしてください。"
                         "過去の添付が多い場合は新しい会話で再送してください。")
    omitted = 0
    for i, j in images:
        if (i, j) in protected:
            continue
        messages[i]["content"][j] = {"type": "text", "text": (
            "[Earlier image omitted to fit the inference server's image budget. "
            "Reopen its source only if needed.]")}
        omitted += 1
        if len(images) - omitted <= max_images:
            break


def chat_request(request, *, max_request_images=None):
    if any(request.get(key) for key in ("previous_response_id", "conversation", "background")):
        raise ValueError("This transport requires stateless input with the full conversation.")
    messages, tools, names = [], [], {}
    if request.get("instructions"):
        messages.append({"role": "system", "content": content_parts(request["instructions"])})

    def tool_list(items, namespace=None):
        for tool in items:
            kind, name = tool["type"], tool.get("name")
            if kind == "namespace":
                tool_list(tool.get("tools", []), name)
                continue
            if kind not in ("function", "custom"):
                raise ValueError(f"Unsupported Responses tool: {kind}")
            flat = f"{namespace}.{name}" if namespace else name
            names[flat] = (kind, name, namespace)
            parameters = tool.get("parameters") or {"type": "object", "properties": {}}
            if kind == "custom":
                parameters = {"type": "object", "properties": {"input": {"type": "string"}},
                              "required": ["input"], "additionalProperties": False}
            tools.append({"type": "function", "function": {
                "name": flat, "description": tool.get("description", ""), "parameters": parameters}})

    tool_list(request.get("tools") or [])
    items = request.get("input")
    if isinstance(items, str):
        items = [{"role": "user", "content": items}]
    if not isinstance(items, list):
        raise ValueError("Responses input must be a string or an array.")
    rejected_calls = set()
    for item in items:
        kind = item.get("type", "message")
        if kind == "message":
            role = item["role"]
            if role not in ("system", "developer", "user", "assistant"):
                raise ValueError(f"Unsupported Responses role: {role}")
            messages.append({"role": "system" if role == "developer" else role,
                             "content": content_parts(item.get("content"))})
        elif kind in ("function_call", "custom_tool_call"):
            name = item["name"]
            if item.get("namespace"):
                name = item["namespace"] + "." + name
            arguments = item.get("arguments", "") if kind == "function_call" else json.dumps({"input": item["input"]})
            if kind == "function_call":
                try:
                    if not isinstance(json.loads(arguments), dict):
                        raise ValueError("Tool arguments must be an object.")
                except (ValueError, TypeError):
                    # Older Responses backends can persist a truncated call before
                    # closing the stream. Do not replay it into a chat template or
                    # invent an executable command to repair its JSON.
                    rejected_calls.add(item["call_id"])
                    messages.append({"role": "assistant", "content": (
                        f"A previous {name} tool call was rejected because its JSON arguments were incomplete or invalid. "
                        "It did not execute. Read the current files before continuing with smaller, complete tool calls.")})
                    continue
            call = {"id": item["call_id"], "type": "function",
                    "function": {"name": name, "arguments": arguments}}
            if not messages or messages[-1]["role"] != "assistant":
                messages.append({"role": "assistant", "content": ""})
            messages[-1].setdefault("tool_calls", []).append(call)
        elif kind in ("function_call_output", "custom_tool_call_output"):
            if item["call_id"] in rejected_calls:
                continue
            messages.append({"role": "tool", "tool_call_id": item["call_id"],
                             "content": content_parts(item.get("output"))})
        elif kind == "reasoning":
            # Only actual assistant text and tool results belong in chat history;
            # opaque reasoning from another protocol is not a user message.
            continue
        else:
            raise ValueError(f"Unsupported Responses input item: {kind}")
    limit_image_history(messages, max_request_images)
    body = {"model": request["model"], "messages": messages, "stream": True,
            "stream_options": {"include_usage": True}}
    for key in ("temperature", "top_p", "parallel_tool_calls"):
        if key in request:
            body[key] = request[key]
    if "max_output_tokens" in request:
        body["max_tokens"] = request["max_output_tokens"]
    effort = (request.get("reasoning") or {}).get("effort")
    if effort:
        body["reasoning_effort"] = effort
    if tools:
        body["tools"] = tools
    choice = request.get("tool_choice")
    if choice:
        if isinstance(choice, dict):
            name = choice["name"]
            if choice.get("namespace"):
                name = choice["namespace"] + "." + name
            choice = {"type": "function", "function": {"name": name}}
        body["tool_choice"] = choice
    return body, names


def sse_data(response, progress=None):
    pending = []
    for raw in response:
        if progress:
            progress()
        line = raw.decode("utf-8").rstrip("\r\n")
        if line.startswith("data:"):
            pending.append(line[5:].lstrip())
        elif not line and pending:
            yield "\n".join(pending)
            pending.clear()
    if pending:
        yield "\n".join(pending)


class ResponseEvents:
    def __init__(self, model, names):
        self.names = names
        self.response = {"id": "resp_" + uuid.uuid4().hex, "object": "response",
                         "created_at": int(time.time()), "model": model, "status": "in_progress",
                         "output": [], "error": None, "incomplete_details": None, "usage": None}
        self.sequence = 0
        self.message = None
        self.calls = {}
        self.finish_reason = None

    def event(self, kind, **fields):
        value = {"type": kind, "sequence_number": self.sequence, **fields}
        self.sequence += 1
        return value

    def start(self):
        return [self.event("response.created", response=self.response),
                self.event("response.in_progress", response=self.response)]

    def add(self, item):
        index = len(self.response["output"])
        self.response["output"].append(item)
        return index, self.event("response.output_item.added", output_index=index, item=deepcopy(item))

    def consume(self, chunk):
        if chunk.get("error"):
            error = chunk["error"]
            raise ValueError(error.get("message", "Upstream generation failed."))
        if chunk.get("usage"):
            usage = chunk["usage"]
            self.response["usage"] = {"input_tokens": usage.get("prompt_tokens", 0),
                                      "output_tokens": usage.get("completion_tokens", 0),
                                      "total_tokens": usage.get("total_tokens", 0)}
            for source, target in (("prompt_tokens_details", "input_tokens_details"),
                                   ("completion_tokens_details", "output_tokens_details")):
                if source in usage:
                    self.response["usage"][target] = usage[source]
        events = []
        for choice in chunk.get("choices", []):
            delta = choice.get("delta") or {}
            text = delta.get("content")
            if text:
                if self.message is None:
                    item = {"id": "msg_" + uuid.uuid4().hex, "type": "message", "role": "assistant",
                            "status": "in_progress", "content": []}
                    index, added = self.add(item)
                    self.message = (index, item)
                    events.append(added)
                    item["content"].append({"type": "output_text", "text": "", "annotations": []})
                    events.append(self.event("response.content_part.added", item_id=item["id"],
                                             output_index=index, content_index=0, part=item["content"][0].copy()))
                index, item = self.message
                item["content"][0]["text"] += text
                events.append(self.event("response.output_text.delta", item_id=item["id"],
                                         output_index=index, content_index=0, delta=text, logprobs=[]))
            for call in delta.get("tool_calls", []):
                index = call["index"]
                record = self.calls.setdefault(index, {"id": "", "name": "", "arguments": ""})
                record["id"] += call.get("id") or ""
                function = call.get("function") or {}
                record["name"] += function.get("name") or ""
                record["arguments"] += function.get("arguments") or ""
            if choice.get("finish_reason"):
                self.finish_reason = choice["finish_reason"]
        return events

    def finish(self):
        if self.finish_reason not in ("stop", "tool_calls", "length"):
            raise ValueError("Upstream stream ended without a successful finish_reason.")
        if self.finish_reason == "length" and self.calls:
            raise ValueError("Upstream output limit interrupted a tool call.")
        events = []
        if self.message:
            index, item = self.message
            item["status"] = "completed"
            text = item["content"][0]["text"]
            events.extend([
                self.event("response.output_text.done", item_id=item["id"], output_index=index,
                           content_index=0, text=text, logprobs=[]),
                self.event("response.content_part.done", item_id=item["id"], output_index=index,
                           content_index=0, part=item["content"][0]),
                self.event("response.output_item.done", output_index=index, item=item)])
        for record in self.calls.values():
            if record["name"] not in self.names or not record["id"]:
                raise ValueError("Upstream returned an unknown or incomplete tool call.")
            kind, name, namespace = self.names[record["name"]]
            custom = kind == "custom"
            field = "input" if custom else "arguments"
            value = record["arguments"]
            if custom:
                value = json.loads(value)["input"]
                if not isinstance(value, str):
                    raise ValueError("A custom tool requires a text input.")
            else:
                try:
                    if not isinstance(json.loads(value), dict):
                        raise ValueError("Tool arguments must be an object.")
                except (ValueError, TypeError) as error:
                    raise ValueError("Upstream returned invalid JSON tool arguments. Use smaller, complete tool calls.") from error
            item = {"id": "call_" + uuid.uuid4().hex, "type": "custom_tool_call" if custom else "function_call",
                    "call_id": record["id"], "name": name, "status": "in_progress", field: ""}
            if namespace:
                item["namespace"] = namespace
            index, added = self.add(item)
            events.append(added)
            prefix = "response.custom_tool_call_input" if custom else "response.function_call_arguments"
            events.append(self.event(prefix + ".delta", item_id=item["id"], output_index=index, delta=value))
            item[field] = value
            item["status"] = "completed"
            events.append(self.event(prefix + ".done", item_id=item["id"], output_index=index, **{field: value}))
            events.append(self.event("response.output_item.done", output_index=index, item=item))
        self.response["status"] = "incomplete" if self.finish_reason == "length" else "completed"
        if self.finish_reason == "length":
            self.response["incomplete_details"] = {"reason": "max_output_tokens"}
        self.response["completed_at"] = int(time.time())
        events.append(self.event("response." + self.response["status"], response=self.response))
        return events

    def failed(self, message):
        self.response.update(status="failed", error={"code": "upstream_error", "message": message})
        return self.event("response.failed", response=self.response)


class ChatResponsesAdapter:
    def __init__(self, source, model, *, max_request_images=None):
        self.source, self.model = source, model
        self.token = secrets.token_urlsafe(32)
        adapter = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def json_response(self, status, value):
                data = json.dumps(value, ensure_ascii=False).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_POST(self):
                events = None
                streaming_started = False
                try:
                    if self.headers.get("Origin") or not hmac.compare_digest(
                            self.headers.get("Authorization", ""), "Bearer " + adapter.token):
                        self.close_connection = True
                        return self.json_response(403, {"error": {"message": "Forbidden"}})
                    if self.path != "/v1/responses":
                        self.close_connection = True
                        return self.json_response(404, {"error": {"message": "Not found"}})
                    length = int(self.headers.get("Content-Length", "0"))
                    if not 0 < length <= MAX_BODY:
                        raise ValueError("Invalid request size.")
                    request = json.loads(self.rfile.read(length))
                    if request.get("model") != adapter.model:
                        raise ValueError("The request must use the explicitly selected model.")
                    body, names = chat_request(request, max_request_images=max_request_images)
                    events = ResponseEvents(adapter.model, names)
                    headers = {"Content-Type": "application/json", "Accept": "text/event-stream"}
                    if adapter.source.api_key:
                        headers["Authorization"] = "Bearer " + adapter.source.api_key
                    upstream = urllib.request.Request(adapter.source.base_url + "/chat/completions",
                        data=json.dumps(body, ensure_ascii=False).encode(), headers=headers)

                    def send(event):
                        data = json.dumps(event, ensure_ascii=False).encode()
                        self.wfile.write(b"event: " + event["type"].encode() + b"\ndata: " + data + b"\n\n")
                        self.wfile.flush()

                    last_heartbeat = time.monotonic()

                    def progress():
                        nonlocal last_heartbeat
                        readable, _, _ = select.select([self.connection], [], [], 0)
                        if readable and not self.connection.recv(1, socket.MSG_PEEK):
                            raise BrokenPipeError("Codex closed its inference connection.")
                        if streaming_started and time.monotonic() - last_heartbeat >= 10:
                            self.wfile.write(b": lami-inference\n\n")
                            self.wfile.flush()
                            last_heartbeat = time.monotonic()

                    with urllib.request.urlopen(upstream, timeout=300) as response:
                        if request.get("stream"):
                            self.close_connection = True
                            self.send_response(200)
                            self.send_header("Content-Type", "text/event-stream")
                            self.send_header("Cache-Control", "no-cache")
                            self.send_header("Connection", "close")
                            self.end_headers()
                            streaming_started = True
                            for event in events.start():
                                send(event)
                        done = False
                        for data in sse_data(response, progress):
                            if data == "[DONE]":
                                done = True
                                break
                            for event in events.consume(json.loads(data)):
                                if streaming_started:
                                    send(event)
                        if not done:
                            raise ValueError("Upstream stream disconnected before [DONE].")
                        final = events.finish()
                        if streaming_started:
                            for event in final:
                                send(event)
                        else:
                            self.json_response(200, events.response)
                except (BrokenPipeError, ConnectionResetError):
                    self.close_connection = True
                except Exception as error:
                    self.close_connection = True
                    status = 502
                    if isinstance(error, urllib.error.HTTPError):
                        status = error.code
                        try:
                            detail = json.loads(error.read(MAX_BODY)).get("error", {})
                            message = detail.get("message", f"Lemonade HTTP {error.code}")
                        except (ValueError, AttributeError):
                            message = f"Lemonade HTTP {error.code}"
                    elif isinstance(error, (ValueError, OSError)):
                        message = str(error)
                        if isinstance(error, ValueError) and events is None:
                            status = 400
                    else:
                        message = "Lemonadeとの通信に失敗しました。"
                    try:
                        if streaming_started:
                            send(events.failed(message))
                        else:
                            kind = "invalid_request_error" if 400 <= status < 500 else "upstream_error"
                            self.json_response(status, {"error": {"message": message, "type": kind}})
                    except OSError:
                        pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
        self.thread.start()

    def provider_source(self):
        return replace(self.source, base_url=f"http://127.0.0.1:{self.server.server_port}/v1", api_key=self.token)

    def close(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)
