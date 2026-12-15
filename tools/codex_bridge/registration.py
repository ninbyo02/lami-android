"""Discover PC inference services and render a local LAMI registration QR."""

from dataclasses import dataclass
import http.client
from ipaddress import ip_address, ip_network
import json
from pathlib import Path
import shutil
import socket
import struct
import sys
import tempfile
from urllib.parse import urlsplit
import zlib

from vendor.qrcodegen import QrCode


REGISTRATION_VERSION = 1

LOCAL_HTTP_RANGES = tuple(map(ip_network, (
    "127.0.0.0/8", "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16",
    "100.64.0.0/10", "::1/128", "fc00::/7", "fe80::/10",
)))


DEFAULT_APIS = {
    "lemonade": ((13305, "/api/v1"), (13305, "/v1")),
    "ollama": ((11434, "/v1"),),
    "strata": ((18080, "/v1"), (8080, "/v1")),
}
DIRECT_APIS = {"vllm": ((8000, "/v1"),), "lm_studio": ((1234, "/v1"),)}


@dataclass(frozen=True)
class DetectedService:
    provider: str
    url: str
    api_key: str
    lan_reachable: bool


def lan_address():
    # A UDP connect selects the source address without sending a packet.
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as route:
        route.connect(("192.0.2.1", 9))
        address = route.getsockname()[0]
    if address.startswith("127.") or address == "0.0.0.0":
        raise OSError("No LAN address")
    return address


def read_backend_json(base_url, path, api_key):
    url = urlsplit(base_url)
    if url.scheme not in ("http", "https") or url.username or url.password or url.query or url.fragment:
        return None
    if api_key and url.scheme == "http" and not is_loopback_host(url.hostname):
        return None
    client = http.client.HTTPSConnection if url.scheme == "https" else http.client.HTTPConnection
    headers = {"Authorization": "Bearer " + api_key} if api_key else {}
    connection = client(url.hostname, url.port, timeout=1.5)
    try:
        connection.request("GET", path, headers=headers)
        response = connection.getresponse()
        if response.status != 200:
            return None
        data = json.loads(response.read(2 * 1024 * 1024))
        return data if isinstance(data, dict) else None
    except (OSError, ValueError, http.client.HTTPException):
        return None
    finally:
        connection.close()


def probe_models(base_url, provider, api_key):
    path = urlsplit(base_url).path.rstrip("/")
    if provider == "ollama":
        path, list_key = path.removesuffix("/v1") + "/api/tags", "models"
    else:
        path, list_key = path + "/models", "data"
    listing = read_backend_json(base_url, path, api_key)
    return listing is not None and isinstance(listing.get(list_key), list)


def is_yasakani(base_url, api_key, configured_url):
    if configured_url and base_url.rstrip("/") == configured_url.rstrip("/"):
        return True
    path = urlsplit(base_url).path.rstrip("/").removesuffix("/v1") + "/health"
    health = read_backend_json(base_url, path, api_key)
    return health is not None and health.get("component") in ("yasakani", "yasakani-gpu-adapter")


def discover_sources(sources, host, yasakani_url=""):
    """Refresh defaults while keeping explicitly configured endpoints and credentials."""
    detected = []
    for provider, endpoints in (*DEFAULT_APIS.items(), ("openai_compatible", ((8765, "/v1"),)), *DIRECT_APIS.items()):
        previous = sources.get(provider, {})
        configured = previous.get("base_url", "").rstrip("/")
        defaults = [f"http://{address}:{port}{path}"
                    for port, path in endpoints for address in ("127.0.0.1", host)]
        api_key = previous.get("api_key", "")
        use_defaults = not configured or (configured in defaults and not api_key)
        candidates = dict.fromkeys([configured, *defaults] if use_defaults else [configured])
        local_hosts = ("127.0.0.1", "localhost", host.lower())
        base_url = next((url for url in candidates if urlsplit(url).hostname in local_hosts
                         and probe_models(url, provider, api_key)
                         and (provider != "openai_compatible" or configured or is_yasakani(url, api_key, yasakani_url))), None)
        if base_url is None:
            if provider in DEFAULT_APIS and not configured:
                port, path = endpoints[0]
                client_paths = [path]
                if provider == "lemonade":
                    client_paths.append("/v1")
                if provider == "ollama":
                    client_paths.append("")
                default = {"base_url": defaults[0], "client_base_urls": [
                    f"http://{address}:{port}{client_path}"
                    for address in dict.fromkeys([host, "127.0.0.1"]) for client_path in client_paths]}
                if provider == "ollama":
                    default["context_window"] = 65536
                sources[provider] = default
            continue

        parsed = urlsplit(base_url)
        port = f":{parsed.port}" if parsed.port is not None else ""
        client_path = parsed.path.removesuffix("/v1") if provider == "ollama" else parsed.path
        default_client_url = f"{parsed.scheme}://{host}{port}{client_path}".rstrip("/")
        existing_clients = previous.get("client_base_urls", [])
        client_candidates = [url.rstrip("/") for url in existing_clients if urlsplit(url).hostname == host.lower()]
        if provider == "ollama":
            client_candidates = [url.removesuffix("/v1") for url in client_candidates]
        client_url = next((url for url in dict.fromkeys([*client_candidates, default_client_url])
                           if probe_models(url, provider, api_key)), None)
        lan_reachable = client_url is not None
        client_url = client_url or default_client_url
        registration_provider = provider
        if provider == "openai_compatible" and (not configured or is_yasakani(base_url, api_key, yasakani_url)):
            registration_provider = "yasakani"
        if all(service.url != client_url for service in detected):
            detected.append(DetectedService(registration_provider, client_url, api_key, lan_reachable))
        if provider in DIRECT_APIS:
            continue
        # Preserve existing clients, including Ollama clients registered with /v1.
        aliases = [client_url, base_url]
        if provider == "ollama":
            aliases.extend([client_url + "/v1", base_url.removesuffix("/v1")])
        if provider == "lemonade" and client_url == default_client_url and client_path in ("/api/v1", "/v1"):
            aliases.append(f"{parsed.scheme}://{host}{port}" + ("/v1" if client_path == "/api/v1" else "/api/v1"))
        allowed = list(dict.fromkeys([*existing_clients, *aliases]))
        settings = {**previous, "base_url": base_url, "client_base_urls": allowed}
        if provider == "ollama":
            settings.setdefault("context_window", 65536)
        sources[provider] = settings
    return detected


