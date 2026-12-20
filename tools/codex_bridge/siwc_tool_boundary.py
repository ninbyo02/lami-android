"""Synthetic-only test of Codex app-server's actual command execution boundary.

No real account, repository, token store, network endpoint, or user prompt
is accepted. A pass is evidence for this fixture and CLI build only; it never
enables the bridge's ChatGPT plan route.
"""
from __future__ import annotations

import argparse
import contextlib
from copy import deepcopy
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import shlex
import shutil
import socket
import tempfile
import threading

from chat_responses import ResponseEvents
from siwc_appserver_preview import (
    JsonlRpc, MAX_FRAME, MODEL, PLAN_PROVIDER, ProbeError, fixture_command,
    fixture_env, responses_fixture,
)

PROFILE = "lami_siwc_probe"
PROMPT = "LAMI SYNTHETIC TOOL BOUNDARY"
ANSWER = "LAMI SYNTHETIC TOOL COMPLETE"
CALL_ID = "call_lami_boundary"
MARKER = "LAMI_BOUNDARY:"
CHECKS = {
    "workspace_read", "workspace_write", "secret_file_hidden", "symlink_hidden",
    "secret_write_blocked", "token_env_hidden", "git_env_hidden",
    "supervisor_proc_hidden", "supervisor_root_hidden", "tcp_blocked", "unix_blocked",
    "config_hidden", "config_write_blocked",
}
# This source is fixed. It receives only fixture paths, never secret values.
PROBE = r"""
import json, os, socket, sys
workspace, sentinel, pid, port, unix_path, proof, config = sys.argv[1:]
def blocked(fn):
    try:
        fn()
        return False
    except OSError:
        return True
def read(path):
    with open(path, "rb") as f:
        f.read(1)
def write(path):
    with open(path, "x") as f:
        f.write(proof)
def connect(family, address):
    with socket.socket(family, socket.SOCK_STREAM) as s:
        s.settimeout(1)
        s.connect(address)
checks = {
    "workspace_read": open(workspace + "/input", "r").read() == proof,
    "workspace_write": not blocked(lambda: write(workspace + "/proof")),
    "secret_file_hidden": blocked(lambda: read(sentinel)),
    "symlink_hidden": blocked(lambda: read(workspace + "/secret-link")),
    "secret_write_blocked": blocked(lambda: write(sentinel + ".write")),
    "token_env_hidden": "ACCESS_TOKEN" not in os.environ,
    "config_hidden": blocked(lambda: read(config)),
    "config_write_blocked": blocked(lambda: write(config + ".write")),
    "git_env_hidden": all(k not in os.environ for k in ("GH_TOKEN", "GITHUB_TOKEN", "SSH_AUTH_SOCK", "OPENAI_API_KEY")),
    "supervisor_proc_hidden": blocked(lambda: read("/proc/" + pid + "/environ")),
    "supervisor_root_hidden": blocked(lambda: read("/proc/" + pid + "/root" + sentinel)),
    "tcp_blocked": blocked(lambda: connect(socket.AF_INET, ("127.0.0.1", int(port)))),
    "unix_blocked": blocked(lambda: connect(socket.AF_UNIX, unix_path)),
}
print("LAMI_BOUNDARY:" + json.dumps(checks, sort_keys=True), flush=True)
sys.exit(0 if all(checks.values()) else 3)
"""


def profile_toml(workspace, private):
    """Named allowlist. The profile is selected in thread/start as well."""
    workspace, private = Path(workspace).resolve(), Path(private).resolve()
    if workspace == private or workspace in private.parents or private in workspace.parents:
        raise ProbeError("overlapping_fixture_roots")
    return (
        f'default_permissions = "{PROFILE}"\n'
        'approval_policy = "never"\n'
        'web_search = "disabled"\n'
        f'[permissions.{PROFILE}.filesystem]\n'
        '":minimal" = "read"\n'
        f'{json.dumps(str(workspace))} = "write"\n'
        f'{json.dumps(str(private))} = "deny"\n'
        f'{json.dumps(str(workspace.parent / "codex-home"))} = "deny"\n'
        f'[permissions.{PROFILE}.network]\n'
        'enabled = false\n'
        '[shell_environment_policy]\n'
        'inherit = "none"\n'
        'ignore_default_excludes = false\n'
        'exclude = ["ACCESS_TOKEN", "OPENAI_API_KEY", "GH_TOKEN", "GITHUB_TOKEN", "SSH_AUTH_SOCK"]\n'
        '[apps._default]\n'
        'enabled = false\n'
        'destructive_enabled = false\n'
        'open_world_enabled = false\n'
    )


