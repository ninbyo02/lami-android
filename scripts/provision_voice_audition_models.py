#!/usr/bin/env python3
"""Verify and stage offline voice audition models in a debuggable LAMI app."""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import shlex
import subprocess
import sys
import tarfile
import tempfile
from typing import BinaryIO
import uuid


SUPER_FILES = (
    "duration_predictor.int8.onnx", "text_encoder.int8.onnx", "vector_estimator.int8.onnx",
    "vocoder.int8.onnx", "tts.json", "unicode_indexer.bin", "voice.bin",
)
SUPER_NPU_DIRECTORY = "files/local_models/tts_acceleration/supertonic3/light5-npu"
SUPER_NPU_ESTIMATOR_SHA256 = "20cd86fa5c6effedfda0e7cffe5b0569ca401c440a0c3a1d72bf39286c0db3fd"
SUPER_NPU_BUCKETS = (
    (32, 64, "ve-edge-t32-l64.bin", 133_033_984, "96a4039b75bb1059557a4be6abc823f08a43a71a35e53c196abda07b24ca5d0a"),
    (64, 128, "ve-edge-t64-l128.bin", 137_027_584, "86facb118fb3b5ccf5cbd656ba3e72a3b53e80ece52425d014309fb4ab3b9bdd"),
)
KOKORO_FILES = ("frontend.json", "render.onnx", "text.onnx")
QWEN_MANIFEST = "voice-text-bundle.json"
QWEN_MANIFEST_SHA256 = "0f9f647a3c2c39d7682b8769ef3bc8aa8327f93742e8ba59b2d35f1ec31c2bca"
QWEN_GPU_VARIANT = "lami-cute-gpu"
QWEN_GPU_PREDICTOR_VARIANT = "lami-cute-gpu-predictor"
QWEN_GPU_BF16_PREDICTOR_VARIANT = "lami-cute-gpu-predictor-bf16"
QWEN_GPU_BF16_PAIR_VARIANT = "lami-cute-gpu-predictor-bf16-pair"
QWEN_GPU_BATCHED_PREDICTOR_VARIANT = "lami-cute-gpu-predictor-t2"
QWEN_GPU_INT8_PREDICTOR_VARIANT = "lami-cute-gpu-predictor-int8"
QWEN_GPU_STATEFUL_WAVEFORM_VARIANT = "lami-cute-gpu-stateful-waveform"
QWEN_GPU_FILES = (
    ("talker-w8-decode-only.tflite", 456_497_776, "d2356cf5a22f7a0f7c0503592284c223f62811ddcd584602448babd29a036ac0"),
    ("codec_decoder_fp32.tflite", 457_272_972, "0fc9357526bd812f08bbb33c118ecbfbe2412d5886be55d3c1bfbb960edd625f"),
    ("libLiteRt.so", 5_629_696, "e5b7e3413a8b428b1a1b669f368cf613058868bc7b63e10d0b9c2e6ba55c97d8"),
    ("libLiteRtClGlAccelerator.so", 3_253_032, "c200369269a3994b646a8d0ac56ff29127c6ce742abcfd345a7d478eab3b6c6d"),
)
QWEN_GPU_PREDICTOR_FILES = (
    ("cp-fp32-cache16-grouped-delta.pte", 314_723_712, "fa0fc342d2d4079e91fa0aab787aba1708851228e786f4121282507f23585ea5"),
)
QWEN_GPU_BF16_PREDICTOR_FILES = (
    ("cp-bf16-storage-fp32.pte", 157_441_968, "150c7d9da98596acc4e6c8d90cb81e89c8a9a44c9093b4b3eb692aa8697c015c"),
)
QWEN_GPU_BF16_PAIR_FILES = (
    ("cp-bf16-independent-2.pte", 157_480_624, "f201d2a577818b71e8bef7e292da60f0c6505863b1e2079cf2ea831c538f3c78"),
)
QWEN_GPU_BATCHED_PREDICTOR_FILES = (
    ("cp-fp32-cache16-grouped-delta-t2.pte", 314_754_432, "6f495358804173bf7f1adc7f7a8c6cb1207a83b31af834fe73c0dd4d94a40d9f"),
)
QWEN_GPU_INT8_PREDICTOR_FILES = (
    ("cp-int8-cache16-grouped-dynamic.pte", 79_085_952, "3ff373ef9e94c6f6ebf4f914d5e5d6995ce14f2bcafb59e17a9b891fe362ee28"),
)
QWEN_GPU_STATEFUL_WAVEFORM_FILES = (
    ("speech-decoder-stateful-v7-t8.pte", 491_275_908, "996e570fda4f970c3e4d4fbd6ba093dd35c91f5b089b154ae2bbd445fa14d3d6"),
)
QWEN_PINNED_ASSETS = {
    QWEN_GPU_VARIANT: QWEN_GPU_FILES,
    QWEN_GPU_PREDICTOR_VARIANT: QWEN_GPU_PREDICTOR_FILES,
    QWEN_GPU_BF16_PREDICTOR_VARIANT: QWEN_GPU_BF16_PREDICTOR_FILES,
    QWEN_GPU_BF16_PAIR_VARIANT: QWEN_GPU_BF16_PAIR_FILES,
    QWEN_GPU_BATCHED_PREDICTOR_VARIANT: QWEN_GPU_BATCHED_PREDICTOR_FILES,
    QWEN_GPU_INT8_PREDICTOR_VARIANT: QWEN_GPU_INT8_PREDICTOR_FILES,
    QWEN_GPU_STATEFUL_WAVEFORM_VARIANT: QWEN_GPU_STATEFUL_WAVEFORM_FILES,
}
DIGEST = re.compile(r"[a-f0-9]{64}")
VARIANT = re.compile(r"[a-z0-9][a-z0-9_-]{0,47}")


