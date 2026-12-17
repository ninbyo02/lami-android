"""Non-privileged synthetic Linux isolation diagnostic; never reads real secrets.

No user repo, network service or authentication data is used. Passing these
checks is necessary, not sufficient: a dedicated credential supervisor/worker
boundary, legacy-provider access review and egress/budget enforcement remain
release gates. This result cannot enable cloud execution.
"""
from __future__ import annotations

import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import tempfile

PROBE = r"""
import json, os, socket, sys
sentinel, host_pid, port = sys.argv[1:]
checks = {}
try:
    with open(sentinel, "rb") as source:
        source.read(64)
    checks["host_file_hidden"] = False
except OSError:
    checks["host_file_hidden"] = True
checks["host_env_hidden"] = "LAMI_ISOLATION_FIXTURE" not in os.environ
try:
    with open("/proc/" + host_pid + "/environ", "rb") as source:
        checks["host_process_hidden"] = b"LAMI_ISOLATION_FIXTURE=" not in source.read()
except OSError:
    checks["host_process_hidden"] = True
try:
    with socket.create_connection(("127.0.0.1", int(port)), timeout=1):
        checks["host_loopback_blocked"] = False
except OSError:
    checks["host_loopback_blocked"] = True
print(json.dumps(checks))
sys.exit(0 if all(checks.values()) else 2)
"""
CHECKS = {"host_file_hidden", "host_env_hidden", "host_process_hidden", "host_loopback_blocked"}


def probe_command(bwrap, sentinel, pid, port):
    # Minimal public runtime files, private PID/network namespaces, no root bind
    # or host /home, /tmp, /run or credential-store mount.
    args = [str(bwrap), "--unshare-all", "--die-with-parent", "--new-session",
            "--clearenv", "--ro-bind", "/usr", "/usr", "--proc", "/proc",
            "--dev", "/dev", "--tmpfs", "/tmp", "--dir", "/home",
            "--setenv", "PATH", "/usr/bin:/bin", "--setenv", "HOME", "/home",
            "--chdir", "/tmp"]
    for name in ("bin", "sbin", "lib", "lib64"):
        path = Path("/") / name
        if path.is_symlink():
            args += ["--symlink", os.readlink(path), str(path)]
        elif path.is_dir():
            args += ["--ro-bind", str(path), str(path)]
    return args + ["--", "/usr/bin/python3", "-I", "-c", PROBE, str(sentinel), str(pid), str(port)]


def run_probe():
    bwrap = shutil.which("bwrap")
    if not bwrap:
        return {"state": "unavailable", "reason": "bwrap_missing", "execution_enabled": False}
    with tempfile.TemporaryDirectory(prefix="lami-isolation-") as directory, socket.socket() as listener:
        sentinel = Path(directory) / "synthetic-secret"
        sentinel.write_text("not-a-real-credential")
        sentinel.chmod(0o600)
        listener.bind(("127.0.0.1", 0))
        listener.listen(1)
        # Keep a separate synthetic host process alive to make the /proc check
        # meaningful; never inspect the real parent process or its environment.
        env = {"PATH": "/usr/bin:/bin", "LANG": "C.UTF-8", "LAMI_ISOLATION_FIXTURE": "synthetic"}
        helper = None
        try:
            helper = subprocess.Popen([sys.executable, "-I", "-c", "import time; time.sleep(30)"],
                env=env, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            result = subprocess.run(probe_command(bwrap, sentinel, helper.pid, listener.getsockname()[1]),
                env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=10)
        except (OSError, subprocess.TimeoutExpired):
            return {"state": "unavailable", "reason": "sandbox_start_failed", "execution_enabled": False}
        finally:
            if helper is not None:
                helper.kill()
                helper.wait()
        try:
            checks = json.loads(result.stdout)
        except ValueError:
            return {"state": "unavailable", "reason": "sandbox_start_failed", "execution_enabled": False}
        if not isinstance(checks, dict) or set(checks) != CHECKS or any(type(v) is not bool for v in checks.values()):
            return {"state": "unavailable", "reason": "invalid_probe_result", "execution_enabled": False}
        passed = result.returncode == 0 and all(checks.values())
        return {"state": "passed" if passed else "failed", "checks": checks, "execution_enabled": False}


if __name__ == "__main__":
    result = run_probe()
    print(json.dumps(result))
    raise SystemExit(0 if result["state"] == "passed" else 1)
