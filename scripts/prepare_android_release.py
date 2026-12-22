#!/usr/bin/env python3
"""Prepare one verified, signed Standard Release artifact with explicit credentials."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from zipfile import BadZipFile, ZipFile

APP_ID = "io.github.ninbyo02.lami"
VARIANT = "standardRelease"
ANDROID = "{http://schemas.android.com/apk/res/android}"
APK_PATH = Path("app/build/outputs/apk/standard/release/app-standard-release-unsigned.apk")
BUNDLE_PATH = Path("app/build/outputs/bundle/standardRelease/app-standard-release.aab")
BUNDLETOOL_SHA256 = "675786493983787ffa11550bdb7c0715679a44e1643f3ff980a529e9c822595c"
KEYSTORE = "LAMI_RELEASE_KEYSTORE_BASE64"
STORE_PASS = "LAMI_RELEASE_STORE_PASSWORD"
KEY_PASS = "LAMI_RELEASE_KEY_PASSWORD"
KEY_ALIAS = "LAMI_RELEASE_KEY_ALIAS"
CERT = "LAMI_RELEASE_CERT_SHA256"
SECRET_NAMES = (KEYSTORE, STORE_PASS, KEY_PASS, KEY_ALIAS)


class ReleaseError(ValueError):
    """An error safe to report without printing signing credentials."""


def sha256_file(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def expected_version(value):
    if not re.fullmatch(r"[1-9][0-9]{0,9}", str(value)) or not 1 <= int(value) <= 2100000000:
        raise ReleaseError("Expected a positive Android version code")
    return int(value)


def require_configuration(env):
    for name in (*SECRET_NAMES, CERT):
        if not env.get(name, "").strip():
            raise ReleaseError(f"Missing required release setting: {name}")
    digest = env[CERT].strip().replace(":", "").lower()
    if not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise ReleaseError("Release certificate must be pinned by its SHA-256 fingerprint")
    if env[KEY_ALIAS].strip().casefold() == "androiddebugkey":
        raise ReleaseError("The Android debug key alias is forbidden for distribution")
    try:
        key_bytes = base64.b64decode(env[KEYSTORE], validate=True)
    except ValueError:
        raise ReleaseError("Invalid base64 release keystore") from None
    if not key_bytes:
        raise ReleaseError("Empty release keystore")
    return digest, key_bytes


def tool_env():
    # Only signing/keytool processes receive the two password variables.
    return {name: value for name, value in os.environ.items() if name not in SECRET_NAMES}


def execute(command, label, env=None, allow_failure=False):
    try:
        result = subprocess.run(
            [str(part) for part in command], env=tool_env() if env is None else env,
            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            check=False,
        )
    except OSError:
        raise ReleaseError(f"{label} could not be started") from None
    if result.returncode and not allow_failure:
        # Tool output and command lines may include the alias or password errors.
        raise ReleaseError(f"{label} failed (exit {result.returncode})")
    return result


def sdk_tool(sdk, name):
    return sdk / "build-tools/36.0.0" / name


def apk_metadata(root):
    try:
        metadata = json.loads((root / APK_PATH.parent / "output-metadata.json").read_text())
        elements = metadata["elements"]
        if (metadata["variantName"] != VARIANT or metadata["applicationId"] != APP_ID
                or len(elements) != 1 or elements[0]["type"] != "SINGLE"
                or elements[0]["filters"] != [] or elements[0]["outputFile"] != APK_PATH.name):
            raise ReleaseError("Expected a single unsigned Standard Release APK")
        return expected_version(elements[0]["versionCode"])
    except (OSError, KeyError, TypeError, IndexError, json.JSONDecodeError):
        raise ReleaseError("Missing or invalid Standard Release APK metadata") from None


def reject_jar_signatures(path):
    with ZipFile(path) as archive:
        for name in archive.namelist():
            name = name.upper()
            if not name.startswith("META-INF/") or "/" in name.removeprefix("META-INF/"):
                continue
            if name.endswith((".SF", ".RSA", ".DSA", ".EC")) or name.startswith("META-INF/SIG-"):
                raise ReleaseError("Release input is already signed")


def check_unsigned(root, sdk):
    version = apk_metadata(root)
    apk, bundle = root / APK_PATH, root / BUNDLE_PATH
    reject_jar_signatures(apk)
    reject_jar_signatures(bundle)
    # APK signing blocks (v2/v3) need not have JAR signature entries.
    result = execute([sdk_tool(sdk, "apksigner"), "verify", apk],
                     "Inspect unsigned APK", allow_failure=True)
    if result.returncode == 0:
        raise ReleaseError("Release input APK is already signed")
    verify_manifest(artifact_manifest(apk, sdk, None), version)
    return version


def verify_manifest(xml, version):
    root = ET.fromstring(xml)
    app = root.find("application")
    if root.tag != "manifest" or root.get("package") != APP_ID or app is None:
        raise ReleaseError("Release application ID does not match the approved app")
    if (root.get(ANDROID + "versionCode") != str(version)
            or root.get(ANDROID + "versionCodeMajor", "0") != "0"):
        raise ReleaseError("Release version code does not match the approved version")
    for flag in ("debuggable", "testOnly"):
        if app.get(ANDROID + flag, "false") != "false":
            raise ReleaseError(f"Release manifest has forbidden {flag} flag")


def artifact_manifest(artifact, sdk, bundletool):
    if artifact.suffix == ".apk":
        analyzer = sdk / "cmdline-tools/latest/bin/apkanalyzer"
        command = [analyzer, "manifest", "print", artifact]
    else:
        if bundletool is None or sha256_file(bundletool) != BUNDLETOOL_SHA256:
            raise ReleaseError("The pinned bundletool 1.18.1 JAR is required to verify AAB manifests")
        command = ["java", "-jar", bundletool, "dump", "manifest", f"--bundle={artifact}"]
    return execute(command, "Inspect Android manifest").stdout


def verify_apk_signature(apk, sdk, expected):
    result = execute([sdk_tool(sdk, "apksigner"), "verify", "--print-certs", apk],
                     "Verify APK signature")
    fingerprints = re.findall(
        r"^Signer #(\d+) certificate SHA-256 digest: ([0-9a-fA-F]{64})$",
        result.stdout.decode("utf-8"), re.MULTILINE,
    )
    if [(number, digest.lower()) for number, digest in fingerprints] != [("1", expected)]:
        raise ReleaseError("APK must have exactly the approved distribution signing certificate")
    execute([sdk_tool(sdk, "zipalign"), "-c", "-P", "16", "4", apk], "Verify signed APK alignment")


def verify_bundle_signature(bundle, expected):
    verifier = Path(__file__).with_name("VerifyBundleSignature.java")
    execute(["java", verifier, bundle, expected], "Verify AAB signature and upload certificate")


def prepare(root, sdk, target, version, output, bundletool=None):
    expected, key_bytes = require_configuration(os.environ)
    if output.exists():
        raise ReleaseError("Release output directory must not already exist")
    if check_unsigned(root, sdk) != version:
        raise ReleaseError("APK build metadata does not match the approved version code")
    source = root / (APK_PATH if target == "apk" else BUNDLE_PATH)
    verify_manifest(artifact_manifest(source, sdk, bundletool), version)

    # Keep the keystore outside the checkout and the upload directory.
    with tempfile.TemporaryDirectory(prefix="lami-release-key-") as key_dir, \
            tempfile.TemporaryDirectory(prefix="lami-release-stage-", dir=output.parent) as staging:
        key = Path(key_dir) / "release.keystore"
        key.touch(mode=0o600, exist_ok=False)
        key.write_bytes(key_bytes)
        password_env = dict(tool_env(), **{
            STORE_PASS: os.environ[STORE_PASS], KEY_PASS: os.environ[KEY_PASS],
        })
        alias = os.environ[KEY_ALIAS]
        certificate = execute(
            ["keytool", "-exportcert", "-keystore", key, "-storepass:env", STORE_PASS,
             "-alias", alias], "Read release signing certificate", password_env,
        ).stdout
        if hashlib.sha256(certificate).hexdigest() != expected:
            raise ReleaseError("Release keystore certificate does not match the approved fingerprint")

        verified = Path(staging) / "verified"
        verified.mkdir(mode=0o700)
        artifact = verified / ("lami-standard-release.apk" if target == "apk"
                               else "lami-standard-play-upload.aab")
        if target == "apk":
            execute([sdk_tool(sdk, "zipalign"), "-c", "-P", "16", "4", source],
                    "Verify unsigned APK alignment")
            execute(
                [sdk_tool(sdk, "apksigner"), "sign", "--ks", key, "--ks-key-alias", alias,
                 "--ks-pass", f"env:{STORE_PASS}", "--key-pass", f"env:{KEY_PASS}",
                 "--v4-signing-enabled", "false", "--out", artifact, source],
                "Sign distribution APK", password_env,
            )
            verify_apk_signature(artifact, sdk, expected)
        else:
            execute(
                ["jarsigner", "-keystore", key, "-storepass:env", STORE_PASS,
                 "-keypass:env", KEY_PASS, "-signedjar", artifact, source, alias],
                "Sign Play upload AAB", password_env,
            )
            verify_bundle_signature(artifact, expected)
        verify_manifest(artifact_manifest(artifact, sdk, bundletool), version)
        report = {
            "variant": VARIANT, "applicationId": APP_ID, "versionCode": version,
            "certificateRole": "distribution" if target == "apk" else "playUpload",
            "certificateSha256": expected, "artifact": artifact.name,
            "artifactSha256": sha256_file(artifact),
            "commit": os.environ.get("GITHUB_SHA", ""),
        }
        (verified / "release.json").write_text(json.dumps(report, indent=2) + "\n")
        # Expose only the completed, verified package and its public receipt.
        verified.rename(output)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("check-config", "check-unsigned", "prepare"))
    parser.add_argument("--root", type=Path, default=Path.cwd())
    parser.add_argument("--sdk", type=Path)
    parser.add_argument("--target", choices=("apk", "play"))
    parser.add_argument("--version-code")
    parser.add_argument("--output-dir", type=Path)
    parser.add_argument("--bundletool", type=Path)
    args = parser.parse_args()
    try:
        if args.command == "check-config":
            expected_version(args.version_code)
            require_configuration(os.environ)
            print("Release configuration is present")
            return 0
        sdk = args.sdk or os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
        if not sdk:
            raise ReleaseError("Set ANDROID_HOME to the Android SDK")
        sdk = Path(sdk)
        if args.command == "check-unsigned":
            version = check_unsigned(args.root, sdk)
            print(f"Unsigned {VARIANT} inputs, version code {version}")
            return 0
        if args.target is None or args.output_dir is None:
            raise ReleaseError("Release target and output directory are required")
        report = prepare(args.root, sdk, args.target, expected_version(args.version_code),
                         args.output_dir, args.bundletool)
        print(json.dumps(report, indent=2))
        return 0
    except ReleaseError as error:
        print(f"Release refused: {error}", file=sys.stderr)
    except (OSError, BadZipFile, ET.ParseError, ValueError):
        # Avoid reporting raw exceptions from signing tools or credential decoding.
        print("Release refused: invalid or unreadable release input", file=sys.stderr)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
