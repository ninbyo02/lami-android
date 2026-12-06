"""Authenticated OpenAI-compatible adapter for the locally installed Codex CLI.

Only the adapter listens on the LAN; Codex app-server uses private stdio.
No third-party Python packages are needed.
"""
from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import queue
import signal
import socket
import sqlite3
import subprocess
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from sources import SourceError, codex_arguments, model_context, resolve_source
from artifacts import has_unexecuted_tool_call, html_downloads, html_snapshot
from verify_html import verify_html

MAX_BODY = 8 * 1024 * 1024
BASE_INSTRUCTIONS = (
    "You are Codex, a coding agent running on the user's PC. The selected local model "
    "provides your reasoning. Use the provided tools to inspect files, edit code, and run "
    "commands when requested. Make real tool calls; never claim work was executed without "
    "a successful tool result. Continue after each tool result until the task is complete. "
    "Work in the configured workspace. Report failures honestly. Reply concisely in Japanese."
)
INSTRUCTIONS = (
    "You are the user's installed PC Codex, accessed from LAMI on Android. "
    "Use Japanese unless the user requests another language. Work in the configured "
    "workspace. Execute requested work and report actual results. For a standalone "
    "HTML program, write the complete standalone HTML file with inline CSS and JavaScript "
    "using actual tools, including after revisions. The bridge attaches the saved file "
    "for download, so do not transcribe the entire source into your answer. Give its filename "
    "and a concise summary. Use only tools actually provided (such as exec_command); never "
    "write <tool_call>, <function=write>, or <parameter=> markup in an assistant message. "
    "Before revising a file, read its current on-disk contents: it may have been updated "
    "outside this conversation. Do not assume a previous tool request was applied. "
    "When .lami/check_html.py exists in the workspace, run python3 .lami/check_html.py "
    "FILE.html --screenshots .lami/qa and fix reported errors before finishing."
)
RETRY_TOOL_CALL = (
    "Your previous assistant message contained unexecuted <tool_call>/<function=write> markup. "
    "That was plain text, not an executed tool call. Inspect the actual files and finish the "
    "user's requested changes using the provided exec_command tool (or actual apply_patch tool). "
    "Do not assume the script was applied. Do not repeat XML tool markup or transcribe the "
    "whole HTML. Save the complete HTML file, validate it, then give the filename and result."
)


class BridgeError(Exception):
    pass


def input_items(messages):
    if not isinstance(messages, list) or not messages:
        raise BridgeError("messagesにはユーザーの依頼が必要です。")
    items = []
    for message in messages:
        if not isinstance(message, dict) or message.get("role") not in ("user", "system", "developer", "assistant"):
            raise BridgeError("未対応のメッセージ形式です。")
        content = message.get("content")
        if isinstance(content, str):
            if content.strip():
                text = content if len(messages) == 1 else f"[{message['role']}]\n{content}"
                items.append({"type": "text", "text": text})
        elif isinstance(content, list):
            for part in content:
                if not isinstance(part, dict):
                    raise BridgeError("未対応の添付形式です。")
                if part.get("type") == "text" and isinstance(part.get("text"), str):
                    items.append({"type": "text", "text": part["text"]})
                elif part.get("type") == "image_url":
                    image = part.get("image_url")
                    url = image.get("url", "") if isinstance(image, dict) else ""
                    if not isinstance(url, str) or not url.startswith(("data:image/png;base64,", "data:image/jpeg;base64,", "data:image/webp;base64,")):
                        raise BridgeError("画像は端末から添付してください。")
                    items.append({"type": "image", "url": url})
                else:
                    raise BridgeError("Codexへの添付はテキストと画像に対応しています。")
        else:
            raise BridgeError("メッセージの本文がありません。")
    if not items:
        raise BridgeError("依頼を入力してください。")
    return items


