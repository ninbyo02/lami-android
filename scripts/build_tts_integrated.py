#!/usr/bin/env python3
"""Build the TTS-integrated APK only with the pinned combined GPU/NPU runtime.

No device is contacted. --verify-only checks inputs without staging or building.
"""

import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
from zipfile import BadZipFile, ZipFile


ROOT = Path(__file__).resolve().parents[1]
NATIVE_DIRECTORY = Path("artifacts/standard-qairt250/native")
SDK_MANIFEST = Path("config/standard_qairt250_runtime.json")
APK = Path("app/build/outputs/apk/standard/debug/app-standard-debug.apk")
GENIEX_APK = Path("geniex-engine/build/outputs/apk/debug/geniex-engine-debug.apk")
GENIEX_SDK = Path("geniex-engine/build/verification/geniex-sdk.aar")
SHERPA_STREAM = Path("app/libs/sherpa-onnx-1.13.6-lami-stream.aar")
SHERPA_STREAM_INPUTS = (
    Path("artifacts/voice-audition/sherpa-onnx-1.13.6-lami-stream-gpu6.aar"),
    Path("artifacts/voice-audition/sherpa-onnx-1.13.6-lami-stream-gpu5.aar"),
    Path("artifacts/voice-audition/sherpa-onnx-1.13.6-lami-stream.aar"),
    SHERPA_STREAM,
)
APK_ARM64 = "lib/arm64-v8a/"
AAR_ARM64 = "jni/arm64-v8a/"

# Use the same hashing/acceptance implementation as the Gradle input/APK gate.
_spec = importlib.util.spec_from_file_location(
    "tts_integrated_runtime_gate", Path(__file__).with_name("stage_standard_qairt250.py"))
runtime_gate = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(runtime_gate)


def digest_entry(archive, name):
    with archive.open(name) as entry:
        return hashlib.file_digest(entry, "sha256").digest()


def verify_geniex_packages(root, sherpa_aar):
    with (ZipFile(root / APK) as lami, ZipFile(sherpa_aar) as sherpa,
          ZipFile(root / GENIEX_APK) as companion, ZipFile(root / GENIEX_SDK) as sdk):
        lami_entries = set(lami.namelist())
        companion_entries = set(companion.namelist())
        geniex_libs = {entry.removeprefix(AAR_ARM64) for entry in sdk.namelist()
                       if entry.startswith(AAR_ARM64) and entry.endswith(".so")}
        rebuilt_geniex = {"libgeniex_plugin_llama_cpp.so", "libmtmd.so"}
        if not (rebuilt_geniex | {"libnpu_jni.so", "libggml-htp-v79.so"}) <= geniex_libs:
            raise ValueError("The GenieX SDK archive is missing the arm64 inference runtime")
        # The app's :geniex service uses its rebuilt plugin and projector.
        for name in sorted(rebuilt_geniex | {"libnpu_jni.so"}):
            apk_entry = APK_ARM64 + name
            if apk_entry not in lami_entries:
                raise ValueError(f"LAMI APK is missing {name} from its GenieX runtime")
            if name in rebuilt_geniex and digest_entry(lami, apk_entry) == digest_entry(sdk, AAR_ARM64 + name):
                raise ValueError(f"LAMI APK must contain the rebuilt GenieX library {name}")
        for name in sorted(geniex_libs):
            if (APK_ARM64 + name not in companion_entries or
                    digest_entry(sdk, AAR_ARM64 + name) != digest_entry(companion, APK_ARM64 + name)):
                raise ValueError(f"GenieX companion APK is missing or modified {name}")
        for name in ("libonnxruntime.so", "libsherpa-onnx-jni.so"):
            if (APK_ARM64 + name not in lami_entries or
                    digest_entry(sherpa, AAR_ARM64 + name) != digest_entry(lami, APK_ARM64 + name)):
                raise ValueError(f"LAMI APK is missing or modified {name} from the streaming sherpa runtime")
        for name in ("libexecutorch.so", "liblami_voice_matrix.so", "liblami_kokoro_scratch.so"):
            if APK_ARM64 + name not in lami_entries:
                raise ValueError(f"LAMI APK is missing {name}")
    return len(geniex_libs)


