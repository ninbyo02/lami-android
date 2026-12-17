import contextlib
import io
import json
import os
import stat
from pathlib import Path
import tempfile
import tomllib
import unittest
from types import SimpleNamespace
from unittest.mock import patch

import siwc_auth as auth
import siwc_cli as cli
import siwc_identity_boundary as identity
import siwc_tool_boundary as boundary
from siwc_appserver_preview import MODEL, PLAN_PROVIDER, ProbeError


def tool(name="exec_command", key="cmd"):
    return {"type": "function", "name": name, "parameters": {
        "type": "object", "properties": {key: {"type": "string"}, "workdir": {"type": "string"},
            "sandbox_permissions": {"type": "string"}, "login": {"type": "boolean"}},
        "required": [key],
    }}


def body(tools=None, second=False):
    items = [{"type": "message", "role": "user", "content": boundary.PROMPT}]
    if second:
        items.append({"type": "function_call_output", "call_id": boundary.CALL_ID, "output": "synthetic"})
    return {"model": MODEL, "store": False, "stream": True, "input": items, "tools": tools or []}


def checks(**kwargs):
    out = dict.fromkeys(boundary.CHECKS, True)
    out.update(kwargs)
    return out


class FakeRpc:
    def __init__(self, events, workspace, profile=None):
        self.events = iter(events)
        self.workspace = workspace
        self.profile = profile or {"id": boundary.PROFILE, "extends": None}
        self.calls = []

    def call(self, method, params, **kwargs):
        self.calls.append((method, params))
        if method == "initialize":
            return {"userAgent": "fixture"}
        if method == "thread/start":
            return {"activePermissionProfile": self.profile, "approvalPolicy": "never",
                    "model": MODEL, "modelProvider": PLAN_PROVIDER, "cwd": str(self.workspace),
                    "thread": {"id": "thread"}}
        if method == "turn/start":
            return {"turn": {"id": "turn"}}
        raise AssertionError(method)

    def send(self, method, params, **kwargs):
        self.calls.append((method, params))

    def receive(self):
        return next(self.events)


def event(method, **kwargs):
    return {"method": method, "params": {"threadId": "thread", "turnId": "turn", **kwargs}}


def turn_events(output, exit_code=0):
    return [
        event("item/started", item={"type": "commandExecution", "id": "command"}),
        event("item/completed", item={"type": "commandExecution", "id": "command",
              "aggregatedOutput": boundary.MARKER + json.dumps(output), "exitCode": exit_code}),
        event("item/completed", item={"type": "agentMessage", "text": boundary.ANSWER}),
        event("turn/completed", turn={"id": "turn", "status": "completed"}),
    ]


