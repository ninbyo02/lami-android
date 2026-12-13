"""Install the host gateway files and manage only its three systemd units."""
import argparse
import ctypes
import json
import os
from pathlib import Path
import shutil

UNITS = ("lemond.service", "ollama.service", "lami-gpu-gateway.service")
FILES = ("coordinator.py", "server.py", "README.md")


def systemd(action, unit=None):
    if unit is not None and unit not in UNITS:
        raise ValueError("Unexpected systemd unit")
    library = ctypes.CDLL("libsystemd.so.0")
    pointer = ctypes.c_void_p
    library.sd_bus_open_system.argtypes = [ctypes.POINTER(pointer)]
    library.sd_bus_open_system.restype = ctypes.c_int
    library.sd_bus_call_method.argtypes = [pointer, ctypes.c_char_p, ctypes.c_char_p, ctypes.c_char_p,
                                          ctypes.c_char_p, pointer, ctypes.POINTER(pointer), ctypes.c_char_p]
    library.sd_bus_call_method.restype = ctypes.c_int
    library.sd_bus_unref.argtypes = [pointer]
    library.sd_bus_message_unref.argtypes = [pointer]
    bus, reply = pointer(), pointer()

    def check(result):
        if result < 0:
            raise OSError(-result, os.strerror(-result))

    check(library.sd_bus_open_system(ctypes.byref(bus)))
    try:
        args = [] if action == "Reload" else [ctypes.c_char_p(unit.encode()), ctypes.c_char_p(b"replace")]
        check(library.sd_bus_call_method(bus, b"org.freedesktop.systemd1", b"/org/freedesktop/systemd1",
            b"org.freedesktop.systemd1.Manager", action.encode(), None, ctypes.byref(reply),
            None if not args else b"ss", *args))
    finally:
        library.sd_bus_message_unref(reply)
        library.sd_bus_unref(bus)


def configuration():
    return {"listen_host": "0.0.0.0", "state_dir": "/var/lib/lami-gpu-gateway",
            "gpu_process_root": "/sys/class/kfd/kfd/proc", "memory_release_timeout_seconds": 15,
            "gpu_device": "/sys/bus/pci/devices/0000:03:00.0", "queue_timeout_seconds": 120,
            "unload_timeout_seconds": 120, "upstream_timeout_seconds": 1800,
            "max_body_bytes": 128 * 1024 * 1024,
            "services": {
                "lemonade": {"upstream": "http://127.0.0.1:23305", "listen_ports": [13305, 9000],
                             "cgroup_match": "/lemond.service",
                             "websocket_public_port": 9000,
                             "min_free_mib": {"Qwen4-35B-A3B-Loom": 28000}},
                "strata": {"upstream": "http://127.0.0.1:28080", "listen_ports": [18080],
                           "cgroup_match": "/lami-gpu-strata.slice/",
                           "model_aliases": {"qwen4-35b-a3b-multilingual-fix": "qwen4-35b-a3b-ud-q4_k_xl"},
                           "min_free_mib": {"qwen4-35b-a3b-ud-q4_k_xl": 28000,
                                            "qwen4-35b-a3b-multilingual-fix": 28000,
                                            "qwen3.8-flash-next-unsloth-ud-q4_k_xl": 28000}},
                "ollama": {"upstream": "http://127.0.0.1:21434", "listen_ports": [11434],
                           "cgroup_match": "/ollama.service"}}}


def install(destination, units, user, group, gid):
    destination.mkdir(parents=True, exist_ok=True)
    destination.chmod(0o755)
    backup = destination / "backup"
    backup.mkdir(mode=0o700, exist_ok=True)
    paths = [units / "lemond.service.d/zz-lami-gpu-gateway.conf",
             units / "ollama.service.d/zzz-lami-gpu-gateway.conf",
             units / "lami-gpu-gateway.service"]
    manifest = backup / "units-before.json"
    if not manifest.exists():
        manifest.write_text(json.dumps({str(p.relative_to(units)): p.read_text() if p.exists() else None for p in paths}, indent=2))
        manifest.chmod(0o600)
    for name in FILES:
        shutil.copyfile(Path(__file__).with_name(name), destination / name)
        (destination / name).chmod(0o644)
    config = destination / "config.json"
    defaults = configuration()
    settings = json.loads(config.read_text()) if config.exists() else defaults
    for key, value in defaults.items():
        settings.setdefault(key, value)
    for name, values in defaults["services"].items():
        for key, value in values.items():
            settings["services"][name].setdefault(key, value)
    config.write_text(json.dumps(settings, indent=2) + "\n")
    config.chmod(0o640)
    os.chown(config, 0, gid)
    contents = [
        "[Service]\nExecStart=\nExecStart=/opt/lemonade/2026.50.5/lemond /var/cache/lemonade /var/lib/lemonade --host 127.0.0.1 --port 23305 --no-broadcast\n",
        '[Service]\nEnvironment="OLLAMA_HOST=127.0.0.1:21434"\n',
        f'''[Unit]
Description=Shared GPU ownership for Lemonade, Strata and Ollama
Wants=network-online.target lemond.service ollama.service docker.service
After=network-online.target lemond.service ollama.service docker.service

[Service]
Type=simple
User={user}
Group={group}
ExecStart=/usr/bin/python3 /opt/lami-gpu-gateway/server.py --config /opt/lami-gpu-gateway/config.json
Environment=PYTHONUNBUFFERED=1
StateDirectory=lami-gpu-gateway
StateDirectoryMode=0700
UMask=0077
Restart=on-failure
RestartSec=2
TimeoutStopSec=20
NoNewPrivileges=yes
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes

[Install]
WantedBy=multi-user.target
''']
    for path, content in zip(paths, contents):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content)
        path.chmod(0o644)
    link = units / "multi-user.target.wants/lami-gpu-gateway.service"
    link.parent.mkdir(exist_ok=True)
    if not link.exists():
        link.symlink_to("../lami-gpu-gateway.service")
    print("Installed GPU gateway files; native listeners require a controlled restart.")


def rollback(destination, units):
    manifest = json.loads((destination / "backup/units-before.json").read_text())
    for name, content in manifest.items():
        path = units / name
        if content is None:
            path.unlink(missing_ok=True)
        else:
            path.write_text(content)
    (units / "multi-user.target.wants/lami-gpu-gateway.service").unlink(missing_ok=True)
    print("Restored previous systemd files.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--destination", type=Path, default=Path("/opt/lami-gpu-gateway"))
    parser.add_argument("--systemd-dir", type=Path, default=Path("/etc/systemd/system"))
    parser.add_argument("--user", default="sato")
    parser.add_argument("--group", default="sato")
    parser.add_argument("--gid", type=int, default=1000)
    parser.add_argument("--action", choices=("install", "rollback", "reload", "start", "stop", "restart"), required=True)
    parser.add_argument("--unit", choices=UNITS)
    args = parser.parse_args()
    if os.geteuid() != 0:
        raise SystemExit("This operation requires the host administrator.")
    if args.action == "install":
        install(args.destination, args.systemd_dir, args.user, args.group, args.gid)
    elif args.action == "rollback":
        rollback(args.destination, args.systemd_dir)
    else:
        methods = {"reload": "Reload", "start": "StartUnit", "stop": "StopUnit", "restart": "RestartUnit"}
        if args.action != "reload" and not args.unit:
            parser.error("--unit is required")
        systemd(methods[args.action], args.unit)
        print("Requested systemd action:", args.action, args.unit or "manager")


if __name__ == "__main__":
    main()
