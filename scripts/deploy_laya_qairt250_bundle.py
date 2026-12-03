#!/usr/bin/env python3
"""Install a verified Laya bundle into a debug app without changing its old bundle or APK."""

import argparse
import json
from pathlib import Path
import re
import shlex
import subprocess
import tarfile
import tempfile
import uuid

from stage_laya_qairt250_bundle import BUNDLE_NAME, sha256, require, verify_bundle

GUARD_ROOT = Path.home() / "project/lami-device-test-guard"


def check_device_permission():
    # The central guard also checks TTS acceptance; a released JSON flag alone is insufficient.
    flag = json.loads((GUARD_ROOT / "PAUSE_NON_TTS_DEVICE_TESTS.json").read_text())
    require(flag.get("state") == "released" and flag.get("user_authorized_resume") is True,
            "Non-TTS device tests are paused; the deployment was not started")
    gate = GUARD_ROOT / "require_non_tts_device_test_permission.sh"
    require(gate.is_file(), f"Missing central device-test guard: {gate}")
    subprocess.run(["bash", str(gate)], check=True, timeout=30)


def run(adb, command, *, check=True, stdin=None, timeout=60):
    # shell v2 propagates the remote exit status; -T keeps tar stdin binary-safe.
    # exec-in/exec-out use the raw protocol and cannot be used for status checks.
    result = subprocess.run([*adb, "shell", "-T", command], stdin=stdin, capture_output=True,
                            text=True, timeout=timeout)
    if check and result.returncode:
        raise RuntimeError(f"ADB command failed ({result.returncode}):\n{result.stdout}\n{result.stderr}")
    return result


def deploy(bundle, serial, package):
    verify_bundle(bundle)
    require(re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+", package) is not None,
            "Invalid Android package name")
    adb = ["adb", "-s", serial]
    soc = run(adb, "getprop ro.soc.model").stdout.strip()
    abi = run(adb, "getprop ro.product.cpu.abi").stdout.strip()
    require((soc.upper(), abi) == ("SM8750", "arm64-v8a"), f"Expected SM8750/arm64-v8a, got {soc}/{abi}")

    def app_command(script):
        return shlex.join(["run-as", package, "sh", "-c", script])

    run(adb, app_command("test ! -L files && pwd"))
    destination = f"files/laya/{BUNDLE_NAME}"
    checksum = sha256(bundle / "SHA256SUMS")

    def verify_script(directory):
        return (f"test ! -L {directory} && cd {directory} && "
                f"printf '%s  SHA256SUMS\\n' {checksum} | sha256sum -c - && "
                "sha256sum -c SHA256SUMS")

    exists = run(adb, app_command(f"test -e {destination} || test -L {destination}"), check=False)
    if exists.returncode == 0:
        verified = run(adb, app_command(verify_script(destination)), check=False)
        require(verified.returncode == 0,
                "A different or incomplete versioned bundle already exists. It was not overwritten.\n" +
                verified.stdout + verified.stderr)
        print(f"Identical verified bundle already installed: {package}/{destination}")
        return
    require(exists.returncode == 1, "Could not determine whether the destination exists")

    # Check the live coordinator state immediately before the first write.
    check_device_permission()
    staging = f"files/laya/.{BUNDLE_NAME}-{uuid.uuid4().hex}.tmp"
    lock = "files/laya/.qairt250-install-lock"
    # Every path is generated above; the archive contains only the verified, fixed file set.
    script = f"""
set -eu
test ! -L files
test ! -L files/laya
mkdir -p files/laya
mkdir {lock}
trap 'rm -rf {staging}; rmdir {lock}' EXIT
test ! -e {destination} && test ! -L {destination}
mkdir {staging}
tar -xf - -C {staging}
(
    {verify_script(staging)}
)
test ! -e {destination} && test ! -L {destination}
mv -T {staging} {destination}
printf 'Installed verified bundle: %s\\n' {destination}
"""
    with tempfile.TemporaryFile() as archive:
        with tarfile.open(fileobj=archive, mode="w") as output:
            for path in sorted(bundle.rglob("*")):
                if path.is_file():
                    output.add(path, arcname=path.relative_to(bundle).as_posix(), recursive=False)
        archive.seek(0)
        result = run(adb, app_command(script), stdin=archive, timeout=600)
    print(result.stdout.strip())
    # Recheck the promoted bundle using a fresh process.
    run(adb, app_command(verify_script(destination)))
    print(f"Verified device bundle: {package}/{destination}")
    print("APK, trial mode, tokenizer and previous Laya model/runtime were not changed.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bundle", type=Path, required=True)
    parser.add_argument("--serial", required=True, help="Explicit authorized SM8750 ADB serial")
    parser.add_argument("--package", default="io.github.ninbyo02.lami")
    args = parser.parse_args()
    deploy(args.bundle.resolve(), args.serial, args.package)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, RuntimeError, KeyError, OSError, subprocess.SubprocessError) as error:
        raise SystemExit(str(error)) from error