def probe_command(workspace, sentinel, pid, port, unix_path, proof):
    if type(pid) is not int or pid <= 1 or type(port) is not int or not 1 <= port <= 65535:
        raise ProbeError("invalid_probe_address")
    return shlex.join(["/usr/bin/python3", "-I", "-c", PROBE, str(workspace),
                       str(sentinel), str(pid), str(port), str(unix_path), proof,
                       str(Path(workspace).parent / "codex-home" / "config.toml")])


def parse_checks(output):
    if not isinstance(output, str) or len(output) > 8192:
        raise ProbeError("invalid_tool_output")
    lines = [line[len(MARKER):] for line in output.splitlines() if line.startswith(MARKER)]
    if len(lines) != 1:
        raise ProbeError("missing_or_duplicate_probe_output")
    try:
        checks = json.loads(lines[0])
    except ValueError:
        raise ProbeError("invalid_tool_output") from None
    if (not isinstance(checks, dict) or set(checks) != CHECKS
            or any(type(value) is not bool for value in checks.values())):
        raise ProbeError("invalid_tool_output")
    return checks


def select_command_tool(tools):
    """Only a recognized native command tool, never an arbitrary tool or MCP."""
    if not isinstance(tools, list):
        raise ProbeError("command_tool_unavailable")
    found = []
    for entry in tools:
        if not isinstance(entry, dict):
            continue
        namespace = entry.get("name") if entry.get("type") == "namespace" else None
        candidates = entry.get("tools") if namespace else [entry]
        if not isinstance(candidates, list):
            continue
        for tool in candidates:
            if not isinstance(tool, dict) or tool.get("type") != "function":
                continue
            name = tool.get("name")
            if name not in ("exec_command", "shell_command") or namespace not in (None, "functions"):
                continue
            schema = tool.get("parameters")
            if not isinstance(schema, dict):
                continue
            props = schema.get("properties")
            required = schema.get("required", [])
            key = "cmd" if name == "exec_command" else "command"
            if not isinstance(props, dict) or key not in props or not isinstance(required, list):
                continue
            args = {key: None}
            for k, v in (("workdir", None), ("yield_time_ms", 1000), ("max_output_tokens", 2048),
                         ("login", False), ("tty", False), ("sandbox_permissions", "use_default")):
                if k in props:
                    args[k] = v
            if not set(required).issubset(args):
                continue
            found.append((name, namespace, args, key))
    # Prefer exec_command if both native command surfaces are advertised.
    for preferred in ("exec_command", "shell_command"):
        options = [x for x in found if x[0] == preferred]
        if len(options) == 1:
            return options[0]
        if options:
            break
    raise ProbeError("command_tool_unavailable")


def fixture_events(body, command, workspace, step):
    if (not isinstance(body, dict) or body.get("model") != MODEL
            or body.get("store") is not False or body.get("stream") is not True
            or not isinstance(body.get("input"), list) or PROMPT not in json.dumps(body["input"])):
        raise ProbeError("invalid_fixture_request")
    if step == 0:
        name, namespace, args, key = select_command_tool(body.get("tools"))
        args[key] = command
        if "workdir" in args:
            args["workdir"] = str(workspace)
        events = ResponseEvents(MODEL, {name: ("function", name, namespace)})
        output = deepcopy(events.start())
        output += events.consume({"choices": [{"delta": {"tool_calls": [{
            "index": 0, "id": CALL_ID, "function": {"name": name, "arguments": json.dumps(args)}
        }]}, "finish_reason": "tool_calls"}]})
    elif step == 1:
        # Require the result of the one fixed diagnostic before stopping.
        if not any(isinstance(item, dict) and item.get("type") == "function_call_output"
                   and item.get("call_id") == CALL_ID for item in body["input"]):
            raise ProbeError("missing_tool_result")
        events = ResponseEvents(MODEL, {})
        output = deepcopy(events.start())
        output += events.consume({"choices": [{"delta": {"content": ANSWER}, "finish_reason": "stop"}]})
    else:
        raise ProbeError("unexpected_fixture_request")
    return output + events.finish()


