#!/usr/bin/env python3
"""Compile/run small cache format and transaction tests; no model inference."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shlex
import subprocess
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--executorch-root", type=Path, required=True,
                        help="Pinned ExecuTorch checkout containing flatcc's xxhash.h")
    parser.add_argument("--output", type=Path,
                        help="Directory for the test binary, logs, and receipts")
    parser.add_argument("--cxx", default=os.environ.get("CXX", "c++"))
    parser.add_argument("--sanitize", action="store_true",
                        help="Run with AddressSanitizer and UndefinedBehaviorSanitizer")
    args = parser.parse_args()
    source_dir = Path(__file__).resolve().parent
    source = source_dir / "ggml_quant_cache_test.cpp"
    header = source_dir / "ggml_quant_cache.h"
    include = args.executorch_root.resolve() / "third-party/flatcc/external/hash"
    if not (include / "xxhash.h").is_file():
        parser.error("--executorch-root does not contain flatcc's xxhash.h")
    output = args.output.resolve() if args.output else Path(tempfile.mkdtemp(prefix="lami-cache-test-build-"))
    output.mkdir(parents=True, exist_ok=True)
    binary = output / "ggml_quant_cache_test"
    command = shlex.split(args.cxx) + [
        "-std=c++20", "-O2", "-pthread", "-Wall", "-Wextra", "-Werror",
        "-DLAMI_QWEN_ENABLE_GGML=1", "-I" + str(include),
        str(source), "-o", str(binary),
    ]
    if args.sanitize:
        command[1:1] = ["-fsanitize=address,undefined", "-fno-omit-frame-pointer"]
    receipt = {
        "compile": command,
        "source_sha256": hashlib.sha256(source.read_bytes()).hexdigest(),
        "header_sha256": hashlib.sha256(header.read_bytes()).hexdigest(),
        "xxhash_sha256": hashlib.sha256((include / "xxhash.h").read_bytes()).hexdigest(),
        "inference": False,
    }
    with (output / "compile.log").open("w") as log:
        compiled = subprocess.run(command, stdout=log, stderr=subprocess.STDOUT)
    receipt["compile_returncode"] = compiled.returncode
    if compiled.returncode:
        (output / "receipt.json").write_text(json.dumps(receipt, indent=2) + "\n")
        print((output / "compile.log").read_text(), end="")
        raise SystemExit(compiled.returncode)
    with (output / "checks.jsonl").open("w") as log:
        checked = subprocess.run([str(binary)], stdout=log, stderr=subprocess.STDOUT,
                                 timeout=30)
    receipt["test_returncode"] = checked.returncode
    (output / "receipt.json").write_text(json.dumps(receipt, indent=2) + "\n")
    print((output / "checks.jsonl").read_text(), end="")
    print("artifacts:", output)
    raise SystemExit(checked.returncode)


if __name__ == "__main__":
    main()