class Rpc:
    def __init__(self, config, source, model, context):
        runtime = Path(config["state_dir"])
        codex_home = runtime / "local-providers" / source.name
        codex_home.mkdir(parents=True, exist_ok=True)
        env = os.environ.copy()
        # These are child Codex runtime settings; the desktop user's configuration is untouched.
        env["CODEX_HOME"] = str(codex_home)
        env.pop("OPENAI_API_KEY", None)
        env.pop("OPENAI_BASE_URL", None)
        env.pop("LAMI_CODEX_LOCAL_KEY", None)
        if source.api_key:
            env["LAMI_CODEX_LOCAL_KEY"] = source.api_key
        for name, directory in {"TMPDIR": "tmp", "XDG_CACHE_HOME": "cache", "XDG_CONFIG_HOME": "config", "XDG_STATE_HOME": "state"}.items():
            path = runtime / directory
            path.mkdir(exist_ok=True)
            env[name] = str(path)
        argv = ["/usr/bin/python3", str(Path(__file__).with_name("sandbox_runner.py")),
                config["workspace"], str(runtime), "--", *codex_arguments(config["codex"], source, model, context)]
        self.process = subprocess.Popen(
            argv, cwd=config["workspace"], stdin=subprocess.PIPE,
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
            encoding="utf-8", start_new_session=True, env=env,
        )
        self.events = queue.Queue()
        self.next_id = 0
        self.active_turn = None
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        try:
            for line in self.process.stdout:
                try:
                    self.events.put(json.loads(line))
                except ValueError:
                    self.events.put({"error": {"message": "Codexから不正な応答を受信しました。"}})
        finally:
            self.events.put(None)

    def send(self, method, params, *, notification=False):
        value = {"method": method, "params": params}
        if not notification:
            self.next_id += 1
            value["id"] = self.next_id
        self.process.stdin.write(json.dumps(value, ensure_ascii=False) + "\n")
        self.process.stdin.flush()
        return value.get("id")

    def receive(self, deadline, heartbeat):
        while time.monotonic() < deadline:
            try:
                value = self.events.get(timeout=0.5)
            except queue.Empty:
                heartbeat()
                continue
            if value is None:
                raise BridgeError("PCのCodexとの接続が終了しました。")
            if value.get("error"):
                raise BridgeError(str(value["error"].get("message", "Codexエラー")))
            if "id" in value and "method" in value:
                # Approval never grants broader permissions than the configured workspace.
                self.process.stdin.write(json.dumps({"id": value["id"], "error": {
                    "code": -32601, "message": "This LAMI connection cannot grant additional permissions."
                }}) + "\n")
                self.process.stdin.flush()
                continue
            return value
        raise BridgeError("Codexの実行時間が上限に達しました。")

    def call(self, method, params, deadline, heartbeat):
        request_id = self.send(method, params)
        while True:
            value = self.receive(deadline, heartbeat)
            if value.get("id") == request_id:
                return value.get("result", {})

    def close(self):
        if self.process.poll() is None:
            try:
                if self.active_turn:
                    self.send("turn/interrupt", self.active_turn)
                self.process.stdin.close()
                self.process.wait(timeout=5)
            except (OSError, subprocess.TimeoutExpired):
                try:
                    os.killpg(self.process.pid, signal.SIGTERM)
                    self.process.wait(timeout=3)
                except (ProcessLookupError, subprocess.TimeoutExpired):
                    if self.process.poll() is None:
                        os.killpg(self.process.pid, signal.SIGKILL)
                        self.process.wait()
        self.process.stdout.close()


