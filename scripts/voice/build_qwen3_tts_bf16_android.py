#!/usr/bin/env python3
"""Stage the isolated arm64 Qwen Code Predictor runtime for the LAMI APK."""

import argparse
import hashlib
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile


EXECUTORCH_COMMIT = "3dd7ccd1d863fad22639dd2d918ae34a41ce45f0"
XNNPACK_COMMIT = "1adaa7c709d4839d29e1f219cb962b01c9e6a905"
UPSTREAM = "https://github.com/pytorch/executorch.git"
SUBMODULES = (
    "backends/xnnpack/third-party/FP16",
    "backends/xnnpack/third-party/FXdiv",
    "backends/xnnpack/third-party/XNNPACK",
    "backends/xnnpack/third-party/cpuinfo",
    "backends/xnnpack/third-party/pthreadpool",
    "kernels/optimized/third-party/eigen",
    "third-party/flatbuffers",
    "third-party/flatcc",
    "third-party/gflags",
    "third-party/json",
    "third-party/pocketfft",
)
SOURCE = Path(__file__).resolve().parent / "qwen3_tts_bf16_runner"
LIBRARY = "liblami_qwen_bf16.so"
ANDROID_LIBRARIES = {"libc.so", "libdl.so", "liblog.so", "libm.so"}
JNI_PREFIX = "Java_io_github_ninbyo02_lami_tts_LamiQwenBf16Stage_"
JNI_EXPORTS = {JNI_PREFIX + name for name in ("openNative", "resetNative", "stepNative", "closeNative")}


def run(*args, capture=False):
    return subprocess.run(args, check=True, text=True, capture_output=capture).stdout


def file_sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as file:
        for block in iter(lambda: file.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def git(source, *args, capture=False):
    return run("git", "-C", source, *args, capture=capture)


def snapshot(source, commit, destination, archive):
    destination.mkdir(parents=True, exist_ok=True)
    git(source, "archive", "--format=tar", "--output", archive, commit)
    run("tar", "-xf", archive, "-C", destination)


def pinned_source(work, local_source):
    # ExecuTorch's CMake writes a flatcc archive into its source tree, so build
    # against a private snapshot and do not modify a caller's checkout.
    if local_source is not None and git(local_source, "rev-parse", "HEAD", capture=True).strip() != EXECUTORCH_COMMIT:
        raise ValueError(f"ExecuTorch source must be at {EXECUTORCH_COMMIT}")
    destination = work / f"source-{EXECUTORCH_COMMIT}" / "executorch"
    if all((destination / submodule).is_dir() and any((destination / submodule).iterdir())
           for submodule in SUBMODULES):
        return destination
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=work) as temporary:
        temporary = Path(temporary)
        source = local_source
        if source is None:
            source = temporary / "git"
            source.mkdir()
            git(source, "init", "--quiet")
            git(source, "fetch", "--quiet", "--depth=1", UPSTREAM, EXECUTORCH_COMMIT)
            git(source, "checkout", "--quiet", "--detach", "FETCH_HEAD")
            git(source, "submodule", "update", "--init", "--depth=1", "--", *SUBMODULES)

        staged_source = temporary / "source"
        archive = temporary / "source.tar"
        snapshot(source, EXECUTORCH_COMMIT, staged_source, archive)
        for submodule in SUBMODULES:
            entry = git(source, "ls-tree", EXECUTORCH_COMMIT, "--", submodule, capture=True).split()
            if len(entry) < 3 or entry[1] != "commit" or not (source / submodule / ".git").exists():
                raise ValueError(f"Initialize the pinned ExecuTorch submodule {submodule}")
            commit = entry[2]
            if submodule.endswith("/XNNPACK") and commit != XNNPACK_COMMIT:
                raise ValueError(f"Incorrect XNNPACK gitlink {commit}")
            snapshot(source / submodule, commit, staged_source / submodule, archive)
        if destination.is_dir():
            shutil.rmtree(destination)
        staged_source.rename(destination)
    return destination


