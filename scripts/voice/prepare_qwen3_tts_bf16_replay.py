#!/usr/bin/env python3
"""Pack captured Code Predictor steps and the production rotary values for replay."""

import argparse
import hashlib
import json
from pathlib import Path

import numpy as np


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--captures", type=Path, nargs="+", required=True)
    parser.add_argument("--bundle-manifest", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--stride-frames", type=int, default=8)
    args = parser.parse_args()
    if args.stride_frames < 1 or args.output.exists():
        parser.error("Expected a positive stride and a new output file")

    manifest = json.loads(args.bundle_manifest.read_text())
    frames = []
    for directory in args.captures:
        records = json.loads((directory / "manifest.json").read_text())["records"]
        if len(records) % 16:
            raise ValueError(f"Capture in {directory} has an incomplete frame")
        for start in range(0, len(records), 16 * args.stride_frames):
            frame = records[start:start + 16]
            if [record["position"] for record in frame] != list(range(16)):
                raise ValueError(f"Invalid step order in {directory}")
            rows = []
            for position, record in enumerate(frame):
                file = directory / record["file"]
                if hashlib.sha256(file.read_bytes()).hexdigest() != record["sha256"]:
                    raise ValueError(f"Capture checksum mismatch in {file}")
                with np.load(file, allow_pickle=False) as captured:
                    hidden = captured["embeddings"].reshape(1024)
                rows.append(np.concatenate((hidden, manifest["rope_cos"][position],
                                            manifest["rope_sin"][position])))
            frames.append(rows)
    if not frames:
        raise ValueError("No complete frames were captured")
    with args.output.open("xb") as output:
        output.write(np.asarray(frames, dtype="<f4").tobytes())
    print(f"{len(frames)} frames, {len(frames) * 16} steps")


if __name__ == "__main__":
    main()
