"""Explicit PC-only preview commands; no bridge, shell tools or API-key use."""
from __future__ import annotations

import argparse
import json
import os
import sys
import time

from siwc_auth import (Store, Transport, SiwcError, RESOURCE, USAGE_URL, MAX_JSON,
                       account_status, access_for, browser_callback, refresh, remote_code, sign_in, sign_out)


def catalog(transport, access):
    body = transport.json(RESOURCE + "/models", access=access)
    models = body.get("models")
    if not isinstance(models, list):
        raise SiwcError("invalid_model_catalog")
    result = []
    for entry in models:
        if not isinstance(entry, dict) or entry.get("visibility") != "list":
            continue
        slug, label = entry.get("slug"), entry.get("display_name")
        if not isinstance(slug, str) or not slug or len(slug) > 256:
            raise SiwcError("invalid_model_catalog")
        if not isinstance(label, str) or not label or len(label) > 256:
            raise SiwcError("invalid_model_catalog")
        result.append({"slug": slug, "display_name": label})
    if len({m["slug"] for m in result}) != len(result):
        raise SiwcError("invalid_model_catalog")
    return result


def event_data(response, *, timeout=90):
    deadline = time.monotonic() + timeout
    pending, size, total = [], 0, 0
    while True:
        if time.monotonic() >= deadline:
            raise SiwcError("smoke_timeout")
        line = response.readline(MAX_JSON + 1)
        if not line:
            if pending:
                raise SiwcError("incomplete_stream")
            return
        total += len(line)
        if len(line) > MAX_JSON or total > 4 * MAX_JSON:
            raise SiwcError("stream_too_large")
        line = line.rstrip(b"\r\n")
        if line.startswith(b"data:"):
            part = line[5:].removeprefix(b" ")
            size += len(part) + 1
            if size > MAX_JSON:
                raise SiwcError("stream_too_large")
            pending.append(part)
        elif not line and pending:
            try:
                event = json.loads(b"\n".join(pending))
            except (ValueError, UnicodeError):
                raise SiwcError("invalid_stream_event") from None
            if not isinstance(event, dict):
                raise SiwcError("invalid_stream_event")
            yield event
            pending, size = [], 0


def smoke(transport, access, model):
    """Exactly one explicitly authorized inference with fixed harmless input.

    No repo content, tools, arbitrary prompt or automatic retry. A completed
    response proves access for this request, not free usage or future allowance.
    """
    if model not in {item["slug"] for item in catalog(transport, access)}:
        raise SiwcError("model_not_in_account_catalog")
    body = {"model": model, "input": [{"role": "user", "content": "Reply exactly: LAMI OK"}],
            "store": False, "stream": True}
    answer = ""
    with transport.open(RESOURCE + "/responses", body=body, access=access) as response:
        for event in event_data(response):
            kind = event.get("type")
            if kind in ("error", "response.failed", "response.incomplete"):
                error = event.get("response", event)
                raise SiwcError(remote_code(error) if isinstance(error, dict) else "remote_error",
                                request_id=response.headers.get("x-request-id"))
            if kind == "response.output_text.delta":
                delta = event.get("delta")
                if not isinstance(delta, str) or len(answer) + len(delta) > 256:
                    raise SiwcError("unexpected_smoke_output")
                answer += delta
            if kind == "response.completed":
                completed = event.get("response", {})
                if not isinstance(completed, dict):
                    raise SiwcError("invalid_stream_event")
                status = completed.get("status")
                if status not in (None, "completed") or answer.strip() != "LAMI OK":
                    raise SiwcError("unexpected_smoke_output")
                return {"status": "completed", "model": model, "billing_route": "chatgpt_plan"}
    raise SiwcError("incomplete_stream")


def safe_status(store):
    # Deliberately exclude client_id, host_id, sub, tokens, scopes and filenames.
    return {"billing_route": "chatgpt_plan", "usage_settings": USAGE_URL,
            "active": store.db["active"],
            "accounts": [{"ref": ref, "email": r.get("email", ""),
                          "status": account_status(r)} for ref, r in store.db["accounts"].items()]}


def dedicated_store(worker_user):
    # Only the deployment's dedicated OS identity can open the real store.
    # Tests inject a synthetic store; there is no CLI flag for an alternate path.
    from siwc_identity_boundary import STATE, IdentityError, identities, require_current, open_state
    if not worker_user:
        raise SiwcError("worker_identity_required")
    try:
        supervisor, _ = identities(worker_user)
        require_current(supervisor.pw_uid)
        fd = open_state(supervisor.pw_uid)
        os.close(fd)
    except IdentityError as error:
        raise SiwcError(error.args[0]) from None
    return Store(STATE / "credentials")


