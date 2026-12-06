"""Install the private user service; prints no connection secrets."""
import argparse
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", required=True, help="PC's LAN IP address")
    parser.add_argument("--port", type=int, default=18081)
    parser.add_argument("--workspace", type=Path, default=Path.home() / "project/lami-codex-workspace")
    parser.add_argument("--playwright-module", type=Path, help="Installed Playwright module for automatic mobile HTML checks")
    args = parser.parse_args()
    os.umask(0o077)
    codex = shutil.which("codex")
    if not codex:
        raise SystemExit("Install Codex CLI first")
    config_dir = Path.home() / ".config/lami-codex-bridge"
    config_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    config_path = config_dir / "config.json"
    previous = json.loads(config_path.read_text()) if config_path.exists() else {}
    args.workspace.mkdir(parents=True, exist_ok=True)
    config = {**previous, "host": args.host, "port": args.port, "codex": codex,
              "workspace": str(args.workspace.resolve()),
              "state_dir": str(Path.home() / ".local/state/lami-codex-bridge"),
              "token": previous.get("token") or secrets.token_urlsafe(48)}
    config.pop("model", None)
    defaults = {
        "strata": {"base_url": "http://127.0.0.1:18080/v1",
                   "client_base_urls": [f"http://{args.host}:18080/v1", "http://127.0.0.1:18080/v1"]},
        "lemonade": {"base_url": "http://127.0.0.1:13305/api/v1",
                     "client_base_urls": [f"http://{args.host}:13305/api/v1", f"http://{args.host}:13305/v1",
                                          "http://127.0.0.1:13305/api/v1"]},
        "ollama": {"base_url": "http://127.0.0.1:11434/v1", "context_window": 65536,
                   "client_base_urls": [f"http://{args.host}:11434/v1", "http://127.0.0.1:11434/v1"]},
    }
    for name, source in defaults.items():
        config.setdefault("sources", {}).setdefault(name, source)
    if args.playwright_module:
        node, chrome = shutil.which("node"), shutil.which("google-chrome") or shutil.which("chromium")
        if not node or not chrome or not (args.playwright_module / "package.json").is_file():
            raise SystemExit("HTML browser checks need Node.js, Chrome/Chromium, and the installed Playwright module")
        config["html_validation"] = {"node": node, "chrome": chrome, "playwright": str(args.playwright_module.resolve())}
    config_path.write_text(json.dumps(config, indent=2) + "\n")
    config_path.chmod(0o600)
    script = Path(__file__).resolve().with_name("server.py")
    unit = Path.home() / ".config/systemd/user/lami-codex-bridge.service"
    unit.parent.mkdir(parents=True, exist_ok=True)
    # Systemd quotes are not shell syntax; all paths are installed absolute paths.
    unit.write_text(f'''[Unit]
Description=LAMI adapter for the installed Codex CLI
After=network-online.target

[Service]
Type=simple
ExecStart=/usr/bin/python3 "{script}" --config "{config_path}"
Environment="PATH={Path(codex).parent}:/usr/local/bin:/usr/bin:/bin"
Environment=PYTHONUNBUFFERED=1
WorkingDirectory={args.workspace.resolve()}
UMask=0077
Restart=on-failure
RestartSec=5
KillMode=control-group
TimeoutStopSec=15

[Install]
WantedBy=default.target
''')
    subprocess.run(["systemctl", "--user", "daemon-reload"], check=True)
    subprocess.run(["systemctl", "--user", "enable", "--now", "lami-codex-bridge.service"], check=True)
    subprocess.run(["systemctl", "--user", "is-active", "--quiet", "lami-codex-bridge.service"], check=True)
    print(f"Codex bridge installed: http://{args.host}:{args.port}/v1")
    print(f"Workspace: {args.workspace.resolve()}")
    print(f"Private configuration: {config_path}")


if __name__ == "__main__":
    main()
