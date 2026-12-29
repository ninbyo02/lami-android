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
import re
import signal
import socket
import sqlite3
import subprocess
import tempfile
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from sources import Source, SourceError, canonical_url, codex_arguments, model_context, resolve_source, validate_gpu_admission
from chat_responses import ChatResponsesAdapter
from execution import BridgeError, ExecutionBudget, ReadLoopGuard, RECOVER_READ_LOOP
from artifacts import checked_html, has_unexecuted_tool_call, html_downloads, html_snapshot, is_html_backup, read_html_bytes
from html_revisions import HtmlRevisionError, HtmlRevisions, conversation_key
from verify_html import verify_html
from yasakani_checkpoint import Checkpoint
from yasakani_work import WorkState, UnloadPending, RECOVERY_INSTRUCTION
from siwc_development import CAPABILITIES_PATH, RouteUnavailable, capabilities, require_registered_route
from link_test_payment import LinkTestPayments

MAX_BODY = 8 * 1024 * 1024
HTML_ARTIFACT_PATH = re.compile(r"/v1/html-artifacts/([0-9a-f]{32})(?:/(latest|[1-9][0-9]{0,15}|restore))?")
OPAQUE_CONVERSATION = re.compile(
    r"(lami-chat-v2:[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})(?::live:(?:null|-?[0-9]+):-?[0-9]+)?"
)
LEGACY_CHAT_KEY_HEADER = "X-LAMI-Legacy-Chat-Key"
CONVERSATION_MIGRATION_PATH = "/v1/conversation-migration"
CLIENT_INFO = {"clientInfo": {"name": "lami_pc_bridge", "version": "0.1.0"}}
BASE_INSTRUCTIONS = (
    "You are Codex, a coding agent running on the user's PC. The selected local model "
    "provides your reasoning. Use the provided tools to inspect files, edit code, and run "
    "commands when requested. Make real tool calls; never claim work was executed without "
    "a successful tool result. Continue requested work until it is complete. If the latest "
    "user message only asks for progress, answer from confirmed results and identify remaining work. "
    "Work in the configured workspace. Report failures honestly. Reply concisely in Japanese."
)
INSTRUCTIONS = (
    "You are the user's installed PC Codex, accessed from LAMI on Android. "
    "Use Japanese unless the user requests another language. Work in the configured "
    "workspace. Execute requested work and report actual results. For a standalone "
    "HTML program, write the complete standalone HTML file with inline CSS and JavaScript "
    "using actual tools, including after revisions. The bridge attaches the saved file "
    "with its own download heading and records verified revisions. Edit the same path when revising; "
    "choose an unused path for a new program. Give the filename in a concise summary, without a download "
    "heading or the full source. Use only tools actually provided (such as exec_command); never "
    "write <tool_call>, <function=write>, or <parameter=> markup in an assistant message. "
    "Before revising a file, read its current on-disk contents: it may have been updated "
    "outside this conversation. Do not assume a previous tool request was applied. "
    "Keep each file edit small and each tool call complete. Split large rewrites into "
    "several edits instead of putting the entire program in one long command argument. "
    "Do not repeat unchanged file reads. Context compaction is not a new task: "
    "continue the next pending step from the summary instead of restarting inspection. "
    "Read only the relevant region, then make and validate one requested change at a time. "
    "For a progress-only request, answer promptly without resuming earlier edits or rerunning tests. "
    "After editing HTML, when .lami/check_html.py exists in the workspace, run python3 "
    ".lami/check_html.py FILE.html --screenshots .lami/qa and fix reported errors before finishing. "
    "On unchanged HTML, use a deterministic check or report intermittent results instead of "
    "rerunning the same browser test with slightly different delays."
)
RETRY_TOOL_CALL = (
    "Your previous assistant message contained unexecuted <tool_call>/<function=write> markup. "
    "That was plain text, not an executed tool call. Inspect the actual files and finish the "
    "user's requested changes using the provided exec_command tool (or actual apply_patch tool). "
    "Do not assume the script was applied. Do not repeat XML tool markup or transcribe the "
    "whole HTML. Save the complete HTML file, validate it, then give the filename and result."
)