def build_integrated(root=ROOT, native_dir=None, verify_only=False, run=None, geniex=False, sdk_dir=None):
    root = Path(root).resolve(strict=True)
    source = Path(native_dir or root / NATIVE_DIRECTORY).resolve()
    sdk = Path(sdk_dir or os.environ.get("QAIRT_SDK_ROOT") or
               Path.home() / "compose/qairt/workspace/sdk/qairt/2.50.40.260831").resolve()
    files = runtime_gate.expected_files(sdk, source, root / SDK_MANIFEST)
    summary = {"verified_inputs": str(source), "library_count": len(files), "verify_only": verify_only}
    sherpa_aar = None
    if geniex:
        sherpa_aar = next((root / path for path in SHERPA_STREAM_INPUTS if (root / path).is_file()), None)
        if sherpa_aar is None:
            raise ValueError("Build the Supertonic streaming AAR with scripts/build_supertonic_streaming_runtime.py first")
    if verify_only:
        return summary

    if run is None:
        run = subprocess.run
    # No forwarded Gradle arguments: these explicit values also override user or
    # environment project properties that could select a non-NPU smoke/trial APK.
    command = [str(root / "gradlew"), "--no-daemon",
         "-Plami.allowMissingQairt244Jni=false",
         f"-Plami.standardQairtSdkDir={sdk}",
         f"-Plami.standardQairtNativeDir={source}",
         "-Plami.voiceIntegrationTrial=false",
         "-Plami.residentCpDiagnosticPackaging=false",
         "-Plami.standardNpuRuntimeEnabled=false",
         "-Plami.gpuIdlePrewarmDiagnostic=false",
         "-Plami.imageBenchmark=false"]
    tasks = [":app:assembleStandardDebug", ":app:assembleStandardDebugAndroidTest"]
    if sherpa_aar is not None:
        command.append(f"-Plami.voiceAuditionSherpaAar={sherpa_aar}")
        tasks.extend([":geniex-engine:assembleDebug", ":geniex-engine:stageGenieXSdkAar"])
    run(command + tasks, cwd=root, check=True)
    apk = root / APK
    if not apk.is_file():
        raise ValueError(f"Integrated APK was not produced: {apk}")
    # Keep this mandatory even though strict assemble also has a verification
    # dependency. A returned Gradle success alone is not delivery evidence.
    run([sys.executable, str(root / "scripts/stage_standard_qairt250.py"),
         "--sdk", str(sdk), "--native", str(source), "--apk", str(apk)], cwd=root, check=True)
    summary.update({"apk": str(apk), "final_apk_verified": True})
    if sherpa_aar is not None:
        summary.update({"geniex_apk": str(root / GENIEX_APK),
                        "geniex_sdk_library_count": verify_geniex_packages(root, sherpa_aar)})
    return summary


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--native-dir", type=Path, help="Native output from rebuild_qairt250_standard_native_stack.sh")
    parser.add_argument("--sdk", type=Path, help="Path to QAIRT 2.50.40.260831")
    parser.add_argument("--verify-only", action="store_true", help="Check inputs without staging or running Gradle")
    parser.add_argument("--geniex", action="store_true", help="Build and verify the matching GenieX companion APK")
    args = parser.parse_args(argv)
    try:
        summary = build_integrated(native_dir=args.native_dir, verify_only=args.verify_only, geniex=args.geniex,
                                   sdk_dir=args.sdk)
    except (OSError, ValueError, BadZipFile, KeyError, subprocess.CalledProcessError) as failure:
        print(f"Integrated TTS build failed: {failure}", file=sys.stderr)
        return 1
    print(json.dumps(summary, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
