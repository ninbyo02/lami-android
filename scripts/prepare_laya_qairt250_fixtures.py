#!/usr/bin/env python3
"""Prepare frozen JNI parity fixtures from a verified QAIRT 2.50 SM8750 run.

This is host-only. It does not run inference or contact a device. References must
come from run_sm8750.sh smoke/full output using the exact staged context/runtime.
The output is separate from the immutable bundle; pass it as fixturesPath to the
LayaQairt250InstrumentedTest instrumentation test.
"""

import argparse
import csv
import hashlib
import json
import math
from pathlib import Path
import re
import shutil
import struct
import tarfile
import tempfile

from stage_laya_qairt250_bundle import (
    BUILD_ID, LIBRARIES, VERSION, require, sha256, validate_context, verify_bundle,
)

NET_RUN_SHA256 = "dd38a6ba45af338896b470aac67be3fa4ed9e8e9ff27b2eaf93fc0fa4b101d53"
INPUT_SIZES = {"input_ids": 1024, "attention_mask": 1024, "marker_pos": 20, "marker_mask": 5}


def recorded_artifacts(path):
    entries = {}
    for line in path.read_text().splitlines():
        match = re.fullmatch(r"([0-9a-f]{64}) [ *](.+)", line)
        require(match is not None, f"Malformed SHA256 record in {path}")
        digest, name = match.groups()
        basename = Path(name).name
        require(basename not in entries, f"Ambiguous artifact basename: {basename}")
        entries[basename] = {"sha256": digest, "path": name}
    return entries


def require_hash(records, name, digest):
    require(name in records and records[name]["sha256"] == digest,
            f"Run provenance mismatch for {name}; use the same QAIRT 2.50 context/runtime/inputs")


def validate_provenance(bundle, run_dir, inputs_tar, input_list):
    manifest = verify_bundle(bundle)
    context = json.loads((run_dir / "context.json").read_text())
    validate_context(context)
    require(context == json.loads((bundle / "context-info.json").read_text()),
            "Run context metadata differs from the selected bundle")
    records = recorded_artifacts(run_dir / "artifact-sha256.txt")
    context_digest = manifest["files"]["router.bin"]["sha256"]
    contexts = [entry for name, entry in records.items() if name.endswith(".bin")]
    require(len(contexts) == 1 and contexts[0]["sha256"] == context_digest,
            "Run context SHA256 differs from the selected bundle")
    for name in LIBRARIES:
        require_hash(records, name, manifest["files"][f"runtime/{name}"]["sha256"])
    require_hash(records, "qnn-net-run", NET_RUN_SHA256)
    require_hash(records, inputs_tar.name, sha256(inputs_tar))
    require_hash(records, input_list.name, sha256(input_list))
    device = (run_dir / "device.txt").read_text().splitlines()
    for value in ("soc=SM8750", "abi=arm64-v8a", "backend=htp"):
        require(value in device, f"Run must record {value}")
    return context_digest, records


def validate_input_list(path):
    lines = path.read_text().splitlines()
    require(bool(lines), "Input list is empty")
    for index, line in enumerate(lines):
        expected = {f"{name}:=inputs/{index:04d}_{name}.raw" for name in INPUT_SIZES}
        parts = line.split()
        require(len(parts) == len(expected) and set(parts) == expected,
                f"Unexpected input mapping on line {index + 1}")
    return len(lines)


def read_input(archive, members, index, name):
    member_name = f"inputs/{index:04d}_{name}.raw"
    require(member_name in members, f"Missing archived input: {member_name}")
    member = members[member_name]
    require(member.isfile() and member.size == INPUT_SIZES[name],
            f"Invalid raw tensor entry: {member_name}")
    with archive.extractfile(member) as stream:
        raw = stream.read()
    require(len(raw) == INPUT_SIZES[name], f"Truncated input: {member_name}")
    if name == "marker_mask":
        require(all(value in (0, 1) for value in raw), f"Invalid marker mask: {member_name}")
    else:
        values = struct.unpack(f"<{len(raw) // 4}i", raw)
        limit = 256000 if name == "input_ids" else 256 if name == "marker_pos" else 2
        require(all(0 <= value < limit for value in values), f"Invalid tensor values: {member_name}")
    return raw