def bridge_chat_key(user, *legacy_keys):
    opaque = OPAQUE_CONVERSATION.fullmatch(user) if user else None
    for key in legacy_keys:
        if key is not None and (opaque is None or not isinstance(key, str) or not re.fullmatch(r"[0-9a-f]{64}", key)):
            raise BridgeError("旧会話の照合キーが不正です。")
    return conversation_key(opaque[1] if opaque else user) if user else None


def legacy_session_suffix(source, model):
    # Match the original JSON serialization, including model names outside ASCII.
    return ", " + json.dumps([source.name, source.base_url, model])[1:]


def input_items(messages, *, resumed=False):
    if not isinstance(messages, list) or not messages:
        raise BridgeError("messagesにはユーザーの依頼が必要です。")
    if resumed:
        # The Codex thread already contains earlier user turns, tool results and
        # answers. Android sends its full chat history on every request; replaying
        # it here duplicates those turns and can restart an earlier failed task.
        users = [m for m in messages if isinstance(m, dict) and m.get("role") == "user"]
        if not users:
            raise BridgeError("messagesにはユーザーの依頼が必要です。")
        messages = [m for m in messages if isinstance(m, dict) and m.get("role") in ("system", "developer")] + [users[-1]]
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
    def __init__(self, config, source, model, context, *, work_fd=None):
        runtime = Path(config["state_dir"])
        codex_home = runtime / "local-providers" / source.name
        codex_home.mkdir(parents=True, exist_ok=True)
        env = os.environ.copy()
        # These are child Codex runtime settings; the desktop user's configuration is untouched.
        env["CODEX_HOME"] = str(codex_home)
        env.pop("OPENAI_API_KEY", None)
        env.pop("OPENAI_BASE_URL", None)
        env.pop("LAMI_CODEX_LOCAL_KEY", None)
        self.adapter = None
        setting = config.get("sources", {}).get(source.name, {})
        if model in setting.get("responses_via_chat_models", []):
            validate_gpu_admission(setting, source, model)
            self.adapter = ChatResponsesAdapter(source, model,
                max_request_images=setting.get("max_request_images"))
            source = self.adapter.provider_source()
        if source.api_key:
            env["LAMI_CODEX_LOCAL_KEY"] = source.api_key
        for name, directory in {"TMPDIR": "tmp", "XDG_CACHE_HOME": "cache", "XDG_CONFIG_HOME": "config", "XDG_STATE_HOME": "state"}.items():
            path = runtime / directory
            path.mkdir(exist_ok=True)
            env[name] = str(path)
        argv = ["/usr/bin/python3", str(Path(__file__).with_name("sandbox_runner.py")),
                config["workspace"], str(runtime), "--", *codex_arguments(config["codex"], source, model, context)]
        try:
            self.process = subprocess.Popen(
                argv, cwd=config["workspace"], stdin=subprocess.PIPE,
                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
                encoding="utf-8", start_new_session=True, env=env,
                pass_fds=(work_fd,) if work_fd is not None else (),
            )
        except Exception:
            if self.adapter:
                self.adapter.close()
            raise
        self.events = queue.Queue()
        self.next_id = 0
        self.active_turn = None
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        try:
            for line in self.process.stdout:
                try:
                    value = json.loads(line)
                    if not isinstance(value, dict):
                        raise ValueError("Expected a JSON-RPC object")
                    self.events.put(value)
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
        while True:
            deadline.check()
            # Token events can arrive continuously while assistant messages are
            # buffered. Keep the phone connection alive during active generation too.
            heartbeat()
            try:
                value = self.events.get(timeout=0.5)
            except queue.Empty:
                continue
            if value is None:
                raise BridgeError("PCのCodexとの接続が終了しました。")
            deadline.check()
            if value.get("error"):
                raise BridgeError(str(value["error"].get("message", "Codexエラー")))
            if "id" in value and "method" in value:
                # Approval never grants broader permissions than the configured workspace.
                self.process.stdin.write(json.dumps({"id": value["id"], "error": {
                    "code": -32601, "message": "This LAMI connection cannot grant additional permissions."
                }}) + "\n")
                self.process.stdin.flush()
                continue
            scope = value.get("params", {})
            active = getattr(self, "active_turn", None)
            if not active or (scope.get("threadId") in (None, active["threadId"]) and
                              scope.get("turnId") in (None, active["turnId"])):
                deadline.observe(value)
            return value

    def call(self, method, params, deadline, heartbeat):
        request_id = self.send(method, params)
        while True:
            value = self.receive(deadline, heartbeat)
            if value.get("id") == request_id:
                return value.get("result", {})

    def close(self, *, shutdown_timeout=5):
        if self.process.poll() is None:
            try:
                if self.active_turn:
                    self.send("turn/interrupt", self.active_turn)
                self.process.stdin.close()
                self.process.wait(timeout=shutdown_timeout)
            except (OSError, subprocess.TimeoutExpired):
                try:
                    os.killpg(self.process.pid, signal.SIGTERM)
                    self.process.wait(timeout=min(3, shutdown_timeout))
                except (ProcessLookupError, subprocess.TimeoutExpired):
                    if self.process.poll() is None:
                        os.killpg(self.process.pid, signal.SIGKILL)
                        self.process.wait()
        self.process.stdin.close()
        self.process.stdout.close()
        if self.adapter:
            self.adapter.close()