@dataclass(frozen=True)
class Asset:
    name: str
    source: Path
    size: int
    digest: str


@dataclass(frozen=True)
class Bundle:
    source: Path
    target: str
    assets: tuple[Asset, ...]
    identity: str

    def summary(self) -> dict:
        return {
            "source": str(self.source), "target": self.target, "identity": self.identity,
            "files": len(self.assets), "bytes": sum(asset.size for asset in self.assets),
        }


def require(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)


def read_json(root: Path, name: str, max_bytes: int) -> tuple[dict, Asset]:
    source = (root / name).resolve(strict=True)
    require(source.is_file(), f"Missing bundle file: {name}")
    with source.open("rb") as stream:
        data = stream.read(max_bytes + 1)
    require(0 < len(data) <= max_bytes, f"Invalid metadata size: {name}")
    metadata = json.loads(data)
    require(isinstance(metadata, dict), f"Metadata must be an object: {name}")
    return metadata, Asset(name, source, len(data), hashlib.sha256(data).hexdigest())


def verify_asset(root: Path, name: str, entry: dict, existing: Asset | None = None) -> Asset:
    require(isinstance(entry, dict), f"Invalid file metadata: {name}")
    size = entry.get("bytes")
    expected = entry.get("sha256")
    require(type(size) is int and size > 0, f"Invalid file size: {name}")
    require(isinstance(expected, str) and DIGEST.fullmatch(expected) is not None, f"Invalid SHA-256: {name}")
    if existing is None:
        # Training revisions may share the same immutable ONNX files through symlinks.
        # Resolve and hash the source, and archive regular file bytes only.
        source = (root / name).resolve(strict=True)
        require(source.is_file() and source.stat().st_size == size, f"Size mismatch: {name}")
        digest = hashlib.sha256()
        with source.open("rb") as stream:
            for data in iter(lambda: stream.read(1024 * 1024), b""):
                digest.update(data)
        existing = Asset(name, source, size, digest.hexdigest())
    require(existing.size == size, f"Size mismatch: {name}")
    require(existing.digest == expected, f"SHA-256 mismatch: {name}")
    return existing


