#!/usr/bin/env python3
"""Build a test-only JNI probe; production APK/native libraries are untouched."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import tarfile

SOURCE_SHA = "e16c6d1076af7a2bdb351e22176dd4b302f244ac4c3822604e2ec64a8a783d44"


def sha(path):
    return hashlib.file_digest(path.open("rb"), "sha256").hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ndk", type=Path, default=Path("/home/sato/Android/Sdk/ndk/28.2.13676358"))
    parser.add_argument("--source-archive", type=Path, default=Path("app/build/intermediates/geniex/source-archives/llama.cpp.tar.gz"))
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if sha(args.source_archive) != SOURCE_SHA:
        raise ValueError("Probe headers must match the application's pinned llama.cpp revision")
    args.output.mkdir(parents=True, exist_ok=True)
    include = args.output / "include"
    include.mkdir(exist_ok=True)
    with tarfile.open(args.source_archive) as archive:
        for entry in archive.getmembers():
            parts = Path(entry.name).parts[1:]
            if entry.isfile() and ((len(parts) == 2 and parts == ("include", "llama.h")) or
                                   (len(parts) == 3 and parts[:2] == ("ggml", "include") and parts[-1].endswith(".h"))):
                (include / parts[-1]).write_bytes(archive.extractfile(entry).read())
    source = Path(__file__).with_name("gguf_backend_probe.cpp").resolve()
    library = (args.output / "liblami_backend_probe.so").resolve()
    compiler = args.ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android31-clang++"
    command = [str(compiler), "-std=c++17", "-O2", "-shared", "-fPIC", "-static-libstdc++",
               "-Wall", "-Wextra", "-I", str(include.resolve()), str(source), "-llog", "-ldl", "-o", str(library)]
    subprocess.run(command, check=True)
    receipt = {"scope": "test_only_pinned_llama_core_probe", "source_archive_sha256": SOURCE_SHA,
               "source_sha256": sha(source), "library_sha256": sha(library), "library": str(library),
               "command": command, "production_libraries_modified": False}
    (args.output / "build-receipt.json").write_text(json.dumps(receipt, indent=2) + "\n")
    print(json.dumps({"library": str(library), "sha256": receipt["library_sha256"]}))


if __name__ == "__main__":
    main()
