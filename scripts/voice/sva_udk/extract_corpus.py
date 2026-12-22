import argparse
import concurrent.futures
import json
import struct
import subprocess
import uuid
from pathlib import Path

import numpy as np


def decode(path):
    command = [
        "ffmpeg",
        "-nostdin",
        "-v",
        "error",
        "-i",
        str(path),
        "-f",
        "s16le",
        "-ac",
        "1",
        "-ar",
        "16000",
        "-",
    ]
    raw = subprocess.check_output(command, timeout=30)
    samples = np.frombuffer(raw, dtype="<i2").astype(np.float32)
    if samples.size < 1600:
        raise ValueError(f"Too short: {path.name}")
    samples = samples[: 16000 * 20]
    peak = np.max(np.abs(samples))
    if peak <= 0:
        raise ValueError(f"Empty recording: {path.name}")
    samples = np.rint(samples * (16384.0 / peak)).astype("<i2")
    # Match the enrollment front end's gain normalization and provide independent
    # silence/noise frames for the silence-model training.
    samples = np.pad(samples, (8000, 8000), mode="constant")
    return samples


def run_features(root, serial, records, mode=0):
    adb = ["adb", "-s", serial]
    remote = "/data/local/tmp/lami-independent-features-" + uuid.uuid4().hex[:8]
    try:
        subprocess.run(
            adb + ["push", str(root / "feature_probe"), remote],
            check=True,
            stdout=subprocess.DEVNULL,
        )
        subprocess.run(adb + ["shell", "chmod", "700", remote], check=True)
        features = []
        # Keep each transaction bounded, including the vendor's temporary memory.
        for start in range(0, len(records), 32):
            chunk = records[start : start + 32]
            payload = b"".join(struct.pack("<I", len(x)) + x.tobytes() for x in chunk)
            result = subprocess.run(
                adb + ["shell", "-T", remote, str(mode)],
                input=payload,
                check=False,
                capture_output=True,
                timeout=120,
            )
            if result.returncode:
                raise RuntimeError(result.stderr.decode(errors="replace")[:1000])
            offset = 0
            for _ in chunk:
                (frames,) = struct.unpack_from("<I", result.stdout, offset)
                offset += 4
                if not 0 < frames <= 2500:
                    raise RuntimeError(f"Invalid frame count: {frames}")
                frame = np.frombuffer(
                    result.stdout, dtype="<i2", count=frames * 39, offset=offset
                ).reshape(-1, 39)
                features.append(frame.astype(np.float32) / 2048)
                offset += frames * 39 * 2
            if offset != len(result.stdout):
                raise RuntimeError("Unexpected feature response bytes")
            print(
                f"Extracted {len(features)}/{len(records)} clips, "
                + str(sum(len(x) for x in features))
                + " frames",
                flush=True,
            )
        return features
    finally:
        subprocess.run(
            adb + ["shell", "unlink", remote],
            check=False,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--split", default="train")
    parser.add_argument("--limit", type=int)
    parser.add_argument("--selection", default="corpus-selection.json")
    parser.add_argument("--offset", type=int, default=0)
    parser.add_argument("--output-name")
    parser.add_argument("--base-features", help="Append to an existing feature archive")
    args = parser.parse_args()
    selection = json.loads((args.root / "corpus" / args.selection).read_text())
    names = selection[args.split][args.offset :]
    if args.limit:
        names = names[: args.limit]
    paths = [args.root / "corpus" / name for name in names]
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as workers:
        records = list(workers.map(decode, paths))
    frames = run_features(args.root, args.serial, records)
    offsets = np.zeros(len(frames) + 1, dtype=np.int64)
    offsets[1:] = np.cumsum([len(f) for f in frames])
    features = np.concatenate(frames)
    sample_counts = np.array([len(r) for r in records])
    if args.base_features:
        with np.load(
            args.root / "results" / args.base_features, allow_pickle=False
        ) as base:
            features = np.concatenate([base["frames"], features])
            offsets = np.r_[base["offsets"], offsets[1:] + base["offsets"][-1]]
            names = np.r_[base["names"], names]
            sample_counts = np.r_[base["sample_counts"], sample_counts]
    output = args.root / "results" / (args.output_name or f"features-{args.split}.npz")
    output.parent.mkdir(parents=True, exist_ok=True)
    np.savez_compressed(
        output,
        frames=features,
        offsets=offsets,
        names=np.array(names),
        sample_counts=sample_counts,
    )
    print("Saved", output, "frames", int(offsets[-1]), flush=True)


if __name__ == "__main__":
    main()
