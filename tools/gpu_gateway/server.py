"""Streaming HTTP/WebSocket front doors sharing one GPU coordinator."""
from __future__ import annotations

import argparse
from contextlib import nullcontext
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import posixpath
import select
import signal
import socket
import threading
from urllib.parse import unquote, urlsplit

from coordinator import ClientGone, Coordinator, GatewayError

HOP_HEADERS = {"connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
               "te", "trailer", "transfer-encoding", "upgrade"}
STATIC_PREFIXES = ("/app", "/assets/", "/static/", "/ui", "/favicon", "/logs", "/metrics")
READ_PATHS = {"/", "/health", "/healthz", "/readyz", "/models", "/tags", "/ps", "/version",
              "/running", "/system-info", "/stats", "/api/profiles", "/internal/config",
              "/internal/settings", "/internal/model-sources", "/internal/backends"}
RELEASE_PATHS = {"/unload", "/api/models/unload", "/api/models/pause"}


def api_path(path):
    path = posixpath.normpath("/" + unquote(urlsplit(path).path).lstrip("/"))
    for prefix in ("/api/v1", "/api/v0", "/v1", "/v0", "/api"):
        if path.startswith(prefix + "/"):
            return path[len(prefix):]
    return path


def action(method, path, body, websocket=False):
    full = posixpath.normpath("/" + unquote(urlsplit(path).path).lstrip("/"))
    short = api_path(path)
    if websocket:
        return "read" if short in ("/logs/stream", "/spans/stream", "/traces/stream") else "use"
    if method == "OPTIONS":
        return "read"
    if full.startswith("/upstream/"):
        return "use"
    if method in ("GET", "HEAD"):
        if short in READ_PATHS or full in READ_PATHS or short.startswith(("/models/", "/jobs/")) or short == "/jobs":
            return "read"
        if full.startswith(STATIC_PREFIXES):
            return "read"
        return "use"
    if method == "POST" and short in ("/show", "/tokenize", "/detokenize", "/count_tokens"):
        return "read" if short == "/show" else "use"
    if method == "POST" and (short in RELEASE_PATHS or full in RELEASE_PATHS or
                             full.startswith("/api/models/unload/")):
        return "release"
    if short.startswith("/jobs/") and (method == "DELETE" or
            (method == "POST" and short.endswith(("/interrupt", "/pause")))):
        return "release"
    if method == "POST" and short in ("/generate", "/chat") and body.get("keep_alive") == 0:
        if not any(body.get(key) for key in ("prompt", "messages", "images", "suffix")):
            return "release"
    return "use"


def disconnected(connection):
    try:
        ready, _, _ = select.select([connection], [], [], 0)
        return bool(ready) and not connection.recv(1, socket.MSG_PEEK | socket.MSG_DONTWAIT)
    except (OSError, ValueError):
        return True


def filtered_headers(headers, websocket=False):
    excluded = HOP_HEADERS | {"content-length", "expect"}
    excluded |= {x.strip().lower() for x in headers.get("Connection", "").split(",") if x.strip()}
    result = {key: value for key, value in headers.items() if key.lower() not in excluded}
    if websocket:
        result.update(Connection="Upgrade", Upgrade="websocket")
    return result


class GatewayServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    request_queue_size = 128

    def __init__(self, address, coordinator, service, *, websocket_port=None):
        self.coordinator = coordinator
        self.service = service
        self.websocket_port = websocket_port
        super().__init__(address, Handler)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        # URLs can contain tokens; inference bodies and headers never enter logs.
        pass

    def json_response(self, status, value):
        self.close_connection = True
        data = json.dumps(value, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        if status in (409, 503):
            self.send_header("Retry-After", "2")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    def read_body(self):
        limit = self.server.coordinator.config.get("max_body_bytes", 128 * 1024 * 1024)
        lengths = self.headers.get_all("Content-Length") or []
        encoding = self.headers.get("Transfer-Encoding", "").lower()
        if len(lengths) > 1 or (lengths and encoding):
            raise GatewayError("Ambiguous request framing.", 400, "invalid_request")
        if encoding:
            if encoding != "chunked":
                raise GatewayError("Unsupported request transfer encoding.", 400, "invalid_request")
            data = bytearray()
            while True:
                line = self.rfile.readline(8193)
                if len(line) > 8192 or not line.endswith(b"\r\n"):
                    raise GatewayError("Invalid chunk header.", 400, "invalid_request")
                try:
                    size = int(line.split(b";", 1)[0], 16)
                except ValueError:
                    raise GatewayError("Invalid chunk size.", 400, "invalid_request") from None
                if size < 0 or len(data) + size > limit:
                    raise GatewayError("Request body is too large.", 413, "request_too_large")
                if size == 0:
                    total = 0
                    while True:
                        trailer = self.rfile.readline(8193)
                        total += len(trailer)
                        if total > 65536 or not trailer:
                            raise GatewayError("Invalid request trailers.", 400, "invalid_request")
                        if trailer == b"\r\n":
                            return bytes(data)
                chunk = self.rfile.read(size)
                if len(chunk) != size or self.rfile.read(2) != b"\r\n":
                    raise ClientGone()
                data.extend(chunk)
        try:
            length = int(lengths[0]) if lengths else 0
        except ValueError:
            raise GatewayError("Invalid Content-Length.", 400, "invalid_request") from None
        if not 0 <= length <= limit:
            raise GatewayError("Request body is too large.", 413, "request_too_large")
        data = self.rfile.read(length)
        if len(data) != length:
            raise ClientGone()
        return data

    def handle_request(self):
        self.close_connection = True
        self.response_started = False
        try:
            if urlsplit(self.path).path == "/_gpu/status":
                if self.command != "GET" or self.client_address[0] not in ("127.0.0.1", "::1"):
                    return self.json_response(403, {"error": "Local status endpoint"})
                return self.json_response(200, self.server.coordinator.status())
            if "\r" in self.path or "\n" in self.path or not self.path.startswith("/"):
                raise GatewayError("Invalid request target.", 400, "invalid_request")
            data = self.read_body()
            body = {}
            if data and "json" in self.headers.get("Content-Type", ""):
                try:
                    parsed = json.loads(data)
                    body = parsed if isinstance(parsed, dict) else {}
                except ValueError:
                    pass
            if api_path(self.path) in ("/internal/set", "/set") and any(
                    key in body for key in ("host", "port", "websocket_port", "broadcast")):
                raise GatewayError("GPUゲートウェイ管理下の待受先は運用設定から変更してください。", 409, "managed_listener")
            websocket = self.headers.get("Upgrade", "").lower() == "websocket"
            operation = action(self.command, self.path, body, websocket)
            coordinator = self.server.coordinator
            lease = nullcontext() if operation == "read" else coordinator.lease(
                self.server.service, body.get("model") or body.get("model_name"),
                release=operation == "release", cancelled=lambda: disconnected(self.connection))
            with lease:
                if websocket:
                    self.relay_websocket()
                else:
                    self.relay_http(data)
        except ClientGone:
            pass
        except (GatewayError, OSError, ValueError, http.client.HTTPException) as error:
            if self.response_started:
                return
            if not isinstance(error, GatewayError):
                error = GatewayError(f"{self.server.service}との通信に失敗しました。", 502, "upstream_error")
            try:
                message = str(error)
                value = {"message": message, "type": error.code, "code": error.code}
                if self.server.service == "ollama" and self.path.startswith("/api/"):
                    value = {"error": message, "code": error.code}
                else:
                    value = {"error": value}
                self.json_response(error.status, value)
            except OSError:
                pass

    def watch_client(self, upstream, stop, gone):
        while not stop.wait(0.05):
            if disconnected(self.connection):
                gone.set()
                try:
                    upstream.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                return

    def relay_http(self, data):
        backend = self.server.coordinator.backends[self.server.service]
        url = urlsplit(backend.base_url)
        connection = http.client.HTTPConnection(url.hostname, url.port, timeout=10)
        stop, gone = threading.Event(), threading.Event()
        watcher = None
        response = None
        try:
            connection.connect()
            upstream_socket = connection.sock
            upstream_socket.settimeout(self.server.coordinator.config.get("upstream_timeout_seconds", 1800))
            watcher = threading.Thread(target=self.watch_client, args=(upstream_socket, stop, gone), daemon=True)
            watcher.start()
            headers = filtered_headers(self.headers)
            headers.update({"Content-Length": str(len(data)), "Connection": "close", "Accept-Encoding": "identity"})
            connection.request(self.command, self.path, body=data, headers=headers)
            response = connection.getresponse()
            rewrite = (self.server.service == "lemonade" and api_path(self.path) == "/health" and
                       response.status == 200 and self.server.websocket_port)
            rewritten = None
            if rewrite:
                value = json.loads(response.read())
                if "websocket_port" in value:
                    value["websocket_port"] = self.server.websocket_port
                rewritten = json.dumps(value, ensure_ascii=False).encode()
            self.send_response(response.status, response.reason)
            response_headers = filtered_headers(response.headers)
            for key, value in response_headers.items():
                self.send_header(key, value)
            if rewritten is not None:
                self.send_header("Content-Length", str(len(rewritten)))
            elif response.getheader("Content-Length") is not None:
                self.send_header("Content-Length", response.getheader("Content-Length"))
            self.send_header("Connection", "close")
            self.end_headers()
            self.response_started = True
            if rewritten is not None:
                self.wfile.write(rewritten)
            elif self.command != "HEAD":
                while True:
                    chunk = response.read1(16384)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    self.wfile.flush()
                if response.length not in (None, 0):
                    raise ConnectionError("Incomplete upstream body")
            if gone.is_set() and not (response.chunked or response.length == 0):
                raise ClientGone()
        finally:
            stop.set()
            if response:
                response.close()
            connection.close()
            if watcher:
                watcher.join(timeout=1)

    def relay_websocket(self):
        backend = self.server.coordinator.backends[self.server.service]
        url = urlsplit(backend.base_url)
        upstream = socket.create_connection((url.hostname, url.port), timeout=10)
        try:
            headers = filtered_headers(self.headers, websocket=True)
            packet = f"{self.command} {self.path} HTTP/1.1\r\n" + "".join(f"{k}: {v}\r\n" for k, v in headers.items()) + "\r\n"
            upstream.sendall(packet.encode("latin-1"))
            received = bytearray()
            while b"\r\n\r\n" not in received:
                chunk = upstream.recv(4096)
                if not chunk or len(received) + len(chunk) > 65536:
                    raise GatewayError("Invalid WebSocket handshake.", 502)
                received.extend(chunk)
            head, tail = bytes(received).split(b"\r\n\r\n", 1)
            self.connection.sendall(head + b"\r\n\r\n" + tail)
            self.response_started = True
            status = int(head.split(b" ", 2)[1])
            if status != 101:
                return
            upstream.settimeout(300)
            while True:
                readable, _, _ = select.select([self.connection, upstream], [], [], 1)
                for source in readable:
                    chunk = source.recv(16384)
                    if not chunk:
                        raise ClientGone()
                    destination = upstream if source is self.connection else self.connection
                    destination.sendall(chunk)
        finally:
            upstream.close()

    do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = do_HEAD = do_OPTIONS = handle_request


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, required=True)
    args = parser.parse_args()
    config = json.loads(args.config.read_text())
    coordinator = Coordinator(config)
    servers, threads = [], []
    done = threading.Event()
    try:
        for name, service in config["services"].items():
            for port in service["listen_ports"]:
                server = GatewayServer((config.get("listen_host", "0.0.0.0"), port), coordinator, name,
                                       websocket_port=service.get("websocket_public_port"))
                servers.append(server)
        for server in servers:
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            threads.append(thread)
        signal.signal(signal.SIGTERM, lambda *_: done.set())
        signal.signal(signal.SIGINT, lambda *_: done.set())
        print("Shared GPU gateway ready", flush=True)
        done.wait()
    finally:
        for server in servers[:len(threads)]:
            server.shutdown()
        for server in servers:
            server.server_close()
        for thread in threads:
            thread.join(timeout=2)
        coordinator.close()


if __name__ == "__main__":
    main()
