#!/usr/bin/env python3
"""Build the arm64 Supertonic profile or HTP runtime from a pinned Sherpa build."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import tempfile
import zipfile


PATCH = Path(__file__).resolve().parents[2] / "patches/sherpa-onnx-1.13.6-lami-stream-profile2.patch"
NPU_PATCH = PATCH.with_name("sherpa-onnx-1.13.6-lami-stream-npu3.patch")
WARM_PATCH = PATCH.with_name("sherpa-onnx-1.13.6-lami-stream-npu-warm4.patch")
GPU_PATCH = PATCH.with_name("sherpa-onnx-1.13.6-lami-stream-gpu5.patch")
AUTO_LANGUAGE_PATCH = PATCH.with_name("sherpa-onnx-1.13.6-lami-stream-gpu6.patch")
BRIDGE_SOURCE = PATCH.parents[1] / "app/src/main/cpp/lami_supertonic_htp.cpp"
GPU_BRIDGE_SOURCE = BRIDGE_SOURCE.with_name("lami_supertonic_gpu.cpp")
SOURCE = Path("sherpa-onnx/csrc/offline-tts-supertonic-impl.cc")
HEADER = SOURCE.with_suffix(".h")
CORE = "lib/libsherpa-onnx-core.a"
JNI = "lib/libsherpa-onnx-jni.so"
ORT = "lami-runtime-deps/arm64-v8a/libonnxruntime.so"
AAR_JNI = "jni/arm64-v8a/libsherpa-onnx-jni.so"
AAR_ORT = "jni/arm64-v8a/libonnxruntime.so"
CAPABILITY = "Java_io_github_ninbyo02_lami_tts_LamiSupertonicStreamingRuntime_version"

BASELINE_AAR_SHA = "ca91e6928a5b64f9c32d6b1b9b496010db2a776b6e52101f9fb4c3c4b72091c1"
BASELINE_JNI_SHA = "7629e2a29555a2c44266c448ecdb24341c62c7e4a97beb6ae2fb08575785159c"
BASELINE_CORE_SHA = "96c0630fa9974be8bd923d0daf24e830995024a7e133a8fb4e4625748e9d43a6"
ORT_SHA = "dc5e4c172b1be9e530c6a62ad8f1be3e0a911cabdee6195abf28dab72477e194"
PROFILE_JNI_SHA = "9fbd88d45c8905d111682293e7bfce4ecf9c40ac741531a617042da955acec5a"
BASELINE_SOURCE_SHA = {
    SOURCE: "3f273c799245d0c6735297ed64e7eba037d2deb600b48d233e08161312e7585f",
    HEADER: "ace8e79a9a1ad915442472cfdeb913874557e603c01e9e96c9bd3ceec72e34f6",
}
PROFILE_SOURCE_SHA = {
    SOURCE: "9e40276ba16a0d30de122183c9df438cf4c07bf2d1ccaa136ce9415ff5812f98",
    HEADER: "efb4decc8b0707de8b09dfab0965eceb446b501c6516c72e559bc98b71a4768d",
}
# The measured library embeds the compilation path in native log strings.
PROFILE_SOURCE_LABEL = "/mnt/cache/lami-tts-pair-app-20261115/supertonic-native/source"


def stream_sha256(file):
    digest = hashlib.sha256()
    for chunk in iter(lambda: file.read(1024 * 1024), b""):
        digest.update(chunk)
    return digest.hexdigest()


def sha256(path):
    with path.open("rb") as file:
        return stream_sha256(file)


def verify_hash(path, expected):
    if sha256(path) != expected:
        raise ValueError(f"Pinned input SHA-256 mismatch: {path}")


def ninja_commands(source, build):
    lines = subprocess.check_output(["ninja", "-t", "commands", "sherpa-onnx-jni"], cwd=build, text=True)
    commands = [shlex.split(line) for line in lines.splitlines() if line]
    compiler, = (command for command in commands if command[-2:] == ["-c", str(source / SOURCE)])
    linker, = (command for command in commands if "-o" in command and command[command.index("-o") + 1] == JNI)
    if linker[:2] != [":", "&&"] or linker[-2:] != ["&&", ":"] or linker[2] != compiler[0]:
        raise ValueError("Unexpected Ninja linker command")
    linker = linker[2:-2]
    if any(token in {"&&", ";", "|", ">", "<"} or token.startswith("@") for token in compiler + linker):
        raise ValueError("Expected direct Ninja compiler/linker arguments")
    if "--target=aarch64-none-linux-android34" not in compiler or str(source / ORT) not in linker:
        raise ValueError("Ninja build must target arm64 Android API 34 and link the pinned ONNX Runtime")
    return compiler, linker


def build_library(
    source, build, scratch, qairt_include=None, npu_warm=False, gpu_fp32=False,
    implementation_source=None, auto_language=False,
):
    overlay = scratch / "source"
    for relative, expected in BASELINE_SOURCE_SHA.items():
        implementation = (implementation_source or source) / relative
        verify_hash(implementation, expected)
        target = overlay / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(implementation, target)
    subprocess.run(["patch", "--silent", "--batch", "--forward", "--fuzz=0", "-p1", "-i", PATCH],
                   cwd=overlay, check=True)
    for relative, expected in PROFILE_SOURCE_SHA.items():
        verify_hash(overlay / relative, expected)

    compiler, linker = ninja_commands(source, build)
    toolchain = Path(compiler[0]).parent
    object_file = scratch / f"{SOURCE.name}.o"
    compiler[compiler.index("-o") + 1] = str(object_file)
    compiler[compiler.index("-MF") + 1] = f"{object_file}.d"
    compiler[1:1] = [f"-I{overlay}", f"-ffile-prefix-map={overlay}={PROFILE_SOURCE_LABEL}"]
    compiler[-1] = str(overlay / SOURCE)
    if qairt_include:
        subprocess.run(["patch", "--silent", "--batch", "--forward", "--fuzz=0", "-p1", "-i", NPU_PATCH],
                       cwd=overlay, check=True)
        compiler.insert(1, f"-I{BRIDGE_SOURCE.parent}")
    warm_flags = ["-DLAMI_SUPERTONIC_WARMUP"] if npu_warm else []
    if npu_warm:
        subprocess.run(["patch", "--silent", "--batch", "--forward", "--fuzz=0", "-p1", "-i", WARM_PATCH],
                       cwd=overlay, check=True)
        compiler[1:1] = warm_flags
    if gpu_fp32:
        subprocess.run(["patch", "--silent", "--batch", "--forward", "--fuzz=0", "-p1", "-i", GPU_PATCH],
                       cwd=overlay, check=True)
    if auto_language:
        subprocess.run(["patch", "--silent", "--batch", "--forward", "--fuzz=0", "-p1", "-i", AUTO_LANGUAGE_PATCH],
                       cwd=overlay, check=True)
    subprocess.run(compiler, cwd=build, check=True)

    archive = scratch / Path(CORE).name
    shutil.copyfile(build / CORE, archive)
    ar = toolchain / "llvm-ar"
    members = subprocess.check_output([ar, "t", archive], text=True).splitlines()
    if members.count(object_file.name) != 1:
        raise ValueError(f"Baseline core must contain exactly one {object_file.name}")
    subprocess.run([ar, "r", archive, object_file], check=True)
    if subprocess.check_output([ar, "t", archive], text=True).splitlines() != members:
        raise ValueError("Replacement changed the baseline archive member order")

    library = scratch / Path(JNI).name
    linker[linker.index("-o") + 1] = str(library)
    linker[linker.index(CORE)] = str(archive)
    if qairt_include:
        bridge = scratch / "lami_supertonic_htp.o"
        subprocess.run([
            compiler[0], "--target=aarch64-none-linux-android34", "-std=c++17", "-O2",
            "-Wall", "-Wextra", "-Werror", "-Wno-missing-field-initializers",
            "-fPIC", "-fvisibility=hidden", f"-I{qairt_include}", *warm_flags,
            "-c", BRIDGE_SOURCE, "-o", bridge,
        ], cwd=build, check=True)
        linker.insert(linker.index(str(archive)), str(bridge))
    if gpu_fp32:
        bridge = scratch / "lami_supertonic_gpu.o"
        subprocess.run([compiler[0], "--target=aarch64-none-linux-android34", "-std=c++17", "-O2",
                        "-Wall", "-Wextra", "-Werror", "-Wno-missing-field-initializers", "-fPIC", "-fvisibility=hidden",
                        "-c", GPU_BRIDGE_SOURCE, "-o", bridge], cwd=build, check=True)
        linker.insert(linker.index(str(archive)), str(bridge))
    subprocess.run(linker, cwd=build, check=True)
    subprocess.run([toolchain / "llvm-strip", "--strip-unneeded", library], check=True)
    return library, toolchain


def verify_library(library, baseline, toolchain):
    readelf = toolchain / "llvm-readelf"
    headers = subprocess.check_output([readelf, "-W", "-h", "-l", library], text=True)
    alignments = [int(line.split()[-1], 16) for line in headers.splitlines() if line.lstrip().startswith("LOAD ")]
    if "ELF64" not in headers or "AArch64" not in headers or "DYN (Shared object file)" not in headers \
            or not alignments or min(alignments) < 16384:
        raise ValueError(f"Expected an arm64 shared library with 16 KiB load alignment: {alignments}")

    def dynamic_entries(path):
        entries = subprocess.check_output([readelf, "-d", path], text=True)
        return [line[line.index("[") + 1:line.index("]")] for line in entries.splitlines()
                if "(NEEDED)" in line or "(SONAME)" in line]

    def exports(path):
        symbols = subprocess.check_output([toolchain / "llvm-nm", "-D", "--defined-only", "-P", path], text=True)
        return {line.split()[0] for line in symbols.splitlines() if line.strip()}

    entries = dynamic_entries(library)
    if entries != dynamic_entries(baseline) or "libonnxruntime.so" not in entries:
        raise ValueError("Candidate changed the baseline native dependencies or SONAME")
    symbols = exports(library)
    if CAPABILITY not in symbols or symbols != exports(baseline):
        raise ValueError("Candidate changed the baseline JNI exports")
    return alignments


def package_aar(baseline, library, output):
    with zipfile.ZipFile(baseline) as original, zipfile.ZipFile(output, "w") as candidate:
        candidate.comment = original.comment
        for item in original.infolist():
            data = library.read_bytes() if item.filename == AAR_JNI else original.read(item)
            candidate.writestr(item, data)
    with zipfile.ZipFile(baseline) as original, zipfile.ZipFile(output) as candidate:
        changed = [name for name in original.namelist() if original.read(name) != candidate.read(name)]
        if original.namelist() != candidate.namelist() or changed != [AAR_JNI]:
            raise ValueError(f"Unexpected changed AAR payloads: {changed}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline-source", type=Path, required=True, help="Pinned Sherpa v1 source tree")
    parser.add_argument("--baseline-build", type=Path, help="Arm64 Ninja build (defaults to build-lami-arm64-v8a)")
    parser.add_argument("--baseline-aar", type=Path, required=True, help="Pinned Sherpa v1 Android AAR")
    parser.add_argument("--qairt-include", type=Path, help="QAIRT include/QNN directory matching the APK runtime")
    parser.add_argument("--npu-warm", action="store_true", help="Include experimental HTP prewarm (requires QAIRT)")
    parser.add_argument("--gpu-fp32", action="store_true", help="Include the FP32 GPU worker (requires the warm4 runtime)")
    parser.add_argument("--auto-language", action="store_true", help="Enable the Supertonic 3 automatic language tag (requires --gpu-fp32)")
    parser.add_argument("--implementation-source", type=Path, help="Separate directory containing the exact pinned baseline translation unit")
    parser.add_argument("--baseline-inputs", type=Path, help="Explicit JSON pins for a different cached JNI/core build; ORT and implementation pins remain mandatory")
    parser.add_argument("--output", type=Path, required=True, help="Path for the new Android AAR")
    args = parser.parse_args()
    output = args.output.absolute()
    if output.suffix != ".aar" or output.exists() or output.is_symlink() or not output.parent.is_dir():
        parser.error("--output needs a new .aar path in an existing directory")

    source = args.baseline_source.resolve()
    build = (args.baseline_build or source / "build-lami-arm64-v8a").resolve()
    qairt_include = args.qairt_include.resolve() if args.qairt_include else None
    if args.npu_warm and not qairt_include:
        parser.error("--npu-warm requires --qairt-include")
    if args.gpu_fp32 and not args.npu_warm:
        parser.error("--gpu-fp32 requires --npu-warm")
    if args.auto_language and not args.gpu_fp32:
        parser.error("--auto-language requires --gpu-fp32")
    if qairt_include and not (qairt_include / "QnnInterface.h").is_file():
        parser.error("--qairt-include must point to the QAIRT include/QNN directory")
    pins = json.loads(args.baseline_inputs.read_text()) if args.baseline_inputs else {}
    baseline_aar_sha = pins.get("baseline_aar_sha256", BASELINE_AAR_SHA)
    baseline_jni_sha = pins.get("baseline_jni_sha256", BASELINE_JNI_SHA)
    baseline_core_sha = pins.get("baseline_core_sha256", BASELINE_CORE_SHA)
    verify_hash(args.baseline_aar, baseline_aar_sha)
    verify_hash(build / JNI, baseline_jni_sha)
    verify_hash(build / CORE, baseline_core_sha)
    verify_hash(source / ORT, ORT_SHA)
    with zipfile.ZipFile(args.baseline_aar) as aar, aar.open(AAR_ORT) as ort:
        if stream_sha256(ort) != ORT_SHA:
            raise ValueError("Packaged ONNX Runtime differs from the pinned link input")

    with tempfile.TemporaryDirectory(prefix="supertonic-profile-", dir=output.parent) as directory:
        scratch = Path(directory)
        library, toolchain = build_library(source, build, scratch, qairt_include, args.npu_warm,
                                          args.gpu_fp32, args.implementation_source, args.auto_language)
        alignments = verify_library(library, build / JNI, toolchain)
        library_sha = sha256(library)
        if not qairt_include and library_sha != PROFILE_JNI_SHA:
            raise ValueError("Built JNI payload differs from the device-tested diagnostic")
        packaged = scratch / output.name
        package_aar(args.baseline_aar, library, packaged)
        report = {
            "baseline_aar_sha256": baseline_aar_sha,
            "baseline_unstripped_jni_sha256": baseline_jni_sha,
            "baseline_core_sha256": baseline_core_sha,
            "arm64_ort_sha256": ORT_SHA,
            "candidate_arm64_jni_sha256": library_sha,
            "candidate_aar_sha256": sha256(packaged),
            "only_replaced_payload": AAR_JNI,
            "load_segment_alignments": alignments,
            "runtime_version": 6 if args.auto_language else 5 if args.gpu_fp32 else 4 if args.npu_warm else 3 if qairt_include else 2,
            "gpu_bridge_sha256": sha256(GPU_BRIDGE_SOURCE) if args.gpu_fp32 else None,
            "gpu_api_header_sha256": sha256(GPU_BRIDGE_SOURCE.with_name("lami_litert_gpu.h")) if args.gpu_fp32 else None,
            "output": str(output),
        }
        # Same filesystem as the output. Do not overwrite a concurrently created artifact.
        os.link(packaged, output)
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
