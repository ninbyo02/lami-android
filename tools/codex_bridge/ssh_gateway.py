"""Serve Codex and the PC's inference APIs over an optional, forwarding-only SSH endpoint."""

import argparse
import asyncio
from contextlib import contextmanager
import fcntl
import hmac
import json
import os
from pathlib import Path
import secrets
import socket
import time
from urllib.parse import urlsplit

import asyncssh

from registration import (
    DIRECT_APIS, DEFAULT_APIS, is_loopback_host, is_yasakani, lan_address, probe_models,
    show_registration_qr, write_private_file,
)
from sources import canonical_url


KEY_ALGORITHM = "ecdsa-sha2-nistp256"
SETUP_COMMAND = "lami-setup-v1"
PAIR_SECONDS = 300
FORWARD_HOST = "127.0.0.1"


class PairingState:
    def __init__(self, directory):
        self.directory = directory
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.path = directory / "clients.json"

    @contextmanager
    def locked(self):
        with (self.directory / "lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            yield

    def read(self):
        if not self.path.exists():
            return {"keys": {}}
        return json.loads(self.path.read_text())

    def write(self, data):
        write_private_file(self.path, json.dumps(data).encode())

    def new_code(self):
        with self.locked():
            data = self.read()
            code = secrets.token_urlsafe(24)
            data["pair"] = {"code": code, "expires": time.time() + PAIR_SECONDS}
            self.write(data)
            return code

    @staticmethod
    def matches(data, code):
        pair = data.get("pair")
        return (
            pair is not None and time.time() < pair["expires"] and code.isascii()
            and hmac.compare_digest(pair["code"], code)
        )

    def accepts_code(self, code):
        return self.matches(self.read(), code)

    @staticmethod
    def public_text(key):
        return " ".join(key.export_public_key("openssh").decode("ascii").split()[:2])

    def accepts_key(self, key):
        saved = self.read()["keys"].get(key.get_fingerprint(), "")
        # The SSH authentication exchange transmits the public key without its file comment.
        return " ".join(saved.split()[:2]) == self.public_text(key)

    def enroll(self, code, public_key):
        key = asyncssh.import_public_key(public_key)
        if key.get_algorithm() != KEY_ALGORITHM:
            return False
        with self.locked():
            data = self.read()
            if not self.matches(data, code):
                return False
            data["keys"][key.get_fingerprint()] = self.public_text(key)
            del data["pair"]
            self.write(data)
            return True

    def revoke(self, fingerprint):
        with self.locked():
            data = self.read()
            if not data["keys"].pop(fingerprint, None):
                return False
            self.write(data)
            return True

    def host_key(self):
        with self.locked():
            path = self.directory / "host_key"
            if not path.exists():
                key = asyncssh.generate_private_key(KEY_ALGORITHM)
                write_private_file(path, key.export_private_key("openssh"))
            return asyncssh.read_private_key(path)


def service_manifest(config, local_address, name):
    routes = {}

    def add(url, key):
        parts = urlsplit(canonical_url(url))
        if parts.scheme != "http":
            raise ValueError("SSH forwarding expects an HTTP endpoint on the PC")
        host = parts.hostname
        if not is_loopback_host(host) and host != local_address:
            raise ValueError("SSH routes must point to a service on this PC")
        host = FORWARD_HOST if host == "localhost" else host
        port = parts.port if parts.port is not None else 80
        if not 1 <= port <= 65535 or routes.setdefault(port, host) != host:
            raise ValueError("SSH routes sharing a port must have the same destination")
        return {"port": port, "path": parts.path or "/", "key": key}

    bridge_host = config.get("host", "127.0.0.1")
    if bridge_host in ("0.0.0.0", "::"):
        bridge_host = "127.0.0.1" if bridge_host == "0.0.0.0" else "::1"
    bridge_authority = f"[{bridge_host}]" if ":" in bridge_host else bridge_host
    bridge = add(f"http://{bridge_authority}:{config.get('port', 18081)}/v1", config["token"])
    services = []
    sources = config.get("sources", {})
    supported = {*DEFAULT_APIS, *DIRECT_APIS, "openai_compatible", "lami_termux"}
    yasakani_url = (config.get("yasakani_work") or {}).get("base_url", "")

    for provider, source in sources.items():
        if provider not in supported:
            continue
        base = canonical_url(source["base_url"])
        parts = urlsplit(base)
        if parts.scheme != "http" or (
            not is_loopback_host(parts.hostname) and parts.hostname != local_address
        ):
            continue
        key = source.get("api_key", "")
        name_on_phone = provider
        if provider == "openai_compatible" and is_yasakani(base, key, yasakani_url):
            name_on_phone = "yasakani"
        allowed = [canonical_url(value) for value in source.get("client_base_urls", [])]
        alias = base if base in allowed else next(iter(allowed), "")
        url = base.removesuffix("/v1") if provider in ("ollama", "lami_termux") else base
        service = add(url, key)
        services.append({**service, "provider": name_on_phone, "codex_url": alias})

    for provider, endpoints in DIRECT_APIS.items():
        if provider in sources:
            continue
        for port, path in endpoints:
            url = f"http://127.0.0.1:{port}{path}"
            if probe_models(url, provider, ""):
                services.append({**add(url, ""), "provider": provider, "codex_url": ""})
                break

    if not services:
        raise ValueError("Configure at least one inference service on this PC")
    if len({(item["port"], item["path"]) for item in services}) != len(services):
        raise ValueError("Each inference service needs a distinct API URL")
    if any(item["port"] == bridge["port"] and item["path"] == bridge["path"] for item in services):
        raise ValueError("Inference services and the bridge need distinct API URLs")
    manifest = {"version": 1, "name": name, "bridge": bridge, "services": services}
    return json.dumps(manifest, ensure_ascii=True).encode(), routes


class Connection(asyncssh.SSHServer):
    def __init__(self, state, manifest, routes):
        self.state = state
        self.manifest = manifest
        self.routes = routes
        self.user = None
        self.code = None
        self.paired = False

    def connection_made(self, conn):
        self.conn = conn

    def begin_auth(self, username):
        self.user = username
        return True

    def public_key_auth_supported(self):
        return self.user == "lami"

    def validate_public_key(self, username, key):
        return username == "lami" and self.state.accepts_key(key)

    def password_auth_supported(self):
        return self.user == "enroll"

    def validate_password(self, username, password):
        if username == "enroll" and self.state.accepts_code(password):
            self.code = password
            return True
        return False

    def session_requested(self):
        return SetupSession(self)

    def connection_requested(self, dest_host, dest_port, orig_host, orig_port):
        if not (self.user == "lami" or self.paired) or dest_host != FORWARD_HOST:
            return False
        host = self.routes.get(dest_port)
        if host is None:
            return False
        return self.conn.forward_connection(host, dest_port)


class SetupSession(asyncssh.SSHServerSession):
    def __init__(self, owner):
        self.owner = owner
        self.public_key = bytearray()
        self.closed = False

    def connection_made(self, channel):
        self.channel = channel

    def exec_requested(self, command):
        return command == SETUP_COMMAND

    def data_received(self, data, datatype):
        if len(self.public_key) + len(data) > 1024:
            self.closed = True
            self.channel.exit(1)
        elif not self.closed:
            self.public_key.extend(data)

    def eof_received(self):
        if self.closed:
            return False
        owner = self.owner
        if owner.user == "enroll" and not owner.paired:
            try:
                owner.paired = owner.code is not None and owner.state.enroll(
                    owner.code, bytes(self.public_key).strip(),
                )
            except (ValueError, asyncssh.KeyImportError):
                owner.paired = False
            owner.code = None
        if owner.user == "lami" or owner.paired:
            self.channel.write(owner.manifest)
            self.channel.exit(0)
        else:
            self.channel.exit(1)
        return False


async def serve(args, state, key, advertise, local_address):
    config = json.loads(args.config.read_text())
    manifest, routes = service_manifest(config, local_address, socket.gethostname())
    async with await asyncssh.listen(
        args.bind or local_address, args.port, server_host_keys=[key],
        server_factory=lambda: Connection(state, manifest, routes),
        encoding=None, login_timeout=15, keepalive_interval=30, keepalive_count_max=2,
    ):
        print(f"LAMI SSH is listening on port {args.port}.", flush=True)
        if args.pair:
            show_pairing(state, key, advertise, args.port)
        await asyncio.Future()


def show_pairing(state, key, host, port):
    public_key = PairingState.public_text(key)
    qr = json.dumps({
        "type": "lami-ssh-pc-setup", "version": 1, "name": socket.gethostname(),
        "host": host, "port": port, "host_key": public_key, "code": state.new_code(),
    }, separators=(",", ":"))
    print(f"SSH host key: {key.get_fingerprint()}")
    print("The pairing QR can be used once within five minutes.")
    show_registration_qr(state.directory / "pairing.png", qr)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, default=Path.home() / ".config/lami-codex-bridge/config.json")
    parser.add_argument("--host", help="PC address advertised to the Android app (defaults to the LAN address)")
    parser.add_argument("--bind", help="SSH listening address (defaults to the detected LAN address)")
    parser.add_argument("--port", type=int, default=2223)
    subparsers = parser.add_subparsers(dest="action", required=True)
    subparsers.add_parser("serve").add_argument("--pair", action="store_true", help="Show a new pairing QR")
    subparsers.add_parser("pair")
    subparsers.add_parser("clients")
    subparsers.add_parser("revoke").add_argument("fingerprint")
    args = parser.parse_args()
    if not 1 <= args.port <= 65535:
        parser.error("SSH port must be between 1 and 65535")
    os.umask(0o077)
    state = PairingState(args.config.parent / "ssh")
    if args.action == "clients":
        for fingerprint in state.read()["keys"]:
            print(fingerprint)
        return
    if args.action == "revoke":
        if not state.revoke(args.fingerprint):
            parser.error("No client with that fingerprint")
        return

    try:
        local_address = lan_address()
    except OSError:
        if not args.host:
            parser.error("Could not determine the PC address. Pass --host.")
        local_address = args.host
    key = state.host_key()
    if args.action == "pair":
        show_pairing(state, key, args.host or local_address, args.port)
    else:
        try:
            asyncio.run(serve(args, state, key, args.host or local_address, local_address))
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