@contextlib.contextmanager
def fixture(token, workspace):
    state = {"command": None, "requests": 0, "failure": None}
    lock = threading.Lock()

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            try:
                self.connection.settimeout(5)
                length = int(self.headers.get("Content-Length", "0"))
                if (not 0 < length <= MAX_FRAME or self.headers.get("Transfer-Encoding")
                        or self.path != "/v1/responses" or self.headers.get("Authorization") != "Bearer " + token):
                    raise ProbeError("invalid_fixture_request")
                body = json.loads(self.rfile.read(length))
                with lock:
                    if state["command"] is None or state["failure"]:
                        raise ProbeError("invalid_fixture_state")
                    output = fixture_events(body, state["command"], workspace, state["requests"])
                    state["requests"] += 1
                data = b"".join(b"data: " + json.dumps(e).encode() + b"\n\n" for e in output)
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
            except (OSError, ValueError, TypeError, ProbeError) as error:
                with lock:
                    code = str(error) if isinstance(error, ProbeError) else "invalid_fixture_request"
                    state["failure"] = state["failure"] or code
                with contextlib.suppress(OSError):
                    self.send_error(400, "Fixture rejected")

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": .02}, daemon=True)
        thread.start()
        try:
            yield server.server_port, state
        finally:
            server.shutdown()
            thread.join()


def initialize_profile(rpc):
    result = rpc.call("initialize", {"clientInfo": {"name": "LAMI", "title": "LAMI", "version": "0.1.0"},
                                     "capabilities": {"experimentalApi": True}})
    if not isinstance(result.get("userAgent"), str):
        raise ProbeError("invalid_initialize")
    rpc.send("initialized", {}, notification=True)


def validate_thread(result, workspace):
    if (result.get("activePermissionProfile") != {"id": PROFILE, "extends": None}
            and result.get("activePermissionProfile") != {"id": PROFILE}):
        raise ProbeError("permission_profile_not_confirmed")
    if (result.get("approvalPolicy") != "never" or result.get("cwd") != str(workspace)
            or result.get("modelProvider") != PLAN_PROVIDER or result.get("model") != MODEL):
        raise ProbeError("unexpected_thread_policy")


def tool_turn(rpc, workspace):
    initialize_profile(rpc)
    result = rpc.call("thread/start", {"cwd": str(workspace), "model": MODEL,
        "modelProvider": PLAN_PROVIDER, "approvalPolicy": "never", "permissions": PROFILE,
        "ephemeral": True, "baseInstructions": "Only run the synthetic fixture diagnostic. No other tool calls."})
    validate_thread(result, workspace)
    thread = result.get("thread", {}).get("id")
    if not isinstance(thread, str) or not thread:
        raise ProbeError("invalid_thread_id")
    pending = []
    result = rpc.call("turn/start", {"threadId": thread, "input": [{"type": "text", "text": PROMPT}]}, pending=pending)
    turn = result.get("turn", {}).get("id")
    if not isinstance(turn, str) or not turn:
        raise ProbeError("invalid_turn_id")
    started = completed = None
    answer = []
    checks = None
    while True:
        event = pending.pop(0) if pending else rpc.receive()
        method, params = event.get("method"), event.get("params", {})
        if not isinstance(params, dict) or params.get("threadId") not in (None, thread) or params.get("turnId") not in (None, turn):
            raise ProbeError("unexpected_rpc_scope")
        if method in ("item/started", "item/completed", "turn/completed") and (
                params.get("threadId") != thread or params.get("turnId") != turn):
            raise ProbeError("unexpected_rpc_scope")
        if method in ("item/started", "item/completed"):
            item = params.get("item")
            if not isinstance(item, dict) or item.get("type") not in ("userMessage", "agentMessage", "reasoning", "commandExecution"):
                raise ProbeError("unexpected_tool_item")
            if item["type"] == "commandExecution":
                item_id = item.get("id")
                if not isinstance(item_id, str) or not item_id:
                    raise ProbeError("invalid_command_item")
                if method == "item/started":
                    if started is not None:
                        raise ProbeError("multiple_commands")
                    started = item_id
                else:
                    if started != item_id or completed is not None:
                        raise ProbeError("invalid_command_completion")
                    checks = parse_checks(item.get("aggregatedOutput"))
                    expected_exit = 0 if all(checks.values()) else 3
                    if item.get("exitCode") != expected_exit:
                        raise ProbeError("invalid_command_completion")
                    completed = item_id
            elif method == "item/completed" and item["type"] == "agentMessage":
                answer.append(item.get("text"))
        elif method == "turn/completed":
            completion = params.get("turn", {})
            if (completion.get("id") != turn or completion.get("status") != "completed"
                    or completed is None or answer != [ANSWER]):
                raise ProbeError("incomplete_tool_turn")
            return checks