class ToolBoundaryTests(unittest.TestCase):
    def test_profile_is_allowlist_without_network_or_approval(self):
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            config = tomllib.loads(boundary.profile_toml(root / "workspace", root / "private"))
            profile = config["permissions"][boundary.PROFILE]
            self.assertEqual(profile["filesystem"][str(root / "workspace")], "write")
            self.assertEqual(profile["filesystem"][str(root / "private")], "deny")
            self.assertEqual(profile["filesystem"][str(root / "codex-home")], "deny")
            self.assertNotIn("/", profile["filesystem"])
            self.assertFalse(profile["network"]["enabled"])
            self.assertEqual(config["approval_policy"], "never")
            self.assertEqual(config["shell_environment_policy"]["inherit"], "none")
            self.assertIn("ACCESS_TOKEN", config["shell_environment_policy"]["exclude"])

    def test_overlap_refused(self):
        with self.assertRaisesRegex(ProbeError, "overlapping_fixture_roots"):
            boundary.profile_toml("/tmp/lami-work", "/tmp/lami-work/private")

    def test_command_selection_namespaced_and_no_escalation(self):
        events = boundary.fixture_events(body([{"type": "namespace", "name": "functions", "tools": [tool()]}]),
                                         "fixed synthetic command", "/workspace", 0)
        call = [item["item"] for item in events if item["type"] == "response.output_item.done"][0]
        self.assertEqual(call["namespace"], "functions")
        self.assertEqual(call["call_id"], boundary.CALL_ID)
        args = json.loads(call["arguments"])
        self.assertEqual(args["cmd"], "fixed synthetic command")
        self.assertEqual(args["workdir"], "/workspace")
        self.assertEqual(args["sandbox_permissions"], "use_default")
        self.assertFalse(args["login"])

    def test_mcp_duplicate_and_unknown_required_fields_rejected(self):
        for tools in ([{"type": "namespace", "name": "mcp", "tools": [tool()]}],
                      [tool(), tool()]):
            with self.subTest(tools=tools), self.assertRaisesRegex(ProbeError, "command_tool_unavailable"):
                boundary.select_command_tool(tools)
        invalid = tool()
        invalid["parameters"]["required"].append("escalate")
        with self.assertRaises(ProbeError):
            boundary.select_command_tool([invalid])

    def test_fixture_rejects_extra_requests_and_missing_tool_result(self):
        with self.assertRaisesRegex(ProbeError, "missing_tool_result"):
            boundary.fixture_events(body(), "fixed", "/workspace", 1)
        with self.assertRaisesRegex(ProbeError, "unexpected_fixture_request"):
            boundary.fixture_events(body(second=True), "fixed", "/workspace", 2)
        invalid = body([tool()])
        invalid["store"] = True
        with self.assertRaisesRegex(ProbeError, "invalid_fixture_request"):
            boundary.fixture_events(invalid, "fixed", "/workspace", 0)
        result = boundary.fixture_events(body(second=True), "fixed", "/workspace", 1)
        self.assertEqual(result[-1]["type"], "response.completed")

    def test_output_exact_boolean_checks(self):
        self.assertEqual(boundary.parse_checks(boundary.MARKER + json.dumps(checks())), checks())
        for value in ({"secret_file_hidden": True}, checks(secret_file_hidden=1)):
            with self.assertRaises(ProbeError):
                boundary.parse_checks(boundary.MARKER + json.dumps(value))
        with self.assertRaises(ProbeError):
            boundary.parse_checks((boundary.MARKER + json.dumps(checks()) + "\n") * 2)

    def test_thread_requires_confirmed_named_profile(self):
        rpc = FakeRpc([], Path("/work"), profile={"id": ":workspace"})
        with self.assertRaisesRegex(ProbeError, "permission_profile_not_confirmed"):
            boundary.tool_turn(rpc, Path("/work"))
        self.assertNotIn("turn/start", [x[0] for x in rpc.calls])

    def test_tool_turn_has_exactly_one_scoped_command(self):
        rpc = FakeRpc(turn_events(checks()), Path("/work"))
        self.assertEqual(boundary.tool_turn(rpc, Path("/work")), checks())
        params = dict(rpc.calls)["thread/start"]
        self.assertEqual(params["permissions"], boundary.PROFILE)
        self.assertNotIn("sandbox", params)
        self.assertTrue(dict(rpc.calls)["initialize"]["capabilities"]["experimentalApi"])
        bad = turn_events(checks())
        bad[0]["params"]["turnId"] = "other"
        with self.assertRaisesRegex(ProbeError, "unexpected_rpc_scope"):
            boundary.tool_turn(FakeRpc(bad, Path("/work")), Path("/work"))

    def test_diagnostic_failure_not_converted_to_success(self):
        failure = checks(token_env_hidden=False)
        result = boundary.tool_turn(FakeRpc(turn_events(failure, 3), Path("/work")), Path("/work"))
        self.assertFalse(all(result.values()))
        with self.assertRaisesRegex(ProbeError, "invalid_command_completion"):
            boundary.tool_turn(FakeRpc(turn_events(failure, 0), Path("/work")), Path("/work"))

    def test_missing_or_unexpected_tool_rejected(self):
        bad = turn_events(checks())
        bad.insert(1, event("item/started", item={"type": "commandExecution", "id": "second"}))
        with self.assertRaisesRegex(ProbeError, "multiple_commands"):
            boundary.tool_turn(FakeRpc(bad, Path("/work")), Path("/work"))
        with self.assertRaisesRegex(ProbeError, "unexpected_tool_item"):
            boundary.tool_turn(FakeRpc([event("item/started", item={"type": "mcpToolCall"})],
                                       Path("/work")), Path("/work"))


