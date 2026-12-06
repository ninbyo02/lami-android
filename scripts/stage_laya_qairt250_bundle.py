#!/usr/bin/env python3
"""Stage an immutable Laya SM8750 bundle built with QAIRT 2.50.40.260831."""

import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

VERSION = "2.50.40.260831"
BUILD_ID = "v2.50.40.260831140417"
BUNDLE_NAME = f"qairt-{VERSION}"
DEFAULT_SDK = Path.home() / "compose/qairt/workspace/sdk/qairt" / VERSION
# Official SDK library hashes, from the archive verified in the QAIRT migration.
LIBRARIES = {
    "libQnnHtp.so": ("aarch64-android", "d299323d79868adbb18997c8e99ae18f961005589ab137f56a51d27e67d6bf0f"),
    "libQnnSystem.so": ("aarch64-android", "b30bd9880dc48f6c5349185a7d45b326f8a064b10072e60094354fa23d9a2027"),
    "libQnnHtpV79Stub.so": ("aarch64-android", "166a3bb724c448e9425aa8f98f16b25aa1465eae6334553e408da7256d76fc99"),
    "libQnnHtpV79Skel.so": ("hexagon-v79/unsigned", "53ad8cde08c1ca2c95bdde7f6f10ab8855f5423edb16e1e7fd6e724ffc27c32b"),
    "libQnnHtpV79.so": ("hexagon-v79/unsigned", "f07b3e9d3f4709d5fa4a9573e7368143f716b311ba722157fd03729544576764"),
    "libQnnHexagonSkel_dspApp.so": ("hexagon-v79/unsigned", "ba133ec0f6427fb07ae8c0975ebfe4975abb6a21784af40c5394be04c6bef135"),
}


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def require(condition, message):
    if not condition:
        raise ValueError(message)


def validate_context(document):
    require(document["version"] == "QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_3",
            "Expected context metadata V3")
    info = document["info"]
    require((info["buildId"], info["coreApiVersion"], info["backendApiVersion"]) ==
            (BUILD_ID, "2.39.0", "5.50.0"), "Context was not compiled with pinned QAIRT 2.50.40")
    require((info["backendId"], info["socModel"], info["contextMetadata"]["info"]["dspArch"]) ==
            (6, 69, 79), "Context must target SM8750 HTP V79")
    require(info["contextMetadata"]["version"] == "QNN_SYSTEM_CONTEXT_HTP_CONTEXT_INFO_BLOB_VERSION_V1",
            "Expected HTP context metadata V1")
    require(info["numGraphs"] == 1 and len(info["graphs"]) == 1, "Expected one Laya graph")
    entry = info["graphs"][0]
    require(entry["version"] == "QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_3", "Expected graph metadata V3")
    graph = entry["info"]
    require(graph["graphName"] == "laya_enc87_finite_qnn", "Unexpected Laya graph name")
    contracts = {
        "graphInputs": [
            ("input_ids", "QNN_DATATYPE_INT_32", 256),
            ("attention_mask", "QNN_DATATYPE_INT_32", 256),
            ("marker_pos", "QNN_DATATYPE_INT_32", 5),
            ("marker_mask", "QNN_DATATYPE_BOOL_8", 5),
        ],
        "graphOutputs": [
            ("logits", "QNN_DATATYPE_UFIXED_POINT_16", 5),
            ("act_logits", "QNN_DATATYPE_UFIXED_POINT_16", 2),
        ],
    }
    for key, expected in contracts.items():
        entries = graph[key]
        require(graph["numGraphInputs" if key == "graphInputs" else "numGraphOutputs"] == len(expected),
                f"Unexpected {key} metadata count")
        require(len(entries) == len(expected), f"Unexpected {key} count")
        for tensor_entry, (name, dtype, width) in zip(entries, expected):
            tensor = tensor_entry["info"]
            direction = "QNN_TENSOR_TYPE_APP_WRITE" if key == "graphInputs" else "QNN_TENSOR_TYPE_APP_READ"
            require(tensor_entry["version"] == "QNN_TENSOR_VERSION_2" and
                    (tensor["name"], tensor["dataType"], tensor["rank"], tensor["dimensions"],
                     tensor["type"], tensor["dataFormat"]) ==
                    (name, dtype, 2, [1, width], direction, "QNN_TENSOR_DATA_FORMAT_FLAT_BUFFER"),
                    f"Unexpected tensor contract: {name}")
            require(not any(tensor.get("isDynamicDimensions", [])),
                    f"Dynamic tensor is not supported: {name}")
            if key == "graphOutputs":
                quant = tensor["quantizeParams"]
                require(quant["definition"] == "QNN_DEFINITION_DEFINED" and
                        quant["quantizationEncoding"] == "QNN_QUANTIZATION_ENCODING_SCALE_OFFSET",
                        f"Invalid quantization: {name}")
                scale = quant["scaleOffset"]["scale"]
                require(math.isfinite(scale) and scale > 0, f"Invalid scale: {name}")


