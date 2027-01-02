#!/usr/bin/env python3
"""Build the patched GenieX plugin and mtmd against the pinned Android AAR."""

import argparse
import hashlib
from pathlib import Path
import shutil
import subprocess
import tempfile
import urllib.request
import zipfile


PATCH_DIR = Path(__file__).resolve().parents[1] / "patches" / "geniex-0.10.0"
GENIEX = (
    "https://codeload.github.com/qualcomm/GenieX/tar.gz/071f609995470bdb0e0769ab964754adfaab7e47",
    "e4e3735c026c797eecb4c80af068c4d1f3ecb3353a0556cfa3dee6e4e4dc2c25",
    "geniex.tar.gz",
)
LLAMA_CPP = (
    "https://codeload.github.com/ggml-org/llama.cpp/tar.gz/19cce6919992fdffd92e0ac152caaf1e2b8f254e",
    "e16c6d1076af7a2bdb351e22176dd4b302f244ac4c3822604e2ec64a8a783d44",
    "llama.cpp.tar.gz",
)


def sha256(path: Path) -> str:
    with path.open("rb") as file:
        digest = hashlib.sha256()
        for block in iter(lambda: file.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def unpack_source(source: tuple[str, str, str], cache: Path, output: Path) -> None:
    url, checksum, name = source
    archive = cache / name
    if not archive.is_file() or sha256(archive) != checksum:
        temporary = archive.with_suffix(".download")
        try:
            with urllib.request.urlopen(url, timeout=90) as response, temporary.open("wb") as file:
                shutil.copyfileobj(response, file)
            if sha256(temporary) != checksum:
                raise ValueError(f"Source archive checksum mismatch for {name}")
            temporary.replace(archive)
        finally:
            temporary.unlink(missing_ok=True)
    output.mkdir(parents=True, exist_ok=True)
    subprocess.run(["tar", "-xf", str(archive), "-C", str(output), "--strip-components=1"], check=True)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aar", type=Path, required=True)
    parser.add_argument("--ndk", type=Path, required=True)
    parser.add_argument("--source-cache", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--jobs", type=int, default=4)
    args = parser.parse_args()
    args.source_cache.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="lami-geniex-") as work_dir:
        work = Path(work_dir)
        source = work / "source"
        llama = source / "third-party" / "llama.cpp"
        unpack_source(GENIEX, args.source_cache, source)
        unpack_source(LLAMA_CPP, args.source_cache, llama)
        # Keep the SDK's Android CPU load mode so packed weights don't sit
        # alongside a second resident copy in the original file mapping.
        for path, name in (
            (source, "01-mmproj-gpu-initialization-fallback.patch"),
            (llama, "02-mmproj-opencl-scheduler.patch"),
            (llama, "03-mmproj-position-embeddings-host.patch"),
        ):
            subprocess.run(["git", "apply", str(PATCH_DIR / name)], cwd=path, check=True)

        stock = work / "stock"
        with zipfile.ZipFile(args.aar) as archive:
            for name in archive.namelist():
                if name.startswith("jni/arm64-v8a/") and name.endswith(".so"):
                    archive.extract(name, stock)

        build = str(work / "build")
        subprocess.run([
            "cmake", "-S", str(PATCH_DIR), "-B", build, "-G", "Ninja",
            f"-DCMAKE_TOOLCHAIN_FILE={args.ndk / 'build/cmake/android.toolchain.cmake'}",
            "-DANDROID_ABI=arm64-v8a", "-DANDROID_PLATFORM=android-31", "-DANDROID_STL=c++_static",
            "-DCMAKE_BUILD_TYPE=Release", f"-DGENIEX_SOURCE_DIR={source}",
            f"-DGENIEX_AAR_LIB_DIR={stock / 'jni/arm64-v8a'}",
        ], check=True)
        subprocess.run(["cmake", "--build", build, "--parallel", str(args.jobs)], check=True)
        subprocess.run([
            "cmake", "--install", build, "--prefix", str(args.output), "--component", "replacements",
        ], check=True)


if __name__ == "__main__":
    main()
