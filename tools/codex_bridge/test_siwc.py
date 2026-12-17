"""Offline and loopback-only tests. Never contact an OpenAI account."""
import contextlib
import io
import json
import os
from pathlib import Path
import tempfile
import threading
import time
import unittest
import urllib.parse
import urllib.error
import urllib.request
from unittest.mock import patch

import jwt
from cryptography.hazmat.primitives.asymmetric import rsa

import siwc_auth as auth
import siwc_cli as cli


def sse(*events):
    out = io.BytesIO(b"".join(b"data: " + json.dumps(e).encode() + b"\n\n" for e in events))
    out.headers = {"x-request-id": "req_fixture"}
    return out


class Fake:
    def __init__(self, key, jwk):
        self.key, self.jwk = key, jwk
        self.calls = []
        self.replies = []
        self.revoke_errors = []
        self.model_list = {"models": [{"slug": "fixture-model", "display_name": "Fixture", "visibility": "list"},
                                      {"slug": "internal", "display_name": "Hidden", "visibility": "hidden"}]}
        self.response = lambda: sse({"type": "response.output_text.delta", "delta": "LAMI OK"},
                                    {"type": "response.completed", "response": {"status": "completed"}})

    def json(self, url, **kwargs):
        self.calls.append((url, kwargs))
        if url == auth.DISCOVERY:
            return {"issuer": auth.ISSUER, "jwks_uri": auth.ISSUER + "/jwks-fixture",
                    "revocation_endpoint": auth.ISSUER + "/revoke-fixture"}
        if url == auth.ISSUER + "/jwks-fixture":
            return {"keys": [self.jwk]}
        if url == auth.TOKEN:
            item = self.replies.pop(0)
            if isinstance(item, Exception):
                raise item
            return item
        if url == auth.RESOURCE + "/models":
            return self.model_list
        raise AssertionError("unexpected route")

    @contextlib.contextmanager
    def open(self, url, **kwargs):
        self.calls.append((url, kwargs))
        if url != auth.RESOURCE + "/responses":
            raise AssertionError("unexpected route")
        with self.response() as response:
            yield response

    def revoke(self, url, form):
        self.calls.append((url, form))
        if self.revoke_errors:
            raise self.revoke_errors.pop(0)

    def token(self, client, nonce=None, sub="subject-1", *, scope=auth.SCOPES, **overrides):
        now = int(time.time())
        claims = {"iss": auth.ISSUER, "aud": client, "sub": sub, "email": "fixture@example.invalid",
                  "iat": now, "exp": now + 600}
        if nonce is not None:
            claims["nonce"] = nonce
        claims.update(overrides.pop("claims", {}))
        body = {"token_type": "Bearer", "access_token": "fixture-access",
                "refresh_token": "fixture-refresh", "scope": scope, "expires_in": 3600,
                "id_token": jwt.encode(claims, self.key, algorithm="RS256", headers={"kid": "fixture"})}
        body.update(overrides)
        return body


class SiwcTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        cls.jwk = json.loads(jwt.algorithms.RSAAlgorithm.to_jwk(cls.key.public_key()))
        cls.jwk.update(kid="fixture", alg="RS256", use="sig")

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name) / "siwc"
        self.store = auth.Store(self.root)
        self.fake = Fake(self.key, self.jwk)

    def authorize(self, host, previous=None, *, consent=False, client="oaiapp_fixture",
                  sub="subject-1", **token_fields):
        attempt = auth.Attempt(host, "http://127.0.0.1:23456/auth/callback", previous, consent=consent)
        query = {"state": attempt.state, "code": "fixture-code"}
        if previous is None:
            query["client_id"] = client
        resolved, code = attempt.callback("/auth/callback?" + urllib.parse.urlencode(query))
        self.fake.replies.append(self.fake.token(resolved, attempt.nonce, sub, **token_fields))
        return attempt, resolved, code

    def login(self, **kwargs):
        return auth.sign_in(self.store, self.fake, authorize=lambda *a, **k: self.authorize(*a, **k, **kwargs))

    def test_pkce_state_nonce_and_exchange_exact_redirect(self):
        a = auth.Attempt("urn:uuid:fixture", "http://127.0.0.1:12345/auth/callback")
        q = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(a.url()).query))
        self.assertEqual(auth.DYNAMIC, q["client_id"])
        self.assertEqual(auth.APP_NAME, q["agent_name_hint"])
        self.assertEqual("S256", q["code_challenge_method"])
        self.assertEqual(auth.b64url(__import__("hashlib").sha256(a.verifier.encode()).digest()), q["code_challenge"])
        self.assertNotIn(a.verifier, a.url())
        with self.assertRaisesRegex(auth.SiwcError, "invalid_callback_state"):
            a.callback("/auth/callback?state=wrong&code=fixture&client_id=oaiapp_fixture")
        client, code = a.callback("/auth/callback?" + urllib.parse.urlencode(
            {"state": a.state, "code": "fixture", "client_id": "oaiapp_fixture"}))
        self.fake.replies.append({})
        a.exchange(self.fake, client, code)
        self.assertEqual((auth.TOKEN, {"form": {"grant_type": "authorization_code",
            "client_id": client, "code": code, "code_verifier": a.verifier,
            "redirect_uri": q["redirect_uri"], "resource": auth.RESOURCE}}), self.fake.calls[-1])
        with self.assertRaisesRegex(auth.SiwcError, "invalid_callback_state"):
            a.callback("/auth/callback?state=" + a.state)

    def test_callback_denial_duplicate_and_missing_client(self):
        for query, error in (("error=access_denied", "access_denied"),
                             ("code=abc", "invalid_client_registration"),
                             ("code=abc&client_id=dynamic_agent_client", "invalid_client_registration"),
                             ("code=abc&code=def", "invalid_callback")):
            a = auth.Attempt("host", "http://127.0.0.1:1/auth/callback")
            with self.subTest(query=query), self.assertRaisesRegex(auth.SiwcError, error):
                a.callback("/auth/callback?state=" + a.state + "&" + query)

    def test_returning_client_cannot_be_swapped_or_hint_leaked(self):
        a = auth.Attempt("host", "http://127.0.0.1:1/auth/callback",
                         {"client_id": "oaiapp_same", "id_token": "secret-hint"}, consent=True)
        q = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(a.url()).query))
        self.assertEqual("oaiapp_same", q["client_id"])
        self.assertEqual("consent", q["prompt"])
        self.assertNotIn("agent_name_hint", q)
        self.assertNotIn("secret-hint", a.url())
        with self.assertRaisesRegex(auth.SiwcError, "client_registration_mismatch"):
            a.callback("/auth/callback?state=" + a.state + "&code=abc&client_id=oaiapp_other")

    def test_browser_loopback_listener_and_no_callback_logs(self):
        jobs = []
        def launch(url):
            q = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(url).query))
            self.assertTrue(q["redirect_uri"].startswith("http://127.0.0.1:"))
            def request():
                with urllib.request.urlopen(q["redirect_uri"] + "?" + urllib.parse.urlencode(
                    {"state": q["state"], "code": "fixture-secret-code", "client_id": "oaiapp_fixture"}),
                    timeout=4) as res:
                    self.assertEqual(200, res.status)
                    self.assertEqual("no-store", res.headers["Cache-Control"])
            t = threading.Thread(target=request)
            jobs.append(t)
            t.start()
            return True
        with contextlib.redirect_stderr(io.StringIO()) as logs:
            _, client, code = auth.browser_callback("host", launch=launch, timeout=5)
            for job in jobs:
                job.join()
        self.assertEqual(("oaiapp_fixture", "fixture-secret-code"), (client, code))
        self.assertNotIn("fixture-secret-code", logs.getvalue())

    def test_id_signature_nonce_issuer_audience_subject_checks(self):
        for overrides, expected in (({"claims": {"iss": "https://bad.example"}}, "invalid_id_token"),
                                    ({"claims": {"aud": "other"}}, "invalid_id_token"),
                                    ({"claims": {"exp": int(time.time()) - 5}}, "invalid_id_token"),
                                    ({"claims": {"nonce": "wrong"}}, "invalid_id_nonce"),
                                    ({"claims": {"aud": ["oaiapp_fixture", "other"]}}, "invalid_id_token"),
                                    ({"id_token": jwt.encode({"sub": "subject-1"}, "fixture" * 5, algorithm="HS256")},
                                     "invalid_id_token")):
            with self.subTest(overrides=list(overrides)), self.assertRaisesRegex(auth.SiwcError, expected):
                body = self.fake.token("oaiapp_fixture", "nonce", **overrides)
                auth.tokens(self.fake, body, "oaiapp_fixture", nonce="nonce")
        foreign = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        body = self.fake.token("oaiapp_fixture", "nonce")
        decoded = jwt.decode(body["id_token"], options={"verify_signature": False})
        body["id_token"] = jwt.encode(decoded, foreign, algorithm="RS256", headers={"kid": "fixture"})
        with self.assertRaisesRegex(auth.SiwcError, "invalid_id_token"):
            auth.tokens(self.fake, body, "oaiapp_fixture", nonce="nonce")

    def test_metadata_cannot_redirect_secrets(self):
        with self.assertRaisesRegex(auth.SiwcError, "invalid_oidc_metadata"):
            auth.secure_auth_url("https://auth.openai.com.evil.invalid/token")
        with self.assertRaisesRegex(auth.SiwcError, "invalid_oidc_metadata"):
            auth.secure_auth_url("http://auth.openai.com/token")
        redirect = auth.NoRedirect()
        self.assertIsNone(redirect.redirect_request(None, None, 302, None, None, "https://evil.invalid/"))

    def test_persist_host_account_isolation_and_permissions(self):
        with self.store.locked():
            ref1 = self.login()
            host = self.store.db["host_id"]
            ref2 = self.login(client="oaiapp_second")  # same email and subject, distinct registration
            self.assertNotEqual(ref1, ref2)
        with self.store.locked():
            self.assertEqual(host, self.store.db["host_id"])
            self.assertEqual("oaiapp_fixture", self.store.record(ref1)["client_id"])
            self.assertEqual("oaiapp_second", self.store.record(ref2)["client_id"])
            self.assertEqual(ref2, self.store.db["active"])
            status = json.dumps(cli.safe_status(self.store))
            self.assertNotIn("fixture-access", status)
            self.assertNotIn("fixture-refresh", status)
            self.assertNotIn("oaiapp_", status)
        self.assertEqual(0o700, self.root.stat().st_mode & 0o777)
        self.assertEqual(0o600, (self.root / "accounts.json").stat().st_mode & 0o777)

    def test_store_rejects_open_permissions_and_symlink(self):
        self.root.mkdir(mode=0o755)
        with self.assertRaisesRegex(auth.SiwcError, "unsafe_credential_store_permissions"):
            with self.store.locked():
                pass
        self.root.chmod(0o700)
        (self.root / "accounts.json").symlink_to("/dev/null")
        with self.assertRaises(OSError):
            with self.store.locked():
                pass

    def test_lock_serializes_rotating_credentials(self):
        started, finished = threading.Event(), threading.Event()
        observed = []
        def other():
            started.set()
            with auth.Store(self.root).locked() as store:
                observed.append(store.db["host_id"])
            finished.set()
        with self.store.locked():
            self.store.save()
            host = self.store.db["host_id"]
            worker = threading.Thread(target=other)
            worker.start()
            self.assertTrue(started.wait(1))
            self.assertFalse(finished.wait(0.05))
        worker.join(2)
        self.assertEqual([host], observed)

    def test_missing_plan_scope_keeps_identity_without_inference(self):
        with self.store.locked():
            ref = self.login(scope="openid profile email offline_access")
            self.assertEqual("consent_required", auth.account_status(self.store.record(ref)))
            calls = len(self.fake.calls)
            with self.assertRaisesRegex(auth.SiwcError, "consent_required"):
                auth.access_for(self.store, self.fake, ref)
            self.assertEqual(calls, len(self.fake.calls))

    def test_reauth_wrong_account_does_not_replace_saved_tokens(self):
        with self.store.locked():
            ref = self.login()
            saved = self.store.record(ref).copy()
            with self.assertRaisesRegex(auth.SiwcError, "account_identity_mismatch"):
                auth.sign_in(self.store, self.fake, ref,
                    authorize=lambda *a, **k: self.authorize(*a, **k, sub="other"))
            self.assertEqual(saved, self.store.record(ref))

    def test_invalid_grant_restarts_once_with_issued_client(self):
        observed = []
        def authorize(*a, **kw):
            observed.append(a[1])
            result = self.authorize(*a, **kw)
            if len(observed) == 1:
                self.fake.replies[0] = auth.SiwcError("invalid_grant", 400)
            return result
        with self.store.locked():
            auth.sign_in(self.store, self.fake, authorize=authorize)
        self.assertEqual([None, {"client_id": "oaiapp_fixture"}], observed)

    def test_refresh_rotates_and_uses_issued_client_without_scope(self):
        with self.store.locked():
            ref = self.login()
            self.fake.replies.append(self.fake.token("oaiapp_fixture", refresh_token="fixture-rotated"))
            record = auth.refresh(self.store, self.fake, ref)
            self.assertEqual("fixture-rotated", record["refresh_token"])
            form = next(kwargs["form"] for url, kwargs in reversed(self.fake.calls) if url == auth.TOKEN)
            self.assertEqual({"grant_type": "refresh_token", "client_id": "oaiapp_fixture",
                "refresh_token": "fixture-refresh", "resource": auth.RESOURCE}, form)
        with self.store.locked():
            self.assertEqual("fixture-rotated", self.store.record(ref)["refresh_token"])

    def test_refresh_temporary_error_preserves_record_terminal_error_clears_it(self):
        with self.store.locked():
            ref = self.login()
            self.fake.replies.append(auth.SiwcError("network_error"))
            with self.assertRaisesRegex(auth.SiwcError, "network_error"):
                auth.refresh(self.store, self.fake, ref)
            self.assertEqual("fixture-refresh", self.store.record(ref)["refresh_token"])
            self.fake.replies.append(auth.SiwcError("invalid_grant", 400))
            with self.assertRaisesRegex(auth.SiwcError, "invalid_grant"):
                auth.refresh(self.store, self.fake, ref)
            self.assertIsNone(self.store.record(ref)["refresh_token"])
            self.assertEqual("oaiapp_fixture", self.store.record(ref)["client_id"])

    def test_refresh_malformed_rotation_fails_closed(self):
        with self.store.locked():
            ref = self.login()
            self.fake.replies.append(self.fake.token("oaiapp_fixture", sub="other", refresh_token="rotation"))
            with self.assertRaisesRegex(auth.SiwcError, "account_identity_mismatch"):
                auth.refresh(self.store, self.fake, ref)
            self.assertIsNone(self.store.record(ref)["access_token"])

    def test_refresh_scope_reduction_stops_inference(self):
        with self.store.locked():
            ref = self.login()
            self.fake.replies.append(self.fake.token("oaiapp_fixture", scope="openid offline_access",
                                                     refresh_token="rotation"))
            self.store.record(ref)["expires_at"] = 0
            with self.assertRaisesRegex(auth.SiwcError, "consent_required"):
                auth.access_for(self.store, self.fake, ref)

    def test_revoke_retries_then_clears_and_retains_registration(self):
        with self.store.locked():
            ref = self.login()
            self.fake.revoke_errors = [auth.SiwcError("remote_error", 503), auth.SiwcError("network_error")]
            sleeps = []
            self.assertTrue(auth.sign_out(self.store, self.fake, ref, sleep=sleeps.append))
            self.assertEqual([1, 2], sleeps)
            self.assertIsNone(self.store.db["active"])
            self.assertIsNone(self.store.record(ref)["access_token"])
            self.assertEqual("oaiapp_fixture", self.store.record(ref)["client_id"])

    def test_revoke_failure_reports_unconfirmed_but_clears_locally(self):
        with self.store.locked():
            ref = self.login()
            self.fake.revoke_errors = [auth.SiwcError("remote_error", 403)]
            self.assertFalse(auth.sign_out(self.store, self.fake, ref))
            self.assertIsNone(self.store.record(ref)["id_token"])

    def test_smoke_explicit_model_and_fixed_body(self):
        result = cli.smoke(self.fake, "fixture-access", "fixture-model")
        self.assertEqual("completed", result["status"])
        url, kwargs = self.fake.calls[-1]
        self.assertEqual(auth.RESOURCE + "/responses", url)
        self.assertEqual({"model": "fixture-model", "input": [{"role": "user", "content": "Reply exactly: LAMI OK"}],
                          "store": False, "stream": True}, kwargs["body"])
        with self.assertRaisesRegex(auth.SiwcError, "model_not_in_account_catalog"):
            cli.smoke(self.fake, "fixture-access", "internal")
        self.assertEqual(auth.RESOURCE + "/models", self.fake.calls[-1][0])

    def test_response_limit_or_truncated_stream_is_never_success(self):
        for events, error in (([{"type": "response.failed", "response": {"error":
                                    {"code": "subscription_sharing_usage_limit_exceeded"}}}],
                               "subscription_sharing_usage_limit_exceeded"),
                              ([{"type": "response.output_text.delta", "delta": "LAMI OK"}], "incomplete_stream"),
                              ([{"type": "response.completed", "response": {"status": "failed"}}],
                               "unexpected_smoke_output")):
            self.fake.response = lambda: sse(*events)
            with self.subTest(error=error), self.assertRaisesRegex(auth.SiwcError, error):
                cli.smoke(self.fake, "fixture-access", "fixture-model")
        self.assertEqual(3, sum(url == auth.RESOURCE + "/responses" for url, _ in self.fake.calls))

    def test_cli_never_uses_network_without_explicit_optin_or_confirmation(self):
        def unexpected():
            raise AssertionError("network or store initialized before consent")
        for args, error in ((["sign-in", "--new"], "preview_opt_in_required"),
                            (["--enable-preview", "smoke", "--account", "id", "--model", "m"],
                             "explicit_plan_usage_confirmation_required")):
            with contextlib.redirect_stderr(io.StringIO()) as stderr:
                self.assertEqual(1, cli.main(args, store_factory=unexpected, transport_factory=unexpected))
            self.assertIn(error, stderr.getvalue())

    def test_activated_cli_signs_in_via_terminal_and_lists_models_without_running_inference(self):
        with patch("siwc_identity_boundary.require_preview_activation") as activation, \
                patch.object(cli, "dedicated_store", return_value=self.store), \
                patch.object(cli, "authorize_from_terminal", side_effect=self.authorize) as authorize, \
                contextlib.redirect_stdout(io.StringIO()) as stdout:
            args = ["--worker-user", "legacy", "--enable-preview"]
            self.assertEqual(0, cli.main(args + ["sign-in", "--new"], transport_factory=lambda: self.fake))
            ref = json.loads(stdout.getvalue())["active"]
            stdout.seek(0)
            stdout.truncate(0)
            self.assertEqual(0, cli.main(args + ["models", "--account", ref], transport_factory=lambda: self.fake))
            self.assertEqual("fixture-model", json.loads(stdout.getvalue())["models"][0]["slug"])
            self.assertNotIn("fixture-access", stdout.getvalue())
        authorize.assert_called_once()
        self.assertEqual(2, activation.call_count)
        self.assertFalse(any(url.endswith("/responses") for url, _ in self.fake.calls))

    def test_terminal_handoff_only_outputs_link_to_local_tty(self):
        written = []
        attempt = auth.Attempt("urn:uuid:fixture", "http://127.0.0.1:23456/auth/callback",
                               {"client_id": "fixture", "id_token": "retained-id-token"}, consent=True)

        class Terminal(io.StringIO):
            def isatty(self):
                return True

            def close(self):
                written.append(self.getvalue())
                super().close()

        def callback(host_id, previous, *, consent, launch):
            self.assertEqual(attempt.host_id, host_id)
            self.assertEqual(attempt.previous, previous)
            self.assertTrue(consent)
            self.assertTrue(launch(attempt.url()))
            return attempt, "fixture", "fixture-code"

        with patch.object(cli, "open", return_value=Terminal(), create=True) as terminal, \
                patch.object(cli, "browser_callback", side_effect=callback), \
                contextlib.redirect_stdout(io.StringIO()) as stdout, \
                contextlib.redirect_stderr(io.StringIO()) as stderr:
            _, client, code = cli.authorize_from_terminal(attempt.host_id, attempt.previous, consent=True)
        terminal.assert_called_once_with("/dev/tty", "w", encoding="utf-8")
        self.assertTrue(written[0].startswith("Continue with ChatGPT"))
        self.assertIn(attempt.url(), written[0])
        for secret in (attempt.verifier, "retained-id-token", code):
            self.assertNotIn(secret, written[0])
        self.assertEqual("fixture", client)
        self.assertEqual("", stdout.getvalue() + stderr.getvalue())

    def test_terminal_handoff_requires_local_tty(self):
        with patch.object(cli, "open", side_effect=OSError, create=True), \
                patch.object(cli, "browser_callback") as browser, \
                self.assertRaisesRegex(auth.SiwcError, "local_terminal_required"):
            cli.authorize_from_terminal("urn:uuid:fixture")
        browser.assert_not_called()

    def test_https_transport_pins_bearer_destination_and_rejects_redirects(self):
        class Response(io.BytesIO):
            status = 200
        transport = auth.Transport()
        seen = []
        def fake_open(request, timeout):
            seen.append(request)
            return Response(b'{"models":[]}')
        with patch.object(transport.opener, "open", side_effect=fake_open):
            with patch.dict(os.environ, {"OPENAI_API_KEY": "wrong-fixture"}):
                transport.json(auth.RESOURCE + "/models", access="correct-fixture")
            self.assertEqual("Bearer correct-fixture", seen[0].get_header("Authorization"))
            for url in ("https://evil.invalid/v1/models", auth.ISSUER + "/somepath"):
                with self.assertRaises(auth.SiwcError):
                    transport.json(url, access="correct-fixture")
        self.assertEqual(1, len(seen))

    def test_http_429_sanitized_without_raw_body_or_retry(self):
        transport = auth.Transport()
        error = urllib.error.HTTPError(auth.RESOURCE + "/responses", 429, "rate limited",
            {"x-request-id": "req_fixture"}, io.BytesIO(json.dumps({"error": {
                "code": "subscription_sharing_usage_limit_exceeded",
                "message": "fixture-secret-message"}}).encode()))
        with patch.object(transport.opener, "open", side_effect=error) as request:
            with self.assertRaises(auth.SiwcError) as raised:
                transport.json(auth.RESOURCE + "/models", access="fixture-access")
            self.assertEqual(429, raised.exception.status)
            self.assertEqual("req_fixture", raised.exception.request_id)
            self.assertNotIn("fixture-secret-message", str(raised.exception))
            request.assert_called_once()

    def test_local_status_never_initializes_transport(self):
        with self.store.locked():
            self.login()
        def unexpected():
            raise AssertionError("network")
        with contextlib.redirect_stdout(io.StringIO()) as stdout:
            self.assertEqual(0, cli.main(["status"], store_factory=lambda: self.store,
                                          transport_factory=unexpected))
        out = json.loads(stdout.getvalue())
        self.assertEqual("authorized", out["accounts"][0]["status"])
        self.assertNotIn("fixture-access", stdout.getvalue())

    def test_model_catalog_rejects_wrong_shape(self):
        self.fake.model_list = {"data": [{"id": "legacy-format"}]}
        with self.assertRaisesRegex(auth.SiwcError, "invalid_model_catalog"):
            cli.catalog(self.fake, "fixture-access")

    def test_refresh_invalid_json_clears_potentially_rotated_session(self):
        with self.store.locked():
            ref = self.login()
            self.fake.replies.append(auth.SiwcError("invalid_json_response"))
            with self.assertRaisesRegex(auth.SiwcError, "invalid_json_response"):
                auth.refresh(self.store, self.fake, ref)
            self.assertIsNone(self.store.record(ref)["refresh_token"])

    def test_legacy_openai_env_is_never_used_by_transport(self):
        with patch.dict(os.environ, {"OPENAI_API_KEY": "do-not-use-fixture"}):
            with self.store.locked():
                ref = self.login()
                self.assertEqual("fixture-access", auth.access_for(self.store, self.fake, ref))
            self.assertNotIn("do-not-use-fixture", repr(self.fake.calls))


if __name__ == "__main__":
    unittest.main()