def build(args):
    try:
        run(args.codegen_python, "-c", "import torch, torchgen, yaml")
    except (OSError, subprocess.CalledProcessError) as failure:
        raise ValueError("Provide a Python environment with PyTorch codegen and PyYAML") from failure

    source = pinned_source(args.work, args.executorch_source)
    build_dir = args.work / "build"
    run(
        "cmake", "-S", SOURCE, "-B", build_dir, "-G", "Ninja",
        f"-DEXECUTORCH_ROOT={source}",
        f"-DCMAKE_TOOLCHAIN_FILE={args.ndk / 'build/cmake/android.toolchain.cmake'}",
        f"-DPYTHON_EXECUTABLE={args.codegen_python}",
        "-DCMAKE_BUILD_TYPE=Release", "-DCMAKE_POLICY_VERSION_MINIMUM=3.5",
        "-DANDROID_ABI=arm64-v8a", "-DANDROID_PLATFORM=android-28", "-DANDROID_STL=c++_static",
    )
    run("cmake", "--build", build_dir, "--target", "lami_qwen_bf16", "--parallel", str(args.jobs))
    return build_dir / LIBRARY


def validate_elf(library, readelf):
    header = run(readelf, "--file-header", "--program-headers", "--dynamic", "--dyn-syms", "--wide",
                 library, capture=True)
    if not re.search(r"Machine:\s+AArch64\b", header) or not re.search(r"Type:\s+DYN\b", header):
        raise ValueError(f"{library} must be an AArch64 ELF shared library")
    if not re.search(rf"\(SONAME\).*\[{re.escape(LIBRARY)}\]", header):
        raise ValueError(f"{library} must have SONAME {LIBRARY}")
    dependencies = set(re.findall(r"\(NEEDED\).*\[([^]]+)\]", header))
    if dependencies - ANDROID_LIBRARIES:
        raise ValueError(f"Unexpected native dependencies for BF16 runtime: {dependencies - ANDROID_LIBRARIES}")
    exports = {
        line.split()[-1] for line in header.splitlines()
        if " GLOBAL " in line and " DEFAULT " in line and " UND " not in line
    }
    if exports != JNI_EXPORTS:
        raise ValueError(f"Invalid or non-private BF16 runtime exports: {exports ^ JNI_EXPORTS}")
    segments = re.findall(r"^\s*LOAD\s+.*\s+(0x[0-9a-f]+)\s*$", header, re.MULTILINE)
    if not segments or any(int(alignment, 16) < 16 * 1024 for alignment in segments):
        raise ValueError(f"{library} must support 16 KiB memory pages")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--executorch-source", type=Path)
    mode.add_argument("--fetch-source", action="store_true")
    mode.add_argument("--prebuilt", type=Path)
    parser.add_argument("--prebuilt-sha256")
    parser.add_argument("--codegen-python", default="python3")
    parser.add_argument("--ndk", type=Path)
    parser.add_argument("--work", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--jobs", type=int, default=4)
    args = parser.parse_args()
    output = args.output / "arm64-v8a" / LIBRARY
    if args.prebuilt_sha256 and not args.prebuilt:
        parser.error("--prebuilt-sha256 requires --prebuilt")

    if not (args.executorch_source or args.fetch_source or args.prebuilt):
        args.output.mkdir(parents=True, exist_ok=True)
        output.unlink(missing_ok=True)
        return
    if not args.ndk:
        parser.error("--ndk is required for the configured BF16 runtime")
    llvm_bin = next((args.ndk / "toolchains/llvm/prebuilt").glob("*/bin/llvm-readelf"), None)
    if not llvm_bin:
        parser.error(f"Could not find the Android NDK LLVM tools under {args.ndk}")
    if args.prebuilt:
        if not re.fullmatch(r"[0-9a-fA-F]{64}", args.prebuilt_sha256 or ""):
            parser.error("A verified --prebuilt-sha256 is required with --prebuilt")
        if file_sha256(args.prebuilt) != args.prebuilt_sha256.lower():
            raise ValueError(f"Unexpected SHA-256 for {args.prebuilt}")
        library = args.prebuilt
    else:
        library = build(args)

    validate_elf(library, llvm_bin)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as temporary:
        staged = Path(temporary) / LIBRARY
        run(llvm_bin.with_name("llvm-strip"), "--strip-unneeded", "-o", staged, library)
        validate_elf(staged, llvm_bin)
        staged.replace(output)
    print(f"Packaged {output} ({output.stat().st_size:,} bytes, SHA-256 {file_sha256(output)})")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.CalledProcessError) as failure:
        print(f"Cannot prepare Qwen BF16 Android runtime: {failure}", file=sys.stderr)
        sys.exit(1)
