"""Install the Codex bridge and display a QR for registering the PC in LAMI."""
import argparse
import fcntl
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
from urllib.parse import urlsplit

from registration import (
    REGISTRATION_VERSION, discover_sources, is_loopback_host, lan_address, registration_bridge_url,
    registration_payload, registration_services, show_registration_qr, write_private_file,
)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", help="PC's LAN address (detected automatically by default)")
    parser.add_argument("--port", type=int, help="Bridge port (18081 on first install)")
    parser.add_argument("--bridge-url", help="HTTPS URL ending in /v1 advertised in the registration QR")
    parser.add_argument("--workspace", type=Path)
    parser.add_argument("--playwright-module", type=Path, help="Installed Playwright module for automatic mobile HTML checks")
    parser.add_argument("--link-cli", type=Path, help="Installed Stripe Link CLI for test payments")
    parser.add_argument("--link-auth-file", type=Path, help="Private Link CLI authentication file for test payments")
    args = parser.parse_args()
    if (args.link_cli is None) != (args.link_auth_file is None):
        parser.error("--link-cli and --link-auth-file must be supplied together")
    os.umask(0o077)
    codex = shutil.which("codex")
    if not codex:
        raise SystemExit("Install Codex CLI first")
    config_dir = Path.home() / ".config/lami-codex-bridge"
    config_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    with (config_dir / "install.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        install_bridge(args, codex, config_dir)


def install_bridge(args, codex, config_dir):
    config_path = config_dir / "config.json"
    previous = json.loads(config_path.read_text()) if config_path.exists() else {}
    advertised = args.bridge_url or previous.get("registration_bridge_url")
    if advertised:
        try:
            advertised = registration_bridge_url(advertised)
        except ValueError as error:
            raise SystemExit(str(error)) from None
    try:
        host = args.host if args.host and args.host != "0.0.0.0" else lan_address()
    except OSError:
        raise SystemExit("Could not determine the PC's LAN address. Pass --host with the LAN address.") from None
    port = args.port if args.port is not None else previous.get("port", 18081)
    if not 1 <= port <= 65535:
        parser.error("--port must be between 1 and 65535")
    workspace = args.workspace or Path(previous.get("workspace", Path.home() / "project/lami-codex-workspace"))
    workspace.mkdir(parents=True, exist_ok=True)
    bind_host = args.host or ("0.0.0.0" if previous.get("host") == "0.0.0.0" else host)
    config = {**previous, "host": bind_host, "port": port, "codex": codex,
              "workspace": str(workspace.resolve()),
              "state_dir": str(Path.home() / ".local/state/lami-codex-bridge"),
              "token": previous.get("token") or secrets.token_urlsafe(48),
              "sources": dict(previous.get("sources", {})), "registration_version": REGISTRATION_VERSION}
    if advertised:
        config["registration_bridge_url"] = advertised
    config.pop("model", None)
    yasakani_url = (config.get("yasakani_work") or {}).get("base_url", "")
    detected = discover_sources(config["sources"], host, yasakani_url)
    if args.playwright_module:
        node, chrome = shutil.which("node"), shutil.which("google-chrome") or shutil.which("chromium")
        if not node or not chrome or not (args.playwright_module / "package.json").is_file():
            raise SystemExit("HTML browser checks need Node.js, Chrome/Chromium, and the installed Playwright module")
        config["html_validation"] = {"node": node, "chrome": chrome, "playwright": str(args.playwright_module.resolve())}
    if args.link_cli is not None:
        node = shutil.which("node")
        cli, auth = args.link_cli.absolute(), args.link_auth_file.absolute()
        if not node or not cli.is_file() or not os.access(cli, os.X_OK) or not auth.is_file():
            raise SystemExit("Link test payments need Node.js, an installed Link CLI and a logged-in Link auth file")
        config["link_test"] = {"cli": str(cli), "node": node, "auth_file": str(auth)}
    write_private_file(config_path, (json.dumps(config, indent=2) + "\n").encode())
    script = Path(__file__).resolve().with_name("server.py")
    unit = Path.home() / ".config/systemd/user/lami-codex-bridge.service"
    unit.parent.mkdir(parents=True, exist_ok=True)
    # Systemd quotes are not shell syntax; all paths are installed absolute paths.
    unit_text = f'''[Unit]
Description=LAMI adapter for the installed Codex CLI
After=network-online.target

[Service]
Type=simple
ExecStart=/usr/bin/python3 "{script}" --config "{config_path}"
Environment="PATH={Path(codex).parent}:/usr/local/bin:/usr/bin:/bin"
Environment=PYTHONUNBUFFERED=1
WorkingDirectory={workspace.resolve()}
UMask=0077
Restart=on-failure
RestartSec=5
KillMode=control-group
TimeoutStopSec=15

[Install]
WantedBy=default.target
'''
    changed = config != previous or not unit.exists() or unit.read_text() != unit_text
    write_private_file(unit, unit_text.encode())
    systemctl = ["systemctl", "--user"]
    service = "lami-codex-bridge.service"
    already_active = subprocess.run([*systemctl, "is-active", "--quiet", service]).returncode == 0
    subprocess.run([*systemctl, "daemon-reload"], check=True)
    subprocess.run([*systemctl, "enable", "--now", service], check=True)
    if already_active and changed:
        subprocess.run([*systemctl, "restart", service], check=True)
    subprocess.run([*systemctl, "is-active", "--quiet", service], check=True)
    bridge_url = advertised or f"http://{host}:{port}/v1"
    print(f"Codex bridge is listening at http://{bind_host}:{port}/v1")
    print(f"Workspace: {workspace.resolve()}")
    print(f"Private configuration: {config_path}")
    for service in detected:
        print(f"Detected {service.provider} at {service.url}")
        if not service.lan_reachable:
            print(f"  Enable LAN access in {service.provider} before connecting from Android.")
    if not advertised and not is_loopback_host(urlsplit(bridge_url).hostname):
        print("For Android registration, set up HTTPS and pass --bridge-url https://PC-HOST/v1.")
        return
    services = registration_services(bridge_url, detected, config["sources"])
    if services:
        payload = registration_payload(socket.gethostname(), bridge_url, config["token"], services)
        show_registration_qr(config_dir / "setup-qr.png", payload)
    else:
        print("Start a supported service and configure a client_base_urls entry on the bridge hostname.")


if __name__ == "__main__":
    main()
