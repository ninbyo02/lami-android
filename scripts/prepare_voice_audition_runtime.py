#!/usr/bin/env python3
"""Stage the Android Sherpa/ONNX runtime shared by the voice audition models."""

import argparse
import hashlib
from pathlib import Path
import shutil
from tempfile import NamedTemporaryFile
from urllib.request import urlopen
from zipfile import ZipFile


VERSION = "1.13.6"
URL = f"https://github.com/k2-fsa/sherpa-onnx/releases/download/v{VERSION}/sherpa-onnx-{VERSION}.aar"
STOCK_SHA256 = "0012d9a28f15bd6fb966b62b70a75da3990512fdccce28b83098248ce4be1698"


def file_hash(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--override", type=Path)
    args = parser.parse_args()
    target = args.output
    if not args.override and target.is_file() and file_hash(target) == STOCK_SHA256:
        return

    target.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=target.parent, suffix=".aar", delete=False) as temporary:
        staged = Path(temporary.name)
    try:
        if args.override:
            shutil.copyfile(args.override, staged)
        else:
            with urlopen(URL, timeout=90) as response, staged.open("wb") as output:
                shutil.copyfileobj(response, output)
            if file_hash(staged) != STOCK_SHA256:
                raise ValueError("Downloaded Sherpa AAR does not match the pinned SHA-256")

        with ZipFile(staged) as archive:
            required = {"classes.jar"} | {
                f"jni/{abi}/{library}"
                for abi in ("arm64-v8a", "x86_64")
                for library in ("libonnxruntime.so", "libsherpa-onnx-jni.so")
            }
            if not required.issubset(archive.namelist()):
                raise ValueError("Sherpa AAR is missing classes or native libraries")
        staged.replace(target)
    finally:
        staged.unlink(missing_ok=True)


if __name__ == "__main__":
    main()