def verify_bundle(bundle):
    """Validate the complete file set before staging, transfer or reuse."""
    require(bundle.is_dir() and not bundle.is_symlink(), f"Missing bundle: {bundle}")
    manifest = json.loads((bundle / "manifest.json").read_text())
    require(manifest["format_version"] == 1 and manifest["qairt_version"] == VERSION and
            manifest["qairt_build_id"] == BUILD_ID, "Unexpected Laya bundle version")
    expected = {"router.bin", "context-info.json"} | {f"runtime/{name}" for name in LIBRARIES}
    require(set(manifest["files"]) == expected, "Bundle manifest has an unexpected file set")
    actual = set()
    for path in bundle.rglob("*"):
        require(not path.is_symlink(), f"Bundle symlink is not allowed: {path}")
        if path.is_file():
            actual.add(path.relative_to(bundle).as_posix())
    require(actual == expected | {"manifest.json", "SHA256SUMS"}, "Bundle has missing or unexpected files")
    for name, metadata in manifest["files"].items():
        path = bundle / name
        require(path.is_file() and path.stat().st_size == metadata["size"] and metadata["size"] > 0,
                f"Missing or truncated bundle file: {name}")
        require(sha256(path) == metadata["sha256"], f"Bundle checksum mismatch: {name}")
    for name, (_, digest) in LIBRARIES.items():
        require(manifest["files"][f"runtime/{name}"]["sha256"] == digest,
                f"Runtime does not match the official QAIRT {VERSION} library: {name}")
    validate_context(json.loads((bundle / "context-info.json").read_text()))
    checksum_names = sorted(expected | {"manifest.json"})
    sums = "".join(f"{sha256(bundle / name)}  {name}\n" for name in checksum_names)
    require((bundle / "SHA256SUMS").read_text() == sums, "Invalid SHA256SUMS")
    return manifest


def stage(context, sdk, output):
    require(not output.exists() and not output.is_symlink(), f"Output already exists: {output}")
    require(context.is_file() and context.stat().st_size > 0, f"Missing context: {context}")
    metadata = (sdk / "sdk.yaml").read_text()
    require(re.search(r"^version: 2\.50\.40\s*$", metadata, re.MULTILINE) is not None and
            re.search(r"^build_id: 260831140417\s*$", metadata, re.MULTILINE) is not None,
            f"Expected the official QAIRT {VERSION} SDK")
    for name, (subdir, digest) in LIBRARIES.items():
        source = sdk / "lib" / subdir / name
        require(source.is_file() and sha256(source) == digest, f"SDK library checksum mismatch: {source}")
    output.parent.mkdir(parents=True, exist_ok=True)
    scratch = Path(tempfile.mkdtemp(prefix=f".{output.name}-", dir=output.parent))
    try:
        (scratch / "runtime").mkdir()
        shutil.copyfile(context, scratch / "router.bin")
        env = os.environ.copy()
        env["LD_LIBRARY_PATH"] = str(sdk / "lib/x86_64-linux-clang")
        inspect = subprocess.run(
            [str(sdk / "bin/x86_64-linux-clang/qnn-context-binary-utility"),
             "--context_binary", str(scratch / "router.bin"),
             "--json_file", str(scratch / "context-info.json")],
            env=env, capture_output=True, text=True, timeout=120)
        require(inspect.returncode == 0, f"Context inspection failed:\n{inspect.stdout}\n{inspect.stderr}")
        validate_context(json.loads((scratch / "context-info.json").read_text()))
        for name, (subdir, _) in LIBRARIES.items():
            shutil.copyfile(sdk / "lib" / subdir / name, scratch / "runtime" / name)
        files = sorted(path for path in scratch.rglob("*") if path.is_file())
        manifest = {
            "format_version": 1, "qairt_version": VERSION, "qairt_build_id": BUILD_ID,
            "graph": "laya_enc87_finite_qnn", "soc": "SM8750", "htp_arch": 79,
            "files": {path.relative_to(scratch).as_posix():
                      {"sha256": sha256(path), "size": path.stat().st_size} for path in files},
        }
        (scratch / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
        files.append(scratch / "manifest.json")
        (scratch / "SHA256SUMS").write_text("".join(
            f"{sha256(path)}  {path.relative_to(scratch).as_posix()}\n"
            for path in sorted(files)))
        verify_bundle(scratch)
        require(not output.exists() and not output.is_symlink(), f"Output appeared during staging: {output}")
        scratch.rename(output)
        print(f"Staged and verified QAIRT {VERSION} Laya bundle: {output}")
    finally:
        if scratch.exists():
            shutil.rmtree(scratch)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--context", type=Path)
    parser.add_argument("--sdk", type=Path, default=Path(os.environ.get("QAIRT_SDK_ROOT", DEFAULT_SDK)))
    parser.add_argument("--output", type=Path)
    parser.add_argument("--verify-bundle", type=Path, help="Verify an existing bundle; no device access")
    args = parser.parse_args()
    if args.verify_bundle:
        require(args.context is None and args.output is None, "--verify-bundle cannot be combined with staging")
        verify_bundle(args.verify_bundle.resolve())
        print(f"Verified QAIRT {VERSION} bundle: {args.verify_bundle}")
    else:
        if not args.context or not args.output:
            parser.error("--context and --output are required")
        stage(args.context.resolve(), args.sdk.resolve(), args.output.absolute())


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, OSError, subprocess.SubprocessError) as error:
        raise SystemExit(str(error)) from error
