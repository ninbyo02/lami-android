"""P2 capability boundary for development execution.

This module must not import credentials, start workers or contact the Internet.
The existing registered-provider chat route remains unchanged. The preview and
API-key routes deliberately have no implementation capable of admitting a turn.
"""
from __future__ import annotations

REGISTERED = "registered_provider"
PLAN = "chatgpt_plan"
API_KEY = "api_key"
CAPABILITIES_PATH = "/v1/development/capabilities"


class RouteUnavailable(ValueError):
    def __init__(self, code, message):
        self.code = code
        super().__init__(message)


def capabilities():
    # A static capability contract, not a credential/account/entitlement check.
    # Do not allow a config flag, presence of a token file or successful
    # app-server initialization to override the isolation gate.
    return {"version": 1, "routes": [
        {"id": REGISTERED, "execution_enabled": True, "state": "existing"},
        {"id": PLAN, "execution_enabled": False, "state": "isolation_unverified"},
        {"id": API_KEY, "execution_enabled": False, "state": "not_implemented"},
    ]}


def require_registered_route(payload):
    """Fail closed for an explicitly chosen billing route; legacy stays intact."""
    selection = payload.get("lami_codex")
    if "billing_route" in payload:
        # No ambiguous root-level alternative, even if nested value matches.
        raise RouteUnavailable("invalid_billing_route", "課金経路はlami_codex内で指定してください。")
    if not isinstance(selection, dict) or "billing_route" not in selection:
        return  # Legacy source validation still applies.
    route = selection["billing_route"]
    if route == REGISTERED:
        return
    if route == PLAN:
        raise RouteUnavailable("siwc_isolation_unverified",
                               "サブスクリプション開発は安全な実行環境の確認後に有効になります。")
    if route == API_KEY:
        raise RouteUnavailable("api_route_disabled", "APIキー開発経路は無効です。")
    raise RouteUnavailable("invalid_billing_route", "指定した課金経路は使用できません。")