class Bridge:
    def __init__(self, config):
        self.config = config
        self.lock = threading.Lock()
        self.db = Path(config["state_dir"]) / "sessions.sqlite3"
        self.db.parent.mkdir(parents=True, exist_ok=True)
        with sqlite3.connect(self.db) as db:
            db.execute("CREATE TABLE IF NOT EXISTS sessions (conversation TEXT PRIMARY KEY, thread TEXT NOT NULL)")

    def run(self, payload, emit, heartbeat):
        source = resolve_source(self.config, payload)
        model = payload["model"]
        context = model_context(source, model)
        if payload.get("tools"):
            raise BridgeError("この接続ではPCのCodexがツールを実行します。")
        items = input_items(payload.get("messages"))
        user = payload.get("user")
        if user is not None and (not isinstance(user, str) or not 1 <= len(user) <= 256):
            raise BridgeError("会話IDが不正です。")
        key = hashlib.sha256(json.dumps(["local-v1", user, source.name, source.base_url, model]).encode()).hexdigest() if user else None
        before = html_snapshot(self.config["workspace"], complete_only=False)
        rpc = Rpc(self.config, source, model, context)
        deadline = time.monotonic() + self.config.get("timeout_seconds", 1800)
        try:
            rpc.call("initialize", {"clientInfo": {"name": "lami_pc_bridge", "version": "0.1.0"}}, deadline, heartbeat)
            rpc.send("initialized", {}, notification=True)
            params = {
                "cwd": self.config["workspace"],
                "approvalPolicy": "never", "developerInstructions": INSTRUCTIONS,
                "baseInstructions": BASE_INSTRUCTIONS,
                "model": model, "modelProvider": source.provider_id,
            }
            thread = None
            if key:
                with sqlite3.connect(self.db) as db:
                    row = db.execute("SELECT thread FROM sessions WHERE conversation=?", (key,)).fetchone()
                    if row:
                        thread = row[0]
            if thread:
                rpc.call("thread/resume", {**params, "threadId": thread, "excludeTurns": True}, deadline, heartbeat)
            else:
                result = rpc.call("thread/start", {**params, "ephemeral": not bool(key)}, deadline, heartbeat)
                thread = result["thread"]["id"]
                if key:
                    with sqlite3.connect(self.db) as db:
                        db.execute("INSERT INTO sessions VALUES (?,?)", (key, thread))
            answers, rejected = [], []
            def publish(text):
                if text:
                    if answers:
                        emit("\n\n")
                    emit(text)
                    answers.append(text)

            for attempt in range(3):
                result = rpc.call("turn/start", {"threadId": thread, "input": items,
                    "sandboxPolicy": {"type": "externalSandbox", "networkAccess": "enabled"}}, deadline, heartbeat)
                turn = result["turn"]["id"]
                rpc.active_turn = {"threadId": thread, "turnId": turn}
                pending, completed = {}, set()
                malformed = False

                def finish_item(item, text):
                    nonlocal malformed
                    if item in completed:
                        return
                    completed.add(item)
                    if has_unexecuted_tool_call(text):
                        malformed = True
                        rejected.append(text)
                    else:
                        publish(text)

                while True:
                    event = rpc.receive(deadline, heartbeat)
                    method, p = event.get("method"), event.get("params", {})
                    if p.get("threadId") not in (None, thread):
                        continue
                    if method == "item/agentMessage/delta":
                        item = p["itemId"]
                        pending[item] = pending.get(item, "") + p["delta"]
                    elif method == "item/completed" and p.get("item", {}).get("type") == "agentMessage":
                        item = p["item"]["id"]
                        finish_item(item, p["item"].get("text", pending.get(item, "")))
                    elif method == "turn/completed":
                        if p["turn"]["id"] != turn:
                            continue
                        rpc.active_turn = None
                        if p["turn"]["status"] != "completed":
                            error = p["turn"].get("error") or {}
                            raise BridgeError(error.get("message", "Codexの処理が完了しませんでした。"))
                        for item, text in pending.items():
                            finish_item(item, text)
                        break

                if malformed and attempt < 2:
                    publish("編集をやり直しています…")
                    items = [{"type": "text", "text": RETRY_TOOL_CALL}]
                    continue
                changed = {name: contents for name, contents in html_snapshot(self.config["workspace"], complete_only=False).items()
                           if before.get(name, (None,))[0] != contents[0] and
                           not any(part in name.lower() for part in (".backup.", ".bak.", ".before-"))}
                invalid = {}
                for name in changed:
                    heartbeat()
                    errors = verify_html(Path(self.config["workspace"]) / name, self.config.get("html_validation"),
                        sandbox=(self.config["workspace"], self.config["state_dir"]), heartbeat=heartbeat)
                    if errors:
                        invalid[name] = errors
                if invalid and attempt < 2 and not malformed:
                    publish("HTMLの検証で問題が見つかったため、修正しています…")
                    items = [{"type": "text", "text": "The saved HTML failed validation. Read the actual files, fix these errors using real tools, "
                        "and save the complete file again. Do not just explain a fix. Do not output the whole source.\n" +
                        json.dumps(invalid, ensure_ascii=False)[:6000]}]
                    continue
                if malformed:
                    publish("修正を完了できませんでした。編集指示が実行されなかったため、今回の変更は反映済みとして扱えません。")
                elif invalid:
                    publish("HTMLの検証が完了しませんでした。今回の修正を完成版としてダウンロードすることはできません。")
                elif not answers and changed:
                    publish("保存したHTMLファイルを確認しました。")
                if not answers:
                    raise BridgeError("Codexから回答がありませんでした。")
                attachment = html_downloads(self.config["workspace"], before, "\n\n".join(answers),
                    incomplete=malformed or bool(invalid), references="\n".join(rejected) + "\n" + "\n".join(invalid),
                    invalid_names=invalid)
                if attachment:
                    emit(attachment)
                return
        finally:
            rpc.close()


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        # Do not log prompts, credentials, file contents, or URL queries.
        print(f"{self.client_address[0]} {self.command} {self.path.split('?')[0]}", flush=True)

    def json_response(self, status, value):
        body = json.dumps(value, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)
        self.close_connection = True

    def authorized(self):
        expected = "Bearer " + self.server.bridge.config["token"]
        if self.headers.get("Origin"):
            self.json_response(403, {"error": {"message": "Browser origins are not supported."}})
            return False
        if not hmac.compare_digest(self.headers.get("Authorization", "").encode(), expected.encode()):
            self.json_response(401, {"error": {"message": "Codex（PC）の接続キーを確認してください。"}})
            return False
        return True

    def do_GET(self):
        if not self.authorized():
            return
        if self.path == "/health":
            self.json_response(200, {"status": "ok", "backend": "installed-codex", "sources": list(self.server.bridge.config.get("sources", {}))})
        elif self.path == "/v1/models":
            self.json_response(200, {"object": "list", "data": [], "execution_service": "codex"})
        else:
            self.json_response(404, {"error": {"message": "Not found"}})

    def do_POST(self):
        if not self.authorized():
            return
        if self.path != "/v1/chat/completions":
            self.json_response(404, {"error": {"message": "Not found"}})
            return
        try:
            self.connection.settimeout(20)
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= MAX_BODY or self.headers.get("Transfer-Encoding"):
                raise BridgeError("依頼が空か、添付ファイルが大きすぎます。")
            raw = self.rfile.read(length)
            if len(raw) != length:
                raise BridgeError("依頼の受信に失敗しました。")
            payload = json.loads(raw)
            if not isinstance(payload, dict):
                raise BridgeError("依頼の形式が不正です。")
            input_items(payload.get("messages"))
            resolve_source(self.server.bridge.config, payload)
            if payload.get("tools"):
                raise BridgeError("CodexモードではPC側のツールを使用します。")
        except (ValueError, BridgeError, OSError) as error:
            self.json_response(400, {"error": {"message": str(error)}})
            return
        bridge = self.server.bridge
        if not bridge.lock.acquire(blocking=False):
            self.json_response(409, {"error": {"message": "PCのCodexが実行中です。完了後に送信してください。"}})
            return
        streaming = payload.get("stream", False)
        identity = "chatcmpl-" + uuid.uuid4().hex
        created = int(time.time())
        last_heartbeat = time.monotonic()
        answer = []

        def event(value):
            self.wfile.write(("data: " + json.dumps(value, ensure_ascii=False) + "\n\n").encode())
            self.wfile.flush()

        def emit(text):
            answer.append(text)
            if streaming:
                event({"id": identity, "object": "chat.completion.chunk", "created": created, "model": payload["model"],
                       "choices": [{"index": 0, "delta": {"content": text}, "finish_reason": None}]})

        def heartbeat():
            nonlocal last_heartbeat
            # Check peer closure even while Codex is executing a tool.
            readable, _, _ = __import__("select").select([self.connection], [], [], 0)
            if readable and not self.connection.recv(1, socket.MSG_PEEK):
                raise BrokenPipeError("client disconnected")
            if streaming and time.monotonic() - last_heartbeat >= 10:
                self.wfile.write(b": codex-pc\n\n")
                self.wfile.flush()
                last_heartbeat = time.monotonic()

        try:
            if streaming:
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Cache-Control", "no-cache")
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.flush()
                self.close_connection = True
            bridge.run(payload, emit, heartbeat)
            if streaming:
                event({"id": identity, "object": "chat.completion.chunk", "created": created, "model": payload["model"],
                       "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]})
                self.wfile.write(b"data: [DONE]\n\n")
                self.wfile.flush()
            else:
                self.json_response(200, {"id": identity, "object": "chat.completion", "model": payload["model"],
                    "choices": [{"index": 0, "message": {"role": "assistant", "content": "".join(answer)}, "finish_reason": "stop"}]})
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception as error:
            print(f"Codex request failed: {type(error).__name__}", flush=True)
            message = str(error) if isinstance(error, (BridgeError, SourceError)) else "PCのCodexとの通信に失敗しました。"
            try:
                if streaming:
                    event({"error": {"message": message}})
                else:
                    self.json_response(502, {"error": {"message": message}})
            except OSError:
                pass
        finally:
            bridge.lock.release()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, required=True)
    args = parser.parse_args()
    os.umask(0o077)
    config = json.loads(args.config.read_text())
    if len(config.get("token", "")) < 32:
        raise SystemExit("A private connection token of at least 32 characters is required")
    if not Path(config["workspace"]).is_dir():
        raise SystemExit("The configured Codex workspace does not exist")
    server = ThreadingHTTPServer((config.get("host", "127.0.0.1"), config.get("port", 18081)), Handler)
    server.daemon_threads = True
    server.bridge = Bridge(config)
    print(f"LAMI Codex bridge listening on {server.server_address[0]}:{server.server_address[1]}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