def prepare(bundle, run_dir, inputs_tar, input_list, output, count=10):
    require(count > 0, "--count must be positive")
    require(not output.exists() and not output.is_symlink(), f"Output already exists: {output}")
    require(not output.resolve().is_relative_to(bundle.resolve()),
            "Fixtures must be outside the immutable bundle; use the fixturesPath argument")
    context_digest, records = validate_provenance(bundle, run_dir, inputs_tar, input_list)
    input_count = validate_input_list(input_list)
    stage = "full" if (run_dir / "full-out").is_dir() else "smoke"
    results = run_dir / f"{stage}-out"
    expected_count = input_count if stage == "full" else 1
    require(results.is_dir(), "Run has no full-out or smoke-out results")
    actual_dirs = {path.name for path in results.glob("Result_*") if path.is_dir()}
    require(actual_dirs == {f"Result_{index}" for index in range(expected_count)},
            "Result coverage is incomplete or has unexpected indices")
    log_path = run_dir / f"{stage}-run.log"
    log = log_path.read_text()
    versions = re.findall(r"^qnn-net-run build version:\s*(\S+)\s*$", log, re.MULTILINE)
    require(versions == [BUILD_ID] and "Finished Executing Graphs" in log,
            "Reference log does not confirm a completed QAIRT 2.50 run")
    profile_path = run_dir / "profile.csv"
    if profile_path.is_file():
        versions_by_component = {"qnn-net-run version": set(), "Backend version": set()}
        with profile_path.open(newline="") as stream:
            for row in csv.reader(stream):
                if len(row) >= 2 and row[0].strip() in versions_by_component:
                    versions_by_component[row[0].strip()].add(row[1].strip())
        require(all(values == {BUILD_ID} for values in versions_by_component.values()),
                "Profile does not confirm the pinned QAIRT 2.50 runner and backend")
    selected = min(count, expected_count)
    cases = []
    raw_files = {}
    references = {}
    with tarfile.open(inputs_tar, "r:*") as archive:
        members = {}
        for member in archive.getmembers():
            require(member.name not in members, f"Duplicate archive entry: {member.name}")
            members[member.name] = member
        for index in range(selected):
            prefix = f"{index:04d}"
            raw_path = results / f"Result_{index}" / "logits.raw"
            raw = raw_path.read_bytes()
            require(len(raw) == 20, f"Expected five float32 logits: {raw_path}")
            logits = struct.unpack("<5f", raw)
            require(all(math.isfinite(value) for value in logits), f"Non-finite logits: {raw_path}")
            for name in INPUT_SIZES:
                raw_files[f"{prefix}_{name}.raw"] = read_input(archive, members, index, name)
            cases.append({"name": f"eval_{prefix}", "input_prefix": prefix, "expected_logits": logits})
            references[f"{stage}-out/Result_{index}/logits.raw"] = hashlib.sha256(raw).hexdigest()
    provenance = {
        "format_version": 1, "qairt_version": VERSION, "qairt_build_id": BUILD_ID,
        "context_sha256": context_digest, "reference": "same-context qnn-net-run float32 output",
        "source_run": str(run_dir), "source_stage": stage, "case_count": selected,
        "source_artifacts": records, "reference_logits_sha256": references,
        "context_metadata_sha256": sha256(run_dir / "context.json"),
        "run_log_sha256": sha256(log_path),
        "profile_sha256": sha256(profile_path) if profile_path.is_file() else None,
        "actions_executed_by_helper": False,
    }
    output.parent.mkdir(parents=True, exist_ok=True)
    scratch = Path(tempfile.mkdtemp(prefix=f".{output.name}-", dir=output.parent))
    try:
        for name, raw in raw_files.items():
            (scratch / name).write_bytes(raw)
        (scratch / "cases.json").write_text(json.dumps(cases, indent=2, allow_nan=False) + "\n")
        (scratch / "provenance.json").write_text(json.dumps(provenance, indent=2) + "\n")
        (scratch / "SHA256SUMS").write_text("".join(
            f"{sha256(path)}  {path.name}\n" for path in sorted(scratch.iterdir())))
        require(not output.exists() and not output.is_symlink(), f"Output appeared during preparation: {output}")
        scratch.rename(output)
    finally:
        if scratch.exists():
            shutil.rmtree(scratch)
    return selected


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bundle", type=Path, required=True)
    parser.add_argument("--run-dir", type=Path, required=True)
    parser.add_argument("--inputs-tar", type=Path, required=True)
    parser.add_argument("--input-list", type=Path, help="Defaults to input_list.txt beside --inputs-tar")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--count", type=int, default=10, help="First N cases, capped by available cases")
    args = parser.parse_args()
    input_list = args.input_list or args.inputs_tar.with_name("input_list.txt")
    count = prepare(args.bundle.resolve(), args.run_dir.resolve(), args.inputs_tar.resolve(),
                    input_list.resolve(), args.output.absolute(), args.count)
    print(f"Prepared {count} QAIRT {VERSION} parity cases: {args.output}")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, OSError, tarfile.TarError) as error:
        raise SystemExit(str(error)) from error