def write_private_file(path: Path, data: bytes):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as output:
        temporary = Path(output.name)
        try:
            output.write(data)
            output.close()
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)


def registration_bridge_url(raw_url):
    """Check the public-facing HTTPS URL for a bridge behind a TLS proxy."""
    url = raw_url.strip().rstrip("/")
    try:
        parsed = urlsplit(url)
        port = parsed.port
    except ValueError:
        raise ValueError("--bridge-url must be an HTTPS URL ending in /v1") from None
    if (parsed.scheme != "https" or not parsed.hostname or parsed.username is not None or
            parsed.password is not None or parsed.query or parsed.fragment or parsed.path != "/v1" or port == 0):
        raise ValueError("--bridge-url must be an HTTPS URL ending in /v1")
    return url


def is_loopback_host(host):
    if host == "localhost":
        return True
    try:
        return ip_address(host).is_loopback
    except ValueError:
        return False


def _is_local_http_host(host):
    host = host.rstrip(".")
    try:
        address = ip_address(host)
        return any(address in network for network in LOCAL_HTTP_RANGES)
    except ValueError:
        return host.endswith((".local", ".lan", ".localhost", ".home.arpa")) or ("." not in host and ":" not in host)


def registration_services(bridge_url, detected, sources):
    """Select Android-facing URLs on the advertised bridge host."""
    bridge_host = urlsplit(bridge_url).hostname
    if not bridge_host:
        return []
    services = []
    seen = set()
    for service in detected:
        provider = "openai_compatible" if service.provider == "yasakani" else service.provider
        aliases = sources.get(provider, {}).get("client_base_urls", [])
        for candidate in [service.url, *aliases]:
            url = candidate.rstrip("/")
            try:
                parsed = urlsplit(url)
                port = parsed.port
            except ValueError:
                continue
            if (parsed.hostname != bridge_host or url == bridge_url or url in seen or port == 0 or
                    parsed.username is not None or parsed.password is not None or parsed.query or parsed.fragment):
                continue
            if parsed.scheme != "https":
                if parsed.scheme != "http" or not _is_local_http_host(bridge_host):
                    continue
                if service.api_key and not is_loopback_host(bridge_host):
                    continue
            services.append(DetectedService(service.provider, url, service.api_key, service.lan_reachable))
            seen.add(url)
            break
    return services


def registration_payload(name, bridge_url, token, services):
    return json.dumps({
        "type": "lami-pc-setup", "version": REGISTRATION_VERSION, "name": name,
        "bridge": bridge_url, "token": token,
        "services": [{"provider": service.provider, "url": service.url,
                      **({"key": service.api_key} if service.api_key else {})} for service in services],
    }, ensure_ascii=True, separators=(",", ":"))


def qr_png(qr):
    scale, border = 8, 4
    size = qr.get_size()
    dimension = (size + border * 2) * scale
    rows = bytearray()
    for y in range(-border, size + border):
        row = b"\0" + b"".join(b"\0" * scale if qr.get_module(x, y) else b"\xff" * scale
                                for x in range(-border, size + border))
        rows.extend(row * scale)

    def chunk(kind, contents):
        payload = kind + contents
        return struct.pack(">I", len(contents)) + payload + struct.pack(">I", zlib.crc32(payload))

    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">2I5B", dimension, dimension, 8, 0, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b""))


def show_registration_qr(path, payload):
    qr = QrCode.encode_text(payload, QrCode.Ecc.LOW)
    write_private_file(path, qr_png(qr))
    size = qr.get_size()
    print("LAMIの「サーバー設定 → QRでPCを追加」で読み取ってください。")
    if sys.stdout.isatty() and shutil.get_terminal_size().columns >= size + 8:
        blocks = {(False, False): " ", (True, False): "▀", (False, True): "▄", (True, True): "█"}
        for y in range(-4, size + 4, 2):
            row = "".join(blocks[qr.get_module(x, y), qr.get_module(x, y + 1)] for x in range(-4, size + 4))
            print(f"\x1b[30;47m{row}\x1b[0m")
    print(f"Registration QR image: {path}")
