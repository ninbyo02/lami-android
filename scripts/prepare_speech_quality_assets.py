#!/usr/bin/env python3
"""Prepare pinned offline ASR assets; large model binaries stay in the local build cache."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import tarfile
import urllib.request


def valid(path, row):
    return (path.is_file() and path.stat().st_size == row["bytes"] and
            hashlib.file_digest(path.open("rb"), "sha256").hexdigest() == row["sha256"])


def prepare(manifest, cache, output, offline=False):
    data = json.loads(manifest.read_text())
    cache.mkdir(parents=True, exist_ok=True)
    rows = {row["name"]: row for row in data["files"]}
    if not all(valid(cache / name, row) for name, row in rows.items()):
        if "archive" not in data:
            for name, row in rows.items():
                if valid(cache / name, row):
                    continue
                if offline:
                    raise RuntimeError("Pinned model assets are missing from the local cache. Run once without --offline.")
                temporary = cache / (name + ".download")
                try:
                    with urllib.request.urlopen(row["url"], timeout=120) as source, temporary.open("wb") as target:
                        shutil.copyfileobj(source, target, 256 * 1024)
                    if not valid(temporary, row):
                        raise RuntimeError("Pinned model asset hash mismatch: " + name)
                    os.replace(temporary, cache / name)
                finally:
                    temporary.unlink(missing_ok=True)
            output.mkdir(parents=True, exist_ok=True)
            for name, row in rows.items():
                if not valid(output / name, row):
                    shutil.copyfile(cache / name, output / name)
            print("Verified and prepared offline model assets.")
            return
        archive = cache / "model.tar.bz2"
        if not valid(archive, data["archive"]):
            if offline:
                raise RuntimeError("Japanese ASR is missing from the local cache. Run this task once without --offline.")
            temporary = archive.with_suffix(".download")
            try:
                with urllib.request.urlopen(data["source"], timeout=120) as source, temporary.open("wb") as target:
                    shutil.copyfileobj(source, target, 256 * 1024)
                if not valid(temporary, data["archive"]):
                    raise RuntimeError("Japanese ASR archive hash mismatch")
                os.replace(temporary, archive)
            finally:
                temporary.unlink(missing_ok=True)
        with tarfile.open(archive, "r:bz2") as bundle:
            for entry in bundle:
                name = Path(entry.name).name
                if name not in rows or not entry.isfile():
                    continue
                if entry.size != rows[name]["bytes"]:
                    raise RuntimeError("Unexpected ASR model size")
                target = cache / (name + ".part")
                with bundle.extractfile(entry) as source, target.open("wb") as stream:
                    shutil.copyfileobj(source, stream, 256 * 1024)
                if not valid(target, rows[name]):
                    raise RuntimeError("ASR model hash mismatch: " + name)
                os.replace(target, cache / name)
    output.mkdir(parents=True, exist_ok=True)
    for name, row in rows.items():
        if not valid(output / name, row):
            shutil.copyfile(cache / name, output / name)
    print("Verified and prepared offline recognition assets.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    prepare(args.manifest, args.cache, args.output, args.offline)