def validate_supertonic(root: Path, variant: str, manifest: dict) -> tuple[tuple[Asset, ...], str]:
    steps = 10 if variant == "hq10" else 5
    profile = manifest.get("profile")
    if isinstance(profile, str):
        step_profile = re.fullmatch(r"(?:hq|light|steps?)[ _-]?(\d+)", profile.strip(), re.IGNORECASE)
        require(step_profile is None or int(step_profile[1]) == steps, f"Supertonic variant {variant} uses {steps} steps")
    else:
        require(profile is None or isinstance(profile, dict), "Invalid Supertonic profile metadata")
    options = manifest.get("recommended_runtime_options", {})
    require(isinstance(options, dict), "Invalid Supertonic runtime options")
    for settings in (manifest, options, profile if isinstance(profile, dict) else {}):
        for key, expected in (("steps", steps), ("sid", 0)):
            require(key not in settings or type(settings[key]) is int and settings[key] == expected,
                    f"Supertonic variant {variant} requires {key}={expected}")

    rows = manifest.get("files")
    require(isinstance(rows, list) and len(rows) == len(SUPER_FILES) and
            all(isinstance(row, dict) and isinstance(row.get("name"), str) for row in rows),
            "Supertonic manifest must list seven runtime files")
    entries = {row["name"]: row for row in rows}
    require(entries.keys() == set(SUPER_FILES), "Supertonic manifest file list does not match the runtime")
    assets = tuple(verify_asset(root, name, entries[name]) for name in sorted(entries))
    canonical = [{"bytes": asset.size, "name": asset.name, "sha256": asset.digest} for asset in assets]
    identity = hashlib.sha256(json.dumps(canonical, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    require(identity == manifest.get("bundle_sha256"), "Supertonic bundle SHA-256 mismatch")
    size = sum(asset.size for asset in assets)
    require(manifest.get("total_bytes", size) == size, "Supertonic bundle size mismatch")
    return assets, identity


def read_supertonic_npu_bundle(directory: Path) -> Bundle:
    root = directory.resolve(strict=True)
    manifest, metadata = read_json(root, "manifest.json", 16_384)
    require(manifest.get("version") == 1 and manifest.get("backend") == "qnn-htp" and
            manifest.get("soc") == "SM8750" and manifest.get("qairtVersion") == "2.44.0.260225" and
            manifest.get("vectorEstimatorSha256") == SUPER_NPU_ESTIMATOR_SHA256,
            "Incompatible Supertonic Light5 NPU bundle")
    buckets = manifest.get("buckets")
    require(isinstance(buckets, list) and len(buckets) == len(SUPER_NPU_BUCKETS),
            "Incompatible Supertonic Light5 NPU context list")
    assets = []
    for entry, (tokens, frames, name, size, digest) in zip(buckets, SUPER_NPU_BUCKETS):
        require(entry == {"textTokens": tokens, "latentFrames": frames, "file": name,
                          "bytes": size, "sha256": digest}, f"Incompatible Supertonic NPU context: {name}")
        assets.append(verify_asset(root, name, entry))
    return Bundle(root, SUPER_NPU_DIRECTORY, (*assets, metadata), metadata.digest)


def validate_kokoro(root: Path, manifest: dict) -> tuple[tuple[Asset, ...], str]:
    integers = {"format_version": 1, "opset": 17, "sample_rate": 24_000, "channels": 1,
                "samples_per_frame": 600, "harmonics": 9, "acoustic_channels": 512, "prosody_channels": 640}
    frames = manifest.get("max_frames")
    require(all(type(manifest.get(key)) is int and manifest[key] == value for key, value in integers.items()) and
            manifest.get("runtime") == "onnxruntime-cpu" and manifest.get("origin") == "all-weights-random-initialized" and
            manifest.get("teacher_forced") is False and manifest.get("strict_state_reload") is True and
            type(frames) is int and 1 <= frames <= 600, "Incompatible Kokoro bundle format")
    checkpoint = manifest.get("checkpoint_sha256")
    require(isinstance(checkpoint, str) and DIGEST.fullmatch(checkpoint) is not None, "Invalid Kokoro checkpoint SHA-256")
    entries = manifest.get("files")
    require(isinstance(entries, dict) and entries.keys() == set(KOKORO_FILES),
            "Kokoro manifest file list does not match the runtime")

    frontend, asset = read_json(root, "frontend.json", 65_536)
    vocabulary = frontend.get("vocab")
    require(all(type(frontend.get(key)) is int and frontend[key] == value for key, value in
                {"bos_id": 0, "eos_id": 0, "min_tokens": 3, "max_tokens": 512}.items()) and
            isinstance(vocabulary, dict) and 1 <= len(vocabulary) <= 512 and
            all(len(symbol) == 1 and type(token) in (int, float) and 1 <= token <= 65_535 and int(token) == token
                for symbol, token in vocabulary.items()), "Invalid Kokoro phoneme vocabulary")
    assets = tuple(verify_asset(root, name, entries[name], asset if name == asset.name else None) for name in KOKORO_FILES)
    fingerprint = f"{checkpoint}\nmax_frames:{frames}\n" + "".join(
        f"{item.name}:{item.size}:{item.digest}\n" for item in assets)
    return assets, hashlib.sha256(fingerprint.encode()).hexdigest()


def validate_qwen(root: Path, manifest: dict, metadata: Asset) -> tuple[tuple[Asset, ...], str]:
    require(metadata.digest == QWEN_MANIFEST_SHA256, "Incompatible Qwen LAMI reference bundle")
    assets = []
    for name, digest in sorted(manifest["sha256"].items()):
        path = PurePosixPath(name)
        require(re.fullmatch(r"[A-Za-z0-9_./-]+", name) is not None and path.parts and
                not path.is_absolute() and path.as_posix() == name and ".." not in path.parts and name != ".",
                f"Unsafe Qwen asset path: {name!r}")
        source = root / path
        assets.append(verify_asset(root, name, {"bytes": source.stat().st_size, "sha256": digest}))
    return tuple(assets), metadata.digest


def validate_trained_kokoro(root: Path, manifest: dict) -> tuple[tuple[Asset, ...], str]:
    require(all(manifest.get(key) == value for key, value in
                {"format_version": 1, "runtime": "mediapipe-kokoro-cpu", "runtime_version": "1.2.2",
                 "voice_id": "jf_alpha", "locale": "ja", "sample_rate": 24_000, "channels": 1}.items()),
            "Incompatible trained Kokoro bundle")
    source = manifest.get("source")
    require(isinstance(source, dict) and
            source.get("style_sha256") == "4f8b06f9d1de8000285a83934053d844cede616be69a46eca21f19d4e9f10ac4",
            "Trained Kokoro bundle requires the shared LAMI voice style")
    entries = manifest.get("files")
    require(isinstance(entries, dict) and entries.keys() == {"model.litertlm"} and
            isinstance(entries["model.litertlm"], dict) and entries["model.litertlm"].get("bytes") == 294_783_298,
            "Invalid trained Kokoro file list")
    asset = verify_asset(root, "model.litertlm", entries["model.litertlm"])
    return (asset,), asset.digest


def read_bundle(directory: Path, family: str, variant: str) -> Bundle:
    require(VARIANT.fullmatch(variant) is not None, f"Invalid variant ID: {variant!r}")
    root = directory.resolve(strict=True)
    target = f"files/local_models/tts_audition/{family}/{variant}"
    if family == "qwen3" and variant in QWEN_PINNED_ASSETS:
        files = QWEN_PINNED_ASSETS[variant]
        assets = tuple(verify_asset(root, name, {"bytes": size, "sha256": digest})
                       for name, size, digest in files)
        fingerprint = "".join(f"{asset.digest}  {asset.name}\n" for asset in assets)
        return Bundle(root, target, assets, hashlib.sha256(fingerprint.encode()).hexdigest())
    if family == "qwen3":
        manifest, metadata = read_json(root, QWEN_MANIFEST, 4_194_304)
        assets, identity = validate_qwen(root, manifest, metadata)
    else:
        manifest, metadata = read_json(root, "manifest.json", 1_048_576)
        if family == "supertonic3":
            assets, identity = validate_supertonic(root, variant, manifest)
        elif family == "kokoro-trained":
            assets, identity = validate_trained_kokoro(root, manifest)
        else:
            assets, identity = validate_kokoro(root, manifest)
    return Bundle(root, target, (*assets, metadata), identity)


class HashingReader:
    def __init__(self, stream: BinaryIO):
        self.stream = stream
        self.digest = hashlib.sha256()

    def read(self, size: int = -1) -> bytes:
        data = self.stream.read(size)
        self.digest.update(data)
        return data


def write_tar(bundle: Bundle, destination: BinaryIO) -> None:
    with tarfile.open(fileobj=destination, mode="w|", format=tarfile.USTAR_FORMAT) as archive:
        for asset in bundle.assets:
            require(asset.source.is_file() and asset.source.stat().st_size == asset.size,
                    f"File changed after validation: {asset.name}")
            info = tarfile.TarInfo(asset.name)
            info.size = asset.size
            info.mode = 0o600
            with asset.source.open("rb") as stream:
                reader = HashingReader(stream)
                archive.addfile(info, reader)
                require(reader.digest.hexdigest() == asset.digest, f"File changed during upload: {asset.name}")


class Adb:
    def __init__(self, command: str, serial: str, package: str):
        self.prefix = [command, "-s", serial]
        self.package = package

    def app_command(self, script: str) -> list[str]:
        return [*self.prefix, "shell", "-T", shlex.join(["run-as", self.package, "sh", "-c", script])]

    def app_run(self, script: str) -> str:
        return subprocess.check_output(self.app_command(script), text=True).strip()

    def upload(self, bundle: Bundle, stage: str) -> None:
        script = f"umask 077; mkdir -p {shlex.quote(stage)} && tar -xf - -C {shlex.quote(stage)}"
        with tempfile.TemporaryFile() as output, subprocess.Popen(
            self.app_command(script), stdin=subprocess.PIPE, stdout=output, stderr=output,
        ) as process:
            assert process.stdin is not None
            try:
                with process.stdin:
                    write_tar(bundle, process.stdin)
            except BrokenPipeError:
                pass  # The remote tar error below is more useful than a closed pipe.
            except BaseException:
                process.terminate()
                raise
            status = process.wait()
            if status != 0:
                output.seek(0)
                raise RuntimeError(f"ADB tar upload failed ({status}): {output.read(8192).decode(errors='replace')}")


def provision(adb: Adb, bundle: Bundle) -> None:
    parent, variant = bundle.target.rsplit("/", 1)
    token = uuid.uuid4().hex
    stage = f"{parent}/.{variant}.stage-{token}"
    backup = f"{parent}/.{variant}.previous-{token}"
    lock = f"{parent}/.{variant}.lock"
    try:
        adb.upload(bundle, stage)
        paths = [shlex.quote(f"{stage}/{asset.name}") for asset in bundle.assets]
        output = adb.app_run("sha256sum " + " ".join(paths))
        require([line.split(maxsplit=1)[0] for line in output.splitlines() if line.strip()] ==
                [asset.digest for asset in bundle.assets], "Device SHA-256 mismatch")

        target_q, stage_q, backup_q, lock_q = map(shlex.quote, (bundle.target, stage, backup, lock))
        adb.app_run(f"""
set -e
mkdir {lock_q}
trap 'rmdir {lock_q}' EXIT
if [ -e {target_q} ]; then mv {target_q} {backup_q}; fi
if ! mv {stage_q} {target_q}; then
    if [ -e {backup_q} ]; then mv {backup_q} {target_q}; fi
    exit 1
fi
if [ -e {backup_q} ]; then rm -r {backup_q}; fi
""")
    finally:
        quoted = shlex.quote(stage)
        try:
            adb.app_run(f"if [ -e {quoted} ]; then rm -r {quoted}; fi")
        except (OSError, subprocess.SubprocessError) as error:
            print(f"Could not remove staging directory {stage}: {error}", file=sys.stderr)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Explicit ADB target; unused with --dry-run")
    parser.add_argument("--package", default="io.github.ninbyo02.lami")
    parser.add_argument("--adb", default="adb", help="ADB executable")
    parser.add_argument("--supertonic-model-dir", type=Path)
    parser.add_argument("--supertonic-variant", default="light5")
    parser.add_argument("--supertonic-npu-dir", type=Path, help="Directory with the verified SM8750 Light5 NPU contexts")
    parser.add_argument("--kokoro-model-dir", type=Path)
    parser.add_argument("--kokoro-variant", default="stage17")
    parser.add_argument("--qwen-model-dir", type=Path)
    parser.add_argument("--qwen-gpu-model-dir", type=Path, help="Directory with the verified Qwen GPU payload")
    parser.add_argument("--qwen-gpu-predictor-dir", type=Path,
                        help="Directory with the optional verified FP32 CPU Code Predictor for the Qwen GPU model")
    parser.add_argument("--qwen-gpu-bf16-predictor-dir", type=Path,
                        help="Directory with the verified BF16-storage, FP32-compute Code Predictor")
    parser.add_argument("--qwen-gpu-bf16-pair-dir", type=Path,
                        help="Directory with the verified BF16 Code Predictor for two independent segments")
    parser.add_argument("--qwen-gpu-batched-predictor-dir", type=Path,
                        help="Directory with the verified FP32 CPU Code Predictor with two-step prefill")
    parser.add_argument("--qwen-gpu-int8-predictor-dir", type=Path,
                        help="Directory with the verified diagnostic INT8 CPU Code Predictor")
    parser.add_argument("--qwen-gpu-stateful-waveform-dir", type=Path,
                        help="Directory with the optional verified streaming waveform decoder for the Qwen GPU model")
    parser.add_argument("--trained-kokoro-model-dir", type=Path)
    parser.add_argument("--dry-run", action="store_true", help="Verify local files without invoking ADB")
    args = parser.parse_args(argv)
    try:
        require(bool(args.serial.strip()), "ADB target cannot be empty")
        require(re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+", args.package) is not None,
                "Invalid Android package name")
        choices = ((args.qwen_model_dir, "qwen3", "lami-cute"),
                   (args.qwen_gpu_model_dir, "qwen3", QWEN_GPU_VARIANT),
                   (args.qwen_gpu_predictor_dir, "qwen3", QWEN_GPU_PREDICTOR_VARIANT),
                   (args.qwen_gpu_bf16_predictor_dir, "qwen3", QWEN_GPU_BF16_PREDICTOR_VARIANT),
                   (args.qwen_gpu_bf16_pair_dir, "qwen3", QWEN_GPU_BF16_PAIR_VARIANT),
                   (args.qwen_gpu_batched_predictor_dir, "qwen3", QWEN_GPU_BATCHED_PREDICTOR_VARIANT),
                   (args.qwen_gpu_int8_predictor_dir, "qwen3", QWEN_GPU_INT8_PREDICTOR_VARIANT),
                   (args.qwen_gpu_stateful_waveform_dir, "qwen3", QWEN_GPU_STATEFUL_WAVEFORM_VARIANT),
                   (args.supertonic_model_dir, "supertonic3", args.supertonic_variant),
                   (args.kokoro_model_dir, "kokoro", args.kokoro_variant),
                   (args.trained_kokoro_model_dir, "kokoro-trained", "lami-shared12"))
        bundles = [read_bundle(path, family, variant) for path, family, variant in choices if path is not None]
        if args.supertonic_npu_dir is not None:
            bundles.append(read_supertonic_npu_bundle(args.supertonic_npu_dir))
        require(bool(bundles), "Supply at least one model directory")
        print(json.dumps({"dry_run": args.dry_run, "serial": args.serial, "package": args.package,
                          "bundles": [bundle.summary() for bundle in bundles]}, indent=2), flush=True)
        if args.dry_run:
            return 0
        adb = Adb(args.adb, args.serial, args.package)
        state = subprocess.check_output([*adb.prefix, "get-state"], text=True).strip()
        require(state == "device", "ADB target is not connected")
        adb.app_run("pwd")
        for bundle in bundles:
            provision(adb, bundle)
            print(f"Provisioned {bundle.target}", flush=True)
        return 0
    except (ValueError, OSError, RuntimeError, subprocess.SubprocessError) as error:
        print(f"Provisioning failed: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
