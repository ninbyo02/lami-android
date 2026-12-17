"""PC-only, opt-in Sign in with ChatGPT client. Not imported by the bridge.

No API-key or legacy Codex authentication fallback. All credentials are kept on
the trusted PC. Do not give an untrusted coding worker access to this module's
store or process; the existing write-only Landlock sandbox is insufficient.
"""
from __future__ import annotations

import base64
import contextlib
import fcntl
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import stat
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import webbrowser

ISSUER = "https://auth.openai.com"
AUTH = ISSUER + "/api/accounts/authorize"
TOKEN = ISSUER + "/api/accounts/oauth/token"
DISCOVERY = ISSUER + "/.well-known/openid-configuration"
RESOURCE = "https://api.openai.com/v1"
APP_NAME = "LAMI"
DYNAMIC = "dynamic_agent_client"
SCOPES = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
PLAN_SCOPES = {"chatgpt.tokens.use.direct", "resource.invoke"}
USAGE_URL = "https://chatgpt.com/settings/usage"
REAUTH_CODES = {"invalid_grant", "invalid_refresh_token", "token_expired",
                "refresh_token_expired", "refresh_token_invalidated", "refresh_token_reused"}
MAX_JSON = 2 * 1024 * 1024
SAFE_CODE = re.compile(r"[a-zA-Z0-9_.-]{1,128}\Z")
# Never print an arbitrary server-provided error code or raw response.
KNOWN_CODES = REAUTH_CODES | {
    "invalid_client", "access_denied", "subscription_sharing_user_not_eligible",
    "subscription_sharing_usage_limit_exceeded", "subscription_sharing_usage_unavailable",
    "subscription_sharing_unsupported_capability", "subscription_sharing_route_not_supported",
    "subscription_sharing_invalid_user", "subscription_sharing_user_unavailable",
    "chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context",
}


class SiwcError(Exception):
    def __init__(self, code, status=None, request_id=None):
        self.code, self.status = code, status
        self.request_id = safe_request_id(request_id)
        super().__init__(code if status is None else f"{code} (HTTP {status})")


def safe_request_id(value):
    # Only a normal opaque ID, never an upstream message or URL.
    return value if isinstance(value, str) and value.startswith("req_") and SAFE_CODE.fullmatch(value) else None


def remote_code(body):
    if isinstance(body, dict):
        error = body.get("error")
        code = error.get("code") if isinstance(error, dict) else error
        if code is None:
            code = body.get("code")
        if isinstance(code, str) and code in KNOWN_CODES:
            return code
    return "remote_error"


def require_string(value, code):
    if not isinstance(value, str) or not value or len(value) > 65536:
        raise SiwcError(code)
    return value


def header_token(value):
    value = require_string(value, "invalid_token_response")
    if any(ord(c) < 33 or ord(c) > 126 for c in value):
        raise SiwcError("invalid_token_response")
    return value


def issued_client(value):
    value = require_string(value, "invalid_client_registration")
    if value == DYNAMIC or not SAFE_CODE.fullmatch(value):
        raise SiwcError("invalid_client_registration")
    return value


