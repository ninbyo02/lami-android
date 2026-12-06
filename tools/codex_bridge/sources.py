"""Resolve an explicitly selected local inference service without remote fallback."""
from dataclasses import dataclass
import json
import re
import urllib.parse
import urllib.request


class SourceError(ValueError):
    pass


def canonical_url(value):
    if not isinstance(value, str):
        raise SourceError("推論サービスの接続先が不正です。")
    url = urllib.parse.urlsplit(value.strip())
    if url.scheme not in ("http", "https") or not url.netloc or url.username or url.password or url.query or url.fragment:
        raise SourceError("推論サービスの接続先が不正です。")
    return urllib.parse.urlunsplit((url.scheme.lower(), url.netloc.lower(), url.path.rstrip("/"), "", ""))


@dataclass(frozen=True)
class Source:
    name: str
    base_url: str
    api_key: str = ""
    context_window: int | None = None

    @property
    def provider_id(self):
        return "lami_local_" + self.name


def resolve_source(config, payload):
    selection = payload.get("lami_codex")
    if not isinstance(selection, dict) or selection.get("provider") not in ("strata", "lemonade", "ollama"):
        raise SourceError("Strata・Lemonade・Ollamaと、使用するモデルを選択してください。")
    name = selection["provider"]
    setting = config.get("sources", {}).get(name)
    if not isinstance(setting, dict):
        raise SourceError("この推論サービスはPCのCodexに登録されていません。")
    selected_url = canonical_url(selection.get("base_url"))
    allowed = [canonical_url(url) for url in setting.get("client_base_urls", [])]
    if selected_url not in allowed:
        raise SourceError("選択中の推論サーバーはPCのCodexに登録されていません。接続先を確認してください。")
    model = payload.get("model")
    if not isinstance(model, str) or not model.strip() or model == "codex-pc":
        raise SourceError("使用する実際のモデルを選択してください。")
    # The client supplies an identifier only. It cannot choose the upstream URL or credentials.
    return Source(name, canonical_url(setting["base_url"]), setting.get("api_key", ""), setting.get("context_window"))


def model_context(source, model):
    headers = {"Accept": "application/json"}
    if source.api_key:
        headers["Authorization"] = "Bearer " + source.api_key
    request = urllib.request.Request(source.base_url + "/models", headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=8) as response:
            data = json.load(response)
    except Exception as error:
        raise SourceError(f"{source.name}のモデル一覧を取得できません。推論サーバーの接続を確認してください。") from error
    metadata = next((m for m in data.get("data", []) if m.get("id") == model), None)
    if metadata is None:
        raise SourceError("選択したモデルが推論サーバーにありません。モデル一覧を更新してください。")
    if source.name == "ollama":
        # /v1/models has no context or tool metadata. Check the selected installed model
        # through Ollama's native API; never pull or substitute another model.
        request = urllib.request.Request(source.base_url.removesuffix("/v1") + "/api/show",
            data=json.dumps({"model": model}).encode(), headers={**headers, "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(request, timeout=8) as response:
                details = json.load(response)
        except Exception as error:
            raise SourceError("Ollamaのモデル情報を取得できません。接続とモデルを確認してください。") from error
        if "tools" not in details.get("capabilities", []):
            raise SourceError("このOllamaモデルはPC作業に必要なツール呼び出しに対応していません。対応モデルを選択してください。")
        parameter = re.search(r"(?m)^num_ctx\s+(\d+)", details.get("parameters", ""))
        context = int(parameter[1]) if parameter else source.context_window or 65536
        maximum = next((v for k, v in details.get("model_info", {}).items() if k.endswith(".context_length")), context)
        context = min(context, maximum)
    else:
        context = source.context_window or metadata.get("context_length") or metadata.get("context_window") or metadata.get("meta", {}).get("n_ctx") or 16384
    return max(4096, min(int(context), 131072))


def codex_arguments(codex, source, model, context):
    provider = source.provider_id
    fields = {
        "name": "LAMI " + source.name,
        "base_url": source.base_url,
        "wire_api": "responses",
        "requires_openai_auth": False,
        "supports_websockets": False,
        "request_max_retries": 0,
        "stream_max_retries": 0,
        "stream_idle_timeout_ms": 300000,
    }
    if source.api_key:
        fields["env_key"] = "LAMI_CODEX_LOCAL_KEY"
    table = "{ " + ", ".join(k + " = " + json.dumps(v, ensure_ascii=False) for k, v in fields.items()) + " }"
    options = {
        "model_provider": json.dumps(provider), "model": json.dumps(model),
        "model_providers." + provider: table,
        "model_context_window": str(context), "model_auto_compact_token_limit": str(int(context * .7)),
        "model_reasoning_effort": '"low"', "model_reasoning_summary": '"none"',
        "web_search": '"disabled"', "features.apps": "false", "features.code_mode_host": "false",
        "features.shell_snapshot": "false", "features.omit_skill_descriptions": "true",
    }
    argv = [codex, "app-server"]
    for key, value in options.items():
        argv.extend(["-c", key + "=" + value])
    return argv