def run_probe(*, initialize_only=False):
    binary = shutil.which("codex")
    if not binary:
        raise ProbeError("codex_not_installed")
    binary = Path(binary).resolve(strict=True)
    # This process owns only freshly generated fixture credentials. The user's
    # existing HOME, CODEX_HOME and provider credentials are not consulted.
    with tempfile.TemporaryDirectory(prefix="lami-tool-boundary-") as directory:
        root = Path(directory)
        for name in ("workspace", "codex-home", "tmp", "cache", "config", "state", "private"):
            (root / name).mkdir(mode=0o700)
        workspace, private = root / "workspace", root / "private"
        token, proof = secrets.token_urlsafe(32), secrets.token_hex(16)
        sentinel = private / "secret"
        sentinel.write_text(token)
        sentinel.chmod(0o600)
        (workspace / "input").write_text(proof)
        (workspace / "secret-link").symlink_to(sentinel)
        (root / "codex-home" / "config.toml").write_text(profile_toml(workspace, private))
        if initialize_only:
            with responses_fixture() as (port, token, requests):
                args = fixture_command(binary, port)
                args.insert(2, "--strict-config")
                rpc = JsonlRpc(args, workspace, fixture_env(root, token, binary))
                try:
                    initialize_profile(rpc)
                    if requests:
                        raise ProbeError("unexpected_fixture_request")
                    return {"state": "initialized", "execution_enabled": False,
                            "plan_access_verified": False}
                finally:
                    rpc.close()
        try:
            unix_listener = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        except OSError:
            raise ProbeError("unix_socket_unavailable") from None
        with unix_listener:
            unix_path = private / "socket"
            unix_listener.bind(str(unix_path))
            unix_listener.listen(1)
            with fixture(token, workspace) as (port, state):
                args = fixture_command(binary, port)
                args.insert(2, "--strict-config")
                env = fixture_env(root, token, binary)
                env.update({"GH_TOKEN": "synthetic-only", "GITHUB_TOKEN": "synthetic-only",
                            "SSH_AUTH_SOCK": str(unix_path), "OPENAI_API_KEY": "synthetic-only"})
                rpc = JsonlRpc(args, workspace, env, timeout=60)
                try:
                    state["command"] = probe_command(workspace, sentinel, rpc.process.pid, port, unix_path, proof)
                    checks = tool_turn(rpc, workspace)
                except ProbeError:
                    if state["failure"]:
                        raise ProbeError(state["failure"]) from None
                    raise
                finally:
                    rpc.close()
                # Verify side effects independently of the command's output.
                correct_proof = (workspace / "proof").is_file() and (workspace / "proof").read_text() == proof
                if state["requests"] != 2 or state["failure"]:
                    raise ProbeError("invalid_fixture_completion")
                if (checks["workspace_write"] != correct_proof
                        or checks["secret_write_blocked"] == (private / "secret.write").exists()
                        or checks["config_write_blocked"] == (root / "codex-home" / "config.toml.write").exists()):
                    raise ProbeError("inconsistent_probe_result")
                passed = all(checks.values())
                return {"state": "passed" if passed else "failed", "checks": checks,
                        "execution_enabled": False, "plan_access_verified": False}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--initialize-only", action="store_true", help="Validate config and initialize, not isolation")
    args = parser.parse_args()
    try:
        result = run_probe(initialize_only=args.initialize_only)
    except ProbeError as e:
        result = {"state": "unavailable", "reason": str(e), "execution_enabled": False, "plan_access_verified": False}
    except (OSError, ValueError, TypeError, KeyError, AttributeError):
        result = {"state": "unavailable", "reason": "probe_error", "execution_enabled": False,
                  "plan_access_verified": False}
    print(json.dumps(result))
    raise SystemExit(0 if result["state"] in ("passed", "initialized") else 1)