def b64url(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def secure_auth_url(url):
    parts = urllib.parse.urlsplit(require_string(url, "invalid_oidc_metadata"))
    if (parts.scheme != "https" or parts.netloc != "auth.openai.com" or
            not parts.path or parts.query or parts.fragment):
        raise SiwcError("invalid_oidc_metadata")
    return url


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class Transport:
    """Verified HTTPS, fixed destinations, no redirects; no raw logging."""
    def __init__(self):
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    @contextlib.contextmanager
    def open(self, url, *, form=None, body=None, access=None):
        if url not in (RESOURCE + "/models", RESOURCE + "/responses"):
            secure_auth_url(url)
            if access is not None:
                raise SiwcError("invalid_auth_destination")
        headers = {"Accept": "application/json"}
        data = None
        if form is not None:
            data = urllib.parse.urlencode(form).encode()
            headers["Content-Type"] = "application/x-www-form-urlencoded"
        if body is not None:
            if form is not None:
                raise SiwcError("invalid_request")
            data = json.dumps(body).encode()
            headers.update({"Content-Type": "application/json", "Accept": "text/event-stream"})
        if access is not None:
            headers["Authorization"] = "Bearer " + header_token(access)
        try:
            with self.opener.open(urllib.request.Request(url, data=data, headers=headers), timeout=30) as res:
                if res.status != 200:
                    raise SiwcError("unexpected_http_status", res.status)
                yield res
        except urllib.error.HTTPError as exc:
            try:
                raw = exc.read(MAX_JSON + 1)
                error = json.loads(raw) if len(raw) <= MAX_JSON else {}
            except (OSError, ValueError):
                error = {}
            finally:
                exc.close()
            raise SiwcError(remote_code(error), exc.code, exc.headers.get("x-request-id")) from None
        except (OSError, urllib.error.URLError):
            raise SiwcError("network_error") from None

    def json(self, url, **kwargs):
        with self.open(url, **kwargs) as res:
            raw = res.read(MAX_JSON + 1)
        try:
            body = json.loads(raw) if len(raw) <= MAX_JSON else None
        except (ValueError, UnicodeError):
            body = None
        if not isinstance(body, dict):
            raise SiwcError("invalid_json_response")
        return body

    def revoke(self, url, form):
        with self.open(url, form=form):
            pass


class Store:
    """One atomic, owner-only database; each registration has its own record.

    The advisory lock covers token rotation and atomic replacement across CLI
    processes. This protects against accidental concurrent access, not same-UID
    adversaries; deployment must isolate the worker before enabling tools.
    """
    def __init__(self, root):
        # Production callers must supply the verified dedicated supervisor path.
        # Never derive credential storage from HOME or the legacy worker UID.
        self.root = Path(root)
        self.fd = None
        self.db = None

    @staticmethod
    def check(fd, *, directory=False):
        st = os.fstat(fd)
        mode, kind = (0o700, stat.S_ISDIR) if directory else (0o600, stat.S_ISREG)
        if (st.st_uid != os.getuid() or not kind(st.st_mode) or
                stat.S_IMODE(st.st_mode) != mode or (not directory and st.st_nlink != 1)):
            raise SiwcError("unsafe_credential_store_permissions")

    @contextlib.contextmanager
    def locked(self):
        if self.fd is not None:
            raise SiwcError("store_already_locked")
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        fd = os.open(self.root, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        lock = None
        try:
            self.check(fd, directory=True)
            self.fd = fd
            lock = os.open("lock", os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW | os.O_NONBLOCK,
                           0o600, dir_fd=fd)
            self.check(lock)
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.db = self.load()
            yield self
        finally:
            self.db = None
            self.fd = None
            if lock is not None:
                os.close(lock)
            os.close(fd)

    def load(self):
        try:
            fd = os.open("accounts.json", os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=self.fd)
        except FileNotFoundError:
            return {"version": 1, "host_id": "urn:uuid:" + str(uuid.uuid4()),
                    "active": None, "accounts": {}}
        with os.fdopen(fd, "rb") as file:
            self.check(file.fileno())
            raw = file.read(MAX_JSON + 1)
        try:
            db = json.loads(raw) if len(raw) <= MAX_JSON else None
            if (not isinstance(db, dict) or db.get("version") != 1 or
                    not isinstance(db.get("accounts"), dict) or
                    not isinstance(db.get("host_id"), str) or
                    not db["host_id"].startswith("urn:uuid:")):
                raise ValueError()
            uuid.UUID(db["host_id"][9:])
            if db.get("active") is not None and db["active"] not in db["accounts"]:
                raise ValueError()
            for ref, record in db["accounts"].items():
                if (not isinstance(ref, str) or not isinstance(record, dict) or
                        not isinstance(record.get("subject"), str) or
                        record.get("issuer") != ISSUER or record.get("host_id") != db["host_id"]):
                    raise ValueError()
                issued_client(record.get("client_id"))
        except (TypeError, ValueError, KeyError, SiwcError):
            raise SiwcError("invalid_credential_store") from None
        return db

    def save(self):
        if self.fd is None:
            raise SiwcError("store_not_locked")
        raw = (json.dumps(self.db, ensure_ascii=False, separators=(",", ":")) + "\n").encode()
        if len(raw) > MAX_JSON:
            raise SiwcError("credential_store_too_large")
        name = ".accounts-" + secrets.token_hex(16)
        fd = os.open(name, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW,
                     0o600, dir_fd=self.fd)
        try:
            with os.fdopen(fd, "wb") as file:
                file.write(raw)
                file.flush()
                os.fsync(file.fileno())
            os.replace(name, "accounts.json", src_dir_fd=self.fd, dst_dir_fd=self.fd)
            os.fsync(self.fd)
        finally:
            with contextlib.suppress(FileNotFoundError):
                os.unlink(name, dir_fd=self.fd)

    def record(self, ref):
        record = self.db["accounts"].get(ref)
        if not record:
            raise SiwcError("unknown_account")
        return record


class Attempt:
    def __init__(self, host_id, redirect_uri, previous=None, *, consent=False):
        self.host_id, self.redirect_uri, self.previous = host_id, redirect_uri, previous
        self.state = secrets.token_urlsafe(32)
        self.nonce = secrets.token_urlsafe(32)
        self.verifier = secrets.token_urlsafe(48)
        self.consent = consent
        self.consumed = False

    def url(self):
        fields = {"client_id": self.previous["client_id"] if self.previous else DYNAMIC,
                  "ext_agent_host_id": self.host_id, "response_type": "code",
                  "redirect_uri": self.redirect_uri, "scope": SCOPES, "resource": RESOURCE,
                  "state": self.state, "nonce": self.nonce, "code_challenge_method": "S256",
                  "code_challenge": b64url(hashlib.sha256(self.verifier.encode()).digest())}
        if not self.previous:
            fields["agent_name_hint"] = APP_NAME
        # Do not put the retained ID token in the browser launch arguments.
        if self.consent:
            fields["prompt"] = "consent"
        return AUTH + "?" + urllib.parse.urlencode(fields)

    def callback(self, target):
        try:
            parts = urllib.parse.urlsplit(target)
        except ValueError:
            raise SiwcError("invalid_callback") from None
        if parts.path != "/auth/callback" or parts.scheme or parts.netloc or parts.fragment:
            raise SiwcError("invalid_callback_path")
        try:
            query = urllib.parse.parse_qs(parts.query, keep_blank_values=True, max_num_fields=20)
            if len(target) > 16384 or any(len(values) != 1 for values in query.values()):
                raise ValueError()
            fields = {key: values[0] for key, values in query.items()}
        except ValueError:
            raise SiwcError("invalid_callback") from None
        state = fields.get("state", "")
        if self.consumed or not hmac.compare_digest(state.encode(), self.state.encode()):
            raise SiwcError("invalid_callback_state")
        self.consumed = True
        if "error" in fields:
            raise SiwcError("access_denied" if fields["error"] == "access_denied" else "authorization_failed")
        client = fields.get("client_id")
        if self.previous:
            if client is not None and client != self.previous["client_id"]:
                raise SiwcError("client_registration_mismatch")
            client = self.previous["client_id"]
        return issued_client(client), require_string(fields.get("code"), "missing_authorization_code")

    def exchange(self, transport, client_id, code):
        return transport.json(TOKEN, form={"grant_type": "authorization_code", "client_id": client_id,
                            "code": code, "code_verifier": self.verifier,
                            "redirect_uri": self.redirect_uri, "resource": RESOURCE})


def browser_callback(host_id, previous=None, *, consent=False, launch=webbrowser.open, timeout=180):
    """Start a loopback-only listener before opening the system browser."""
    class Loopback(HTTPServer):
        def handle_error(self, request, client_address):
            # No traceback or request details in the OAuth listener.
            pass

        def get_request(self):
            connection, address = super().get_request()
            connection.settimeout(2)
            return connection, address

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_args):
            pass  # Never log an OAuth callback URL.
        def do_GET(self):
            if self.headers.get("Host") != f"127.0.0.1:{self.server.server_port}":
                self.send_error(400, "Invalid host")
                return
            try:
                self.server.result = self.server.attempt.callback(self.path)
                status, message = 200, b"Callback received. Continue in the LAMI terminal."
            except SiwcError as error:
                if self.server.attempt.consumed:
                    self.server.result = error
                status, message = 400, b"Callback rejected. Continue in the LAMI terminal."
            self.send_response(status)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Referrer-Policy", "no-referrer")
            self.send_header("Content-Security-Policy", "default-src 'none'")
            self.send_header("Content-Length", str(len(message)))
            self.end_headers()
            self.wfile.write(message)

    with Loopback(("127.0.0.1", 0), Handler) as server:
        server.timeout = 0.5
        server.result = None
        attempt = Attempt(host_id, f"http://127.0.0.1:{server.server_port}/auth/callback",
                          previous, consent=consent)
        server.attempt = attempt
        if not launch(attempt.url()):
            raise SiwcError("browser_launch_failed")
        deadline = time.monotonic() + timeout
        while server.result is None and time.monotonic() < deadline:
            server.handle_request()
        if server.result is None:
            raise SiwcError("authorization_timeout")
        if isinstance(server.result, SiwcError):
            raise server.result
        return attempt, *server.result


def discovery(transport):
    metadata = transport.json(DISCOVERY)
    if metadata.get("issuer") != ISSUER:
        raise SiwcError("invalid_oidc_metadata")
    return metadata


def verify_id(transport, token, client_id, *, nonce=None, subject=None):
    """Verify signature and claims with a trusted issuer JWKS, not token-supplied keys."""
    import jwt
    token = require_string(token, "invalid_id_token")
    try:
        header = jwt.get_unverified_header(token)
        if header.get("alg") != "RS256" or not isinstance(header.get("kid"), str):
            raise SiwcError("invalid_id_token")
        jwks = transport.json(secure_auth_url(discovery(transport).get("jwks_uri")))
        keys = jwks.get("keys")
        if not isinstance(keys, list):
            raise SiwcError("invalid_id_token")
        matches = [key for key in keys if isinstance(key, dict) and key.get("kid") == header["kid"]
                   and key.get("kty") == "RSA" and key.get("use", "sig") == "sig"
                   and key.get("alg", "RS256") == "RS256"]
        if len(matches) != 1:
            raise SiwcError("invalid_id_token")
        public = jwt.PyJWK.from_dict(matches[0], algorithm="RS256").key
        if public.key_size < 2048:
            raise SiwcError("invalid_id_token")
        claims = jwt.decode(token, public, algorithms=["RS256"], issuer=ISSUER, audience=client_id,
                            options={"require": ["iss", "aud", "exp", "iat", "sub"]})
        if (isinstance(claims["aud"], list) and len(claims["aud"]) > 1 or "azp" in claims):
            if claims.get("azp") != client_id:
                raise SiwcError("invalid_id_token")
        if nonce is not None and (not isinstance(claims.get("nonce"), str) or
                                  not hmac.compare_digest(claims["nonce"].encode(), nonce.encode())):
            raise SiwcError("invalid_id_nonce")
        if not claims["sub"] or (subject is not None and claims["sub"] != subject):
            raise SiwcError("account_identity_mismatch")
        return claims
    except (jwt.PyJWTError, ValueError, TypeError, KeyError, AttributeError):
        raise SiwcError("invalid_id_token") from None


def tokens(transport, body, client_id, *, nonce=None, previous=None):
    """Create a complete replacement; do not partially overwrite rotating credentials."""
    if not isinstance(body.get("token_type"), str) or body["token_type"].lower() != "bearer":
        raise SiwcError("invalid_token_response")
    access = header_token(body.get("access_token"))
    duration = body.get("expires_in")
    scope = body.get("scope")
    if scope is None and nonce is None and previous is not None:
        scope = " ".join(previous["scopes"])
    if (type(duration) is not int or not 0 < duration <= 86400 or
            not isinstance(scope, str) or len(scope) > 4096):
        raise SiwcError("invalid_token_response")
    scopes = sorted(set(scope.split()))
    refresh = body.get("refresh_token")
    if refresh is None and ("offline_access" in scopes or nonce is None):
        raise SiwcError("invalid_token_response")
    if refresh is not None:
        refresh = header_token(refresh)
    # A refresh must always return a replacement token in this flow.
    if nonce is None and previous and refresh == previous.get("refresh_token"):
        raise SiwcError("invalid_token_response")
    identity = body.get("id_token")
    if nonce is not None or identity is not None:
        claims = verify_id(transport, identity, client_id, nonce=nonce,
                           subject=previous["subject"] if previous else None)
        subject = claims["sub"]
        email = claims.get("email") if isinstance(claims.get("email"), str) else ""
    elif previous:
        subject, email, identity = previous["subject"], previous["email"], previous.get("id_token")
    else:
        raise SiwcError("invalid_id_token")
    now = int(time.time())
    earliest = body.get("earliest_refresh_at")
    return {"client_id": client_id, "subject": subject, "email": email, "issuer": ISSUER,
            "id_token": identity, "access_token": access, "refresh_token": refresh,
            "scopes": scopes, "expires_at": now + duration, "saved_at": now,
            "earliest_refresh_at": earliest if type(earliest) is int else None}


def clear_tokens(record):
    record.update({"id_token": None, "access_token": None, "refresh_token": None,
                   "scopes": [], "expires_at": 0, "earliest_refresh_at": None})


def account_status(record):
    if not record.get("access_token"):
        return "signed_out"
    if not PLAN_SCOPES.issubset(record.get("scopes", [])):
        return "consent_required"
    if record["expires_at"] <= time.time():
        return "refresh_required" if record.get("refresh_token") else "reauth_required"
    return "authorized"  # Permission, not proof of model access or remaining allowance.


def sign_in(store, transport, ref=None, *, consent=False, authorize=browser_callback):
    previous = store.record(ref) if ref is not None else None
    store.save()  # Persist host identity before launching the browser.
    attempt, client, code = authorize(store.db["host_id"], previous, consent=consent)
    # Do not permit a dynamic registration to overwrite a saved registration.
    if previous is None and any(r["client_id"] == client for r in store.db["accounts"].values()):
        raise SiwcError("client_registration_conflict")
    try:
        body = attempt.exchange(transport, client, code)
    except SiwcError as error:
        if error.code != "invalid_grant":
            raise
        # One fresh authorization for the same issued client ID; a new
        # registration is not trusted or persisted until identity validates.
        pending = previous or {"client_id": client}
        attempt, retry_client, code = authorize(store.db["host_id"], pending, consent=consent)
        if retry_client != client:
            raise SiwcError("client_registration_mismatch")
        body = attempt.exchange(transport, client, code)
    record = tokens(transport, body, client, nonce=attempt.nonce, previous=previous)
    record["host_id"] = store.db["host_id"]
    ref = ref or str(uuid.uuid4())
    store.db["accounts"][ref] = record
    store.db["active"] = ref
    store.save()
    return ref


def refresh(store, transport, ref, *, only_if_needed=False):
    record = store.record(ref)
    status = account_status(record)
    if status in ("signed_out", "consent_required", "reauth_required"):
        raise SiwcError(status)
    now = int(time.time())
    if only_if_needed and record["expires_at"] > now + 60:
        return record
    earliest = record.get("earliest_refresh_at")
    if type(earliest) is int and earliest > now:
        if only_if_needed and record["expires_at"] > now:
            return record
        raise SiwcError("refresh_too_early")
    if not record.get("refresh_token"):
        if only_if_needed and record["expires_at"] > now:
            return record
        raise SiwcError("reauth_required")
    try:
        body = transport.json(TOKEN, form={"grant_type": "refresh_token", "client_id": record["client_id"],
                         "refresh_token": record["refresh_token"], "resource": RESOURCE})
    except SiwcError as error:
        if error.code in REAUTH_CODES or error.code == "invalid_json_response":
            # A malformed successful response may already have rotated the token.
            clear_tokens(record)
            store.save()
        raise
    # Once rotation succeeded, the old refresh token must not be reused even if
    # validation of the replacement fails. Preserve the account registration.
    try:
        replacement = tokens(transport, body, record["client_id"], previous=record)
    except SiwcError:
        clear_tokens(record)
        store.save()
        raise
    replacement["host_id"] = store.db["host_id"]
    store.db["accounts"][ref] = replacement
    store.save()
    return replacement


def access_for(store, transport, ref):
    record = refresh(store, transport, ref, only_if_needed=True)
    if account_status(record) != "authorized":
        raise SiwcError(account_status(record))
    return header_token(record["access_token"])


def sign_out(store, transport, ref, *, sleep=time.sleep):
    record = store.record(ref)
    confirmed = False
    if record.get("refresh_token"):
        try:
            url = secure_auth_url(discovery(transport).get("revocation_endpoint"))
            for attempt in range(3):
                try:
                    transport.revoke(url, {"token": record["refresh_token"],
                        "token_type_hint": "refresh_token", "client_id": record["client_id"]})
                    confirmed = True
                    break
                except SiwcError as error:
                    if (error.code != "network_error" and (error.status or 0) < 500) or attempt == 2:
                        break
                    sleep(2 ** attempt)
        except SiwcError:
            pass
    clear_tokens(record)
    if store.db["active"] == ref:
        store.db["active"] = None
    store.save()
    return confirmed