def authorize_from_terminal(host_id, previous=None, *, consent=False):
    # Let the operator open their own browser. The dedicated account never
    # inherits the desktop session or sends authorization parameters to a log.
    try:
        terminal = open("/dev/tty", "w", encoding="utf-8")
    except OSError:
        raise SiwcError("local_terminal_required") from None
    with terminal:
        if not terminal.isatty():
            raise SiwcError("local_terminal_required")

        def show_link(url):
            terminal.write("Continue with ChatGPT in a browser on this PC:\n" + url + "\n")
            terminal.flush()
            return True

        return browser_callback(host_id, previous, consent=consent, launch=show_link)


def main(argv=None, *, store_factory=None, transport_factory=Transport):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--worker-user", help="Existing bridge OS account (required for dedicated store)")
    parser.add_argument("--enable-preview", action="store_true",
                        help="Explicit opt-in for a PC-side network operation")
    sub = parser.add_subparsers(dest="action", required=True)
    sub.add_parser("status", help="Local account status, no network")
    login = sub.add_parser("sign-in", help="Show the consent link in the local terminal")
    choice = login.add_mutually_exclusive_group(required=True)
    choice.add_argument("--new", action="store_true")
    choice.add_argument("--account", help="Saved account ref from status")
    login.add_argument("--consent", action="store_true", help="Explicitly request plan permission again")
    for action in ("select", "refresh", "sign-out", "models", "smoke"):
        command = sub.add_parser(action)
        command.add_argument("--account", required=True, help="Exact saved account ref")
        if action == "smoke":
            command.add_argument("--model", required=True, help="Exact account catalog slug")
            command.add_argument("--confirm-plan-usage", action="store_true",
                help="One real inference uses your ChatGPT allowance/available credits")
    args = parser.parse_args(argv)
    try:
        if args.action not in ("status", "select", "sign-out") and not args.enable_preview:
            raise SiwcError("preview_opt_in_required")
        if args.action == "smoke" and not args.confirm_plan_usage:
            raise SiwcError("explicit_plan_usage_confirmation_required")
        if args.action == "sign-in" and args.new and args.consent:
            raise SiwcError("consent_requires_saved_account")
        real_store = store_factory is None
        if real_store:
            if args.action in ("sign-in", "refresh", "models", "smoke"):
                from siwc_identity_boundary import IdentityError, require_preview_activation
                if not args.worker_user:
                    raise SiwcError("supervisor_activation_not_verified")
                try:
                    require_preview_activation(args.worker_user)
                except IdentityError as error:
                    raise SiwcError(error.args[0]) from None
            store_factory = lambda: dedicated_store(args.worker_user)
        # Verify optional dependency before opening an OAuth browser or refreshing.
        if args.action in ("sign-in", "refresh", "models", "smoke"):
            try:
                import jwt  # noqa: F401
                import cryptography  # noqa: F401
            except ImportError:
                raise SiwcError("install_requirements_siwc") from None
        with store_factory().locked() as store:
            if args.action == "status":
                result = safe_status(store)
            elif args.action == "select":
                store.record(args.account)
                store.db["active"] = args.account
                store.save()
                result = safe_status(store)
            else:
                transport = transport_factory()
                if args.action == "sign-in":
                    authorize = authorize_from_terminal if real_store else browser_callback
                    sign_in(store, transport, args.account, consent=args.consent, authorize=authorize)
                    result = safe_status(store)
                elif args.action == "refresh":
                    refresh(store, transport, args.account)
                    result = safe_status(store)
                elif args.action == "sign-out":
                    confirmed = sign_out(store, transport, args.account)
                    result = {"status": "signed_out", "remote_revocation_confirmed": confirmed,
                              "usage_settings": USAGE_URL}
                else:
                    access = access_for(store, transport, args.account)
                    if args.action == "models":
                        result = {"billing_route": "chatgpt_plan", "models": catalog(transport, access)}
                    else:
                        result = smoke(transport, access, args.model)
        print(json.dumps(result, ensure_ascii=True))
        return 0
    except SiwcError as error:
        # Never include server response, tokens, request headers, URL or tracebacks.
        print(json.dumps({"error": error.code, "http_status": error.status,
                          "request_id": error.request_id, "usage_settings": USAGE_URL}), file=sys.stderr)
        return 1
    except (OSError, ValueError, KeyError, TypeError, AttributeError, ImportError):
        print(json.dumps({"error": "local_or_protocol_failure"}), file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print(json.dumps({"error": "cancelled"}), file=sys.stderr)
        return 130


if __name__ == "__main__":
    sys.exit(main())
