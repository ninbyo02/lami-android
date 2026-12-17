"""Offline P2 contract tests; no real credentials, network or repository work."""
import contextlib
import http.client
import json
import os
from pathlib import Path
import subprocess
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from unittest.mock import patch

import server
from sources import resolve_source
import siwc_appserver_preview as app
import siwc_development as dev
import siwc_isolation_probe as isolation


class FakeRpc:
    def __init__(self, completion="completed", extra=None, answer=app.ANSWER):
        self.calls = []
        self.events = iter(([extra] if extra else []) + [
            {"method": "item/completed", "params": {"threadId": "t", "turnId": "u",
                  "item": {"id": "m", "type": "agentMessage", "text": answer}}},
            {"method": "turn/completed", "params": {"threadId": "t",
                  "turn": {"id": "u", "status": completion}}}
        ])

    def call(self, method, params, *, pending=None):
        self.calls.append((method, params))
        if method == "initialize":
            return {"userAgent": "fixture"}
        if method == "thread/start":
            return {"thread": {"id": "t"}}
        if method == "turn/start":
            return {"turn": {"id": "u"}}
        raise AssertionError(method)

    def send(self, method, params, *, notification=False):
        self.calls.append((method, params))

    def receive(self):
        return next(self.events)


class DevelopmentTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.config = {"state_dir": self.temp.name, "workspace": self.temp.name, "token": "pc-fixture",
            "siwc_enabled": True,  # Must not bypass the runtime gate.
            "sources": {"ollama": {"base_url": "http://127.0.0.1:11434/v1",
                                   "client_base_urls": ["http://pc.test:11434/v1"]}}}
        self.bridge = server.Bridge(self.config)

    def selection(self, **kw):
        return {"model": "fixture", "lami_codex": {"provider": "ollama",
            "base_url": "http://pc.test:11434/v1", **kw},
            "messages": [{"role": "user", "content": "fixture"}]}

    @contextlib.contextmanager
    def httpd(self):
        with server.ThreadingHTTPServer(("127.0.0.1", 0), server.Handler) as httpd:
            httpd.bridge = self.bridge
            thread = threading.Thread(target=httpd.serve_forever, kwargs={"poll_interval": .01}, daemon=True)
            thread.start()
            try:
                yield httpd.server_address
            finally:
                httpd.shutdown()
                thread.join()

    def request(self, address, method, path, payload=None, *, headers=None):
        with contextlib.closing(http.client.HTTPConnection(*address, timeout=3)) as client:
            headers = {"Authorization": "Bearer pc-fixture"} if headers is None else headers
            client.request(method, path, body=json.dumps(payload) if payload is not None else None, headers=headers)
            response = client.getresponse()
            return response.status, json.loads(response.read())

    def test_capabilities_only_exposes_static_routes_and_requires_pc_auth(self):
        with self.httpd() as address, patch.object(self.bridge, "check_codex_startup",
                                                     side_effect=AssertionError("must not start Codex")):
            self.assertEqual(401, self.request(address, "GET", dev.CAPABILITIES_PATH, headers={})[0])
            self.assertEqual(403, self.request(address, "GET", dev.CAPABILITIES_PATH,
                headers={"Authorization": "Bearer pc-fixture", "Origin": "https://fixture.invalid"})[0])
            status, body = self.request(address, "GET", dev.CAPABILITIES_PATH)
            self.assertEqual(200, status)
            self.assertEqual(dev.capabilities(), body)
            self.assertNotIn("pc-fixture", json.dumps(body))
            self.assertNotIn(self.temp.name, json.dumps(body))

    def test_explicit_cloud_and_api_routes_are_denied_before_any_execution(self):
        with self.httpd() as address, patch.object(self.bridge, "_run", side_effect=AssertionError("no run")):
            for route, code in ((dev.PLAN, "siwc_isolation_unverified"), (dev.API_KEY, "api_route_disabled")):
                for path in ("/v1/chat/completions", "/v1/model-release"):
                    status, body = self.request(address, "POST", path, self.selection(billing_route=route))
                    self.assertEqual(403, status)
                    self.assertEqual(code, body["error"]["code"])
                with self.assertRaises(dev.RouteUnavailable):
                    self.bridge.run(self.selection(billing_route=route), lambda _: None, lambda: None)

    def test_legacy_and_explicit_registered_source_keep_same_model(self):
        a = resolve_source(self.config, self.selection())
        b = resolve_source(self.config, self.selection(billing_route=dev.REGISTERED))
        self.assertEqual(a, b)
        for value in ("", None, {}, False, "other"):
            with self.assertRaisesRegex(dev.RouteUnavailable, "指定した課金経路"):
                resolve_source(self.config, self.selection(billing_route=value))
        payload = self.selection(billing_route=dev.REGISTERED)
        payload["billing_route"] = dev.PLAN
        with self.assertRaises(dev.RouteUnavailable):
            resolve_source(self.config, payload)

    def test_no_arbitrary_development_job_endpoint(self):
        with self.httpd() as address:
            self.assertEqual(404, self.request(address, "POST", "/v1/development/jobs", self.selection())[0])

    def test_official_provider_config_and_mock_launch_never_use_real_endpoint(self):
        config = app.official_plan_config()
        self.assertEqual("https://api.openai.com/v1", config["model_providers.openai_chatgpt_plan.base_url"])
        self.assertEqual("ACCESS_TOKEN", config["model_providers.openai_chatgpt_plan.env_key"])
        self.assertFalse(config["model_providers.openai_chatgpt_plan.requires_openai_auth"])
        args = app.fixture_command("/fixture/codex", 23456)
        self.assertNotIn("https://api.openai.com/v1", " ".join(args))
        self.assertIn('model_providers.openai_chatgpt_plan.base_url="http://127.0.0.1:23456/v1"', args)
        with patch.dict(os.environ, {"OPENAI_API_KEY": "real-looking-fixture", "ACCESS_TOKEN": "wrong",
                                     "SSH_AUTH_SOCK": "/secret", "CODEX_HOME": "/secret"}):
            env = app.fixture_env(Path(self.temp.name), "synthetic", "/fixture/codex")
        self.assertEqual("synthetic", env["ACCESS_TOKEN"])
        self.assertNotIn("OPENAI_API_KEY", env)
        self.assertNotIn("SSH_AUTH_SOCK", env)
        self.assertNotEqual("/secret", env["CODEX_HOME"])

    def test_fake_turn_correlates_ids_and_requires_completed_text(self):
        rpc = FakeRpc()
        result = app.offline_turn(rpc, Path(self.temp.name))
        self.assertEqual("completed", result["turn"])
        self.assertFalse(result["plan_access_verified"])
        self.assertEqual(["initialize", "initialized", "thread/start", "turn/start"],
                         [method for method, _ in rpc.calls])
        self.assertEqual(app.PLAN_PROVIDER, rpc.calls[2][1]["modelProvider"])
        for fixture in (FakeRpc(completion="failed"), FakeRpc(completion="interrupted"),
                       FakeRpc(answer="wrong"), FakeRpc(extra={"method": "item/started",
                         "params": {"threadId": "t", "turnId": "u", "item": {"type": "commandExecution"}}}),
                       FakeRpc(extra={"method": "item/completed", "params": {
                           "threadId": "other", "item": {"type": "agentMessage", "text": app.ANSWER}}})):
            with self.assertRaises(app.ProbeError):
                app.offline_turn(fixture, Path(self.temp.name))

    def test_loopback_fixture_only_one_fixed_inference_and_no_real_token(self):
        with app.responses_fixture() as (port, token, requests):
            def post(auth, **extra):
                body = {"model": app.MODEL, "store": False, "stream": True,
                        "input": [{"role": "user", "content": app.PROMPT}], **extra}
                req = urllib.request.Request(f"http://127.0.0.1:{port}/v1/responses",
                    data=json.dumps(body).encode(), headers={"Authorization": "Bearer " + auth})
                with urllib.request.urlopen(req, timeout=3) as response:
                    return response.read().decode()
            for auth, extra in (("bad", {}), (token, {"store": True}), (token, {"model": "wrong"})):
                with self.assertRaises(urllib.error.HTTPError):
                    post(auth, **extra)
            self.assertEqual([], requests)
            self.assertIn("response.completed", post(token))
            with self.assertRaises(urllib.error.HTTPError):
                post(token)
            self.assertEqual(1, len(requests))

    def test_isolation_probe_never_enables_cloud_even_on_pass(self):
        outputs = [
            (subprocess.CompletedProcess([], 0, json.dumps(dict.fromkeys(isolation.CHECKS, True)), ""), "passed"),
            (subprocess.CompletedProcess([], 2, json.dumps(dict.fromkeys(isolation.CHECKS, False)), ""), "failed"),
            (subprocess.CompletedProcess([], 1, "", "permission denied"), "unavailable"),
        ]
        for completed, state in outputs:
            with patch.object(isolation.shutil, "which", return_value="/usr/bin/bwrap"), patch.object(
                    isolation.subprocess, "run", return_value=completed):
                probe = isolation.run_probe()
            self.assertEqual(state, probe["state"])
            self.assertFalse(probe["execution_enabled"])
        self.assertFalse(next(r for r in dev.capabilities()["routes"] if r["id"] == dev.PLAN)["execution_enabled"])

    def test_isolation_command_does_not_mount_home_root_or_share_network(self):
        args = isolation.probe_command("/usr/bin/bwrap", "/tmp/synthetic", 123, 456)
        self.assertIn("--unshare-all", args)
        self.assertIn("--clearenv", args)
        self.assertNotIn("--share-net", args)
        for i, arg in enumerate(args):
            if arg in ("--bind", "--ro-bind"):
                self.assertNotIn(args[i+1], ("/", "/home", "/tmp", "/run", "/proc"))
