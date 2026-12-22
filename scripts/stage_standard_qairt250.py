#!/usr/bin/env python3
"""Stage and verify the SDK and LiteRT libraries used by the Standard app."""

import argparse
import hashlib
import json
import mmap
from pathlib import Path
import re
import shutil
import zipfile


ROOT = Path(__file__).resolve().parents[1]
MANIFEST = ROOT / "config/standard_qairt250_runtime.json"
BUILD_ID = "v2.50.40.260831140417"
ANDROID_ABI = "arm64-v8a"
DELEGATE_AAR = "lib/android/qtld-release.aar"
DELEGATE_LIBRARIES = {"libQnnTFLiteDelegate.so", "libqnn_delegate_jni.so"}
APP_QNN_PROBE = "libqnn_direct_probe_debug.so"
KOTLIN_CONVERSATION_JNI = "liblitertlm_jni.so"
SAMPLER_MARKER = b"qairt244_kotlin_npu_conversation_sampler_v1"
LITERT_LIBRARIES = {
    "libLiteRt.so", "libLiteRtDispatch_Qualcomm.so", "libLiteRtCompilerPlugin_Qualcomm.so",
    "libGemmaModelConstraintProvider.so", "libLiteRtOpenClAccelerator.so",
    KOTLIN_CONVERSATION_JNI, "liblami_qairt244_npu_jni.so",
}


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def expected_files(sdk, native, manifest_path=MANIFEST):
    manifest = json.loads(manifest_path.read_text())
    if manifest["sdk_build"] != BUILD_ID:
        raise ValueError("Unexpected Standard QAIRT SDK manifest version")
    if f'#define QNN_SDK_BUILD_ID "{BUILD_ID}"' not in (sdk / "include/QNN/QnnSdkBuildId.h").read_text().splitlines():
        raise ValueError(f"Use the pinned QAIRT SDK {BUILD_ID}")
    provenance = (native / "build-provenance.txt").read_text().splitlines()
    for key in ("sdk_build", "litert_lm_commit", "litert_commit"):
        if f"{key}={manifest[key]}" not in provenance:
            raise ValueError(f"Unexpected {key} in Standard LiteRT inputs; rebuild with rebuild_qairt250_standard_native_stack.sh")

    inputs = {}
    for relative, sha in manifest["sdk"].items():
        path = sdk / relative
        if digest(path) != sha:
            raise ValueError(f"Unexpected QAIRT SDK file: {path}")
        if relative != DELEGATE_AAR:
            inputs[path.name] = (path, sha)

    lite_rt_pins = {}
    for line in (native / "SHA256SUMS").read_text().splitlines():
        sha, name = line.split()
        if not re.fullmatch(r"[a-f0-9]{64}", sha) or name in lite_rt_pins or name not in LITERT_LIBRARIES:
            raise ValueError(f"Invalid Standard LiteRT checksum entry: {line}")
        lite_rt_pins[name] = sha
    if lite_rt_pins.keys() != LITERT_LIBRARIES:
        raise ValueError("The Standard LiteRT build is incomplete")
    for name, sha in lite_rt_pins.items():
        path = native / name
        if digest(path) != sha:
            raise ValueError(f"The LiteRT input changed since the native build: {path}")
        inputs[name] = (path, sha)

    with (native / KOTLIN_CONVERSATION_JNI).open("rb") as stream, \
            mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as jni:
        if jni.find(SAMPLER_MARKER) < 0:
            raise ValueError(f"The Standard NPU route requires the sampler-aligned {KOTLIN_CONVERSATION_JNI}")
    return inputs


def stage(inputs, output):
    target = output / ANDROID_ABI
    target.mkdir(parents=True, exist_ok=True)
    for path in target.glob("*.so"):
        if path.name not in inputs:
            path.unlink()
    for name, (source, sha) in inputs.items():
        path = target / name
        if path.is_file() and digest(path) == sha:
            continue
        temporary = path.with_suffix(".so.tmp")
        shutil.copyfile(source, temporary)
        if digest(temporary) != sha:
            raise ValueError(f"The native source changed during staging: {source}")
        temporary.replace(path)


def verify_apk(sdk, inputs, apk):
    expected = {name: pair[1] for name, pair in inputs.items()}
    with zipfile.ZipFile(sdk / DELEGATE_AAR) as delegate:
        for name in DELEGATE_LIBRARIES:
            with delegate.open(f"jni/{ANDROID_ABI}/{name}") as stream:
                expected[name] = hashlib.file_digest(stream, "sha256").hexdigest()

    with zipfile.ZipFile(apk) as package:
        native_entries = [name for name in package.namelist() if name.startswith(f"lib/{ANDROID_ABI}/")]
        qnn = {Path(name).name for name in native_entries
               if Path(name).name.startswith(("libQnn", "libqnn_")) and Path(name).name != APP_QNN_PROBE}
        expected_qnn = {name for name in expected if name.startswith(("libQnn", "libqnn_"))}
        if qnn != expected_qnn:
            raise ValueError(f"Unexpected or missing APK QNN libraries: {sorted(qnn ^ expected_qnn)}")
        for name, sha in expected.items():
            entry = f"lib/{ANDROID_ABI}/{name}"
            if native_entries.count(entry) != 1:
                raise ValueError(f"The APK must contain exactly one {entry}")
            with package.open(entry) as stream:
                if hashlib.file_digest(stream, "sha256").hexdigest() != sha:
                    raise ValueError(f"The APK contains a stale or altered {entry}")
    print(f"QAIRT {BUILD_ID}: {len(expected)} verified libraries in {apk.name}")


def main():
    arguments = argparse.ArgumentParser(description=__doc__)
    arguments.add_argument("--sdk", type=Path, required=True)
    arguments.add_argument("--native", type=Path, required=True)
    operation = arguments.add_mutually_exclusive_group(required=True)
    operation.add_argument("--output", type=Path)
    operation.add_argument("--apk", type=Path)
    args = arguments.parse_args()
    try:
        inputs = expected_files(args.sdk, args.native)
        if args.apk:
            verify_apk(args.sdk, inputs, args.apk)
        else:
            stage(inputs, args.output)
    except (OSError, ValueError, KeyError, zipfile.BadZipFile) as error:
        arguments.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