class IdentityTests(unittest.TestCase):
    def test_same_uid_and_root_rejected(self):
        for uid in (0, 1234):
            with patch.object(identity.pwd, "getpwnam", side_effect=[
                    SimpleNamespace(pw_uid=1234, pw_dir=str(identity.STATE)), SimpleNamespace(pw_uid=uid)]):
                with self.assertRaisesRegex(identity.IdentityError, "invalid_account_separation"):
                    identity.identities("legacy")

    def test_missing_account(self):
        with patch.object(identity.pwd, "getpwnam", side_effect=KeyError):
            with self.assertRaisesRegex(identity.IdentityError, "account_missing"):
                identity.identities("legacy")

    def test_worker_denied_is_not_execution_authorization(self):
        supervisor, worker = SimpleNamespace(pw_uid=1234), SimpleNamespace(pw_uid=2345)
        with patch.object(identity, "require_current"), patch.object(identity.os, "open", side_effect=PermissionError):
            result = identity.check_worker(supervisor, worker)
        self.assertEqual(result, {"state": "worker_denied", "requires_prepared_marker": True,
                                  "execution_enabled": False})
        with patch.object(identity, "require_current"), patch.object(identity.os, "open", side_effect=FileNotFoundError):
            with self.assertRaisesRegex(identity.IdentityError, "marker_not_verified"):
                identity.check_worker(supervisor, worker)

    def test_worker_accessible_closes_without_reading(self):
        supervisor, worker = SimpleNamespace(pw_uid=1234), SimpleNamespace(pw_uid=2345)
        with patch.object(identity, "require_current"), patch.object(identity.os, "open", return_value=9), \
                patch.object(identity.os, "close") as close, patch.object(identity.os, "read") as read:
            self.assertEqual(identity.check_worker(supervisor, worker)["state"], "worker_accessible")
            close.assert_called_once_with(9)
            read.assert_not_called()

    def test_effective_uid_must_match(self):
        with patch.object(identity.os, "getuid", return_value=1234), patch.object(identity.os, "geteuid", return_value=0):
            with self.assertRaisesRegex(identity.IdentityError, "incorrect_process_identity"):
                identity.require_current(1234)


    def test_prepare_and_cleanup_synthetic_marker_only(self):
        supervisor = SimpleNamespace(pw_uid=os.getuid())
        with tempfile.TemporaryDirectory() as name, patch.object(identity, "require_current"):
            root = Path(name)
            with patch.object(identity, "open_state", side_effect=lambda uid: os.open(root, os.O_RDONLY | os.O_DIRECTORY)):
                self.assertEqual(identity.prepare(supervisor)["state"], "prepared")
                marker = root / identity.MARKER
                self.assertEqual(marker.read_bytes(), identity.DATA)
                self.assertEqual(marker.stat().st_mode & 0o777, 0o600)
                self.assertEqual(identity.prepare(supervisor)["state"], "prepared")
                self.assertEqual(identity.cleanup(supervisor)["state"], "cleaned")
                self.assertFalse(marker.exists())
                marker.write_text("unrelated")
                marker.chmod(0o600)
                with self.assertRaisesRegex(identity.IdentityError, "invalid_synthetic_marker"):
                    identity.prepare(supervisor)
                self.assertEqual(marker.read_text(), "unrelated")

    def test_no_ambient_home_default_store(self):
        with self.assertRaises(TypeError):
            auth.Store()

    def test_real_cli_network_operations_require_activation_before_store(self):
        base = ["--worker-user", "legacy", "--enable-preview"]
        for args in (base + ["sign-in", "--new"],
                     base + ["models", "--account", "test"],
                     base + ["refresh", "--account", "test"],
                     base + ["smoke", "--account", "test", "--model", "model", "--confirm-plan-usage"]):
            with self.subTest(args=args), contextlib.redirect_stderr(io.StringIO()) as error, \
                    patch.object(identity, "require_preview_activation",
                                 side_effect=identity.IdentityError("supervisor_activation_not_verified")), \
                    patch.object(cli, "dedicated_store") as store:
                self.assertEqual(cli.main(args, transport_factory=lambda: self.fail("network called")), 1)
                self.assertIn("supervisor_activation_not_verified", error.getvalue())
                store.assert_not_called()

    def test_activation_requires_root_owned_deployment_and_exact_configured_worker(self):
        directory = SimpleNamespace(st_uid=0, st_mode=stat.S_IFDIR | 0o755)
        marker = SimpleNamespace(st_uid=0, st_mode=stat.S_IFREG | 0o644, st_size=7, st_nlink=1)
        wrong_mode = SimpleNamespace(**{**vars(marker), "st_mode": stat.S_IFREG | 0o664})
        wrong_owner = SimpleNamespace(**{**vars(marker), "st_uid": 1234})
        for config, data, allowed in (
            (marker, b"legacy\n", True),
            (marker, b"other\n", False),
            (wrong_mode, b"legacy\n", False),
            (wrong_owner, b"legacy\n", False),
        ):
            with self.subTest(config=config, data=data), \
                    patch.object(identity.os, "open", side_effect=[10, 11, 12]), \
                    patch.object(identity.os, "fstat", side_effect=[directory, directory, config]), \
                    patch.object(identity.os, "read", return_value=data), \
                    patch.object(identity.os, "close") as close:
                if allowed:
                    identity.require_preview_activation("legacy")
                else:
                    with self.assertRaisesRegex(identity.IdentityError, "supervisor_activation_not_verified"):
                        identity.require_preview_activation("legacy")
                self.assertEqual([12, 11, 10], [call.args[0] for call in close.call_args_list])

    def test_production_store_requires_distinct_identity_and_fixed_path(self):
        with self.assertRaisesRegex(auth.SiwcError, "worker_identity_required"):
            cli.dedicated_store(None)
        supervisor, worker = SimpleNamespace(pw_uid=1234), SimpleNamespace(pw_uid=2345)
        with patch.object(identity, "identities", return_value=(supervisor, worker)), \
                patch.object(identity, "require_current") as current, patch.object(identity, "open_state", return_value=8), \
                patch.object(cli.os, "close") as close, patch.dict(os.environ, {"HOME": "/untrusted"}):
            store = cli.dedicated_store("legacy")
            self.assertEqual(store.root, identity.STATE / "credentials")
            current.assert_called_once_with(1234)
            close.assert_called_once_with(8)
        with patch.object(identity, "identities", return_value=(supervisor, worker)), \
                patch.object(identity, "require_current", side_effect=identity.IdentityError("incorrect_process_identity")):
            with self.assertRaisesRegex(auth.SiwcError, "incorrect_process_identity"):
                cli.dedicated_store("legacy")


if __name__ == "__main__":
    unittest.main()