class Bridge:
    def __init__(self, config):
        self.config = config
        self.lock = threading.Lock()
        self.yasakani = config.get("yasakani_work")
        self.work = WorkState(self.yasakani["state_dir"]) if self.yasakani else None
        self.db = Path(config["state_dir"]) / "sessions.sqlite3"
        self.db.parent.mkdir(parents=True, exist_ok=True)
        with sqlite3.connect(self.db) as db:
            db.execute("CREATE TABLE IF NOT EXISTS sessions (conversation TEXT PRIMARY KEY, thread TEXT NOT NULL)")
            if self.work:
                Checkpoint.create_table(db)
        self.html_revisions = HtmlRevisions(self.db, config["workspace"])
        self.link_test = LinkTestPayments(self.db, config["link_test"]) if config.get("link_test") else None

    def check_codex_startup(self):
        # Use the normal sandbox and transport with isolated state and no model request.
        with tempfile.TemporaryDirectory(prefix="health-", dir=self.config["state_dir"]) as state:
            config = {"codex": self.config["codex"], "workspace": self.config["workspace"], "state_dir": state}
            deadline = ExecutionBudget({"timeout_seconds": 2})
            source = Source("health_check", "http://127.0.0.1:1/v1")
            rpc = Rpc(config, source, "health-check", 16384)
            try:
                result = rpc.call("initialize", CLIENT_INFO, deadline, lambda: None)
                if not isinstance(result, dict) or not result.get("userAgent"):
                    raise BridgeError("Codexの起動応答が不正です。")
            finally:
                rpc.close(shutdown_timeout=0.2)

    def model_release(self, payload):
        if self.work is None:
            raise BridgeError("このPCではYASAKANIのモデル解放が設定されていません。")
        action = payload.get("action")
        model = self.yasakani["model"]
        if action not in ("status", "unload") or payload.get("model", model) != model:
            raise BridgeError("このPCで設定済みのYASAKANIモデルを選択してください。")
        if action == "unload" and payload.get("model") != model:
            raise BridgeError("解放するモデルを指定してください。")
        source = resolve_source(self.config, {**payload, "model": model})
        if source.name != "openai_compatible" or source.base_url != canonical_url(self.yasakani["base_url"]):
            raise BridgeError("選択中の接続先はこのPCのYASAKANIと一致しません。")
        state = self.work.request_unload() if action == "unload" else self.work.unload_status()
        return {"model": model, "status": state["status"], "id": state.get("id")}

    def run(self, payload, emit, heartbeat, *, html_attachments=None):
        source = resolve_source(self.config, payload)
        if (self.work and source.base_url.rstrip("/") == self.yasakani["base_url"].rstrip("/")
                and payload["model"] == self.yasakani["model"]):
            try:
                with self.work.admit() as work_fd:
                    return self._run(payload, emit, heartbeat, source, work_fd=work_fd, html_attachments=html_attachments)
            except UnloadPending as error:
                raise BridgeError(str(error)) from error
        return self._run(payload, emit, heartbeat, source, html_attachments=html_attachments)

    def _run(self, payload, emit, heartbeat, source, *, work_fd=None, html_attachments=None):
        recoverable = work_fd is not None
        model = payload["model"]
        context = model_context(source, model)
        if payload.get("tools"):
            raise BridgeError("この接続ではPCのCodexがツールを実行します。")
        items = input_items(payload.get("messages"))
        user = payload.get("user")
        if user is not None and (not isinstance(user, str) or not 1 <= len(user) <= 256):
            raise BridgeError("会話IDが不正です。")
        key = hashlib.sha256(json.dumps(["local-v1", user, source.name, source.base_url, model]).encode()).hexdigest() if user else None
        selection = payload["lami_codex"]
        legacy_chat = selection.get("legacy_chat_key")
        legacy_session = selection.get("legacy_session_key")
        html_chat = bridge_chat_key(user, legacy_chat, legacy_session)
        if legacy_session is not None and selection.get("legacy_session_scope") != conversation_key(
            legacy_session_suffix(source, model)
        ):
            raise BridgeError("PCの推論接続先が変わりました。再送してください。")
        workspace = self.html_revisions.workspace
        before = html_snapshot(workspace, complete_only=False)
        deadline = ExecutionBudget(self.config)
        loop_guard = ReadLoopGuard(self.config["workspace"])
        checkpoint = None
        completed_run = False
        rpc_options = {"work_fd": work_fd} if recoverable else {}
        rpc = Rpc(self.config, source, model, context, **rpc_options)
        try:
            rpc.call("initialize", CLIENT_INFO, deadline, heartbeat)
            rpc.send("initialized", {}, notification=True)
            params = {
                "cwd": self.config["workspace"],
                "approvalPolicy": "never", "developerInstructions": INSTRUCTIONS,
                "baseInstructions": BASE_INSTRUCTIONS,
                "model": model, "modelProvider": source.provider_id,
            }
            if recoverable:
                params["developerInstructions"] += " " + RECOVERY_INSTRUCTION
            thread = None
            if key:
                with sqlite3.connect(self.db) as db:
                    if legacy_session is not None:
                        db.execute("INSERT OR IGNORE INTO sessions SELECT ?, thread FROM sessions WHERE conversation=?",
                                   (key, legacy_session))
                    row = db.execute("SELECT thread FROM sessions WHERE conversation=?", (key,)).fetchone()
                    if row:
                        thread = row[0]
            if thread:
                if recoverable:
                    checkpoint = Checkpoint(self.db, thread, self.config["workspace"])
                    recovery = checkpoint.begin()
                    if recovery:
                        params["developerInstructions"] += "\n" + recovery
                rpc.call("thread/resume", {**params, "threadId": thread, "excludeTurns": True}, deadline, heartbeat)
                items = input_items(payload.get("messages"), resumed=True)
            else:
                result = rpc.call("thread/start", {**params, "ephemeral": not bool(key)}, deadline, heartbeat)
                thread = result["thread"]["id"]
                if key:
                    with sqlite3.connect(self.db) as db:
                        db.execute("INSERT INTO sessions VALUES (?,?)", (key, thread))
                    if recoverable:
                        checkpoint = Checkpoint(self.db, thread, self.config["workspace"])
                        checkpoint.begin()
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
                if checkpoint:
                    checkpoint.start_turn(turn)
                pending, completed = {}, set()
                phases = {}
                checked = {}
                malformed = False
                report = ""
                last_unclassified_answer = ""

                def finish_item(item, text, phase=None):
                    nonlocal malformed, report, last_unclassified_answer
                    if item in completed:
                        return
                    completed.add(item)
                    if has_unexecuted_tool_call(text):
                        malformed = True
                        rejected.append(text)
                    else:
                        publish(text)
                        if text.strip():
                            if phase == "final_answer":
                                report = text
                            elif phase is None:
                                last_unclassified_answer = text

                while True:
                    event = rpc.receive(deadline, heartbeat)
                    method, p = event.get("method"), event.get("params", {})
                    if p.get("threadId") not in (None, thread):
                        continue
                    if p.get("turnId") not in (None, turn):
                        continue
                    if checkpoint and method in ("item/started", "item/completed"):
                        checkpoint.observe(p.get("item", {}), finished=method == "item/completed")
                    if method == "error" and p.get("willRetry"):
                        # Codex retries the inference request within the same turn.
                        # Unfinished text from its abandoned stream is not an answer.
                        pending.clear()
                        phases.clear()
                    elif method == "item/started":
                        started = p.get("item", {})
                        if started.get("type") == "agentMessage":
                            phases[started["id"]] = started.get("phase")
                    elif method == "item/agentMessage/delta":
                        item = p["itemId"]
                        pending[item] = pending.get(item, "") + p["delta"]
                    elif method == "item/completed":
                        finished = p.get("item", {})
                        if verified := checked_html(self.config["workspace"], finished):
                            name, digest = verified
                            checked[name] = digest
                        if finished.get("type") == "agentMessage":
                            item = finished["id"]
                            started_phase = phases.pop(item, None)
                            finish_item(item, finished.get("text", pending.get(item, "")),
                                        finished.get("phase") or started_phase)
                        if loop_guard.observe(finished):
                            rpc.send("turn/steer", {"threadId": thread, "expectedTurnId": turn,
                                "input": [{"type": "text", "text": RECOVER_READ_LOOP}]})
                            emit("同じ確認や検証が続いているため、作業を進めるよう調整しています…\n\n")
                    elif method == "turn/completed":
                        if p["turn"]["id"] != turn:
                            continue
                        rpc.active_turn = None
                        if p["turn"]["status"] != "completed":
                            error = p["turn"].get("error") or {}
                            raise BridgeError(error.get("message", "Codexの処理が完了しませんでした。"))
                        for item, text in pending.items():
                            finish_item(item, text, phases.get(item))
                        break

                if malformed and attempt < 2:
                    publish("編集をやり直しています…")
                    items = [{"type": "text", "text": RETRY_TOOL_CALL}]
                    continue
                after = html_snapshot(workspace, complete_only=False)
                changed = {name: contents[0] for name, contents in after.items()
                           if before.get(name, (None,))[0] != contents[0] and
                           not is_html_backup(name)}
                candidates = {name: digest for name, digest in checked.items() if not is_html_backup(name)}
                candidates.update(changed)
                invalid = {}
                verified = {}
                for name, digest in candidates.items():
                    heartbeat()
                    path = workspace / name
                    contents = read_html_bytes(workspace, path)
                    if contents is None or hashlib.sha256(contents).hexdigest() != digest:
                        errors = ["検証の前にHTMLファイルが変更されました。"]
                    else:
                        errors = verify_html(path, self.config.get("html_validation"),
                            sandbox=(workspace, self.config["state_dir"]), heartbeat=heartbeat)
                        if not errors and read_html_bytes(workspace, path) != contents:
                            errors = ["検証中にHTMLファイルが変更されました。"]
                    if errors:
                        invalid[name] = errors
                    elif html_chat and name.isprintable() and not any(char in name for char in ("\\", "`")):
                        verified[name] = digest, contents
                if invalid and attempt < 2 and not malformed:
                    publish("HTMLの検証で問題が見つかったため、修正しています…")
                    items = [{"type": "text", "text": "The saved HTML failed validation. Read the actual files, fix these errors using real tools, "
                        "and save the complete file again. Do not just explain a fix. Do not output the whole source.\n" +
                        json.dumps(invalid, ensure_ascii=False)[:6000]}]
                    continue
                bridge_report = ""
                if malformed:
                    bridge_report = "修正を完了できませんでした。編集指示が実行されなかったため、今回の変更は反映済みとして扱えません。"
                elif invalid:
                    bridge_report = "HTMLの検証が完了しませんでした。今回の修正を完成版としてダウンロードすることはできません。"
                elif not answers and changed:
                    bridge_report = "保存したHTMLファイルを確認しました。"
                publish(bridge_report)
                if not answers:
                    raise BridgeError("Codexから回答がありませんでした。")
                answer = "\n\n".join(answers)
                incomplete = malformed or bool(invalid)
                rejected_names = (set(changed) | invalid.keys()) if incomplete else set()
                managed, refs = {}, {}
                if html_chat:
                    if not incomplete:
                        refs = self.html_revisions.record(html_chat, verified)
                        managed = {name: (digest, data.decode("utf-8-sig")) for name, (digest, data) in verified.items()}
                    referenced = {name for name in after if name in answer or Path(name).name in answer}
                    for name, (ref, source) in self.html_revisions.saved(
                        html_chat, (referenced | rejected_names) - refs.keys(), legacy_chat=legacy_chat,
                    ).items():
                        refs[name], managed[name] = ref, source
                attachment = html_downloads(workspace, before, answer, incomplete=incomplete,
                    references="\n".join(rejected) + "\n" + "\n".join(invalid), invalid_names=rejected_names,
                    checked=checked, managed=managed)
                if attachment:
                    emit(attachment)
                if html_attachments is not None:
                    html_attachments.extend(refs.values())
                completed_run = not incomplete
                return bridge_report or report or last_unclassified_answer
        finally:
            try:
                rpc.close()
            except BaseException:
                completed_run = False
                raise
            finally:
                if checkpoint:
                    checkpoint.finish(completed_run)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        # Do not log prompts, credentials, file contents, or URL queries.
        print(f"{self.client_address[0]} {self.command} {self.path.split('?')[0]}", flush=True)

    def json_response(self, status, value, *, no_store=False):
        body = json.dumps(value, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        if no_store:
            self.send_header("Cache-Control", "no-store")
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

    def conversation_keys(self):
        user = self.headers.get("X-LAMI-Conversation", "")
        if not 1 <= len(user) <= 256:
            raise BridgeError("会話IDが不正です。")
        legacy = self.headers.get(LEGACY_CHAT_KEY_HEADER)
        return bridge_chat_key(user, legacy), legacy

    def do_GET(self):
        if not self.authorized():
            return
        if self.path == "/health":
            bridge = self.server.bridge
            try:
                bridge.check_codex_startup()
            except (BridgeError, KeyError, OSError):
                self.json_response(503, {"status": "unavailable", "error": {"code": "codex_unavailable",
                    "message": "PCのCodexを起動できません。Codex CLIのインストール先と実行権限を確認してください。"}})
                return
            sources = bridge.config.get("sources", {})
            self.json_response(200, {"status": "ok", "backend": "installed-codex", "sources": list(sources),
                "client_base_urls": {name: source.get("client_base_urls", []) for name, source in sources.items()}})
        elif self.path == CAPABILITIES_PATH:
            self.json_response(200, capabilities())
        elif self.path == "/v1/models":
            self.json_response(200, {"object": "list", "data": [], "execution_service": "codex"})
        elif (match := HTML_ARTIFACT_PATH.fullmatch(self.path)) and match[2] != "restore":
            self.serve_html_revision(match[1], match[2])
        else:
            self.json_response(404, {"error": {"message": "Not found"}})

    def serve_html_revision(self, artifact, version):
        try:
            chat, legacy = self.conversation_keys()
            result = self.server.bridge.html_revisions.read(chat, artifact, version, legacy_chat=legacy)
        except BridgeError as error:
            self.json_response(400, {"error": {"message": str(error)}})
        except HtmlRevisionError as error:
            self.json_response(error.status, {"error": {"message": str(error)}})
        except sqlite3.Error:
            self.json_response(500, {"error": {"message": "HTML履歴を読み込めませんでした。"}})
        else:
            self.json_response(200, result)

    def do_POST(self):
        if not self.authorized():
            return
        release = self.path == "/v1/model-release"
        link_test = self.path == "/v1/link-test-payment"
        migration = self.path == CONVERSATION_MIGRATION_PATH
        html_request = HTML_ARTIFACT_PATH.fullmatch(self.path)
        restore = html_request and html_request[2] == "restore"
        if not release and not restore and not link_test and not migration and self.path != "/v1/chat/completions":
            self.json_response(404, {"error": {"message": "Not found"}})
            return
        try:
            self.connection.settimeout(20)
            length = int(self.headers.get("Content-Length", "0"))
            if not 0 < length <= (4096 if release or restore or link_test or migration else MAX_BODY) or self.headers.get("Transfer-Encoding"):
                raise BridgeError("依頼が空か、添付ファイルが大きすぎます。")
            raw = self.rfile.read(length)
            if len(raw) != length:
                raise BridgeError("依頼の受信に失敗しました。")
            payload = json.loads(raw)
            if not isinstance(payload, dict):
                raise BridgeError("依頼の形式が不正です。")
            require_registered_route(payload)
            if release:
                return self.json_response(200, self.server.bridge.model_release(payload))
            if link_test:
                return self.handle_link_test(payload)
            if restore:
                return self.restore_html_revision(html_request[1], payload)
            if migration:
                source = resolve_source(self.server.bridge.config, payload)
                suffix = legacy_session_suffix(source, payload["model"])
                return self.json_response(200, {
                    "session_key_suffix": suffix, "session_key_scope": conversation_key(suffix),
                }, no_store=True)
            input_items(payload.get("messages"))
            resolve_source(self.server.bridge.config, payload)
            if payload.get("tools"):
                raise BridgeError("CodexモードではPC側のツールを使用します。")
        except RouteUnavailable as error:
            self.json_response(400 if error.code == "invalid_billing_route" else 403,
                               {"error": {"code": error.code, "message": str(error)}})
            return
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
        html_attachments = []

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
            report = bridge.run(payload, emit, heartbeat, html_attachments=html_attachments)
            metadata = {"lami_codex_html": html_attachments} if html_attachments else {}
            if streaming:
                event({"id": identity, "object": "chat.completion.chunk", "created": created, "model": payload["model"],
                       "lami_codex_report": report, **metadata,
                       "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]})
                self.wfile.write(b"data: [DONE]\n\n")
                self.wfile.flush()
            else:
                self.json_response(200, {"id": identity, "object": "chat.completion", "model": payload["model"], **metadata,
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

    def handle_link_test(self, payload):
        service = self.server.bridge.link_test
        if service is None:
            self.json_response(503, {"error": {"message": "PCでLink CLIのテスト決済連携を設定してください。"}})
            return
        chat, legacy = self.conversation_keys()
        try:
            self.json_response(200, service.dispatch(chat, payload, legacy_conversation=legacy), no_store=True)
        except (sqlite3.Error, OSError, TypeError, KeyError, AttributeError, ValueError):
            self.json_response(502, {"error": {"message": "Linkテスト決済の状態を確認できませんでした。"}})

    def restore_html_revision(self, artifact, payload):
        bridge = self.server.bridge
        version, expected = payload.get("version"), payload.get("expected_version")
        if any(type(value) is not int or not 1 <= value < 10**16 for value in (version, expected)):
            raise BridgeError("HTMLの版番号が不正です。")
        chat, legacy = self.conversation_keys()
        if not bridge.lock.acquire(blocking=False):
            return self.json_response(409, {"error": {"message": "PCのCodexが実行中です。完了後に復元してください。"}})
        try:
            result = bridge.html_revisions.restore(chat, artifact, version, expected, legacy_chat=legacy)
        except HtmlRevisionError as error:
            self.json_response(error.status, {"error": {"message": str(error)}})
        except (OSError, sqlite3.Error):
            self.json_response(500, {"error": {"message": "HTMLの復元を保存できませんでした。"}})
        else:
            self.json_response(200, result)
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
